package au.com.webauth

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.CleanupOutcome
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.DeliveryAttemptEntity
import au.com.webauth.data.DocumentPublicationEntity
import au.com.webauth.data.FileDigest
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
import org.junit.Assert.assertNotNull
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
        assertTrue(queue.enqueueAccount(scope.accountId))
        assertTrue(queue.enqueueScope(scope))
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
        assertEquals(CleanupOutcome.PendingRetry, store.forgetAccountDurably(scope.accountId))
        assertTrue(scope.accountId in PendingCleanupStore(context).accounts())
    }

    /**
     * D-56: record the cleanup obligation before attempting cleanup; a failed
     * queue commit is reported as SchedulingFailed and cleanup is not run.
     */
    @Test
    fun d56CleanupSchedulingFailureIsReportedBeforeCleanup() = runBlocking {
        commit(listOf(item("a", 1)))
        val fake = FakeSharedPreferences()
        val store = VaultStore(
            context,
            repo,
            cleanupStoreProvider = { PendingCleanupStore(context, fake) },
        )
        fake.failCommits = true
        assertEquals(CleanupOutcome.SchedulingFailed, store.forgetAccountDurably(scope.accountId))
        assertNotNull(
            "cleanup must not run when the obligation could not be persisted",
            db.vaultItemDao().find(scope.accountId, scope.vaultId, "a"),
        )
        assertTrue(PendingCleanupStore(context, fake).accounts().isEmpty())

        fake.failCommits = false
        assertEquals(CleanupOutcome.Completed, store.forgetAccountDurably(scope.accountId))
        assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "a"))
        assertTrue(PendingCleanupStore(context, fake).accounts().isEmpty())
    }

    /** D-56: queue writes are checked, serialized, and survive store recreation. */
    @Test
    fun d56PendingCleanupQueueSurvivesRestartAndSerializesConcurrentWrites() {
        val fake = FakeSharedPreferences()
        val first = PendingCleanupStore(context, fake)
        assertTrue(first.enqueueAccount("a@example.test"))
        val otherScope = VaultScopeIdentity.forSigning("b@example.test")!!
        assertTrue(first.enqueueScope(otherScope))

        val reopened = PendingCleanupStore(context, fake)
        assertTrue("a@example.test" in reopened.accounts())
        assertEquals(listOf(otherScope), reopened.scopes())

        fake.failCommits = true
        assertFalse(reopened.enqueueAccount("failed@example.test"))
        fake.failCommits = false

        val latch = java.util.concurrent.CountDownLatch(1)
        val threads = listOf("c@example.test", "d@example.test").map { email ->
            Thread {
                latch.await()
                reopened.enqueueAccount(email)
            }
        }
        threads.forEach { it.start() }
        latch.countDown()
        threads.forEach { it.join() }
        assertTrue(reopened.accounts().containsAll(listOf("a@example.test", "c@example.test", "d@example.test")))
        assertFalse("failed@example.test" in reopened.accounts())
    }

    private fun digestFor(dir: File, text: String): String {
        val sample = File(dir, ".digest-${UUID.randomUUID()}.tmp")
        try {
            sample.writeText(text)
            return FileDigest.sha256Hex(sample)
        } finally {
            sample.delete()
        }
    }

    /**
     * D-55/R-2: a database failure after the immutable file is written leaves
     * the old committed revision/file untouched; the new file is unreferenced
     * and publication can complete later on a fresh immutable path.
     */
    @Test
    fun d55PublishFailureBeforeCommitLeavesCommittedFileAndRecordIntact() = runBlocking {
        val dir = File(context.cacheDir, "d55f-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val rev3 = File(dir, "revision-3.pdf").apply { writeText("revision-3") }
            val digest3 = FileDigest.sha256Hex(rev3)
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(scope, "doc-f", 3, 3, digest3, rev3.path) {
                    rev3.writeText("revision-3")
                },
            )
            val rev4 = File(dir, "revision-4.pdf")
            val digest4 = digestFor(dir, "revision-4")
            val failing = VaultRepository(
                db,
                faults = object : ConsistencyFaults {
                    override fun beforeCommit(kind: String) {
                        if (kind == "document_publish") throw IllegalStateException("injected commit failure")
                    }
                },
            )
            var publishCalls = 0
            val result = failing.publishDownloadedDocument(scope, "doc-f", 4, 4, digest4, rev4.path) {
                publishCalls++
                rev4.writeText("revision-4")
            }
            assertTrue(result is VaultRepository.PublicationResult.PersistenceFailed)
            assertEquals("immutable revision-4 file is persisted before commit", 1, publishCalls)
            assertTrue("revision-4 file remains as an unreferenced orphan", rev4.isFile)
            assertEquals("committed revision-3 file must be untouched", "revision-3", rev3.readText())
            val record = repo.publishedDocument(scope, "doc-f")!!
            assertEquals(3, record.revision)
            assertEquals(rev3.path, record.localPath)
            val resolved = repo.resolvePublishedDocument(scope, "doc-f")
            assertTrue(
                resolved is VaultRepository.PublishedDocumentResolution.Verified &&
                    resolved.revision == 3 && resolved.localPath == rev3.path,
            )
            // Retry after the failure publishes revision 4 to its immutable path.
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(scope, "doc-f", 4, 4, digest4, rev4.path) {
                    rev4.writeText("revision-4")
                },
            )
            assertEquals("revision-3", rev3.readText())
            val updated = repo.publishedDocument(scope, "doc-f")!!
            assertEquals(4, updated.revision)
            assertEquals(rev4.path, updated.localPath)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r11CleanupKeepsPublicationsOfEveryAccountOnTheDevice() = runBlocking {
        val store = DocumentFileStore(context)
        val mine = VaultScopeIdentity.forSigning("r11-me@example.test")!!
        val theirs = VaultScopeIdentity.forSigning("r11-other@example.test")!!
        val myFile = store.publishedDocumentFile(mine, "doc-r11", 1)
        val theirFile = store.publishedDocumentFile(theirs, "doc-r11", 1)
        try {
            for ((owner, file) in listOf(mine to myFile, theirs to theirFile)) {
                val bytes = "r11-${owner.accountId}"
                val digest = digestFor(file.parentFile!!, bytes)
                val result = repo.publishDownloadedDocument(owner, "doc-r11", 1, 1, digest, file.path) {
                    file.writeText(bytes)
                }
                assertEquals(VaultRepository.PublicationResult.Published, result)
                file.setLastModified(System.currentTimeMillis() - 10_000L)
            }
            // The signed-in account must not decide what survives for other
            // accounts: the cleanup walks every account folder.
            store.cleanStaleDocuments(
                nowMillis = System.currentTimeMillis(),
                ageMillis = 0,
                referencedPaths = repo.allPublishedDocumentPaths(),
            )
            assertTrue("signed-in account's publication kept", myFile.isFile)
            assertTrue("other account's committed publication kept", theirFile.isFile)
            assertTrue(
                repo.resolvePublishedDocument(theirs, "doc-r11")
                    is VaultRepository.PublishedDocumentResolution.Verified,
            )
        } finally {
            myFile.delete()
            theirFile.delete()
        }
    }

    @Test
    fun d26PublishDownloadedDocumentIsRevisionGuarded() = runBlocking {
        val dir = File(context.cacheDir, "d26-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val rev12 = File(dir, "revision-12.pdf").apply { writeText("revision-12") }
            val digest12 = FileDigest.sha256Hex(rev12)
            val digest11 = digestFor(dir, "revision-11")
            var publishCalls = 0
            val first = repo.publishDownloadedDocument(
                scope = scope,
                documentId = "doc-1",
                revision = 12,
                authoritativeRevision = 12,
                digest = digest12,
                localPath = rev12.path,
            ) {
                publishCalls++
                rev12.writeText("revision-12")
            }
            assertEquals(VaultRepository.PublicationResult.Published, first)

            // An older revision finishing later is superseded and cannot replace the file.
            val rev11 = File(dir, "revision-11.pdf")
            val older = repo.publishDownloadedDocument(
                scope, "doc-1", 11, 12, digest11, rev11.path,
            ) {
                publishCalls++
                rev11.writeText("revision-11")
            }
            assertEquals(VaultRepository.PublicationResult.Superseded, older)
            assertEquals(1, publishCalls)
            assertEquals("revision-12", rev12.readText())

            // Same revision with a different digest is a conflict, never an overwrite.
            val conflictFile = File(dir, "revision-12-conflict.pdf")
            val conflict = repo.publishDownloadedDocument(
                scope, "doc-1", 12, 12, digestFor(dir, "tampered"), conflictFile.path,
            ) {
                publishCalls++
                conflictFile.writeText("tampered")
            }
            assertEquals(VaultRepository.PublicationResult.DigestConflict, conflict)
            assertEquals(1, publishCalls)
            assertEquals("revision-12", rev12.readText())

            // Same revision + same digest verifies the physical file and is idempotent.
            val idempotent = repo.publishDownloadedDocument(
                scope, "doc-1", 12, 12, digest12, rev12.path,
            ) { publishCalls++ }
            assertEquals(VaultRepository.PublicationResult.Idempotent, idempotent)
            assertEquals(1, publishCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * D-55: idempotent publication must verify the physical digest rather than
     * merely checking that the file exists. A corrupted/mismatched file is
     * rejected by resolution and repaired only from a validated download.
     */
    @Test
    fun d55IdempotentPublicationVerifiesPhysicalDigestAndResolverRejectsCorruption() = runBlocking {
        val dir = File(context.cacheDir, "d55v-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val rev12 = File(dir, "revision-12.pdf").apply { writeText("revision-12") }
            val digest12 = FileDigest.sha256Hex(rev12)
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(scope, "doc-v", 12, 12, digest12, rev12.path) {
                    rev12.writeText("revision-12")
                },
            )
            // Simulate the reviewer's stale/mutable-file corruption: the path
            // recorded for revision 12 now contains revision 13 bytes.
            rev12.writeText("revision-13")
            assertTrue(repo.resolvePublishedDocument(scope, "doc-v") is VaultRepository.PublishedDocumentResolution.IntegrityFailure)

            val staged = File(dir, "staged-12.pdf").apply { writeText("revision-12") }
            val repaired = repo.publishDownloadedDocument(scope, "doc-v", 12, 12, digest12, rev12.path) {
                java.nio.file.Files.move(
                    staged.toPath(),
                    rev12.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
            assertEquals(VaultRepository.PublicationResult.Idempotent, repaired)
            assertEquals("revision-12", rev12.readText())
            val resolved = repo.resolvePublishedDocument(scope, "doc-v")
            assertTrue(
                resolved is VaultRepository.PublishedDocumentResolution.Verified &&
                    resolved.revision == 12 && resolved.localPath == rev12.path,
            )

            // Legacy/mutable path: same revision/digest migrates to the new
            // immutable path without touching the old committed file.
            val legacy = File(dir, "doc-legacy.pdf").apply { writeText("revision-20") }
            val digest20 = FileDigest.sha256Hex(legacy)
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(scope, "doc-legacy", 20, 20, digest20, legacy.path) {
                    legacy.writeText("revision-20")
                },
            )
            val immutable = File(dir, "revision-20-immutable.pdf")
            val migrated = repo.publishDownloadedDocument(scope, "doc-legacy", 20, 20, digest20, immutable.path) {
                immutable.writeText("revision-20")
            }
            assertEquals(VaultRepository.PublicationResult.Idempotent, migrated)
            assertEquals("revision-20", legacy.readText())
            assertEquals("revision-20", immutable.readText())
            assertEquals(immutable.path, repo.publishedDocument(scope, "doc-legacy")!!.localPath)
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
            val digest3 = digestFor(dir, "revision-3")
            val accountScope = VaultScopeIdentity.forSigning("d22@example.test")!!
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(accountScope, "doc-r3", 3, 3, digest3, file.path) {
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

    @Test
    fun repositoryPublicationQueriesMissingRecordAndMissingFile() = runBlocking {
        val accountScope = VaultScopeIdentity.forSigning("repo-query@example.test")!!
        val dir = File(context.cacheDir, "repo-query-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val file = File(dir, "revision-1.pdf")
            val digest = digestFor(dir, "revision-1")
            assertEquals(
                VaultRepository.PublicationResult.Published,
                repo.publishDownloadedDocument(accountScope, "doc-query", 1, 1, digest, file.path) {
                    file.writeText("revision-1")
                },
            )
            assertEquals(1, repo.publishedDocuments(accountScope).size)
            assertEquals(1, repo.publishedDocumentsForAccount(accountScope.accountId).size)
            assertEquals(
                VaultRepository.PublishedDocumentResolution.NotFound,
                repo.resolvePublishedDocument(accountScope, "doc-absent"),
            )
            val missingPath = File(dir, "missing.pdf")
            db.documentPublicationDao().upsert(
                DocumentPublicationEntity(
                    accountId = accountScope.accountId,
                    vaultId = accountScope.vaultId,
                    documentId = "doc-missing-file",
                    revision = 1,
                    contentDigest = digest,
                    localPath = missingPath.path,
                    updatedAt = 1L,
                ),
            )
            val missing = repo.resolvePublishedDocument(accountScope, "doc-missing-file")
            assertTrue(missing is VaultRepository.PublishedDocumentResolution.IntegrityFailure)
            assertTrue((missing as VaultRepository.PublishedDocumentResolution.IntegrityFailure).reason.contains("missing"))
            repo.clearAllForTests()
        } finally {
            dir.deleteRecursively()
        }
    }
}

/** In-memory SharedPreferences with injectable commit failure for D-56 tests. */
private class FakeSharedPreferences : SharedPreferences {
    var failCommits: Boolean = false
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = HashMap(values)

    override fun getString(key: String?, defValue: String?): String? =
        values[key] as? String ?: defValue

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (values[key] as? Set<*>)?.mapNotNull { it as? String }?.toMutableSet() ?: defValues

    override fun getInt(key: String?, defValue: Int): Int =
        values[key] as? Int ?: defValue

    override fun getLong(key: String?, defValue: Long): Long =
        values[key] as? Long ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float =
        values[key] as? Float ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val updates = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) updates[key] = value
        }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply {
            if (key != null) updates[key] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) updates[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) updates[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) updates[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) updates[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) removals.add(key)
        }

        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

        override fun commit(): Boolean {
            if (failCommits) return false
            if (clearAll) {
                values.clear()
                removals.clear()
            }
            removals.forEach { values.remove(it) }
            updates.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
