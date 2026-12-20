package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.SigningState
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.UUID

/** D-22: durable signing journal used by DocumentsActivity, on a real Room database. */
@RunWith(AndroidJUnit4::class)
class D22SigningJournalInstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var db: WebAuthDatabase
    private lateinit var repo: VaultRepository
    private val vaultKey = ByteArray(32) { (it + 31).toByte() }
    private val scope = VaultScopeIdentity.forVault("signing@example.test", vaultKey)!!
    private val doc = "a".repeat(64)
    private val photo = "b".repeat(64)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-sign-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        db = Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .build()
        repo = VaultRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private suspend fun only() = db.signingOperationDao().forScope(scope.accountId, scope.vaultId).single()

    private val fullResponse = JSONObject()
        .put("id", "doc-1").put("sha256", "f00d").put("verify_url", "https://verify/1").put("emailed", true)

    @Test
    fun successRecordsSignedResultAndDelivery() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> fullResponse }
        assertTrue(result is VaultRepository.DurableSignResult.Signed)
        val op = only()
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals("doc-1", op.documentId)
        assertEquals("f00d", op.resultHash)
        assertEquals(DeliveryState.ACCEPTED.name, op.deliveryState)
        assertEquals("", op.encryptedMetadata)
    }

    @Test
    fun emailFailureNeverAffectsTheSignature() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> fullResponse.put("emailed", false) }
        val op = only()
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.FAILED.name, op.deliveryState)
    }

    @Test
    fun definiteRefusalIsFailedAndNotADuplicateRisk() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ ->
            throw VaultApiException(422, "Signing photo missing")
        }
        assertTrue(result is VaultRepository.DurableSignResult.Refused)
        assertEquals(SigningState.FAILED.name, only().signingState)
        assertTrue(repo.priorSignings(scope, doc).isEmpty())
    }

    @Test
    fun unknownOutcomeIsKeptForTheUserAndNeverMarkedSigned() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> throw IOException("reset") }
        assertTrue(result is VaultRepository.DurableSignResult.Unknown)
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, only().signingState)
        val prior = repo.priorSignings(scope, doc)
        assertEquals(1, prior.size)
        assertTrue(!prior.single().definitelySigned)
    }

    @Test
    fun serverErrorIsUnknownNotRefused() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> throw VaultApiException(503, "busy") }
        assertTrue(result is VaultRepository.DurableSignResult.Unknown)
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, only().signingState)
    }

    @Test
    fun d45UserDecisionToSignAgainPreservesUnknownOutcomeAndLinksReplacement() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> throw IOException("reset") }
        val originalId = only().operationId

        val replacement = repo.signDocumentDurably(
            scope, doc, photo, "Deed.pdf", "", userConfirmedSignAgain = true,
        ) { _, _ -> fullResponse }
        assertTrue(replacement is VaultRepository.DurableSignResult.Signed)

        val original = db.signingOperationDao().find(originalId)!!
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, original.signingState)
        assertEquals(VaultRepository.USER_DECISION_SIGN_AGAIN, original.userDecision)
        val replacementRow = db.signingOperationDao()
            .forScope(scope.accountId, scope.vaultId)
            .single { it.operationId != originalId }
        assertEquals(SigningState.SIGNED.name, replacementRow.signingState)
        assertEquals(replacementRow.operationId, original.replacementOperation)
        assertTrue(original.decisionTimestamp != null)
        // The superseded original no longer prompts; the new SIGNED one does.
        assertTrue(repo.priorSignings(scope, doc).single().definitelySigned)
        assertEquals(replacementRow.operationId, repo.priorSignings(scope, doc).single().operationId)

        // Another sign-again decision never rewrites the original or the SIGNED record.
        repo.signDocumentDurably(
            scope, doc, photo, "Deed.pdf", "", userConfirmedSignAgain = true,
        ) { _, _ -> fullResponse }
        assertEquals(original, db.signingOperationDao().find(originalId))
        assertEquals(replacementRow, db.signingOperationDao().find(replacementRow.operationId))
    }

    @Test
    fun acceptedWithoutDetailsIsProcessingWithReasonAndNotDefinitelySignedD48() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> JSONObject().put("emailed", true) }
        assertTrue(result is VaultRepository.DurableSignResult.AcceptedWithoutResult)
        val op = only()
        assertEquals(SigningState.PROCESSING.name, op.signingState)
        assertEquals("result_metadata_missing", op.reasonCode)
        assertFalse(repo.priorSignings(scope, doc).single().definitelySigned)
    }

    /** D-52: pre-Q-7 development rows under the vault scope move to signing:v1. */
    @Test
    fun d52DevelopmentVaultScopedSigningRowsMigrateToAccountScope() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> throw IOException("reset") }
        val signingScope = VaultScopeIdentity.forSigning("signing@example.test")!!
        val prior = repo.priorSignings(signingScope, doc)
        assertEquals(1, prior.size)
        assertTrue(db.signingOperationDao().forScope(scope.accountId, scope.vaultId).isEmpty())
        assertEquals(1, db.signingOperationDao().forScope(signingScope.accountId, signingScope.vaultId).size)
    }

    @Test
    fun d46ServerAcceptedSigningPersistenceFailureIsExplicitPending() = runBlocking {
        val failing = VaultRepository(
            db,
            faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind == "signing_outcome") throw IOException("simulated disk full")
                }
            },
        )
        val result = failing.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> fullResponse }
        assertTrue(result is VaultRepository.DurableSignResult.ServerAcceptedPersistencePending)
        val op = only()
        // Result metadata was rolled back (never half-written) and the row was
        // durably marked for reconciliation instead of being reported Signed.
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, op.signingState)
        assertEquals("server_accepted_local_persistence_pending", op.reasonCode)
        assertEquals(null, op.documentId)
        assertTrue(op.deliveryId == null)
    }

    @Test
    fun d47ReconcilePendingSigningAdoptsServerTerminalOutcome() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> throw IOException("reset") }
        val opId = only().operationId
        var lookedUp = 0
        val unresolved = repo.reconcilePendingSignings(scope) { requested ->
            assertEquals(opId, requested)
            lookedUp++
            JSONObject()
                .put("signing_state", "SIGNED")
                .put("state", "SIGNED")
                .put("result", fullResponse)
        }
        assertEquals(0, unresolved)
        assertEquals(1, lookedUp)
        val reconciled = only()
        assertEquals(SigningState.SIGNED.name, reconciled.signingState)
        assertEquals("doc-1", reconciled.documentId)
        assertEquals(DeliveryState.ACCEPTED.name, reconciled.deliveryState)
    }

    @Test
    fun d47ReconcilePendingSigningNeverBlindlyResubmits() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> throw IOException("reset") }
        val unresolved = repo.reconcilePendingSignings(scope) {
            JSONObject().put("signing_state", "PROCESSING").put("state", "PROCESSING")
        }
        assertEquals(1, unresolved)
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, only().signingState)
    }

    @Test
    fun differentDocumentBytesAreNotDuplicates() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> fullResponse }
        assertTrue(repo.priorSignings(scope, "c".repeat(64)).isEmpty())
    }

    /** Q-7: key rotation forgets the vault scope, never the account's signing history. */
    @Test
    fun signingHistorySurvivesKeyRotationButNotAccountDeletion() = runBlocking {
        val signingScope = VaultScopeIdentity.forSigning("signing@example.test")!!
        repo.signDocumentDurably(signingScope, doc, photo, "Deed.pdf", "") { _, _ -> throw IOException("reset") }
        // Rotation forgets the old vault scope (any key) for the same account.
        repo.forgetScope(VaultScopeIdentity.forVault("signing@example.test", vaultKey)!!)
        repo.forgetScope(VaultScopeIdentity.forVault("signing@example.test", ByteArray(32) { 9 })!!)
        assertEquals(1, repo.priorSignings(signingScope, doc).size)
        // Account deletion removes it.
        repo.forgetAccount(signingScope.accountId)
        assertTrue(repo.priorSignings(signingScope, doc).isEmpty())
    }

    private fun queuedResponse(documentId: String = "doc-q") = JSONObject()
        .put("id", documentId)
        .put("sha256", "q-$documentId")
        .put("verify_url", "https://verify/$documentId")
        .put("emailed", JSONObject.NULL)
        .put("delivery_state", "QUEUED")
        .put("delivery_id", "srv-delivery-1")
        .put("delivery_status", "queued")

    @Test
    fun outboxQueuedResponseIsRecordedAsSignedWithQueuedDelivery() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> queuedResponse() }
        assertTrue(result is VaultRepository.DurableSignResult.Signed)
        val op = only()
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.QUEUED.name, op.deliveryState)
        assertEquals("srv-delivery-1", op.deliveryId)
        val attempt = repo.deliveryAttempts(op.operationId).single()
        assertEquals("srv-delivery-1", attempt.deliveryId)
        assertEquals(DeliveryState.QUEUED.name, attempt.state)
        assertTrue(repo.priorSignings(scope, doc).single().definitelySigned)
    }

    @Test
    fun d47ReconcilePendingOutboxDeliveryAdoptsAcceptanceWithoutResigning() = runBlocking {
        var submits = 0
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ ->
            submits++
            queuedResponse()
        }
        val opId = only().operationId
        val acceptedResult = queuedResponse()
            .put("emailed", true)
            .put("delivery_state", "ACCEPTED")
            .put("delivery_status", "emailed_attachment")
        val unresolved = repo.reconcilePendingSignings(scope) { requested ->
            assertEquals(opId, requested)
            JSONObject()
                .put("signing_state", "SIGNED")
                .put("delivery_state", "ACCEPTED")
                .put("delivery_id", "srv-delivery-1")
                .put("provider_message_id", "Q999")
                .put("result", acceptedResult)
        }
        assertEquals(0, unresolved)
        assertEquals(1, submits)
        val op = only()
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.ACCEPTED.name, op.deliveryState)
        assertEquals("srv-delivery-1", op.deliveryId)
        assertEquals("Q999", op.providerMessageId)
    }

    @Test
    fun d47ReconcileOutboxDeliveryUnknownStaysUnresolvedAndNeverResends() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ -> queuedResponse() }
        val unresolved = repo.reconcilePendingSignings(scope) {
            JSONObject()
                .put("signing_state", "SIGNED")
                .put("delivery_state", "DELIVERY_UNKNOWN")
                .put("delivery_id", "srv-delivery-1")
                .put("result", queuedResponse().put("delivery_state", "DELIVERY_UNKNOWN"))
        }
        assertEquals(1, unresolved)
        val op = only()
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.DELIVERY_UNKNOWN.name, op.deliveryState)
        assertEquals("srv-delivery-1", op.deliveryId)
    }

    @Test
    fun deliveryReconciliationCannotRegressAcceptedToQueued() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { _, _ ->
            queuedResponse().put("emailed", true)
                .put("delivery_state", "ACCEPTED")
                .put("delivery_status", "emailed_attachment")
        }
        val opId = only().operationId
        assertEquals(DeliveryState.ACCEPTED.name, only().deliveryState)
        val result = repo.reconcileSigningDelivery(
            opId,
            JSONObject()
                .put("signing_state", "SIGNED")
                .put("delivery_state", "QUEUED")
                .put("delivery_id", "srv-delivery-1"),
        )
        assertEquals(VaultRepository.StateUpdateResult.REJECTED_REGRESSION, result)
        assertEquals(DeliveryState.ACCEPTED.name, only().deliveryState)
    }
}
