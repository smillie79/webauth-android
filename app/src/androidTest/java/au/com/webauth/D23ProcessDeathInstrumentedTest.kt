package au.com.webauth

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.SigningState
import au.com.webauth.consistency.StorageAuthorityState
import au.com.webauth.data.AuthorityStateResult
import au.com.webauth.data.FileDigest
import au.com.webauth.data.MigrationCheck
import au.com.webauth.data.SigningOperationEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.WebAuthDatabase
import au.com.webauth.debug.CrashScenarios
import au.com.webauth.debug.CrashVictimService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * D-23: genuine OS process termination in the middle of a Room transaction.
 *
 * The operation runs in the separate ":crashvictim" process (debug-only
 * CrashVictimService). It blocks inside the open transaction at the
 * scenario's commit point; this test then kills that process with
 * android.os.Process.killProcess, reopens the database here, and checks that
 * nothing from the interrupted transaction survived and that the operation
 * can be completed afterwards.
 */
@RunWith(AndroidJUnit4::class)
class D23ProcessDeathInstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var marker: File
    private val scope = CrashScenarios.scope
    private val key = CrashScenarios.vaultKey

    @Before
    fun setUp() {
        LegacyVaultSource.resetForTest()
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-d23-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        marker = File(context.cacheDir, "$dbName.inside")
        marker.delete()
        clearLegacyPrefs()
    }

    private fun clearLegacyPrefs() {
        for (name in listOf("webauth_vault", "webauth_vault_cache")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    /**
     * Legacy stores write with apply(); force them to disk so the victim
     * process (which reads the files fresh) sees exactly what this process wrote.
     */
    private fun flushLegacyPrefs() {
        for (name in listOf("webauth_vault", "webauth_vault_cache")) {
            assertTrue(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().commit())
        }
    }

    private fun legacyItems() = listOf(CrashScenarios.item("a", 4), CrashScenarios.item("b", 1))

    @After
    fun tearDown() {
        victimPid()?.let { android.os.Process.killProcess(it) }
        context.deleteDatabase(dbName)
        marker.delete()
        clearLegacyPrefs()
        LegacyVaultSource.resetForTest()
    }

    private fun openDb(): WebAuthDatabase =
        Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .build()

    private fun victimPid(): Int? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val name = context.packageName + CrashScenarios.PROCESS_SUFFIX
        return manager.runningAppProcesses?.firstOrNull { it.processName == name }?.pid
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50L)
        }
        return condition()
    }

    /** Shared starting state: a Room-authoritative scope holding items a (v4) and b (v1). */
    private fun prepare(extra: suspend (VaultRepository, WebAuthDatabase) -> Unit = { _, _ -> }) {
        val db = openDb()
        try {
            runBlocking {
                val repo = VaultRepository(db)
                LegacyVaultSource.markRetired()
                assertTrue(repo.initializeRoomNativeScope(scope))
                val books = repo.loadBookkeeping(scope)
                books.noteKnownItemIds(listOf("a", "b"))
                repo.commitServerSync(
                    scope, key,
                    listOf(CrashScenarios.item("a", CrashScenarios.DELETE_BASE_VERSION), CrashScenarios.item("b", 1)),
                    emptyMap(), setOf("a", "b"), books, confirmedEpoch = 1,
                )
                extra(repo, db)
            }
        } finally {
            db.close()
            LegacyVaultSource.resetForTest()
        }
    }

    /** Start [scenario] in the victim process, wait until it is inside the transaction, kill it. */
    private fun killVictimInside(scenario: String) {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val intent = Intent(context, CrashVictimService::class.java)
            .putExtra(CrashScenarios.EXTRA_DB, dbName)
            .putExtra(CrashScenarios.EXTRA_SCENARIO, scenario)
            .putExtra(CrashScenarios.EXTRA_MARKER, marker.absolutePath)
        assertTrue("victim service must bind", context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        if (!waitFor(30_000L) { marker.exists() }) fail("victim never reached the commit point for $scenario")
        val pid = victimPid() ?: run { fail("victim process not found"); return }
        assertTrue("victim must be a different OS process", pid != android.os.Process.myPid())
        // Unbind first so the system does not restart the service after the kill.
        context.unbindService(connection)
        android.os.Process.killProcess(pid)
        assertTrue("victim process must be gone", waitFor(10_000L) { victimPid() == null })
    }

    @Test
    fun killedDuringSyncCommitLeavesNoPartialSync() {
        prepare()
        killVictimInside(CrashScenarios.SYNC_COMMIT)
        val db = openDb()
        try {
            runBlocking {
                val repo = VaultRepository(db)
                // Nothing from the interrupted transaction survived.
                assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "c"))
                assertFalse("c" in repo.loadBookkeeping(scope).knownItemIds())
                assertEquals(setOf("a", "b"), repo.eligibleVaultItems(scope, key).map { it.id }.toSet())
                // The same sync completes after "restart".
                val books = repo.loadBookkeeping(scope)
                books.noteKnownItemIds(listOf("a", "b", "c"))
                val retry = repo.commitServerSync(
                    scope, key,
                    listOf(CrashScenarios.item("a", CrashScenarios.DELETE_BASE_VERSION), CrashScenarios.item("b", 1), CrashScenarios.item("c", 1)),
                    emptyMap(), setOf("a", "b", "c"), books, confirmedEpoch = 1,
                )
                assertEquals(1, retry.applied)
                assertEquals(setOf("a", "b", "c"), repo.eligibleVaultItems(scope, key).map { it.id }.toSet())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun killedDuringDeletionConfirmationKeepsTheJournalAndRecovers() {
        prepare { repo, _ ->
            repo.recordDeletionIntent(
                scope, CrashScenarios.DELETE_OPERATION_ID, CrashScenarios.DELETE_ITEM_ID, "login",
                CrashScenarios.DELETE_BASE_VERSION, "crash-payload",
            )
            assertEquals(
                VaultRepository.StateUpdateResult.UPDATED,
                repo.markDeletionState(CrashScenarios.DELETE_OPERATION_ID, DeletionState.SUBMITTED),
            )
        }
        killVictimInside(CrashScenarios.DELETE_CONFIRM)
        val db = openDb()
        try {
            runBlocking {
                val repo = VaultRepository(db)
                val op = db.deletionOperationDao().find(CrashScenarios.DELETE_OPERATION_ID)
                assertNotNull(op)
                assertEquals(DeletionState.SUBMITTED.name, op!!.state)
                // Item row is still there but stays hidden while the outcome is unresolved.
                assertNotNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, CrashScenarios.DELETE_ITEM_ID))
                assertFalse(CrashScenarios.DELETE_ITEM_ID in repo.eligibleVaultItems(scope, key).map { it.id })
                assertEquals(0, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion)
                // Confirmation completes after "restart".
                assertEquals(
                    VaultRepository.StateUpdateResult.UPDATED,
                    repo.applyDeletionConfirmation(CrashScenarios.DELETE_OPERATION_ID, CrashScenarios.DELETE_SERVER_VERSION),
                )
                assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, CrashScenarios.DELETE_ITEM_ID))
                assertEquals(
                    CrashScenarios.DELETE_SERVER_VERSION,
                    db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "a")!!.highestDeletedVersion,
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun killedDuringSigningCompletionNeverRecordsSignedWithoutResult() {
        prepare { repo, _ ->
            val now = System.currentTimeMillis()
            repo.createSigningOperation(
                SigningOperationEntity(
                    operationId = CrashScenarios.SIGN_OPERATION_ID,
                    accountId = scope.accountId,
                    vaultId = scope.vaultId,
                    payloadHash = "crash-sign-payload",
                    documentDigest = "d".repeat(64),
                    photoDigest = "p".repeat(64),
                    encryptedMetadata = "",
                    signingState = SigningState.PREPARED.name,
                    deliveryState = DeliveryState.NOT_REQUESTED.name,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            repo.updateSigningState(CrashScenarios.SIGN_OPERATION_ID, SigningState.PROCESSING)
        }
        killVictimInside(CrashScenarios.SIGNING_COMPLETE)
        val db = openDb()
        try {
            runBlocking {
                val repo = VaultRepository(db)
                val op = repo.signingOperation(CrashScenarios.SIGN_OPERATION_ID)
                assertNotNull(op)
                assertEquals(SigningState.PROCESSING.name, op!!.signingState)
                assertNull(op.documentId)
                assertNull(op.resultHash)
                assertEquals(
                    VaultRepository.StateUpdateResult.UPDATED,
                    repo.completeSigning(CrashScenarios.SIGN_OPERATION_ID, "crash-doc", "crash-hash", "https://verify/crash"),
                )
                assertEquals(SigningState.SIGNED.name, repo.signingOperation(CrashScenarios.SIGN_OPERATION_ID)!!.signingState)
            }
        } finally {
            db.close()
        }
    }

    /** Kill during the first legacy import: no snapshot is half-verified; import retries cleanly. */
    @Test
    fun killedDuringLegacyImportLeavesLegacyAuthoritativeAndRetries() {
        VaultPrefs(context).email = CrashScenarios.EMAIL
        VaultCache(context).save(legacyItems(), key)
        flushLegacyPrefs()

        killVictimInside(CrashScenarios.LEGACY_IMPORT)

        val db = openDb()
        try {
            runBlocking {
                val repo = VaultRepository(db)
                val state = (repo.authorityState(scope) as? AuthorityStateResult.Known)?.state
                assertTrue(
                    "interrupted import must not claim a verified snapshot (state=$state)",
                    state == null || state == StorageAuthorityState.NOT_STARTED || state == StorageAuthorityState.IMPORTING,
                )
                assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
                // Legacy data untouched and still readable.
                assertEquals(legacyItems(), VaultCache(context).loadReadOnly(key))
                // Import completes after "restart".
                val check = CrashScenarios.coordinator(context, repo).ensureMigrated(key)
                assertTrue("retry must verify the snapshot, got $check", check is MigrationCheck.SnapshotVerified)
            }
        } finally {
            db.close()
        }
    }

    /** Kill during the final cutover: legacy stays the single authority; cutover retries cleanly. */
    @Test
    fun killedDuringFinalCutoverKeepsLegacyAuthoritativeAndRetries() {
        VaultPrefs(context).email = CrashScenarios.EMAIL
        VaultCache(context).save(legacyItems(), key)
        val setupDb = openDb()
        try {
            runBlocking {
                val check = CrashScenarios.coordinator(context, VaultRepository(setupDb)).ensureMigrated(key)
                assertTrue("setup must verify the snapshot, got $check", check is MigrationCheck.SnapshotVerified)
            }
        } finally {
            setupDb.close()
        }
        // Legacy keeps taking writes after verification: c added.
        val latest = legacyItems() + CrashScenarios.item("c", 1)
        VaultCache(context).save(latest, key)
        flushLegacyPrefs()

        killVictimInside(CrashScenarios.LEGACY_CUTOVER)

        val db = openDb()
        try {
            runBlocking {
                val repo = VaultRepository(db)
                val state = (repo.authorityState(scope) as AuthorityStateResult.Known).state
                assertFalse("Room must not be authoritative after an interrupted cutover", state.roomAuthoritative)
                assertNull("c must not have been merged", db.vaultItemDao().find(scope.accountId, scope.vaultId, "c"))
                assertEquals(latest, VaultCache(context).loadReadOnly(key))
                assertFalse("this process never retired legacy", LegacyVaultSource.isRetired())
                // Cutover completes after "restart"; the latest legacy write is included.
                val result = CrashScenarios.coordinator(context, repo).performFinalCutover(key)
                assertTrue("retry must complete, got $result", result is VaultRepository.CutoverResult.Completed)
                assertNotNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "c"))
                assertEquals(
                    AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                    repo.authorityState(scope),
                )
            }
        } finally {
            db.close()
        }
    }

    /**
     * D-55/R-2: kill the process after the immutable revision-2 file is on disk
     * but before the publication transaction commits. The committed revision-1
     * record and file must remain intact; the orphan revision-2 file is cleaned
     * independently, and publication completes on retry.
     */
    @Test
    fun killedAfterDocumentFilePublicationBeforeCommitKeepsCommittedRevision() {
        val oldFile = CrashScenarios.publicationFile(context, 1)
        val newFile = CrashScenarios.publicationFile(context, 2)
        oldFile.delete()
        newFile.delete()
        var staged: File? = null
        try {
            prepare { repo, _ ->
                oldFile.parentFile?.mkdirs()
                oldFile.writeText(CrashScenarios.publicationContent(1))
                val digest1 = FileDigest.sha256Hex(oldFile)
                assertEquals(
                    VaultRepository.PublicationResult.Published,
                    repo.publishDownloadedDocument(
                        scope = CrashScenarios.publicationScope,
                        documentId = CrashScenarios.DOCUMENT_ID,
                        revision = 1,
                        authoritativeRevision = 1,
                        digest = digest1,
                        localPath = oldFile.path,
                    ) {
                        oldFile.writeText(CrashScenarios.publicationContent(1))
                    },
                )
            }

            killVictimInside(CrashScenarios.DOCUMENT_PUBLISH)
            assertTrue("victim must have published the immutable file before dying", newFile.isFile)
            assertEquals(CrashScenarios.publicationContent(2), newFile.readText())
            assertEquals(CrashScenarios.publicationContent(1), oldFile.readText())

            val db = openDb()
            try {
                runBlocking {
                    val repo = VaultRepository(db)
                    val record = db.documentPublicationDao().find(
                        CrashScenarios.publicationScope.accountId,
                        CrashScenarios.publicationScope.vaultId,
                        CrashScenarios.DOCUMENT_ID,
                    )
                    assertNotNull(record)
                    assertEquals(1, record!!.revision)
                    assertEquals(oldFile.path, record.localPath)
                    val resolved = repo.resolvePublishedDocument(
                        CrashScenarios.publicationScope,
                        CrashScenarios.DOCUMENT_ID,
                    )
                    assertTrue(
                        "committed reference must still resolve to revision 1",
                        resolved is VaultRepository.PublishedDocumentResolution.Verified &&
                            resolved.revision == 1 && resolved.localPath == oldFile.path,
                    )

                    val fileStore = DocumentFileStore(context)
                    fileStore.cleanStaleDocuments(
                        nowMillis = System.currentTimeMillis(),
                        ageMillis = 0,
                        referencedPaths = setOf(oldFile.path),
                    )
                    assertFalse("unreferenced revision-2 orphan must be cleaned", newFile.exists())
                    assertTrue("committed revision-1 file must be preserved", oldFile.exists())

                    staged = File(context.cacheDir, ".d23-retry-${UUID.randomUUID()}.part").apply {
                        writeText(CrashScenarios.publicationContent(2))
                    }
                    val digest2 = FileDigest.sha256Hex(staged!!)
                    val retry = repo.publishDownloadedDocument(
                        scope = CrashScenarios.publicationScope,
                        documentId = CrashScenarios.DOCUMENT_ID,
                        revision = 2,
                        authoritativeRevision = 2,
                        digest = digest2,
                        localPath = newFile.path,
                    ) {
                        newFile.parentFile?.mkdirs()
                        Files.move(
                            staged!!.toPath(),
                            newFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                    assertEquals(VaultRepository.PublicationResult.Published, retry)
                    val updated = db.documentPublicationDao().find(
                        CrashScenarios.publicationScope.accountId,
                        CrashScenarios.publicationScope.vaultId,
                        CrashScenarios.DOCUMENT_ID,
                    )!!
                    assertEquals(2, updated.revision)
                    assertEquals(newFile.path, updated.localPath)
                    val resolved2 = repo.resolvePublishedDocument(
                        CrashScenarios.publicationScope,
                        CrashScenarios.DOCUMENT_ID,
                    )
                    assertTrue(
                        resolved2 is VaultRepository.PublishedDocumentResolution.Verified &&
                            resolved2.revision == 2 && resolved2.localPath == newFile.path,
                    )
                    fileStore.cleanStaleDocuments(
                        nowMillis = System.currentTimeMillis(),
                        ageMillis = 0,
                        referencedPaths = setOf(newFile.path),
                    )
                    assertFalse("superseded unreferenced revision-1 file is cleaned later", oldFile.exists())
                    assertTrue("committed revision-2 file is preserved", newFile.exists())
                }
            } finally {
                db.close()
            }
        } finally {
            staged?.delete()
            oldFile.delete()
            newFile.delete()
        }
    }
}
