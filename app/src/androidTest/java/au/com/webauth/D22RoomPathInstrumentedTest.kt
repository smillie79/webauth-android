package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.DeliveryAttemptEntity
import au.com.webauth.data.DocumentPublicationEntity
import au.com.webauth.data.LegacyMigrationMetadata
import au.com.webauth.data.SigningOperationEntity
import au.com.webauth.data.SyncMetadataEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.UUID

/**
 * D-22: the repository operations the screens use once Room is authoritative,
 * on a real Room database.
 */
@RunWith(AndroidJUnit4::class)
class D22RoomPathInstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var db: WebAuthDatabase
    private lateinit var repo: VaultRepository
    private val vaultKey = ByteArray(32) { (it + 21).toByte() }
    private val scope = VaultScopeIdentity.forVault("d22@example.test", vaultKey)!!

    @Before
    fun setUp() = runBlocking {
        LegacyVaultSource.resetForTest()
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-d22-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        db = Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2)
            .build()
        repo = VaultRepository(db, clock = { System.currentTimeMillis() })
        // A Room-native scope: the same path a new key takes after cutover.
        LegacyVaultSource.markRetired()
        assertTrue(repo.initializeRoomNativeScope(scope))
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        LegacyVaultSource.resetForTest()
    }

    private fun item(id: String, version: Int, password: String = "p-$id") = VaultItem(
        id = id, type = "login", title = "T $id", username = "u", password = password,
        url = "https://$id.example", notes = "", version = version, folder = "Firm",
    )

    private suspend fun visibleIds() = repo.eligibleVaultItems(scope, vaultKey).map { it.id }.toSet()

    private suspend fun commit(
        items: List<VaultItem>,
        tombstones: Map<String, Int> = emptyMap(),
        serverIds: Set<String> = items.map { it.id }.toSet() + tombstones.keys,
    ): VaultRepository.SyncCommitResult {
        val books = repo.loadBookkeeping(scope)
        items.forEach { books.noteItemVersion(it.id, it.version); books.noteItemLiveVersion(it.id, it.version) }
        books.noteKnownItemIds(items.map { it.id })
        return repo.commitServerSync(scope, vaultKey, items, tombstones, serverIds, books, confirmedEpoch = 1)
    }

    @Test
    fun roomNativeScopeIsAuthoritativeAndOnlyAfterRetirement() = runBlocking {
        val other = VaultScopeIdentity.forVault("other@example.test", vaultKey)!!
        LegacyVaultSource.resetForTest()
        assertFalse("must not start Room-native while legacy is live", repo.initializeRoomNativeScope(other))
    }

    @Test
    fun syncCommitAppliesItemsTombstonesAndBookkeepingTogether() = runBlocking {
        val first = commit(listOf(item("a", 1), item("b", 1)))
        assertEquals(2, first.applied)
        assertEquals(setOf("a", "b"), visibleIds())

        // b deleted on the server with an authenticated tombstone at v2.
        val second = commit(listOf(item("a", 1)), tombstones = mapOf("b" to 2))
        assertEquals(1, second.tombstonesApplied)
        assertEquals(setOf("a"), visibleIds())
        assertEquals(2, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "b")!!.highestDeletedVersion)

        // A stale listing still showing b v1 cannot bring it back.
        val stale = commit(listOf(item("a", 1), item("b", 1)))
        assertEquals(listOf("b"), stale.rejectedDeleted)
        assertEquals(setOf("a"), visibleIds())

        // Bookkeeping was written in the same commits.
        val books = repo.loadBookkeeping(scope)
        assertEquals(1, books.itemLiveVersion("a"))
        assertTrue("a" in books.knownItemIds())
    }

    @Test
    fun itemTheServerDidNotListGetsNoDeletionFloor() = runBlocking {
        commit(listOf(item("a", 1), item("b", 3)))
        // Listing omits b entirely (no tombstone): D-38 says absence is not deletion.
        val result = commit(listOf(item("a", 1)), serverIds = setOf("a"))
        assertEquals(1, result.awaitingReconciliation)
        assertEquals(setOf("b"), repo.itemsAwaitingReconciliation(scope))
        assertEquals(0, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "b")!!.highestDeletedVersion)
        // When b reappears it is accepted and leaves reconciliation.
        commit(listOf(item("a", 1), item("b", 3)))
        assertTrue(repo.itemsAwaitingReconciliation(scope).isEmpty())
    }

    @Test
    fun reEncryptedServerCopyIsNotAConflict() = runBlocking {
        commit(listOf(item("a", 2)))
        val again = commit(listOf(item("a", 2)))
        assertEquals(1, again.unchanged)
        assertTrue(again.conflicts.isEmpty())
        val changed = commit(listOf(item("a", 2, password = "different")))
        assertEquals(listOf("a"), changed.conflicts)
    }

    @Test
    fun confirmedDeleteRemovesItemAndRecordsFloor() = runBlocking {
        commit(listOf(item("a", 4)))
        val result = repo.deleteItemDurably(scope, item("a", 4)) { 5 }
        assertEquals(VaultRepository.DurableDeleteResult.Deleted(5), result)
        assertFalse("a" in visibleIds())
        assertEquals(5, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion)
        assertTrue("journal completed", repo.unresolvedDeletions(scope).isEmpty())
    }

    @Test
    fun definitiveRefusalKeepsTheItemVisible() = runBlocking {
        commit(listOf(item("a", 4)))
        val result = repo.deleteItemDurably(scope, item("a", 4)) { throw VaultApiException(409, "changed elsewhere") }
        assertTrue(result is VaultRepository.DurableDeleteResult.Rejected)
        assertTrue("a" in visibleIds())
        assertTrue(repo.unresolvedDeletions(scope).isEmpty())
    }

    @Test
    fun unknownOutcomeHidesItemUntilServerListingSettlesIt() = runBlocking {
        commit(listOf(item("a", 4), item("b", 7)))
        val lost = repo.deleteItemDurably(scope, item("a", 4)) { throw IOException("connection reset") }
        assertTrue(lost is VaultRepository.DurableDeleteResult.Pending)
        assertFalse("pending delete must stay hidden", "a" in visibleIds())

        val notSent = repo.deleteItemDurably(scope, item("b", 7)) { throw VaultApiException(503, "busy") }
        assertTrue(notSent is VaultRepository.DurableDeleteResult.Pending)
        assertFalse("b" in visibleIds())

        // Listing fetched after both: a was deleted (tombstone v5), b is still live.
        val unresolved = repo.reconcilePendingDeletions(
            scope = scope,
            vaultKey = vaultKey,
            liveServerItems = mapOf("b" to item("b", 7)),
            authenticatedTombstones = mapOf("a" to 5),
            listingRequestedAt = System.currentTimeMillis() + 1,
        )
        assertEquals(0, unresolved)
        assertFalse("a" in visibleIds())
        assertTrue("b restored because the server still has it", "b" in visibleIds())
        assertEquals(5, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion)
    }

    @Test
    fun listingRequestedBeforeTheDeleteCannotRestoreIt() = runBlocking {
        commit(listOf(item("a", 4)))
        val listingRequestedAt = System.currentTimeMillis() - 60_000
        repo.deleteItemDurably(scope, item("a", 4)) { throw IOException("lost") }
        // A listing that predates the delete still shows a live; it must be ignored.
        val unresolved = repo.reconcilePendingDeletions(
            scope, vaultKey, mapOf("a" to item("a", 4)), emptyMap(), listingRequestedAt,
        )
        assertEquals(1, unresolved)
        assertFalse("a" in visibleIds())
    }

    @Test
    fun serverAcceptedEditIsStoredWithBookkeeping() = runBlocking {
        commit(listOf(item("a", 1)))
        repo.recordServerAcceptedItem(scope, vaultKey, item("a", 2, password = "new"), confirmedEpoch = 1)
        assertEquals("new", repo.eligibleVaultItems(scope, vaultKey).single().password)
        val books = repo.loadBookkeeping(scope)
        assertEquals(2, books.itemLiveVersion("a"))
        assertTrue(books.itemFormatIsV2("a"))
    }

    @Test
    fun roomWritesAreRefusedWhenRoomIsNotAuthoritative() = runBlocking {
        val other = VaultScopeIdentity.forVault("legacy@example.test", vaultKey)!!
        val refused = runCatching {
            repo.commitServerSync(other, vaultKey, listOf(item("x", 1)), emptyMap(), setOf("x"), repo.loadBookkeeping(other), 0)
        }
        assertTrue(refused.exceptionOrNull() is IllegalStateException)
        assertTrue(db.vaultItemDao().forScope(other.accountId, other.vaultId).isEmpty())
    }

    @Test
    fun corruptBookkeepingFailsClosed() = runBlocking {
        db.syncMetadataDao().upsert(
            SyncMetadataEntity(scope.accountId, scope.vaultId, LegacyMigrationMetadata.ITEM_VERSIONS, "{broken", 1L),
        )
        assertTrue(runCatching { repo.loadBookkeeping(scope) }.exceptionOrNull() is IllegalStateException)
    }

    private suspend fun seedDocumentRecords(opId: String) {
        val now = System.currentTimeMillis()
        db.signingOperationDao().upsert(
            SigningOperationEntity(
                operationId = opId,
                accountId = scope.accountId,
                vaultId = scope.vaultId,
                payloadHash = "payload-$opId",
                documentDigest = "doc-digest",
                photoDigest = "photo-digest",
                encryptedMetadata = "",
                signingState = "PREPARED",
                deliveryState = "NOT_REQUESTED",
                createdAt = now,
                updatedAt = now,
            ),
        )
        db.deliveryAttemptDao().upsert(
            DeliveryAttemptEntity(
                operationId = opId,
                deliveryId = "local-$opId",
                attemptNumber = 1,
                state = "ACCEPTED",
                createdAt = now,
                updatedAt = now,
            ),
        )
        db.documentPublicationDao().upsert(
            DocumentPublicationEntity(
                accountId = scope.accountId,
                vaultId = scope.vaultId,
                documentId = "doc-$opId",
                revision = 1,
                contentDigest = "digest-$opId",
                localPath = "/tmp/doc-$opId.pdf",
                updatedAt = now,
            ),
        )
    }

    private suspend fun assertDocumentRecordsGone(opId: String) {
        assertTrue(db.signingOperationDao().forScope(scope.accountId, scope.vaultId).isEmpty())
        assertTrue(db.deliveryAttemptDao().forOperation(opId).isEmpty())
        assertTrue(db.documentPublicationDao().forScope(scope.accountId, scope.vaultId).isEmpty())
    }

    @Test
    fun forgettingScopeOrAccountRemovesLocalVaultData() = runBlocking {
        commit(listOf(item("a", 1)))
        seedDocumentRecords("op-scope")
        repo.forgetScope(scope)
        assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
        assertNull(db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a"))
        assertNull(repo.metadata(scope, LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE))
        assertDocumentRecordsGone("op-scope")

        assertTrue(repo.initializeRoomNativeScope(scope))
        commit(listOf(item("b", 1)))
        seedDocumentRecords("op-account")
        repo.forgetAccount(scope.accountId)
        assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
        assertDocumentRecordsGone("op-account")
    }
}
