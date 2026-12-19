package au.com.webauth

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.DeliveryAttemptEntity
import au.com.webauth.data.ItemVersionRecordEntity
import au.com.webauth.data.VaultItemEntity
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.WebAuthDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * D-31 / P2-18: opening a version-1 database with the explicit 1 -> 2 migration
 * must preserve every existing operation record and create the new tables.
 */
@RunWith(AndroidJUnit4::class)
class DatabaseMigrationInstrumentedTest {
    private lateinit var context: Context
    private lateinit var dbName: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "webauth-db-migration-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun createVersion1Database(vararg extraSql: String) {
        val file = context.getDatabasePath(dbName)
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `vault_items` (`account_id` TEXT NOT NULL, `vault_id` TEXT NOT NULL, `item_id` TEXT NOT NULL, `type` TEXT NOT NULL, `ciphertext` TEXT NOT NULL, `nonce` TEXT NOT NULL, `format` INTEGER NOT NULL, `version` INTEGER NOT NULL, `folder` TEXT NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`account_id`, `vault_id`, `item_id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `deletion_operations` (`operation_id` TEXT NOT NULL, `account_id` TEXT NOT NULL, `vault_id` TEXT NOT NULL, `item_id` TEXT NOT NULL, `item_type` TEXT NOT NULL, `base_version` INTEGER NOT NULL, `payload_hash` TEXT NOT NULL, `state` TEXT NOT NULL, `server_version` INTEGER, `reason_code` TEXT, `reason_message` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`operation_id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `signing_operations` (`operation_id` TEXT NOT NULL, `account_id` TEXT NOT NULL, `vault_id` TEXT NOT NULL, `payload_hash` TEXT NOT NULL, `document_digest` TEXT NOT NULL, `photo_digest` TEXT NOT NULL, `encrypted_metadata` TEXT NOT NULL, `staged_document_path` TEXT, `staged_selfie_path` TEXT, `signing_state` TEXT NOT NULL, `delivery_state` TEXT NOT NULL, `delivery_id` TEXT, `provider_message_id` TEXT, `document_id` TEXT, `result_hash` TEXT, `verify_url` TEXT, `reason_code` TEXT, `reason_message` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`operation_id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `document_publications` (`account_id` TEXT NOT NULL, `vault_id` TEXT NOT NULL, `document_id` TEXT NOT NULL, `revision` INTEGER NOT NULL, `content_digest` TEXT NOT NULL, `local_path` TEXT NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`account_id`, `vault_id`, `document_id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sync_metadata` (`account_id` TEXT NOT NULL, `vault_id` TEXT NOT NULL, `metadata_key` TEXT NOT NULL, `value` TEXT NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`account_id`, `vault_id`, `metadata_key`))",
            )
            db.execSQL(
                "INSERT INTO `vault_items` VALUES ('acct','vault','item-v1','login','cipher','nonce',2,4,'Firm',1000)",
            )
            db.execSQL(
                "INSERT INTO `deletion_operations` VALUES ('op-v1','acct','vault','item-v1','login',3,'payload-v1','SUBMITTED',NULL,NULL,NULL,1000,1000)",
            )
            db.execSQL(
                "INSERT INTO `signing_operations` VALUES ('sign-v1','acct','vault','payload-sign','doc-digest','photo-digest','meta',NULL,NULL,'PROCESSING','QUEUED','delivery-1',NULL,NULL,NULL,NULL,NULL,NULL,1000,1000)",
            )
            db.execSQL(
                "INSERT INTO `document_publications` VALUES ('acct','vault','doc-v1',7,'digest-v1','/tmp/doc-v1.pdf',1000)",
            )
            db.execSQL(
                "INSERT INTO `sync_metadata` VALUES ('acct','vault','meta-v1','kept',1000)",
            )
            extraSql.forEach { db.execSQL(it) }
            db.version = 1
        } finally {
            db.close()
        }
    }

    @Test
    fun migrationFromVersion1PreservesExistingRecordsAndCreatesNewTables() = runBlocking {
        createVersion1Database()
        val opened = Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        try {
            val item = opened.vaultItemDao().find("acct", "vault", "item-v1")
            assertNotNull(item)
            assertEquals(4, item!!.version)
            assertEquals("cipher", item.ciphertext)
            assertNotNull(opened.deletionOperationDao().find("op-v1"))
            val migratedSigning = opened.signingOperationDao().find("sign-v1")
            assertNotNull(migratedSigning)
            // D-45 v3 columns are additive and nullable for existing rows.
            assertEquals(null, migratedSigning!!.userDecision)
            assertEquals(null, migratedSigning.replacementOperation)
            assertEquals(null, migratedSigning.decisionTimestamp)
            assertNotNull(opened.documentPublicationDao().find("acct", "vault", "doc-v1"))
            assertEquals("kept", opened.syncMetadataDao().find("acct", "vault", "meta-v1")?.value)

            // New v2 tables are usable after migration.
            opened.deliveryAttemptDao().upsert(
                DeliveryAttemptEntity(
                    operationId = "sign-v1",
                    deliveryId = "delivery-1",
                    attemptNumber = 1,
                    state = "QUEUED",
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                ),
            )
            assertEquals(1, opened.deliveryAttemptDao().forOperation("sign-v1").size)
            opened.itemVersionRecordDao().upsert(
                ItemVersionRecordEntity(
                    accountId = "acct",
                    vaultId = "vault",
                    itemId = "item-v1",
                    highestLiveVersion = 4,
                    highestDeletedVersion = 0,
                    lastConfirmedEpoch = 0,
                    updatedAt = 1_000L,
                ),
            )
            assertEquals(1, opened.itemVersionRecordDao().forScope("acct", "vault").size)
        } finally {
            opened.close()
        }

        val check = SQLiteDatabase.openDatabase(
            context.getDatabasePath(dbName).path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        )
        try {
            assertEquals(3, check.version)
            check.rawQuery("SELECT COUNT(*) FROM `delivery_attempts`", null).use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            check.rawQuery("SELECT COUNT(*) FROM `item_version_records`", null).use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
        } finally {
            check.close()
        }
    }

    private fun openMigrated(): WebAuthDatabase =
        Room.databaseBuilder(context, WebAuthDatabase::class.java, dbName)
            .addMigrations(WebAuthDatabase.MIGRATION_1_2, WebAuthDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

    private fun serverItem(itemId: String, version: Int) = VaultItemEntity(
        accountId = "acct",
        vaultId = "vault",
        itemId = itemId,
        type = "login",
        ciphertext = "c-$version",
        nonce = "n-$version",
        format = 2,
        version = version,
        folder = "Firm",
        updatedAt = 2_000L,
    )

    /**
     * P1-35 / D-39: the reviewer's check. A deletion confirmed at v5 in v1 must
     * become a persistent version record, and must survive the journal entry
     * being reconciled and removed.
     */
    @Test
    fun confirmedV1DeletionSurvivesUpgradeAndReconciliation() = runBlocking {
        createVersion1Database(
            "UPDATE `deletion_operations` SET state = 'CONFIRMED', server_version = 5 WHERE operation_id = 'op-v1'",
            "INSERT INTO `deletion_operations` VALUES ('op-gone','acct','vault','gone','login',7,'p','RECONCILED',9,NULL,NULL,1000,1000)",
            "INSERT INTO `deletion_operations` VALUES ('op-open','acct','vault','open','login',2,'p','CONFLICT',3,NULL,NULL,1000,1000)",
        )
        val opened = openMigrated()
        try {
            val dao = opened.itemVersionRecordDao()
            assertEquals(5, dao.find("acct", "vault", "item-v1")!!.highestDeletedVersion)
            assertEquals(4, dao.find("acct", "vault", "item-v1")!!.highestLiveVersion)
            assertEquals(9, dao.find("acct", "vault", "gone")!!.highestDeletedVersion)
            // Unresolved conflicts are not turned into deletions.
            assertEquals(null, dao.find("acct", "vault", "open"))
            assertNotNull(opened.deletionOperationDao().find("op-open"))

            // Journal entries reconciled and removed: history must remain.
            opened.deletionOperationDao().delete("op-gone")
            val repo = VaultRepository(opened, clock = { 3_000L })
            assertEquals(VaultRepository.ItemUpsertResult.REJECTED_DELETED, repo.upsertItem(serverItem("gone", 9)))
            assertEquals(VaultRepository.ItemUpsertResult.APPLIED, repo.upsertItem(serverItem("gone", 10)))
        } finally {
            opened.close()
        }
    }

    /** P2-24: the v1 delivery recorded on the signing operation becomes attempt 1. */
    @Test
    fun existingDeliveryIsPreservedAsAttemptHistory() = runBlocking {
        createVersion1Database()
        val opened = openMigrated()
        try {
            val attempts = opened.deliveryAttemptDao().forOperation("sign-v1")
            assertEquals(1, attempts.size)
            assertEquals("delivery-1", attempts[0].deliveryId)
            assertEquals(1, attempts[0].attemptNumber)
            assertEquals("QUEUED", attempts[0].state)
        } finally {
            opened.close()
        }
    }
}
