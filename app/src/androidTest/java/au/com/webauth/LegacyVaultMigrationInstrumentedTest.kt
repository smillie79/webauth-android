package au.com.webauth

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.LegacyVaultSource
import au.com.webauth.MetadataReadResult
import au.com.webauth.consistency.StorageAuthorityState
import au.com.webauth.data.AuthorityStateResult
import au.com.webauth.data.ConsistencyFaults
import au.com.webauth.data.LegacyMigrationMetadata
import au.com.webauth.data.LegacyMetadataCodec
import au.com.webauth.data.LegacySnapshotDigest
import au.com.webauth.data.LegacyVaultMetadata
import au.com.webauth.data.LegacyVaultMigrationCoordinator
import au.com.webauth.data.LegacyVaultSnapshot
import au.com.webauth.data.MigrationCheck
import au.com.webauth.data.VaultItemCodec
import au.com.webauth.data.VaultItemEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.SecretKey

/**
 * Legacy cache -> Room migration recovery suite (D-32..D-37).
 *
 * Uses the real encrypted SharedPreferences cache and a real file-backed Room
 * database, closing the database to simulate an app restart. Injected faults
 * abort transactions at their boundaries to model process death.
 */
@RunWith(AndroidJUnit4::class)
class LegacyVaultMigrationInstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private val vaultKey = ByteArray(32) { (it + 7).toByte() }
    private val email = "migration-test@example.test"

    /** Tests hold the cutover ticket but never retire legacy, so later legacy saves still work. */
    private suspend fun <T> withCutoverTicket(block: suspend (LegacyVaultSource.CutoverTicket) -> T): T {
        val ticket = LegacyVaultSource.beginCutover()
        try {
            return block(ticket)
        } finally {
            LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = false)
        }
    }

    @Before
    fun setUp() {
        LegacyVaultSource.resetForTest()
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-migration-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        LegacyVaultSource.resetForTest()
        context.deleteDatabase(dbName)
        context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun openDb(): WebAuthDatabase =
        Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

    private fun scope() = VaultScopeIdentity.forVault(email, vaultKey)!!

    private fun scopeFor(account: String) = VaultScopeIdentity.forVault(account, vaultKey)!!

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

    /**
     * Write the pre-v2 legacy cache format: outer Keystore AES-GCM encryption of
     * the plain JSON array without the "v2:" inner wrapper. Used to prove the
     * migration reader never rewrites the source (D-37).
     */
    private fun writeLegacyV1Cache(items: List<VaultItem>) {
        // Create the AndroidKeyStore cache key through the normal save path first.
        VaultCache(context).save(emptyList(), vaultKey)
        val prefs = context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE)
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey("webauth_vault_cache_key", null) as SecretKey
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("type", item.type)
                    .put("title", item.title)
                    .put("username", item.username)
                    .put("password", item.password)
                    .put("url", item.url)
                    .put("notes", item.notes)
                    .put("version", item.version)
                    .put("folder", item.folder),
            )
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val nonce = cipher.iv
        val ciphertext = cipher.doFinal(array.toString().toByteArray(Charsets.UTF_8))
        val packed = ByteArray(nonce.size + ciphertext.size)
        System.arraycopy(nonce, 0, packed, 0, nonce.size)
        System.arraycopy(ciphertext, 0, packed, nonce.size, ciphertext.size)
        val encoded = Base64.encodeToString(packed, Base64.NO_WRAP)
        prefs.edit().putString("items", encoded).commit()
    }

    @Test
    fun interruptedInitialMigrationRollsBackAndRetriesAfterRestart() = runBlocking {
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
        assertEquals(AuthorityStateResult.NotStarted, failing.authorityState(scope))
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
            // D-32: a verified snapshot is NOT authoritative.
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.SNAPSHOT_VERIFIED),
                restarted.authorityState(scope),
            )
            assertEquals(items, restarted.eligibleVaultItems(scope, vaultKey))
            assertEquals("2", restarted.metadata(scope, LegacyMigrationMetadata.MIGRATION_ITEM_COUNT))
            assertEquals("1", restarted.metadata(scope, LegacyMigrationMetadata.MIGRATION_VERSION))
            // Migration never retires the legacy cache.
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
            assertEquals(AuthorityStateResult.NotStarted, failing.authorityState(scope))
            assertNull(db.itemVersionRecordDao().forScope(scope.accountId, scope.vaultId).firstOrNull())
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
            assertEquals(AuthorityStateResult.NotStarted, failing.authorityState(scope))
            assertNull(db.syncMetadataDao().find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.KNOWN_ITEM_IDS))
            assertNull(db.syncMetadataDao().find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.VAULT_EPOCH))
        } finally {
            db.close()
        }
    }

    @Test
    fun changedLegacyAfterVerifiedSnapshotMarksCutoverPendingWithoutOverwritingSnapshot() = runBlocking {
        val scope = scope()
        val initial = legacyItems()
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(initial)),
            )
            // Legacy cache changes after snapshot verification (P1-28 scenario).
            val changed = listOf(item("item-1", 5, "First updated"), item("item-3", 1, "Third"))
            val changedMetadata = LegacyVaultMetadata(
                knownItemIds = changed.map { it.id }.toSet(),
                itemVersions = mapOf("item-1" to 5, "item-2" to 8, "item-3" to 1),
                itemLiveVersions = mapOf("item-1" to 5, "item-3" to 1),
                vaultEpoch = 2,
            )
            val pending = repo.migrateLegacySnapshot(
                scope,
                vaultKey,
                snapshot(changed, changedMetadata),
            )
            val expectedDigest = LegacySnapshotDigest.compute(snapshot(changed, changedMetadata))
            assertTrue("Expected CutoverPending, got $pending", pending is VaultRepository.MigrationResult.CutoverPending)
            assertEquals(expectedDigest, (pending as VaultRepository.MigrationResult.CutoverPending).pendingDigest)
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.CUTOVER_PENDING),
                repo.authorityState(scope),
            )
            // The verified Room snapshot is NOT overwritten until explicit cutover.
            assertEquals(initial, repo.eligibleVaultItems(scope, vaultKey))
            assertEquals(expectedDigest, repo.metadata(scope, LegacyMigrationMetadata.MIGRATION_PENDING_DIGEST))
        } finally {
            db.close()
        }
    }

    @Test
    fun cutoverMergesAddsUpdatesAndDeletionsAndOnlyThenRoomIsAuthoritative() = runBlocking {
        val scope = scope()
        val initial = legacyItems()
        VaultCache(context).save(initial, vaultKey)
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(initial)),
            )

            // P1-28/P1-33: after snapshot verification the user updates item-1,
            // deletes item-2 and adds item-3 while legacy storage is authoritative.
            val updated1 = item("item-1", 5, "First updated")
            val added3 = item("item-3", 1, "Third")
            val finalItems = listOf(updated1, added3)
            val finalMetadata = LegacyVaultMetadata(
                knownItemIds = setOf("item-1", "item-3"),
                itemVersions = mapOf("item-1" to 5, "item-2" to 8, "item-3" to 1),
                itemLiveVersions = mapOf("item-1" to 5, "item-3" to 1),
                // D-49: item-2's v8 tombstone is explicit authenticated evidence.
                itemDeletedVersions = mapOf("item-2" to 8),
                itemFormatsV2 = mapOf("item-1" to true, "item-3" to true),
                vaultEpoch = 2,
            )
            // Not authoritative before cutover (D-32).
            assertFalse(
                (repo.authorityState(scope) as AuthorityStateResult.Known).state.roomAuthoritative,
            )

            val cutover = withCutoverTicket { ticket -> repo.cutoverLegacySnapshot(
                scope,
                vaultKey,
                snapshot(finalItems, finalMetadata), ticket) }
            assertEquals(
                VaultRepository.CutoverResult.Completed(itemCount = 2, deletedCount = 1),
                cutover,
            )
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                repo.authorityState(scope),
            )
            assertEquals(finalItems.sortedBy { it.id }, repo.eligibleVaultItems(scope, vaultKey))

            // Deleted item remains absent and its persisted deletion version blocks stale sync.
            assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "item-2"))
            val deletedRecord = db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "item-2")
            assertNotNull(deletedRecord)
            assertEquals(8, deletedRecord!!.highestDeletedVersion)
            assertEquals(
                VaultRepository.ItemUpsertResult.REJECTED_DELETED,
                repo.upsertItem(
                    VaultItemEntity(
                        accountId = scope.accountId,
                        vaultId = scope.vaultId,
                        itemId = "item-2",
                        type = "login",
                        ciphertext = "stale-cipher",
                        nonce = "stale-nonce",
                        format = 2,
                        version = 7,
                        folder = "Firm",
                        updatedAt = 1L,
                    ),
                ),
            )
            assertNull(db.vaultItemDao().find(scope.accountId, scope.vaultId, "item-2"))
            // The legacy cache is still present until explicit retirement.
            assertTrue(VaultCache(context).hasStoredCache())
        } finally {
            db.close()
        }
    }

    @Test
    fun processDeathDuringCutoverLeavesPriorLegacyAuthoritativeStateAndRetries() = runBlocking {
        val scope = scope()
        val initial = legacyItems()
        VaultCache(context).save(initial, vaultKey)
        val finalItems = listOf(item("item-1", 5, "First updated"), item("item-3", 1, "Third"))
        val finalMetadata = LegacyVaultMetadata(
            knownItemIds = setOf("item-1", "item-3"),
            itemVersions = mapOf("item-1" to 5, "item-2" to 8, "item-3" to 1),
            // D-49: explicit authenticated tombstone evidence, not an inferred version gap.
            itemLiveVersions = mapOf("item-1" to 4, "item-2" to 7, "item-3" to 1),
            itemDeletedVersions = mapOf("item-2" to 8),
            vaultEpoch = 2,
        )

        val firstDb = openDb()
        try {
            val setup = VaultRepository(firstDb, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                setup.migrateLegacySnapshot(scope, vaultKey, snapshot(initial)),
            )
            val failing = VaultRepository(
                firstDb,
                clock = { 2_000L },
                faults = object : ConsistencyFaults {
                    override fun beforeCommit(kind: String) {
                        if (kind == "legacy_cutover") throw IOException("simulated kill during cutover")
                    }
                },
            )
            val failed = withCutoverTicket { ticket -> failing.cutoverLegacySnapshot(
                scope,
                vaultKey,
                snapshot(finalItems, finalMetadata), ticket) }
            assertTrue(failed is VaultRepository.CutoverResult.PersistenceFailed)
            // Exactly one authoritative store remains: legacy, with the verified snapshot unchanged.
            val state = (failing.authorityState(scope) as AuthorityStateResult.Known).state
            assertTrue(state.legacyAuthoritative)
            assertFalse(state.roomAuthoritative)
            assertEquals(initial, failing.eligibleVaultItems(scope, vaultKey))
        } finally {
            firstDb.close()
        }
        // Legacy cache is intact after the interrupted cutover.
        assertEquals(initial, VaultCache(context).load(vaultKey))

        val reopenedDb = openDb()
        try {
            val restarted = VaultRepository(reopenedDb, clock = { 3_000L })
            val retried = withCutoverTicket { ticket -> restarted.cutoverLegacySnapshot(
                scope,
                vaultKey,
                snapshot(finalItems, finalMetadata), ticket) }
            assertEquals(VaultRepository.CutoverResult.Completed(2, 1), retried)
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                restarted.authorityState(scope),
            )
            assertEquals(finalItems, restarted.eligibleVaultItems(scope, vaultKey))
        } finally {
            reopenedDb.close()
        }
    }

    @Test
    fun d49InterruptedEditBetweenBookkeepingWritesRemainsRecoverable() = runBlocking {
        val scope = scope()
        val prefs = VaultPrefs(context)
        prefs.email = email
        // Reproduce the old separate-write interrupted edit: high-water moved to
        // 11, live version stayed at 10, and no explicit deletion evidence exists.
        prefs.noteItemVersion("pw", 11)
        prefs.noteItemLiveVersion("pw", 10)
        val metadata = prefs.legacyMetadataRead().toMetadataOrNull()!!
        assertTrue(metadata.itemDeletedVersions.isEmpty())

        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            // Migration with the item absent: the ambiguous gap must NOT become
            // a permanent deletion floor.
            assertEquals(
                VaultRepository.MigrationResult.Completed(0),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(emptyList(), metadata)),
            )
            val record = db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "pw")!!
            assertEquals(0, record.highestDeletedVersion)
            assertEquals(10, record.highestLiveVersion)
            assertTrue("pw" in repo.itemsAwaitingReconciliation(scope))

            // The legitimate version 11 returns from the server and is recoverable.
            val live11 = item("pw", 11, "Password")
            val (ciphertext, nonce) = VaultItemCodec.encrypt(live11, vaultKey)
            val result = repo.upsertItem(
                VaultItemEntity(
                    accountId = scope.accountId,
                    vaultId = scope.vaultId,
                    itemId = live11.id,
                    type = live11.type,
                    ciphertext = ciphertext,
                    nonce = nonce,
                    format = VaultItemCodec.LOCAL_FORMAT,
                    version = live11.version,
                    folder = live11.folder,
                    updatedAt = 2_000L,
                ),
                vaultKey = vaultKey,
            )
            assertEquals(VaultRepository.ItemUpsertResult.APPLIED, result)
            assertEquals(listOf(live11), repo.eligibleVaultItems(scope, vaultKey))
            assertTrue(repo.itemsAwaitingReconciliation(scope).isEmpty())
            assertEquals(11, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "pw")!!.highestLiveVersion)
            assertEquals(0, db.itemVersionRecordDao().find(scope.accountId, scope.vaultId, "pw")!!.highestDeletedVersion)

            // And the new atomic path updates high-water and live together.
            prefs.noteItemAcceptedVersion("pw2", 11, formatV2 = true)
            assertEquals(11, prefs.itemVersionHighWater("pw2"))
            assertEquals(11, prefs.itemLiveVersion("pw2"))
            assertEquals(0, prefs.itemDeletedVersion("pw2"))
        } finally {
            db.close()
        }
    }

    @Test
    fun freshInstallationWithoutLegacyCacheAwaitsInitialSync() = runBlocking {
        val prefs = VaultPrefs(context)
        prefs.email = email
        val cache = VaultCache(context)
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val coordinator = LegacyVaultMigrationCoordinator(repo, cache, prefs)
            val scope = scope()

            // P1-29: no legacy cache means no authoritative state yet.
            assertEquals(MigrationCheck.AwaitingInitialSync, coordinator.ensureMigrated(vaultKey))
            assertEquals(AuthorityStateResult.NotStarted, repo.authorityState(scope))
            assertFalse(repo.migrationVerified(scope))
            assertTrue(db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isEmpty())

            // After the first successful sync stores a genuinely empty cache, migration may verify it.
            VaultCache(context).save(emptyList(), vaultKey)
            assertEquals(MigrationCheck.SnapshotVerified(0), coordinator.ensureMigrated(vaultKey))
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.SNAPSHOT_VERIFIED),
                repo.authorityState(scope),
            )
            assertEquals(MigrationCheck.AlreadyVerified, coordinator.ensureMigrated(vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun corruptLegacyMetadataBlocksMigrationVerification() = runBlocking {
        val items = legacyItems()
        VaultCache(context).save(items, vaultKey)
        val prefs = VaultPrefs(context)
        prefs.email = email
        // Corrupt one metadata record directly in legacy preferences (D-34).
        context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE)
            .edit()
            .putString("item_versions", "{not-valid-json")
            .commit()
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val coordinator = LegacyVaultMigrationCoordinator(repo, VaultCache(context), prefs)
            val check = coordinator.ensureMigrated(vaultKey)
            assertTrue("Expected Failed, got $check", check is MigrationCheck.Failed)
            assertTrue((check as MigrationCheck.Failed).detail.contains("metadata", ignoreCase = true))
            assertEquals(AuthorityStateResult.NotStarted, repo.authorityState(scope()))
            assertFalse(repo.migrationVerified(scope()))
            assertTrue(db.vaultItemDao().forScope(scope().accountId, scope().vaultId).isEmpty())
            // The legacy store is left untouched for recovery.
            assertEquals(items, VaultCache(context).load(vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun concurrentLegacyUpdateDuringMigrationRetriesWithLatestConsistentSnapshot() = runBlocking {
        val items = listOf(item("item-1", 1, "First"))
        VaultCache(context).save(items, vaultKey)
        val prefs = VaultPrefs(context)
        prefs.email = email
        prefs.noteItemVersion("item-1", 1)
        val updatedItems = listOf(item("item-1", 2, "First v2"))
        val injected = AtomicBoolean(false)
        val db = openDb()
        try {
            val repo = VaultRepository(
                db,
                clock = { 1_000L },
                faults = object : ConsistencyFaults {
                    override fun afterWriteBeforeCommit(kind: String) {
                        if (kind == "legacy_migration_item" && injected.compareAndSet(false, true)) {
                            // Simulate a concurrent legacy write during the Room transaction (D-35).
                            VaultCache(context).save(updatedItems, vaultKey)
                            prefs.noteItemVersion("item-1", 2)
                        }
                    }
                },
            )
            val coordinator = LegacyVaultMigrationCoordinator(repo, VaultCache(context), prefs)
            val check = coordinator.ensureMigrated(vaultKey)
            // The first attempt aborted before commit because the source revision
            // changed; the retry captured a consistent latest snapshot and verified it.
            assertEquals(MigrationCheck.SnapshotVerified(1), check)
            assertEquals(updatedItems, VaultCache(context).loadReadOnly(vaultKey))
            val latestMetadata = prefs.legacyMetadataRead().toMetadataOrNull()
            assertNotNull(latestMetadata)
            val latestSnapshot = LegacyVaultSnapshot(updatedItems, latestMetadata!!)
            assertEquals(
                LegacySnapshotDigest.compute(latestSnapshot),
                repo.metadata(scope(), LegacyMigrationMetadata.MIGRATION_SNAPSHOT_DIGEST),
            )
            // No stale first-snapshot commit, no mixed state: Room holds the latest
            // consistent capture, and is still only snapshot-verified (not authoritative).
            assertEquals(updatedItems, repo.eligibleVaultItems(scope(), vaultKey))
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.SNAPSHOT_VERIFIED),
                repo.authorityState(scope()),
            )
            assertNull(repo.metadata(scope(), LegacyMigrationMetadata.MIGRATION_PENDING_DIGEST))

            val cutover = withCutoverTicket { ticket -> repo.cutoverLegacySnapshot(scope(), vaultKey, latestSnapshot, ticket) }
            assertEquals(VaultRepository.CutoverResult.Completed(1, 0), cutover)
            assertEquals(updatedItems, repo.eligibleVaultItems(scope(), vaultKey))
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                repo.authorityState(scope()),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun cleanupRequiresRoomAuthorityAndDurableConfirmedRemoval() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        VaultCache(context).save(items, vaultKey)
        val cache = VaultCache(context)
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            // Before any migration, cleanup is refused and never invoked.
            var called = false
            assertEquals(
                VaultRepository.LegacyCleanupResult.NotAuthoritative(StorageAuthorityState.NOT_STARTED),
                repo.retireLegacyCache(scope, { true }, { called = true; true }),
            )
            assertFalse(called)
            assertTrue(cache.hasStoredCache())

            // After snapshot verification only, retirement is still refused (D-32).
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(items)),
            )
            called = false
            assertEquals(
                VaultRepository.LegacyCleanupResult.NotAuthoritative(StorageAuthorityState.SNAPSHOT_VERIFIED),
                repo.retireLegacyCache(scope, { true }, { called = true; true }),
            )
            assertFalse(called)

            assertEquals(
                VaultRepository.CutoverResult.Completed(2, 0),
                withCutoverTicket { ticket -> repo.cutoverLegacySnapshot(scope, vaultKey, snapshot(items), ticket) },
            )

            // P2-20: cleanup persistence failure leaves ROOM_AUTHORITATIVE and pending.
            val failedCommit = repo.retireLegacyCache(
                scope,
                isLegacyPresent = { cache.hasStoredCache() },
                clearLegacy = { false },
            )
            assertTrue(failedCommit is VaultRepository.LegacyCleanupResult.CleanupFailed)
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                repo.authorityState(scope),
            )
            assertTrue(cache.hasStoredCache())
            assertEquals(items, repo.eligibleVaultItems(scope, vaultKey))

            // Claimed success without actual removal is not accepted either.
            val unconfirmed = repo.retireLegacyCache(
                scope,
                isLegacyPresent = { cache.hasStoredCache() },
                clearLegacy = { true },
            )
            assertTrue(unconfirmed is VaultRepository.LegacyCleanupResult.CleanupFailed)
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                repo.authorityState(scope),
            )

            // Retry with durable clear + verification succeeds and records LEGACY_RETIRED.
            assertEquals(
                VaultRepository.LegacyCleanupResult.Cleared,
                repo.retireLegacyCache(
                    scope,
                    isLegacyPresent = { cache.hasStoredCache() },
                    clearLegacy = { cache.clearDurably() },
                ),
            )
            assertFalse(cache.hasStoredCache())
            assertTrue(cache.loadReadOnly(vaultKey).isEmpty())
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.LEGACY_RETIRED),
                repo.authorityState(scope),
            )
            assertTrue(repo.migrationVerified(scope))
            assertEquals(items, repo.eligibleVaultItems(scope, vaultKey))
            // Idempotent second retirement.
            assertEquals(
                VaultRepository.LegacyCleanupResult.Cleared,
                repo.retireLegacyCache(scope, { cache.hasStoredCache() }, { cache.clearDurably() }),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun readOnlyMigrationReaderLeavesLegacyV1CacheByteIdentical() = runBlocking {
        val items = legacyItems()
        writeLegacyV1Cache(items)
        val cachePrefs = context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE)
        val before = cachePrefs.getString("items", null)
        assertNotNull(before)
        val cache = VaultCache(context)

        // P2-21: the migration reader does not rewrite a v1 cache entry.
        assertEquals(items, cache.loadReadOnly(vaultKey))
        assertEquals(before, cachePrefs.getString("items", null))

        val prefs = VaultPrefs(context)
        prefs.email = email
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val coordinator = LegacyVaultMigrationCoordinator(repo, cache, prefs)
            assertEquals(MigrationCheck.SnapshotVerified(2), coordinator.ensureMigrated(vaultKey))
            // Even a full migration pass must not rewrite the legacy source.
            assertEquals(before, cachePrefs.getString("items", null))
            assertEquals(items, repo.eligibleVaultItems(scope(), vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun changingAccountEmailStartsANewScopeWithoutMixingVaults() = runBlocking {
        val items = legacyItems()
        VaultCache(context).save(items, vaultKey)
        val prefs = VaultPrefs(context)
        prefs.email = "first@example.test"
        val firstScope = scopeFor("first@example.test")
        val secondScope = scopeFor("second@example.test")
        assertNotEquals(firstScope, secondScope)
        assertNotEquals(firstScope.vaultId, secondScope.vaultId)

        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            val coordinator = LegacyVaultMigrationCoordinator(repo, VaultCache(context), prefs)
            assertEquals(MigrationCheck.SnapshotVerified(2), coordinator.ensureMigrated(vaultKey))
            assertEquals(
                VaultRepository.CutoverResult.Completed(2, 0),
                withCutoverTicket { ticket -> repo.cutoverLegacySnapshot(firstScope, vaultKey, snapshot(items), ticket) },
            )
            assertEquals(items, repo.eligibleVaultItems(firstScope, vaultKey))

            // Account email changes; the same vault key now maps to a separate scope.
            prefs.email = "second@example.test"
            val secondItems = listOf(item("other-1", 1, "Other account item"))
            VaultCache(context).save(secondItems, vaultKey)
            assertEquals(MigrationCheck.SnapshotVerified(1), coordinator.ensureMigrated(vaultKey))
            assertEquals(
                VaultRepository.CutoverResult.Completed(1, 0),
                withCutoverTicket { ticket -> repo.cutoverLegacySnapshot(secondScope, vaultKey, snapshot(secondItems), ticket) },
            )
            assertEquals(secondItems, repo.eligibleVaultItems(secondScope, vaultKey))
            // The first account's scope and records are untouched.
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.ROOM_AUTHORITATIVE),
                repo.authorityState(firstScope),
            )
            assertEquals(items, repo.eligibleVaultItems(firstScope, vaultKey))
        } finally {
            db.close()
        }
    }

    @Test
    fun secondMigrationWithSameSnapshotIsAlreadyVerifiedAndAlteredSnapshotNeverOverwrites() = runBlocking {
        val items = legacyItems()
        val scope = scope()
        val db = openDb()
        try {
            val repo = VaultRepository(db, clock = { 1_000L })
            assertEquals(
                VaultRepository.MigrationResult.Completed(2),
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(items)),
            )
            assertEquals(
                VaultRepository.MigrationResult.AlreadyVerified,
                repo.migrateLegacySnapshot(scope, vaultKey, snapshot(items)),
            )
            val altered = listOf(item("item-1", 99, "Overwritten"))
            val pending = repo.migrateLegacySnapshot(scope, vaultKey, snapshot(altered))
            assertTrue(pending is VaultRepository.MigrationResult.CutoverPending)
            // Neither attempt may overwrite the verified snapshot.
            assertEquals(items, repo.eligibleVaultItems(scope, vaultKey))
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
        val metadata = prefs.legacyMetadataRead().toMetadataOrNull()
        assertNotNull(metadata)
        assertEquals(12, metadata!!.vaultEpoch)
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
                (LegacyMetadataCodec.decodeStringSet(
                    repo.metadata(scope, LegacyMigrationMetadata.KNOWN_ITEM_IDS),
                ) as MetadataReadResult.Valid).value,
            )
            assertEquals(
                metadata.itemVersions,
                (LegacyMetadataCodec.decodeIntMap(
                    repo.metadata(scope, LegacyMigrationMetadata.ITEM_VERSIONS),
                ) as MetadataReadResult.Valid).value,
            )
            assertEquals(
                metadata.itemLiveVersions,
                (LegacyMetadataCodec.decodeIntMap(
                    repo.metadata(scope, LegacyMigrationMetadata.ITEM_LIVE_VERSIONS),
                ) as MetadataReadResult.Valid).value,
            )
            assertEquals(
                metadata.itemFormatsV2,
                (LegacyMetadataCodec.decodeBooleanMap(
                    repo.metadata(scope, LegacyMigrationMetadata.ITEM_FORMATS_V2),
                ) as MetadataReadResult.Valid).value,
            )
            assertEquals("12", repo.metadata(scope, LegacyMigrationMetadata.VAULT_EPOCH))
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
            assertEquals(AuthorityStateResult.NotStarted, repo.authorityState(scope))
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
            assertEquals(AuthorityStateResult.NotStarted, repo.authorityState(scope))
        } finally {
            db.close()
        }
    }

    @Test
    fun coordinatorSkipsWithoutAccountIdentity() = runBlocking {
        val prefs = VaultPrefs(context)
        val cache = VaultCache(context)
        val db = openDb()
        try {
            val repo = VaultRepository(db)
            val coordinator = LegacyVaultMigrationCoordinator(repo, cache, prefs)
            assertEquals(MigrationCheck.Skipped, coordinator.ensureMigrated(vaultKey))
            assertEquals(AuthorityStateResult.NotStarted, repo.authorityState(scope()))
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
            assertEquals(MigrationCheck.SnapshotVerified(2), coordinator.ensureMigrated(vaultKey))
            assertEquals(items, repo.eligibleVaultItems(scope(), vaultKey))
            assertEquals(
                AuthorityStateResult.Known(StorageAuthorityState.SNAPSHOT_VERIFIED),
                repo.authorityState(scope()),
            )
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
            assertEquals(AuthorityStateResult.NotStarted, repo.authorityState(scope()))
            assertTrue(db.vaultItemDao().forScope(scope().accountId, scope().vaultId).isEmpty())
            // The corrupt legacy store is left untouched for the existing error path.
            assertEquals(
                "definitely-not-a-valid-encrypted-cache",
                cachePrefs.getString("items", null),
            )
        } finally {
            db.close()
        }
    }
}
