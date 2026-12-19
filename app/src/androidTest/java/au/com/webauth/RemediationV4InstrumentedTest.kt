package au.com.webauth

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.consistency.StorageAuthorityState
import au.com.webauth.data.AuthorityStateResult
import au.com.webauth.data.LegacyVaultMetadata
import au.com.webauth.data.LegacyVaultMigrationCoordinator
import au.com.webauth.data.LegacyVaultSnapshot
import au.com.webauth.data.MigrationCheck
import au.com.webauth.data.VaultItemCodec
import au.com.webauth.data.VaultItemEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Review round 4: P1-34, P1-37, P1-38 and the D-38 cutover path, on a real Room database. */
@RunWith(AndroidJUnit4::class)
class RemediationV4InstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private val vaultKey = ByteArray(32) { (it + 11).toByte() }
    private val email = "remediation-v4@example.test"

    @Before
    fun setUp() {
        LegacyVaultSource.resetForTest()
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-v4-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        clearPrefs()
    }

    @After
    fun tearDown() {
        LegacyVaultSource.resetForTest()
        context.deleteDatabase(dbName)
        clearPrefs()
    }

    private fun clearPrefs() {
        context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun openDb(): WebAuthDatabase =
        Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .build()

    private fun scope() = VaultScopeIdentity.forVault(email, vaultKey)!!

    private fun item(id: String, version: Int, title: String = "Item $id") = VaultItem(
        id = id, type = "login", title = title, username = "u-$id", password = "p-$id",
        url = "https://$id.example.test", notes = "", version = version, folder = "Firm",
    )

    private fun entity(item: VaultItem): VaultItemEntity {
        val (ciphertext, nonce) = VaultItemCodec.encrypt(item, vaultKey)
        return VaultItemEntity(
            accountId = scope().accountId,
            vaultId = scope().vaultId,
            itemId = item.id,
            type = item.type,
            ciphertext = ciphertext,
            nonce = nonce,
            format = VaultItemCodec.LOCAL_FORMAT,
            version = item.version,
            folder = item.folder,
            updatedAt = 1L,
        )
    }

    /**
     * D-53: while a cutover ticket is deliberately held open, a guarded legacy
     * mutation called from the main thread must suspend on IO instead of
     * blocking the main looper. We prove the main looper still runs a probe
     * coroutine while the mutation is waiting, then release the cutover.
     */
    @Test
    fun d53HeldCutoverNeverBlocksMainThreadAndSuspendingMutationWaitsOffMain() = runBlocking {
        val mainThread = Looper.getMainLooper().thread
        val worker = withContext(Dispatchers.Main) {
            LegacyVaultSource.mutateSuspending { Thread.currentThread() }
        }
        assertNotEquals(mainThread, worker)

        val ticket = LegacyVaultSource.beginCutover()
        val mutation = CoroutineScope(Dispatchers.Main).async {
            LegacyVaultSource.mutateSuspending { "done" }
        }
        try {
            var mainResponsive = false
            val probe = CoroutineScope(Dispatchers.Main).launch {
                delay(1)
                mainResponsive = true
            }
            withTimeout(2_000) {
                while (!mainResponsive) delay(10)
            }
            probe.join()
            assertTrue("main looper stayed responsive while cutover was held", mainResponsive)
            assertFalse("guarded mutation must still be waiting for the cutover", mutation.isCompleted)
            LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = false)
            assertEquals("done", withTimeout(2_000) { mutation.await() })
        } finally {
            if (LegacyVaultSource.isCutoverActive()) {
                LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = false)
            }
        }
    }

    /** P1-34: the reviewer's exact scenario during initial import. */
    @Test
    fun liveItemMissingFromSnapshotCreatesNoFalseDeletion() = runBlocking {
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val metadata = LegacyVaultMetadata(
                knownItemIds = setOf("item-1", "pw"),
                itemVersions = mapOf("item-1" to 4, "pw" to 10),
                itemLiveVersions = mapOf("item-1" to 4, "pw" to 10),
                vaultEpoch = 1,
            )
            assertEquals(
                VaultRepository.MigrationResult.Completed(1),
                repo.migrateLegacySnapshot(scope(), vaultKey, LegacyVaultSnapshot(listOf(item("item-1", 4)), metadata)),
            )
            val record = db.itemVersionRecordDao().find(scope().accountId, scope().vaultId, "pw")!!
            assertEquals(0, record.highestDeletedVersion)
            assertEquals(10, record.highestLiveVersion)
            assertEquals(setOf("pw"), repo.itemsAwaitingReconciliation(scope()))

            // The legitimate v10 arrives from the server and is accepted (it used to be rejected).
            assertEquals(
                VaultRepository.ItemUpsertResult.APPLIED,
                repo.upsertItem(entity(item("pw", 10)), vaultKey = vaultKey),
            )
            assertTrue(repo.itemsAwaitingReconciliation(scope()).isEmpty())
        } finally {
            db.close()
        }
    }

    /** P2-23 through the repository: same content, fresh encryption, same version. */
    @Test
    fun reEncryptedIdenticalItemIsIdempotentNotConflict() = runBlocking {
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val original = item("pw", 3)
            assertEquals(VaultRepository.ItemUpsertResult.APPLIED, repo.upsertItem(entity(original), vaultKey = vaultKey))
            assertEquals(VaultRepository.ItemUpsertResult.IDEMPOTENT, repo.upsertItem(entity(original), vaultKey = vaultKey))
            assertEquals(
                VaultRepository.ItemUpsertResult.CONFLICT,
                repo.upsertItem(entity(original.copy(password = "changed")), vaultKey = vaultKey),
            )
        } finally {
            db.close()
        }
    }

    /** P1-37: cutover without a held ticket is rejected and changes nothing. */
    @Test
    fun cutoverWithoutHeldTicketIsRejected() = runBlocking {
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val items = listOf(item("item-1", 4))
            repo.migrateLegacySnapshot(scope(), vaultKey, LegacyVaultSnapshot(items, LegacyVaultMetadata()))

            val released = LegacyVaultSource.beginCutover()
            LegacyVaultSource.endCutover(released, roomNowAuthoritative = false)
            assertEquals(
                VaultRepository.CutoverResult.CutoverNotHeld,
                repo.cutoverLegacySnapshot(scope(), vaultKey, LegacyVaultSnapshot(items, LegacyVaultMetadata()), released),
            )
            // P1-36 defensive check: a write slipping in after the ticket was issued is caught.
            val ticket = LegacyVaultSource.beginCutover()
            LegacyVaultSource.noteExternalWriteForTest()
            assertEquals(
                VaultRepository.CutoverResult.CutoverNotHeld,
                repo.cutoverLegacySnapshot(scope(), vaultKey, LegacyVaultSnapshot(items, LegacyVaultMetadata()), ticket),
            )
            LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = false)
            assertFalse(
                (repo.authorityState(scope()) as AuthorityStateResult.Known).state.roomAuthoritative,
            )
        } finally {
            db.close()
        }
    }

    /** D-38 in cutover: an item that vanished from legacy without evidence is restorable. */
    @Test
    fun cutoverDoesNotInventDeletionForItemMissingWithoutEvidence() = runBlocking {
        val prefs = VaultPrefs(context)
        prefs.email = email
        val initial = listOf(item("item-1", 4), item("pw", 10))
        VaultCache(context).save(initial, vaultKey)
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val coordinator = LegacyVaultMigrationCoordinator(repo, VaultCache(context), prefs)
            assertTrue(coordinator.ensureMigrated(vaultKey) is MigrationCheck.SnapshotVerified)

            // "pw" disappears from the legacy cache with no deletion recorded anywhere.
            VaultCache(context).save(listOf(item("item-1", 4)), vaultKey)
            prefs.noteItemVersion("pw", 10)
            prefs.noteItemLiveVersion("pw", 10)

            val result = coordinator.performFinalCutover(vaultKey)
            assertEquals(VaultRepository.CutoverResult.Completed(1, 0), result)
            val record = db.itemVersionRecordDao().find(scope().accountId, scope().vaultId, "pw")!!
            assertEquals(0, record.highestDeletedVersion)
            assertEquals(setOf("pw"), repo.itemsAwaitingReconciliation(scope()))
            assertEquals(
                VaultRepository.ItemUpsertResult.APPLIED,
                repo.upsertItem(entity(item("pw", 10)), vaultKey = vaultKey),
            )
        } finally {
            db.close()
        }
    }

    /** P1-38: process killed right after the authority change; restart has one authoritative store. */
    @Test
    fun restartAfterCutoverRoutesWritesAwayFromLegacy() = runBlocking {
        val prefs = VaultPrefs(context)
        prefs.email = email
        VaultCache(context).save(listOf(item("item-1", 4)), vaultKey)
        var db = openDb()
        try {
            val coordinator = LegacyVaultMigrationCoordinator(VaultRepository(db), VaultCache(context), prefs)
            assertTrue(coordinator.ensureMigrated(vaultKey) is MigrationCheck.SnapshotVerified)
            assertEquals(VaultRepository.CutoverResult.Completed(1, 0), coordinator.performFinalCutover(vaultKey))
            assertTrue(LegacyVaultSource.isRetired())
        } finally {
            db.close()
        }

        // Simulated process death: in-memory routing is lost, durable Room state is not.
        LegacyVaultSource.resetForTest()
        assertFalse(LegacyVaultSource.isRetired())

        db = openDb()
        try {
            val repo = VaultRepository(db)
            val coordinator = LegacyVaultMigrationCoordinator(repo, VaultCache(context), prefs)
            assertTrue(coordinator.restoreWriteRouting(vaultKey))
            assertTrue(LegacyVaultSource.isRetired())
            assertTrue(
                runCatching { VaultCache(context).save(listOf(item("item-1", 5)), vaultKey) }
                    .exceptionOrNull() is LegacyStoreRetiredException,
            )
            // Cleanup can still retire the old store.
            val cleanup = repo.retireLegacyCache(
                scope(),
                isLegacyPresent = { VaultCache(context).hasStoredCache() },
                clearLegacy = { VaultCache(context).clearDurably() },
            )
            assertEquals(VaultRepository.LegacyCleanupResult.Cleared, cleanup)
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.LEGACY_RETIRED),
                repo.authorityState(scope()),
            )
        } finally {
            db.close()
        }
    }
}
