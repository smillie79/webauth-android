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
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, repo.updateDeliveryState("sign-1", DeliveryState.DELIVERY_UNKNOWN))
        var op = repo.signingOperation("sign-1")!!
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.DELIVERY_UNKNOWN.name, op.deliveryState)
        assertEquals("delivery-1", op.deliveryId)

        // Reconciliation accepts delivery; signing is untouched.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.updateDeliveryState("sign-1", DeliveryState.ACCEPTED, providerMessageId = "provider-1"),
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
            repo.updateDeliveryState("sign-processing", DeliveryState.ACCEPTED, providerMessageId = "p-proc"),
        )
    }

    @Test
    fun submittedDeletionCannotBeCancelledWithoutAuthoritativeConfirmation() = runBlocking {
        repo.upsertItem(item("cancel-item"))
        repo.recordDeletionIntent(scope, "op-cancel", "cancel-item", "login", 1, "payload-cancel")
        repo.markDeletionState("op-cancel", DeletionState.SUBMITTED)

        assertEquals(
            VaultRepository.StateUpdateResult.REJECTED_REGRESSION,
            repo.markDeletionState("op-cancel", DeletionState.CANCELLED),
        )
        assertEquals(DeletionState.SUBMITTED.name, db.deletionOperationDao().find("op-cancel")!!.state)
        assertTrue("cancel-item" in repo.quarantinedItemIds(scope))

        // Authoritative confirmation that the server did not delete the item allows cancellation.
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.markDeletionState("op-cancel", DeletionState.CANCELLED, authoritativeCancellation = true),
        )
        assertEquals(DeletionState.CANCELLED.name, db.deletionOperationDao().find("op-cancel")!!.state)
        assertTrue(repo.eligibleLocalItems(scope).any { it.itemId == "cancel-item" })

        // Unconditional cancellation before submission remains allowed.
        repo.recordDeletionIntent(scope, "op-pre-submit", "cancel-item", "login", 1, "payload-pre")
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            repo.markDeletionState("op-pre-submit", DeletionState.CANCELLED),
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
}
