package au.com.webauth

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.LegacyMigrationMetadata
import au.com.webauth.data.LegacyMetadataCodec
import au.com.webauth.data.LegacyVaultMetadata
import au.com.webauth.data.LegacyVaultMigrationCoordinator
import au.com.webauth.data.LegacyVaultSnapshot
import au.com.webauth.data.MigrationCheck
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.WebAuthDatabase
import au.com.webauth.data.legacyMetadata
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
import java.io.IOException
import java.util.UUID

/**
 * Legacy cache -> Room migration recovery suite.
 *
 * Uses the real encrypted SharedPreferences cache and a real file-backed Room
 * database, closing the database to simulate an app restart. Injected faults
 * abort the transaction at its boundaries to model process death before commit.
 */
@RunWith(AndroidJUnit4::class)
class LegacyVaultMigrationInstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private val vaultKey = ByteArray(32) { (it + 7).toByte() }
    private val email = "migration-test@example.test"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-migration-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
        context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun openDb(): WebAuthDatabase =
        Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()

    private fun scope() = VaultScopeIdentity.forVault(email, vaultKey)!!

    private fun item(id: String, version: Int, title: String) = VaultItem(
        id = id,
        type = "login",
        title = title,
        username = "user-$id",
        password = "password-$id",
        url = "https://$id.example.test",
        notes = "notes for $id",
        version = version,
        folder = "Firm",
    )

    private fun legacyItems() = listOf(
        item("item-1", 4, "First"),
        item("item-2", 7, "Second"),
    )

    private fun snapshot(
        items: List<VaultItem>,
        metadata: LegacyVaultMetadata = LegacyVaultMetadata(),
    ) = LegacyVaultSnapshot(items, metadata)

    @Test
    fun interruptedMigrationRollsBackAndRetriesFromLegacyStoreAfterRestart() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        VaultCache(context).save(items, vaultKey)

        val firstDb = openDb()
        val failing = VaultRepository(
            firstDb,
            clock = { 1_000L },
            faults = object : ConsistencyFaults {
                override fun beforeCommit(kind: String) {
                    if (kind == "legacy_migration") throw IOException("simulated kill before commit")
                }
            },
        )
        val failed = failing.migrateLegacySnapshot(scope, vaultKey, snapshot(items))
        assertTrue("Expected PersistenceFailed, got $failed", failed is VaultRepository.MigrationResult.PersistenceFailed)
        assertTrue(firstDb.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
        assertFalse(failing.migrationVerified(scope))
        assertNull(
            firstDb.syncMetadataDao().find(
                scope.accountId,
                scope.vaultId,
                LegacyMigrationMetadata.MIGRATION_VERIFIED,
            ),
        )
        // Simulate process restart: release the database file.
        firstDb.close()

        // The legacy store must still be intact after the interrupted migration.
        assertEquals(items, VaultCache(context).load(vaultKey))

        val reopenedDb = openDb()
        try {
            val restarted = VaultRepository(reopenedDb, clock = { 2_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                restarted.migrateLegacySnapshot(scope, vaultKey, snapshot(items)),
            )
            assertTrue(restarted.migrationVerified(scope))
            assertEquals(items, restarted.eligibleVaultItems(scope, vaultKey))
            assertEquals("2", restarted.metadata(scope, LegacyMigrationMetadata.MIGRATION_ITEM_COUNT))
            assertEquals("1", restarted.metadata(scope, LegacyMigrationMetadata.MIGRATION_VERSION))
            // Migration never retires the legacy cache; that is a separate step.
            assertEquals(items, VaultCache(context).load(vaultKey))
        } finally {
            reopenedDb.close()
        }
    }

    @Test
    fun failureAfterFirstItemWriteRollsBackAllItemsAndMarker() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        VaultCache(context).save(items, vaultKey)
        val db = openDb()
        try {
            val failing = VaultRepository(
                db,
                faults = object : ConsistencyFaults {
                    override fun afterWriteBeforeCommit(kind: String) {
                        if (kind == "legacy_migration_item") throw IOException("disk full")
                    }
                },
            )
            val result = failing.migrateLegacySnapshot(scope, vaultKey, snapshot(items))
            assertTrue(result is VaultRepository.MigrationResult.PersistenceFailed)
            assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
            assertFalse(failing.migrationVerified(scope))
            assertNull(db.syncMetadataDao().find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.KNOWN_ITEM_IDS))
            assertEquals(items, VaultCache(context).load(vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun failureAfterMetadataWriteRollsBackItemsAndMetadata() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        val metadata = LegacyVaultMetadata(knownItemIds = items.map { it.id }.toSet(), vaultEpoch = 3)
        val db = openDb()
        try {
            val failing = VaultRepository(
                db,
                faults = object : ConsistencyFaults {
                    override fun afterWriteBeforeCommit(kind: String) {
                        if (kind == "legacy_migration_metadata") throw IOException("simulated kill")
                    }
                },
            )
            val result = failing.migrateLegacySnapshot(scope, vaultKey, snapshot(items, metadata))
            assertTrue(result is VaultRepository.MigrationResult.PersistenceFailed)
            assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
            assertFalse(failing.migrationVerified(scope))
            assertNull(db.syncMetadataDao().find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.KNOWN_ITEM_IDS))
            assertNull(db.syncMetadataDao().find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.VAULT_EPOCH))
        } finally {
            db.close()
        }
    }

    @Test
    fun secondMigrationIsNoOpAndCannotOverwriteVerifiedStore() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(items)),
            )
            val altered = listOf(item("item-1", 99, "Overwritten"))
            assertEquals(
                VaultRepository.MigrationResult.AlreadyMigrated,
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(altered)),
            )
            assertEquals(items, repo.eligibleVaultItems(scope, vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun cleanupFailureLeavesVerifiedStoreAuthoritativeAndRetryClearsLegacyCache() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        VaultCache(context).save(items, vaultKey)
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(items)),
            )

            val failed = repo.retireLegacyCache(scope) { throw IOException("cache file busy") }
            assertTrue(failed is VaultRepository.LegacyCleanupResult.CleanupFailed)
            assertTrue(repo.migrationVerified(scope))
            assertEquals(items, repo.eligibleVaultItems(scope, vaultKey))
            assertEquals(items, VaultCache(context).load(vaultKey))

            val cleared = repo.retireLegacyCache(scope) { VaultCache(context).clear() }
            assertEquals(VaultRepository.LegacyCleanupResult.Cleared, cleared)
            assertFalse(VaultCache(context).hasStoredCache())
            assertTrue(VaultCache(context).load(vaultKey).isEmpty())
            // The verified Room store remains authoritative after cleanup.
            assertTrue(repo.migrationVerified(scope))
            assertEquals(items, repo.eligibleVaultItems(scope, vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun cleanupIsRefusedBeforeMigrationIsVerified() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        VaultCache(context).save(items, vaultKey)
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            var called = false
            val result = repo.retireLegacyCache(scope) { called = true }
            assertEquals(VaultRepository.LegacyCleanupResult.NotVerified, result)
            assertFalse(called)
            assertEquals(items, VaultCache(context).load(vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun legacyPreferenceMetadataAndEpochAreImportedIntoTheTransactionalStore() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        val prefs = VaultPrefs(context)
        prefs.email = email
        prefs.vaultEpoch = 12
        prefs.noteKnownItemIds(items.map { it.id })
        prefs.noteItemVersion("item-1", 4)
        prefs.noteItemVersion("item-2", 7)
        prefs.noteItemLiveVersion("item-1", 3)
        prefs.noteItemFormatV2("item-1")
        val metadata = prefs.legacyMetadata()
        assertEquals(12, metadata.vaultEpoch)
        assertEquals(setOf("item-1", "item-2"), metadata.knownItemIds)

        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(items, metadata)),
            )
            assertEquals(
                metadata.knownItemIds,
                LegacyMetadataCodec.decodeStringSet(
                    repo.metadata(scope, LegacyMigrationMetadata.KNOWN_ITEM_IDS),
                ),
            )
            assertEquals(
                metadata.itemVersions,
                LegacyMetadataCodec.decodeIntMap(
                    repo.metadata(scope, LegacyMigrationMetadata.ITEM_VERSIONS),
                ),
            )
            assertEquals(
                metadata.itemLiveVersions,
                LegacyMetadataCodec.decodeIntMap(
                    repo.metadata(scope, LegacyMigrationMetadata.ITEM_LIVE_VERSIONS),
                ),
            )
            assertEquals(
                metadata.itemFormatsV2,
                LegacyMetadataCodec.decodeBooleanMap(
                    repo.metadata(scope, LegacyMigrationMetadata.ITEM_FORMATS_V2),
                ),
            )
            assertEquals(
                "12",
                repo.metadata(scope, LegacyMigrationMetadata.VAULT_EPOCH),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun conflictingDuplicateLegacyItemsFailWithoutWritingAnything() = runBlocking {
        val scope = scope()
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val duplicate = listOf(item("item-1", 1, "A"), item("item-1", 1, "B"))
            val result = repo.migrateLegacySnapshot(scope, vaultKey, snapshot(duplicate))
            assertTrue(result is VaultRepository.MigrationResult.VerificationFailed)
            assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
            assertFalse(repo.migrationVerified(scope))
        } finally {
            db.close()
        }
    }

    @Test
    fun invalidVaultKeySizeIsRejectedBeforeTouchingTheStore() = runBlocking {
        val scope = scope()
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val result = repo.migrateLegacySnapshot(scope, ByteArray(16), snapshot(legacyItems()))
            assertTrue(result is VaultRepository.MigrationResult.InvalidSnapshot)
            assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())
            assertFalse(repo.migrationVerified(scope))
        } finally {
            db.close()
        }
    }

    @Test
    fun coordinatorSkipsWithoutAccountIdentityAndVerifiesFreshInstall() = runBlocking {
        val prefs = VaultPrefs(context)
        val cache = VaultCache(context)
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val coordinator = LegacyVaultMigrationCoordinator(repo, cache, prefs)
            val scope = scope()

            assertTrue(coordinator.ensureMigrated(vaultKey) is MigrationCheck.Skipped)
            assertFalse(repo.migrationVerified(scope))

            prefs.email = email
            assertEquals(MigrationCheck.Verified(0), coordinator.ensureMigrated(vaultKey))
            assertTrue(repo.migrationVerified(scope))
            assertEquals("0", repo.metadata(scope, LegacyMigrationMetadata.MIGRATION_ITEM_COUNT))
            assertEquals(MigrationCheck.AlreadyVerified, coordinator.ensureMigrated(vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun coordinatorMigratesRealLegacyCacheAndRetainsIt() = runBlocking {
        val items = legacyItems()
        VaultCache(context).save(items, vaultKey)
        val prefs = VaultPrefs(context).also { it.email = email }
        val cache = VaultCache(context)
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val coordinator = LegacyVaultMigrationCoordinator(repo, cache, prefs)
            assertEquals(MigrationCheck.Verified(2), coordinator.ensureMigrated(vaultKey))
            assertEquals(items, repo.eligibleVaultItems(scope(), vaultKey))
            assertEquals(items, cache.load(vaultKey))
            assertEquals(MigrationCheck.AlreadyVerified, coordinator.ensureMigrated(vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun coordinatorReportsCorruptLegacyCacheWithoutMarkingVerified() = runBlocking {
        val cachePrefs = context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE)
        cachePrefs.edit().putString("items", "definitely-not-a-valid-encrypted-cache").commit()
        val prefs = VaultPrefs(context).also { it.email = email }
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val coordinator = LegacyVaultMigrationCoordinator(repo, VaultCache(context), prefs)
            val check = coordinator.ensureMigrated(vaultKey)
            assertTrue("Expected Failed, got $check", check is MigrationCheck.Failed)
            assertFalse(repo.migrationVerified(scope()))
            assertTrue(db.vaultItemDao().forScope(scope().accountId, scope().vaultId).isEmpty())
            // The corrupt legacy store is left untouched for the existing error path.
            assertEquals(
                "definitely-not-a-valid-encrypted-cache",
                cachePrefs.getString("items", null),
            )
            assertNotNull(cachePrefs.getString("items", null))
        } finally {
            db.close()
        }
    }
}
