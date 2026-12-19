package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.SigningState
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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
            .addMigrations(WebAuthDatabase.MIGRATION_1_2)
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
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { fullResponse }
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
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { fullResponse.put("emailed", false) }
        val op = only()
        assertEquals(SigningState.SIGNED.name, op.signingState)
        assertEquals(DeliveryState.FAILED.name, op.deliveryState)
    }

    @Test
    fun definiteRefusalIsFailedAndNotADuplicateRisk() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") {
            throw VaultApiException(422, "Signing photo missing")
        }
        assertTrue(result is VaultRepository.DurableSignResult.Refused)
        assertEquals(SigningState.FAILED.name, only().signingState)
        assertTrue(repo.priorSignings(scope, doc).isEmpty())
    }

    @Test
    fun unknownOutcomeIsKeptForTheUserAndNeverMarkedSigned() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { throw IOException("reset") }
        assertTrue(result is VaultRepository.DurableSignResult.Unknown)
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, only().signingState)
        val prior = repo.priorSignings(scope, doc)
        assertEquals(1, prior.size)
        assertTrue(!prior.single().definitelySigned)
    }

    @Test
    fun serverErrorIsUnknownNotRefused() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { throw VaultApiException(503, "busy") }
        assertTrue(result is VaultRepository.DurableSignResult.Unknown)
        assertEquals(SigningState.RECONCILIATION_REQUIRED.name, only().signingState)
    }

    @Test
    fun userDecisionToSignAgainClosesOnlyUnknownRecords() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { throw IOException("reset") }
        assertEquals(1, repo.closeUnknownSigningsByUser(scope, doc))
        assertTrue(repo.priorSignings(scope, doc).isEmpty())
        assertEquals("user_signed_again_after_unknown_outcome", only().reasonCode)

        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { fullResponse }
        // A definite signature is never closed by the user action.
        assertEquals(0, repo.closeUnknownSigningsByUser(scope, doc))
        assertTrue(repo.priorSignings(scope, doc).single().definitelySigned)
    }

    @Test
    fun acceptedWithoutDetailsIsProcessingWithReason() = runBlocking {
        val result = repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { JSONObject().put("emailed", true) }
        assertTrue(result is VaultRepository.DurableSignResult.AcceptedWithoutResult)
        val op = only()
        assertEquals(SigningState.PROCESSING.name, op.signingState)
        assertEquals("result_metadata_missing", op.reasonCode)
        assertTrue(repo.priorSignings(scope, doc).single().definitelySigned)
    }

    @Test
    fun differentDocumentBytesAreNotDuplicates() = runBlocking {
        repo.signDocumentDurably(scope, doc, photo, "Deed.pdf", "") { fullResponse }
        assertTrue(repo.priorSignings(scope, "c".repeat(64)).isEmpty())
    }

    /** Q-7: key rotation forgets the vault scope, never the account's signing history. */
    @Test
    fun signingHistorySurvivesKeyRotationButNotAccountDeletion() = runBlocking {
        val signingScope = VaultScopeIdentity.forSigning("signing@example.test")!!
        repo.signDocumentDurably(signingScope, doc, photo, "Deed.pdf", "") { throw IOException("reset") }
        // Rotation forgets the old vault scope (any key) for the same account.
        repo.forgetScope(VaultScopeIdentity.forVault("signing@example.test", vaultKey)!!)
        repo.forgetScope(VaultScopeIdentity.forVault("signing@example.test", ByteArray(32) { 9 })!!)
        assertEquals(1, repo.priorSignings(signingScope, doc).size)
        // Account deletion removes it.
        repo.forgetAccount(signingScope.accountId)
        assertTrue(repo.priorSignings(signingScope, doc).isEmpty())
    }
}
