package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.SigningState
import au.com.webauth.data.SigningOperationEntity
import au.com.webauth.data.VaultItemEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * File-backed recovery suite: creates a real Room database file, persists
 * operations, closes all database instances and reopens from disk. This checks
 * on-disk persistence/recovery; a separate process-kill test is still required
 * for genuine Android process death.
 */
@RunWith(AndroidJUnit4::class)
class VaultRepositoryFilePersistenceTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private val scope = OperationScope("acct-file", "vault-file")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-recovery-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun openDb(): WebAuthDatabase =
        Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()

    private fun item(id: String, version: Int) = VaultItemEntity(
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
    fun outstandingOperationsSurviveDatabaseCloseAndReopenFromDisk() = runBlocking {
        val firstDb = openDb()
        val first = VaultRepository(firstDb, clock = { 1_000L })
        first.upsertItem(item("delete-me", 4))
        assertEquals(
            VaultRepository.DeletionIntentResult.Persisted,
            first.recordDeletionIntent(scope, "op-persisted-delete", "delete-me", "login", 4, "payload-delete"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            first.markDeletionState("op-persisted-delete", DeletionState.SUBMITTED),
        )
        val signing = SigningOperationEntity(
            operationId = "op-persisted-sign",
            accountId = scope.accountId,
            vaultId = scope.vaultId,
            payloadHash = "payload-sign",
            documentDigest = "doc-digest",
            photoDigest = "photo-digest",
            encryptedMetadata = "encrypted-meta",
            signingState = SigningState.PREPARED.name,
            deliveryState = DeliveryState.NOT_REQUESTED.name,
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertEquals(VaultRepository.SigningCreateResult.Persisted, first.createSigningOperation(signing))
        assertEquals(VaultRepository.StateUpdateResult.UPDATED, first.updateSigningState(signing.operationId, SigningState.PROCESSING))
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            first.completeSigning(signing.operationId, "doc-1", "result-hash", "https://verify.example/doc-1"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            first.updateDeliveryState(signing.operationId, DeliveryState.QUEUED, deliveryId = "delivery-1"),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            first.updateDeliveryState(signing.operationId, DeliveryState.SENDING),
        )
        assertEquals(
            VaultRepository.StateUpdateResult.UPDATED,
            first.updateDeliveryState(signing.operationId, DeliveryState.DELIVERY_UNKNOWN),
        )
        assertEquals(
            VaultRepository.PublicationResult.Published,
            first.publishDocument(scope, "doc-1", revision = 12, digest = "d12", localPath = "/tmp/doc-12.pdf"),
        )
        first.putMetadata(scope, "migration_verified", "1")

        // Close every database instance and reopen the same file from disk.
        firstDb.close()

        val reopenedDb = openDb()
        try {
            val reopened = VaultRepository(reopenedDb, clock = { 2_000L })
            val deletionOp = reopenedDb.deletionOperationDao().find("op-persisted-delete")
            assertNotNull(deletionOp)
            assertEquals(DeletionState.SUBMITTED.name, deletionOp!!.state)
            assertTrue(reopened.eligibleLocalItems(scope).isEmpty())
            assertEquals(setOf("delete-me"), reopened.quarantinedItemIds(scope))

            val signingOp = reopened.signingOperation("op-persisted-sign")
            assertNotNull(signingOp)
            assertEquals(SigningState.SIGNED.name, signingOp!!.signingState)
            assertEquals(DeliveryState.DELIVERY_UNKNOWN.name, signingOp.deliveryState)
            assertEquals("delivery-1", signingOp.deliveryId)
            assertEquals("doc-1", signingOp.documentId)
            assertEquals("result-hash", signingOp.resultHash)
            assertEquals("https://verify.example/doc-1", signingOp.verifyUrl)

            val publication = reopened.publishedDocument(scope, "doc-1")
            assertNotNull(publication)
            assertEquals(12, publication!!.revision)
            assertEquals("1", reopened.metadata(scope, "migration_verified"))

            // Recovery after reopen: complete the confirmed deletion and reconcile delivery.
            assertEquals(
                VaultRepository.StateUpdateResult.UPDATED,
                reopened.applyDeletionConfirmation("op-persisted-delete", serverVersion = 5),
            )
            assertNull(reopenedDb.vaultItemDao().find(scope.accountId, scope.vaultId, "delete-me"))
            assertEquals(
                VaultRepository.StateUpdateResult.UPDATED,
                reopened.updateDeliveryState("op-persisted-sign", DeliveryState.ACCEPTED, providerMessageId = "provider-1"),
            )
            val reconciled = reopened.signingOperation("op-persisted-sign")!!
            assertEquals(SigningState.SIGNED.name, reconciled.signingState)
            assertEquals(DeliveryState.ACCEPTED.name, reconciled.deliveryState)
        } finally {
            reopenedDb.close()
        }
    }
}
