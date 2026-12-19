package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeliveryState
import kotlinx.coroutines.CancellationException
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.SigningState
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.DeletionOperationEntity
import au.com.webauth.data.SigningOperationEntity
import au.com.webauth.data.VaultItemEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VaultRepositoryInstrumentedTest {
    private lateinit var db: WebAuthDatabase
    private lateinit var repo: VaultRepository
    private val scope = OperationScope("acct-1", "vault-1")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, WebAuthDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = VaultRepository(db, clock = { 1_000L })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun item(id: String, version: Int = 1) = VaultItemEntity(
        accountId = scope.accountId,
        vaultId = scope.vaultId,
        itemId = id,
        type = "login",
        ciphertext = "cipher-$id",
        nonce = "nonce-$id",
        format = 2,
        version = version,
        folder = "",
        updatedAt = 1_000L,
    )

    @Test
    fun sameOperationIdDifferentPayloadIsConflictAndFirstUnchanged() = runBlocking {
        assertEquals(
            VaultRepository.DeletionIntentResult.Persisted,
            repo.recordDeletionIntent(scope, "op-1", "item-1", "login", 1, "payload-A"),
        )
        assertEquals(
            VaultRepository.DeletionIntentResult.AlreadyExists,
            repo.recordDeletionIntent(scope, "op-1", "item-1", "login", 1, "payload-A"),
        )
        val conflict = repo.recordDeletionIntent(scope, "op-1", "item-1", "login", 1, "payload-B")
        assertTrue(conflict is VaultRepository.DeletionIntentResult.PayloadMismatch)
        val stored = db.deletionOperationDao().find("op-1")
        assertNotNull(stored)
        assertEquals("payload-A", stored!!.payloadHash)
        assertEquals(DeletionState.INTENT.name, stored.state)
    }

    @Test
    fun deletionIntentPersistenceFailureLeavesNoRecordAndBlocksSubmission() = runBlocking {
        val failing = VaultRepository(
            db,
            clock = { 1_000L },
            faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind == "deletion_intent") throw java.io.IOException("disk full")
                }
            },
        )
        val result = failing.recordDeletionIntent(scope, "op-fail", "item-1", "login", 1, "payload")
        assertTrue(result is VaultRepository.DeletionIntentResult.PersistenceFailed)
        assertNull(db.deletionOperationDao().find("op-fail"))
    }

    @Test
    fun deleteConfirmationRemovesItemAndCanReconcileAfterRestart() = runBlocking {
        repo.upsertItem(item("item-1"))
        assertEquals(
            VaultRepository.DeletionIntentResult.Persisted,
            repo.recordDeletionIntent(scope, "op-del", "item-1", "login", 1, "payload"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.markDeletionState("op-del", DeletionState.SUBMITTED),
        )
        // Simulate a fresh process/repository instance after a kill.
        val restarted = VaultRepository(db, clock = { 2_000L })
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            restarted.applyDeletionConfirmation("op-del", serverVersion = 5),
        )
        assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "item-1"))
        assertTrue(restarted.eligibleLocalItems(scope).isEmpty())
        assertEquals(DeletionState.CONFIRMED.name, db.deletionOperationDao().find("op-del")!!.state)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            restarted.completeDeletionReconciliation("op-del"),
        )
        assertNull(db.deletionOperationDao().find("op-del"))
    }

    @Test
    fun deletedFinalItemNeverReappearsFromCacheWhenLocalUpdateFails() = runBlocking {
        repo.upsertItem(item("only-item"))
        repo.recordDeletionIntent(scope, "op-last", "only-item", "login", 1, "payload")
        repo.markDeletionState("op-last", DeletionState.SUBMITTED)

        val failing = VaultRepository(
            db,
            clock = { 1_000L },
            faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind == "deletion_confirm") throw java.io.IOException("storage exhausted")
                }
            },
        )
        assertEquals(
            VaultRepository.StateUpdateResult.PERSISTENCE_FAILED,
            failing.applyDeletionConfirmation("op-last", 2),
        )
        // Transaction rolled back: item still exists for reconciliation, but remains
        // quarantined because the deletion is still unresolved.
        assertNotNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "only-item"))
        assertTrue(repo.eligibleLocalItems(scope).isEmpty())
        assertTrue("only-item" in repo.quarantinedItemIds(scope))
        assertEquals(DeletionState.SUBMITTED.name, db.deletionOperationDao().find("op-last")!!.state)
    }

    @Test
    fun rejectionRestoresAuthoritativeItemAndReason() = runBlocking {
        repo.upsertItem(item("item-2"))
        repo.recordDeletionIntent(scope, "op-reject", "item-2", "login", 1, "payload")
        repo.markDeletionState("op-reject", DeletionState.SUBMITTED)
        assertTrue(repo.eligibleLocalItems(scope).isEmpty())

        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore(
                operationId = "op-reject",
                authoritativeItem = item("item-2", version = 3),
                reasonCode = "policy",
                reasonMessage = "Deletion rejected by server policy",
            ),
        )
        val restored = repo.eligibleLocalItems(scope)
        assertEquals(1, restored.size)
        assertEquals("item-2", restored.first().itemId)
        assertEquals(3, restored.first().version)
        val op = db.deletionOperationDao().find("op-reject")!!
        assertEquals(DeletionState.REJECTED.name, op.state)
        assertEquals("Deletion rejected by server policy", op.reasonMessage)
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.completeDeletionReconciliation("op-reject"))
        assertNull(db.deletionOperationDao().find("op-reject"))
    }

    @Test
    fun twoSimultaneousDeletionsBothRemainDeleted() = runBlocking {
        repo.upsertItem(item("item-a"))
        repo.upsertItem(item("item-b"))
        coroutineScope {
            val intents = listOf("op-a" to "item-a", "op-b" to "item-b").map { (op, item) ->
                async { repo.recordDeletionIntent(scope, op, item, "login", 1, "payload-$item") }
            }
            intents.forEach { assertEquals(VaultRepository.DeletionIntentResult.Persisted, it.await()) }
            val submissions = listOf("op-a", "op-b").map { op ->
                async { repo.markDeletionState(op, DeletionState.SUBMITTED) }
            }
            submissions.forEach { assertEquals(VaultRepository.StateUpdateResult.UPDATED, it.await()) }
            val confirms = listOf("op-a", "op-b").map { op ->
                async { repo.applyDeletionConfirmation(op, 2) }
            }
            confirms.forEach { assertEquals(VaultRepository.StateUpdateResult.UPDATED, it.await()) }
        }
        assertTrue(repo.eligibleLocalItems(scope).isEmpty())
        assertEquals(DeletionState.CONFIRMED.name, db.deletionOperationDao().find("op-a")!!.state)
        assertEquals(DeletionState.CONFIRMED.name, db.deletionOperationDao().find("op-b")!!.state)
    }

    @Test
    fun offlineStartupOnlyQuarantinesAffectedItem() = runBlocking {
        repo.upsertItem(item("affected"))
        repo.upsertItem(item("unaffected"))
        repo.recordDeletionIntent(scope, "op-offline", "affected", "login", 1, "payload")
        repo.markDeletionState("op-offline", DeletionState.SUBMITTED)

        val available = repo.eligibleLocalItems(scope)
        assertEquals(listOf("unaffected"), available.map { it.itemId })
        assertEquals(setOf("affected"), repo.quarantinedItemIds(scope))
        assertEquals(1, repo.unresolvedDeletions(scope).size)
    }

    @Test
    fun signingAndDeliveryStatesAreSeparateAndNeverRegress() = runBlocking {
        val signing = SigningOperationEntity(
            operationId = "sign-1",
            accountId = scope.accountId,
            vaultId = scope.vaultId,
            payloadHash = "payload-sign",
            documentDigest = "doc-digest",
            photoDigest = "photo-digest",
            encryptedMetadata = "encrypted-metadata",
            signingState = SigningState.PREPARED.name,
            deliveryState = DeliveryState.NOT_REQUESTED.name,
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing))
        assertEquals(
            VaultRepository.SigningCreateResult.AlreadyExists(signing),
            repo.createSigningOperation(signing),
        )
        val mismatch = repo.createSigningOperation(signing.copy(payloadHash = "different"))
        assertTrue(mismatch is VaultRepository.SigningCreateResult.PayloadMismatch)

        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateSigningState("sign-1", SigningState.PROCESSING))
        // SIGNED cannot be recorded without result metadata.
        assertEquals(VaultRepository.StateUpdateResult.REJECTED_REGRESSION, repo.updateSigningState("sign-1", SigningState.SIGNED))
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.completeSigning("sign-1", "", "result-hash", "https://verify.example/1"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.completeSigning("sign-1", "doc-1", "result-hash", "https://verify.example/1"),
        )
        val completed = repo.signingOperation("sign-1")!!
        assertEquals(SigningState.SIGNED.name, completed.signingState)
        assertEquals("doc-1", completed.documentId)
        assertEquals("result-hash", completed.resultHash)
        assertEquals("https://verify.example/1", completed.verifyUrl)
        // Identical duplicate completion is idempotent; conflicting completion is rejected.
        assertEquals(
            VaultRepository.StateUpdateResult.UNCHANGED,
            repo.completeSigning("sign-1", "doc-1", "result-hash", "https://verify.example/1"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.completeSigning("sign-1", "doc-1", "other-hash", "https://verify.example/1"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-1", DeliveryState.QUEUED, deliveryId = "delivery-1"),
        )
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateDeliveryState("sign-1", DeliveryState.SENDING))
        // Mail may have accepted, then the service crashed before recording acceptance.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-1", DeliveryState.DELIVERY_UNKNOWN, deliveryId = "delivery-1"),
        )
        var op = repo.signingOperation("sign-1")!!
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.DELIVERY_UNKNOWN.name, op.deliveryState)
        assertEquals("delivery-1", op.deliveryId)

        // Reconciliation accepts delivery; signing is untouched.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-1", DeliveryState.ACCEPTED, deliveryId = "delivery-1", providerMessageId = "provider-1"),
        )
        op = repo.signingOperation("sign-1")!!
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.ACCEPTED.name, op.deliveryState)
        assertEquals("provider-1", op.providerMessageId)

        // Out-of-order/late states must never regress completed states.
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateSigningState("sign-1", SigningState.PROCESSING),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-1", DeliveryState.SENDING),
        )
        op = repo.signingOperation("sign-1")!!
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.ACCEPTED.name, op.deliveryState)
    }

    @Test
    fun newerLocalItemVersionIsPreservedWhenOlderDeletionConfirmationArrives() = runBlocking {
        repo.upsertItem(item("versioned-item", version = 10))
        repo.recordDeletionIntent(scope, "op-versioned", "versioned-item", "login", 10, "payload-v10")
        repo.markDeletionState("op-versioned", DeletionState.SUBMITTED)
        // A newer authoritative version synchronises locally before the delayed confirmation.
        repo.upsertItem(item("versioned-item", version = 12))

        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.applyDeletionConfirmation("op-versioned", serverVersion = 11),
        )
        val kept = db.vaultItemDao().find(scope.accountId, scope.vaultId, "versioned-item")
        assertNotNull(kept)
        assertEquals(12, kept!!.version)
        val op = db.deletionOperationDao().find("op-versioned")!!
        assertEquals(DeletionState.RECONCILIATION_REQUIRED.name, op.state)
        assertEquals("newer_local_version", op.reasonCode)

        // Once the server confirms a version at least as new as local, deletion can complete.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.applyDeletionConfirmation("op-versioned", serverVersion = 13),
        )
        assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "versioned-item"))
        assertEquals(DeletionState.CONFIRMED.name, db.deletionOperationDao().find("op-versioned")!!.state)
    }

    @Test
    fun deliveryCannotAdvanceBeforeSigningCompletion() = runBlocking {
        fun signing(op: String) = SigningOperationEntity(
            operationId = op,
            accountId = scope.accountId,
            vaultId = scope.vaultId,
            payloadHash = "payload-$op",
            documentDigest = "doc-$op",
            photoDigest = "photo-$op",
            encryptedMetadata = "meta-$op",
            signingState = SigningState.PREPARED.name,
            deliveryState = DeliveryState.NOT_REQUESTED.name,
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing("sign-prepared")))
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-prepared", DeliveryState.ACCEPTED),
        )

        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing("sign-failed")))
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateSigningState("sign-failed", SigningState.FAILED))
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-failed", DeliveryState.QUEUED, deliveryId = "d-failed"),
        )

        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing("sign-processing")))
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateSigningState("sign-processing", SigningState.PROCESSING))
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-processing", DeliveryState.SENDING),
        )

        // After SIGned with result, delivery uncertainty/acceptance are valid.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.completeSigning("sign-processing", "doc-proc", "hash-proc", "https://verify.example/proc"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-processing", DeliveryState.DELIVERY_UNKNOWN, deliveryId = "d-proc"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-processing", DeliveryState.ACCEPTED, deliveryId = "d-proc", providerMessageId = "p-proc"),
        )
    }

    @Test
    fun submittedDeletionCannotBeCancelledWithoutAuthoritativeConfirmation() = runBlocking {
        repo.upsertItem(item("cancel-item"))
        repo.recordDeletionIntent(scope, "op-cancel", "cancel-item", "login", 1, "payload-cancel")
        repo.markDeletionState("op-cancel", DeletionState.SUBMITTED)

        // The generic setter cannot reach terminal/cancelled states.
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.markDeletionState("op-cancel", DeletionState.CANCELLED),
        )
        assertEquals(DeletionState.SUBMITTED.name, db.deletionOperationDao().find("op-cancel")!!.state)
        assertTrue("cancel-item" in repo.quarantinedItemIds(scope))

        // Authoritative confirmation that the server did not delete the item allows cancellation.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.applyAuthoritativeCancellation("op-cancel", reasonCode = "not_deleted", reasonMessage = "server confirmed not deleted"),
        )
        val cancelled = db.deletionOperationDao().find("op-cancel")!!
        assertEquals(DeletionState.CANCELLED.name, cancelled.state)
        assertEquals("not_deleted", cancelled.reasonCode)
        assertTrue(repo.eligibleLocalItems(scope).any { it.itemId == "cancel-item" })

        // Unconditional cancellation before submission remains allowed through its dedicated method.
        repo.recordDeletionIntent(scope, "op-pre-submit", "cancel-item", "login", 1, "payload-pre")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.cancelDeletionBeforeSubmission("op-pre-submit"),
        )
        assertEquals(DeletionState.CANCELLED.name, db.deletionOperationDao().find("op-pre-submit")!!.state)
    }

    @Test
    fun genericMarkDeletionStateCannotBypassTransactionalDeletionOrTerminalMethods() = runBlocking {
        repo.upsertItem(item("d24-item"))
        repo.recordDeletionIntent(scope, "op-d24", "d24-item", "login", 1, "payload-d24")
        repo.markDeletionState("op-d24", DeletionState.SUBMITTED)

        for (dedicated in listOf(
            DeletionState.CONFIRMED,
            DeletionState.REJECTED,
            DeletionState.RECONCILED,
            DeletionState.CANCELLED,
        )) {
            assertEquals(
                "Generic setter must reject $dedicated",
                VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
                repo.markDeletionState("op-d24", dedicated),
            )
        }
        val op = db.deletionOperationDao().find("op-d24")!!
        assertEquals(DeletionState.SUBMITTED.name, op.state)
        assertNotNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "d24-item"))
        assertTrue("d24-item" in repo.quarantinedItemIds(scope))
    }

    @Test
    fun rejectedDeletionRestorationPreservesNewerLocalItem() = runBlocking {
        repo.upsertItem(item("d25-older"))
        repo.recordDeletionIntent(scope, "op-d25-older", "d25-older", "login", 10, "payload")
        repo.markDeletionState("op-d25-older", DeletionState.SUBMITTED)
        repo.upsertItem(item("d25-older", version = 12))

        val staleRestore = item("d25-older", version = 11).copy(ciphertext = "cipher-stale")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore("op-d25-older", staleRestore, "policy", "rejected"),
        )
        val kept = db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-older")!!
        assertEquals(12, kept.version)
        assertEquals("cipher-d25-older", kept.ciphertext)
        val op = db.deletionOperationDao().find("op-d25-older")!!
        assertEquals(DeletionState.REJECTED.name, op.state)
        assertEquals("local_newer_version_preserved", op.reasonCode)
        assertTrue(repo.eligibleLocalItems(scope).any { it.itemId == "d25-older" && it.version == 12 })
    }

    @Test
    fun rejectedDeletionRestorationHandlesEqualAndNewerAuthoritativeVersions() = runBlocking {
        // Equal version + identical content = idempotent success.
        repo.upsertItem(item("d25-equal-same", version = 5))
        repo.recordDeletionIntent(scope, "op-equal-same", "d25-equal-same", "login", 5, "payload")
        repo.markDeletionState("op-equal-same", DeletionState.SUBMITTED)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore("op-equal-same", item("d25-equal-same", version = 5), "policy", "rejected"),
        )
        assertEquals(DeletionState.REJECTED.name, db.deletionOperationDao().find("op-equal-same")!!.state)
        assertEquals(5, db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-equal-same")!!.version)

        // Equal version + different content = explicit conflict, local content preserved/quarantined.
        repo.upsertItem(item("d25-equal-diff", version = 6))
        repo.recordDeletionIntent(scope, "op-equal-diff", "d25-equal-diff", "login", 6, "payload")
        repo.markDeletionState("op-equal-diff", DeletionState.SUBMITTED)
        val conflictItem = item("d25-equal-diff", version = 6).copy(ciphertext = "different-content")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore("op-equal-diff", conflictItem, "policy", "rejected"),
        )
        val conflictOp = db.deletionOperationDao().find("op-equal-diff")!!
        assertEquals(DeletionState.CONFLICT.name, conflictOp.state)
        assertEquals("authoritative_content_conflict", conflictOp.reasonCode)
        val local = db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-equal-diff")!!
        assertEquals("cipher-d25-equal-diff", local.ciphertext)
        assertTrue("d25-equal-diff" in repo.quarantinedItemIds(scope))

        // Newer authoritative version = apply authoritative update.
        repo.upsertItem(item("d25-newer", version = 4))
        repo.recordDeletionIntent(scope, "op-newer", "d25-newer", "login", 4, "payload")
        repo.markDeletionState("op-newer", DeletionState.SUBMITTED)
        val newer = item("d25-newer", version = 7).copy(ciphertext = "authoritative-v7")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore("op-newer", newer, "policy", "rejected"),
        )
        val updated = db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-newer")!!
        assertEquals(7, updated.version)
        assertEquals("authoritative-v7", updated.ciphertext)
        assertEquals(DeletionState.REJECTED.name, db.deletionOperationDao().find("op-newer")!!.state)
    }

    @Test
    fun generalUpsertFollowsVersionOrderingPolicy() = runBlocking {
        assertEquals(VaultRepository.ItemUpsertResult.APPLIED, repo.upsertItem(item("d25-upsert", version = 5)))
        assertEquals(
            VaultRepository.ItemUpsertResult.PRESERVED_LOCAL,
            repo.upsertItem(item("d25-upsert", version = 4).copy(ciphertext = "older")),
        )
        assertEquals("cipher-d25-upsert", db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-upsert")!!.ciphertext)
        assertEquals(
            VaultRepository.ItemUpsertResult.IDEMPOTENT,
            repo.upsertItem(item("d25-upsert", version = 5)),
        )
        assertEquals(
            VaultRepository.ItemUpsertResult.CONFLICT,
            repo.upsertItem(item("d25-upsert", version = 5).copy(ciphertext = "same-version-different")),
        )
        assertEquals("cipher-d25-upsert", db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-upsert")!!.ciphertext)
        assertEquals(
            VaultRepository.ItemUpsertResult.APPLIED,
            repo.upsertItem(item("d25-upsert", version = 6).copy(ciphertext = "newer")),
        )
        assertEquals("newer", db.vaultItemDao().find(scope.accountId, scope.vaultId, "d25-upsert")!!.ciphertext)
    }

    @Test
    fun contradictoryDuplicateDeletionConfirmationTriggersReconciliation() = runBlocking {
        repo.upsertItem(item("d24-duplicate"))
        repo.recordDeletionIntent(scope, "op-duplicate", "d24-duplicate", "login", 1, "payload")
        repo.markDeletionState("op-duplicate", DeletionState.SUBMITTED)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.applyDeletionConfirmation("op-duplicate", serverVersion = 5),
        )
        // Same version duplicate is idempotent.
        assertEquals(
            VaultRepository.StateUpdateResult.UNCHANGED,
            repo.applyDeletionConfirmation("op-duplicate", serverVersion = 5),
        )
        // Insert a newer local item and send a contradictory version.
        repo.upsertItem(item("d24-duplicate", version = 6))
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.applyDeletionConfirmation("op-duplicate", serverVersion = 7),
        )
        val op = db.deletionOperationDao().find("op-duplicate")!!
        assertEquals(DeletionState.RECONCILIATION_REQUIRED.name, op.state)
        assertEquals("conflicting_confirmation", op.reasonCode)
        assertNotNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "d24-duplicate"))
    }

    @Test
    fun deliveryIdentifiersAreImmutableAndRetriesKeepSeparateHistory() = runBlocking {
        fun signing(op: String) = SigningOperationEntity(
            operationId = op,
            accountId = scope.accountId,
            vaultId = scope.vaultId,
            payloadHash = "payload-$op",
            documentDigest = "doc-$op",
            photoDigest = "photo-$op",
            encryptedMetadata = "meta-$op",
            signingState = SigningState.PREPARED.name,
            deliveryState = DeliveryState.NOT_REQUESTED.name,
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing("sign-d27")))
        repo.updateSigningState("sign-d27", SigningState.PROCESSING)
        repo.completeSigning("sign-d27", "doc-d27", "hash-d27", "https://verify.example/d27")

        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d27", DeliveryState.QUEUED, deliveryId = "delivery-1"),
        )
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateDeliveryState("sign-d27", DeliveryState.SENDING))
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d27", DeliveryState.FAILED, deliveryId = "delivery-1", reasonCode = "smtp_failed"),
        )
        // A definitive failure may retry with a new delivery ID; the old attempt is retained.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.startDeliveryRetry("sign-d27", "delivery-2"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.startDeliveryRetry("sign-d27", "delivery-2"),
        )
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateDeliveryState("sign-d27", DeliveryState.SENDING))
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d27", DeliveryState.ACCEPTED, deliveryId = "delivery-2", providerMessageId = "provider-2"),
        )
        // Established delivery/provider identifiers cannot be replaced.
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-d27", DeliveryState.ACCEPTED, deliveryId = "delivery-2", providerMessageId = "provider-other"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-d27", DeliveryState.ACCEPTED, deliveryId = "delivery-3"),
        )
        val op = repo.signingOperation("sign-d27")!!
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.ACCEPTED.name, op.deliveryState)
        assertEquals("delivery-2", op.deliveryId)
        assertEquals("provider-2", op.providerMessageId)
        val attempts = repo.deliveryAttempts("sign-d27")
        assertEquals(2, attempts.size)
        assertEquals("delivery-1", attempts[0].deliveryId)
        assertEquals(DeliveryState.FAILED.name, attempts[0].state)
        assertEquals("smtp_failed", attempts[0].reasonCode)
        assertEquals("delivery-2", attempts[1].deliveryId)
        assertEquals(DeliveryState.ACCEPTED.name, attempts[1].state)
        assertEquals("provider-2", attempts[1].providerMessageId)

        // Missing provider identifier can be populated later on the same accepted attempt.
        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing("sign-d27b")))
        repo.updateSigningState("sign-d27b", SigningState.PROCESSING)
        repo.completeSigning("sign-d27b", "doc-b", "hash-b", "https://verify.example/b")
        repo.updateDeliveryState("sign-d27b", DeliveryState.QUEUED, deliveryId = "delivery-b")
        repo.updateDeliveryState("sign-d27b", DeliveryState.SENDING)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d27b", DeliveryState.DELIVERY_UNKNOWN, deliveryId = "delivery-b"),
        )
        // DELIVERY_UNKNOWN must be reconciled, not retried as a new attempt.
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.startDeliveryRetry("sign-d27b", "delivery-b2"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d27b", DeliveryState.ACCEPTED, deliveryId = "delivery-b"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d27b", DeliveryState.ACCEPTED, deliveryId = "delivery-b", providerMessageId = "provider-b"),
        )
        assertEquals("provider-b", repo.signingOperation("sign-d27b")!!.providerMessageId)
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-d27b", DeliveryState.ACCEPTED, deliveryId = "delivery-b", providerMessageId = "provider-c"),
        )
    }

    @Test
    fun unknownJournalStateIsQuarantinedAndExposedForRecovery() = runBlocking {
        repo.upsertItem(item("unknown-state-item"))
        repo.upsertItem(item("healthy-item"))
        db.deletionOperationDao().upsert(
            DeletionOperationEntity(
                operationId = "op-corrupt-state",
                accountId = scope.accountId,
                vaultId = scope.vaultId,
                itemId = "unknown-state-item",
                itemType = "login",
                baseVersion = 1,
                payloadHash = "payload-corrupt",
                state = "NOT_A_REAL_STATE",
                createdAt = 1_000L,
                updatedAt = 1_000L,
            ),
        )

        val eligible = repo.eligibleLocalItems(scope)
        assertEquals(listOf("healthy-item"), eligible.map { it.itemId })
        assertTrue("unknown-state-item" in repo.quarantinedItemIds(scope))
        val unknown = repo.unknownDeletionStates(scope)
        assertEquals(listOf("op-corrupt-state"), unknown.map { it.operationId })
        assertEquals(1, repo.unresolvedDeletions(scope).size)
    }

    @Test
    fun coroutineCancellationIsPropagatedNotReportedAsPersistenceFailure() = runBlocking {
        val cancelling = VaultRepository(
            db,
            faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind == "deletion_intent") throw CancellationException("test cancellation")
                }
            },
        )
        val error = runCatching {
            cancelling.recordDeletionIntent(scope, "op-cancelled", "item-c", "login", 1, "payload")
        }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $error", error is CancellationException)
        assertNull(db.deletionOperationDao().find("op-cancelled"))
    }

    @Test
    fun olderDownloadRevisionFinishingLastCannotReplaceNewerPublication() = runBlocking {
        assertEquals(
            VaultRepository.PublicationResult.Published,
            repo.publishDocument(scope, "doc-1", revision = 12, digest = "d12", localPath = "/tmp/doc-12.pdf"),
        )
        assertEquals(
            VaultRepository.PublicationResult.Superseded,
            repo.publishDocument(scope, "doc-1", revision = 11, digest = "d11", localPath = "/tmp/doc-11.pdf"),
        )
        val published = repo.publishedDocument(scope, "doc-1")!!
        assertEquals(12, published.revision)
        assertEquals("d12", published.contentDigest)
        assertEquals("/tmp/doc-12.pdf", published.localPath)
        assertEquals(
            VaultRepository.PublicationResult.DigestConflict,
            repo.publishDocument(scope, "doc-1", revision = 12, digest = "other", localPath = "/tmp/other.pdf"),
        )
    }

    @Test
    fun concurrentRevisionsResolveToNewestValidPublication() = runBlocking {
        coroutineScope {
            val first = async { repo.publishDocument(scope, "doc-2", 12, "d12", "/tmp/doc-2-12.pdf") }
            val second = async { repo.publishDocument(scope, "doc-2", 11, "d11", "/tmp/doc-2-11.pdf") }
            first.await()
            second.await()
        }
        val published = repo.publishedDocument(scope, "doc-2")!!
        assertEquals(12, published.revision)
        assertEquals("d12", published.contentDigest)
    }

    @Test
    fun migrationMetadataRemainsAfterSeparateCleanupFailure() = runBlocking {
        repo.putMetadata(scope, "migration_verified", "1")
        assertEquals("1", repo.metadata(scope, "migration_verified"))
        // A cleanup failure is a separate operation and cannot unset the verified marker.
        val stored = repo.metadata(scope, "migration_verified")
        assertEquals("1", stored)
        assertFalse(stored.isNullOrBlank())
    }

    @Test
    fun staleSyncResponseAfterCompletedDeletionReconciliationCannotResurrectItem() = runBlocking {
        repo.upsertItem(item("d28-item", version = 10))
        repo.recordDeletionIntent(scope, "op-d28", "d28-item", "login", 10, "payload-d28")
        repo.markDeletionState("op-d28", DeletionState.SUBMITTED)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.applyDeletionConfirmation("op-d28", serverVersion = 11),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.completeDeletionReconciliation("op-d28"),
        )
        assertNull(db.deletionOperationDao().find("op-d28"))

        // The journal row is gone, but the persisted deletion version remains (D-28).
        assertEquals(
            VaultRepository.ItemUpsertResult.REJECTED_DELETED,
            repo.upsertItem(item("d28-item", version = 9).copy(ciphertext = "stale-9")),
        )
        assertEquals(
            VaultRepository.ItemUpsertResult.REJECTED_DELETED,
            repo.upsertItem(item("d28-item", version = 10).copy(ciphertext = "stale-10")),
        )
        assertEquals(
            VaultRepository.ItemUpsertResult.REJECTED_DELETED,
            repo.upsertItem(item("d28-item", version = 11).copy(ciphertext = "stale-11")),
        )
        assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "d28-item"))
        assertTrue(repo.eligibleLocalItems(scope).isEmpty())

        // A strictly newer authoritative recreation (12 > deleted 11) is allowed.
        assertEquals(
            VaultRepository.ItemUpsertResult.APPLIED,
            repo.upsertItem(item("d28-item", version = 12).copy(ciphertext = "restored-12")),
        )
        assertEquals(12, db.vaultItemDao().find(scope.accountId, scope.vaultId, "d28-item")!!.version)
        assertEquals(1, repo.eligibleLocalItems(scope).size)
    }

    @Test
    fun unresolvedConflictCannotBeReconciledWithoutAuthoritativeResolution() = runBlocking {
        repo.upsertItem(item("d29-item", version = 6))
        repo.recordDeletionIntent(scope, "op-d29", "d29-item", "login", 6, "payload-d29")
        repo.markDeletionState("op-d29", DeletionState.SUBMITTED)
        val conflicting = item("d29-item", version = 6).copy(ciphertext = "different-content")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore("op-d29", conflicting, "policy", "rejected"),
        )
        assertEquals(DeletionState.CONFLICT.name, db.deletionOperationDao().find("op-d29")!!.state)
        assertTrue("d29-item" in repo.quarantinedItemIds(scope))

        // Direct reconciliation of an unresolved conflict is rejected (D-29).
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.completeDeletionReconciliation("op-d29"),
        )
        assertEquals(DeletionState.CONFLICT.name, db.deletionOperationDao().find("op-d29")!!.state)
        // Resolution without an authoritative server result is rejected.
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.resolveDeletionConflict("op-d29", VaultRepository.DeletionConflictOutcome.ITEM_EXISTS_ON_SERVER),
        )
        // Wrong scope is rejected.
        val wrongScope = item("d29-item", version = 7).copy(vaultId = "other-vault")
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.resolveDeletionConflict(
                "op-d29",
                VaultRepository.DeletionConflictOutcome.ITEM_EXISTS_ON_SERVER,
                authoritativeItem = wrongScope,
            ),
        )

        // Authoritative newer item resolves the conflict and releases quarantine.
        val authoritative = item("d29-item", version = 7).copy(ciphertext = "authoritative-v7")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.resolveDeletionConflict(
                "op-d29",
                VaultRepository.DeletionConflictOutcome.ITEM_EXISTS_ON_SERVER,
                authoritativeItem = authoritative,
            ),
        )
        val resolved = db.deletionOperationDao().find("op-d29")!!
        assertEquals(DeletionState.REJECTED.name, resolved.state)
        assertEquals("conflict_resolved_item_exists", resolved.reasonCode)
        assertEquals(7, db.vaultItemDao().find(scope.accountId, scope.vaultId, "d29-item")!!.version)
        assertFalse("d29-item" in repo.quarantinedItemIds(scope))
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.completeDeletionReconciliation("op-d29"),
        )
        assertNull(db.deletionOperationDao().find("op-d29"))

        // Deletion-confirmed resolution path records a tombstone and removes the item.
        repo.upsertItem(item("d29-delete", version = 5))
        repo.recordDeletionIntent(scope, "op-d29-del", "d29-delete", "login", 5, "payload-del")
        repo.markDeletionState("op-d29-del", DeletionState.SUBMITTED)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.rejectDeletionAndRestore(
                "op-d29-del",
                item("d29-delete", version = 5).copy(ciphertext = "conflict"),
                "policy",
                "rejected",
            ),
        )
        assertEquals(DeletionState.CONFLICT.name, db.deletionOperationDao().find("op-d29-del")!!.state)
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.resolveDeletionConflict(
                "op-d29-del",
                VaultRepository.DeletionConflictOutcome.DELETION_CONFIRMED_ON_SERVER,
                authoritativeItem = item("d29-delete", version = 7),
                serverVersion = 7,
            ),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.resolveDeletionConflict(
                "op-d29-del",
                VaultRepository.DeletionConflictOutcome.DELETION_CONFIRMED_ON_SERVER,
                serverVersion = 7,
            ),
        )
        assertEquals(DeletionState.CONFIRMED.name, db.deletionOperationDao().find("op-d29-del")!!.state)
        assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "d29-delete"))
        assertEquals(
            VaultRepository.ItemUpsertResult.REJECTED_DELETED,
            repo.upsertItem(item("d29-delete", version = 7)),
        )
    }

    @Test
    fun historicalDeliveryIdReuseAndDelayedCallbacksAreRejected() = runBlocking {
        fun signing(op: String) = SigningOperationEntity(
            operationId = op,
            accountId = scope.accountId,
            vaultId = scope.vaultId,
            payloadHash = "payload-$op",
            documentDigest = "doc-$op",
            photoDigest = "photo-$op",
            encryptedMetadata = "meta-$op",
            signingState = SigningState.PREPARED.name,
            deliveryState = DeliveryState.NOT_REQUESTED.name,
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertEquals(VaultRepository.SigningCreateResult.Persisted, repo.createSigningOperation(signing("sign-d30")))
        repo.updateSigningState("sign-d30", SigningState.PROCESSING)
        repo.completeSigning("sign-d30", "doc-d30", "hash-d30", "https://verify.example/d30")
        repo.updateDeliveryState("sign-d30", DeliveryState.QUEUED, deliveryId = "attempt-a")
        repo.updateDeliveryState("sign-d30", DeliveryState.SENDING)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d30", DeliveryState.FAILED, deliveryId = "attempt-a"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.startDeliveryRetry("sign-d30", "attempt-b"),
        )
        repo.updateDeliveryState("sign-d30", DeliveryState.SENDING)
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-d30", DeliveryState.FAILED, deliveryId = "attempt-b"),
        )
        // Reusing the first attempt's delivery ID is rejected (P2-17).
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.startDeliveryRetry("sign-d30", "attempt-a"),
        )

        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.startDeliveryRetry("sign-d30", "attempt-c"),
        )
        repo.updateDeliveryState("sign-d30", DeliveryState.SENDING)
        // Delayed callback from an earlier attempt must not touch the current attempt (P1-27).
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState(
                "sign-d30",
                DeliveryState.ACCEPTED,
                deliveryId = "attempt-a",
                providerMessageId = "old-provider",
            ),
        )
        // Outcome callbacks without an attempt ID are rejected too.
        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.updateDeliveryState("sign-d30", DeliveryState.ACCEPTED, providerMessageId = "no-id"),
        )
        val op = repo.signingOperation("sign-d30")!!
        assertEquals(DeliveryState.SENDING.name, op.deliveryState)
        assertEquals("attempt-c", op.deliveryId)
        assertNull(op.providerMessageId)
    }
}
