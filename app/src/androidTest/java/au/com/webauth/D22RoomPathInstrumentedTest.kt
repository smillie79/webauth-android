package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.DeliveryAttemptEntity
import au.com.webauth.data.DocumentPublicationEntity
import au.com.webauth.data.LegacyMigrationMetadata
import au.com.webauth.data.PendingCleanupStore
import au.com.webauth.data.SigningOperationEntity
import au.com.webauth.data.SyncMetadataEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.VaultStore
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
import java.io.File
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
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .build()
        context.getSharedPreferences("webauth_pending_cleanup", Context.MODE_PRIVATE)
            .edit().clear().commit()
        repo = VaultRepository(db, clock = { System.currentTimeMillis() })
        // A Room-native scope: the same path a new key takes after cutover.
        LegacyVaultSource.markRetired()
        assertTrue(repo.initializeRoomNativeScope(scope))
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        context.deleteDatabase(dbName)
        context.getSharedPreferences("webauth_pending_cleanup", Context.MODE_PRIVATE)
            .edit().clear().commit()
        LegacyVaultSource.resetForTest()
    }

    private fun item(id: String, version: Int, password: String = "p-$id") = VaultItem(
        id = id, type = "login", title = "T $id", username = "u", password = password,
        url = "https://$id.example", notes = "", version = version, folder = "Firm",
    )

    private suspend fun visibleIds() = repo.eligibleVaultItems(scope, vaultKey).map { it.id }.toSet()

    @Test
    fun d44FailedCleanupQueuesDurablyAndRetriesOnNextPass() = runBlocking {
        commit(listOf(item("a", 1)))
        val queue = PendingCleanupStore(context)
        // A failure (e.g. DB unavailable) leaves the account/scope queued.
        queue.enqueueAccount(scope.accountId)
        queue.enqueueScope(scope)
        val reopenedQueue = PendingCleanupStore(context)
        assertTrue(scope.accountId in reopenedQueue.accounts())
        assertEquals(listOf(scope), reopenedQueue.scopes())

        VaultStore(context, repo).retryPendingCleanups()

        assertTrue(reopenedQueue.accounts().isEmpty())
        assertTrue(reopenedQueue.scopes().isEmpty())
        assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
    }

    @Test
    fun d44ClosedDatabaseCleanupFailureIsReportedAndQueued() = runBlocking {
        commit(listOf(item("a", 1)))
        db.close()
        val store = VaultStore(context, repo)
        assertFalse(store.forgetAccountDurably(scope.accountId))
        assertTrue(scope.accountId in PendingCleanupStore(context).accounts())
    }

    /** R-2: a database failure during publication leaves the file and its record in step. */
    @Test
    fun d26PublishFailureBeforeCommitLeavesFileAndRecordConsistent() = runBlocking {
        val dir = File(context.cacheDir, "d26f-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val finalFile = File(dir, "doc.pdf").apply { writeText("revision-3") }
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(scope, "doc-f", 3, 3, "digest-3", finalFile.path) {
                    finalFile.writeText("revision-3")
                },
            )
            val failing = VaultRepository(
                db,
                faults = object : ConsistencyFaults {
                    override fun beforeCommit(kind: String) {
                        if (kind == "document_publish") throw IllegalStateException("injected commit failure")
                    }
                },
            )
            var publishCalls = 0
            val result = failing.publishDownloadedDocument(scope, "doc-f", 5, 5, "digest-5", finalFile.path) {
                publishCalls++
                finalFile.writeText("revision-5")
            }
            assertTrue(result is VaultRepository.PublicationResult.PersistenceFailed)
            assertEquals("file must not be replaced when the record cannot be saved", 0, publishCalls)
            assertEquals("revision-3", finalFile.readText())
            assertEquals(3, repo.publishedDocument(scope, "doc-f")!!.revision)
            // The record still says revision 3, so a later revision-4 download
            // publishes normally, moving file and record together.
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(scope, "doc-f", 4, 4, "digest-4", finalFile.path) {
                    finalFile.writeText("revision-4")
                },
            )
            assertEquals("revision-4", finalFile.readText())
            assertEquals(4, repo.publishedDocument(scope, "doc-f")!!.revision)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun d26PublishDownloadedDocumentIsRevisionGuarded() = runBlocking {
        val dir = File(context.cacheDir, "d26-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val finalFile = File(dir, "doc.pdf").apply { writeText("revision-12") }
            var publishCalls = 0
            val first = repo.publishDownloadedDocument(
                scope = scope,
                documentId = "doc-1",
                revision = 12,
                authoritativeRevision = 12,
                digest = "digest-12",
                localPath = finalFile.path,
            ) {
                publishCalls++
                finalFile.writeText("revision-12")
            }
            assertEquals(VaultRepository.PublicationResult.Published, first)

            // An older revision finishing later is superseded and cannot replace the file.
            val older = repo.publishDownloadedDocument(
                scope, "doc-1", 11, 12, "digest-11", finalFile.path,
            ) {
                publishCalls++
                finalFile.writeText("revision-11")
            }
            assertEquals(VaultRepository.PublicationResult.Superseded, older)
            assertEquals("revision-12", finalFile.readText())

            // Same revision with a different digest is a conflict, never an overwrite.
            val conflict = repo.publishDownloadedDocument(
                scope, "doc-1", 12, 12, "other-digest", finalFile.path,
            ) {
                publishCalls++
                finalFile.writeText("tampered")
            }
            assertEquals(VaultRepository.PublicationResult.DigestConflict, conflict)
            assertEquals("revision-12", finalFile.readText())

            // Same revision + same digest is idempotent (file already present).
            val idempotent = repo.publishDownloadedDocument(
                scope, "doc-1", 12, 12, "digest-12", finalFile.path,
            ) { publishCalls++ }
            assertEquals(VaultRepository.PublicationResult.Idempotent, idempotent)
            assertEquals(1, publishCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun commit(
        items: List<VaultItem>,
        tombstones: Map<String, Int> = emptyMap(),
        serverIds: Set<String> = items.map { it.id }.toSet() + tombstones.keys,
    ): VaultRepository.SyncCommitResult {
        val books = repo.loadBookkeeping(scope)
        items.forEach { books.noteItemAcceptedVersion(it.id, it.version, formatV2 = true) }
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
    fun d50CorruptAuthorityAfterRestartFailsClosedNeverLegacy() = runBlocking {
        // Simulate a restart after cutover: in-memory retirement is gone, but
        // the durable authority row is corrupt. Neither legacy nor Room may be
        // chosen until the authority state is established again.
        VaultPrefs(context).email = "d22@example.test"
        db.syncMetadataDao().upsert(
            SyncMetadataEntity(
                scope.accountId,
                scope.vaultId,
                LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE,
                "NOT_A_REAL_AUTHORITY_STATE",
                1L,
            ),
        )
        LegacyVaultSource.resetForTest()
        val store = VaultStore(context, repo)
        assertNull("corrupt authority must not resolve to a store", store.resolveModeOrNull(vaultKey))
        assertTrue(runCatching { store.resolveMode(vaultKey) }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun d51DatabaseUnavailableNeverFallsBackToLegacy() = runBlocking {
        VaultPrefs(context).email = "d22@example.test"
        LegacyVaultSource.resetForTest()
        db.close()
        val store = VaultStore(context, repo)
        assertNull("closed database must not select legacy", store.resolveModeOrNull(vaultKey))
        assertTrue(runCatching { store.resolveMode(vaultKey) }.exceptionOrNull() != null)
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
        val result = repo.deleteItemDurably(scope, item("a", 4)) { _, _ -> 5 }
        assertEquals(VaultRepository.DurableDeleteResult.Deleted(5), result)
        assertFalse("a" in visibleIds())
        assertEquals(5, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion)
        assertTrue("journal completed", repo.unresolvedDeletions(scope).isEmpty())
    }

    @Test
    fun d46DeleteConfirmationPersistenceFailureIsExplicitPending() = runBlocking {
        commit(listOf(item("a", 4)))
        val failing = VaultRepository(
            db,
            faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind == "deletion_confirm") throw IOException("simulated disk full")
                }
            },
        )
        val result = failing.deleteItemDurably(scope, item("a", 4)) { _, _ -> 5 }
        assertTrue(result is VaultRepository.DurableDeleteResult.ServerAcceptedPersistencePending)
        // The journal row is unresolved and, per D-22, the item stays hidden
        // until the next sync retries the local confirmation successfully.
        assertEquals(1, repo.unresolvedDeletions(scope).size)
        assertFalse("a" in visibleIds())
        val listingSequence = repo.beginServerListing(scope)
        val unresolved = repo.reconcilePendingDeletions(
            scope = scope,
            vaultKey = vaultKey,
            liveServerItems = emptyMap(),
            authenticatedTombstones = mapOf("a" to 5),
            listingSequence = listingSequence,
        )
        assertEquals(0, unresolved)
        assertEquals(5, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion)
        assertFalse("a" in visibleIds())
    }

    @Test
    fun definitiveRefusalKeepsTheItemVisible() = runBlocking {
        commit(listOf(item("a", 4)))
        val result = repo.deleteItemDurably(scope, item("a", 4)) { _, _ -> throw VaultApiException(409, "changed elsewhere") }
        assertTrue(result is VaultRepository.DurableDeleteResult.Rejected)
        assertTrue("a" in visibleIds())
        assertTrue(repo.unresolvedDeletions(scope).isEmpty())
    }

    @Test
    fun unknownOutcomeHidesItemUntilServerListingSettlesIt() = runBlocking {
        commit(listOf(item("a", 4), item("b", 7)))
        val lost = repo.deleteItemDurably(scope, item("a", 4)) { _, _ -> throw IOException("connection reset") }
        assertTrue(lost is VaultRepository.DurableDeleteResult.Pending)
        assertFalse("pending delete must stay hidden", "a" in visibleIds())

        val notSent = repo.deleteItemDurably(scope, item("b", 7)) { _, _ -> throw VaultApiException(503, "busy") }
        assertTrue(notSent is VaultRepository.DurableDeleteResult.Pending)
        assertFalse("b" in visibleIds())

        // Listing fetched after both: a was deleted (tombstone v5), b is still live.
        val listingSequence = repo.beginServerListing(scope)
        val unresolved = repo.reconcilePendingDeletions(
            scope = scope,
            vaultKey = vaultKey,
            liveServerItems = mapOf("b" to item("b", 7)),
            authenticatedTombstones = mapOf("a" to 5),
            listingSequence = listingSequence,
        )
        assertEquals(0, unresolved)
        assertFalse("a" in visibleIds())
        assertTrue("b restored because the server still has it", "b" in visibleIds())
        assertEquals(5, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion)
    }

    @Test
    fun listingSequenceBeforeTheDeleteCannotRestoreIt() = runBlocking {
        commit(listOf(item("a", 4)))
        // The listing starts; the device clock value is irrelevant.
        val listingSequence = repo.beginServerListing(scope)
        repo.deleteItemDurably(scope, item("a", 4)) { _, _ -> throw IOException("lost") }
        // A listing fetched before the delete still shows a live; it must be ignored
        // because the operation was recorded at the same durable listing boundary.
        val unresolved = repo.reconcilePendingDeletions(
            scope, vaultKey, mapOf("a" to item("a", 4)), emptyMap(), listingSequence,
        )
        assertEquals(1, unresolved)
        assertFalse("a" in visibleIds())

        // A later listing boundary (sequence + 1) is authoritative and restores
        // the item because the server still reports it live. Wall-clock changes,
        // forwards or backwards, have no effect on this decision.
        val laterListing = repo.beginServerListing(scope)
        assertTrue(laterListing > listingSequence)
        val resolved = repo.reconcilePendingDeletions(
            scope, vaultKey, mapOf("a" to item("a", 4)), emptyMap(), laterListing,
        )
        assertEquals(0, resolved)
        assertTrue("a" in visibleIds())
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

    /** R-3: publication records use the account scope, so key rotation keeps the D-26 guard. */
    @Test
    fun r3PublicationRecordsSurviveVaultKeyRotation() = runBlocking {
        val dir = File(context.cacheDir, "r3-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val file = File(dir, "doc.pdf")
            val accountScope = VaultScopeIdentity.forSigning("d22@example.test")!!
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(accountScope, "doc-r3", 3, 3, "digest-3", file.path) {
                    file.writeText("revision-3")
                },
            )
            // Key rotation forgets the old vault scopes, never the account's
            // document publication record.
            repo.forgetScope(scope)
            repo.forgetScope(VaultScopeIdentity.forVault("d22@example.test", ByteArray(32) { 7 })!!)
            val record = repo.publishedDocument(accountScope, "doc-r3")
            assertTrue(record != null)
            assertEquals(3, record!!.revision)
            assertEquals(
                VaultRepository.PublicationResult.Superseded,
                repo.publishDownloadedDocument(accountScope, "doc-r3", 2, 2, "digest-2", file.path) {
                    file.writeText("revision-2")
                },
            )
            assertEquals(3, repo.publishedDocument(accountScope, "doc-r3")?.revision)
        } finally {
            dir.deleteRecursively()
        }
    }
}
