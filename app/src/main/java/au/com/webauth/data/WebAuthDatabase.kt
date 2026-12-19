package au.com.webauth.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        VaultItemEntity::class,
        DeletionOperationEntity::class,
        SigningOperationEntity::class,
        DocumentPublicationEntity::class,
        SyncMetadataEntity::class,
        DeliveryAttemptEntity::class,
        ItemVersionRecordEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class WebAuthDatabase : RoomDatabase() {
    abstract fun vaultItemDao(): VaultItemDao
    abstract fun deletionOperationDao(): DeletionOperationDao
    abstract fun signingOperationDao(): SigningOperationDao
    abstract fun documentPublicationDao(): DocumentPublicationDao
    abstract fun syncMetadataDao(): SyncMetadataDao
    abstract fun deliveryAttemptDao(): DeliveryAttemptDao
    abstract fun itemVersionRecordDao(): ItemVersionRecordDao

    companion object {
        const val DATABASE_NAME = "webauth_consistency.db"

        /**
         * Explicit v1 -> v2 migration: adds delivery_attempts (incremented
         * history) and item_version_records (persistent deletion-version
         * metadata). Existing rows are preserved; no destructive fallback.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `delivery_attempts` (
                        `operation_id` TEXT NOT NULL,
                        `delivery_id` TEXT NOT NULL,
                        `attempt_number` INTEGER NOT NULL,
                        `state` TEXT NOT NULL,
                        `provider_message_id` TEXT,
                        `reason_code` TEXT,
                        `reason_message` TEXT,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`operation_id`, `delivery_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `item_version_records` (
                        `account_id` TEXT NOT NULL,
                        `vault_id` TEXT NOT NULL,
                        `item_id` TEXT NOT NULL,
                        `highest_live_version` INTEGER NOT NULL,
                        `highest_deleted_version` INTEGER NOT NULL,
                        `last_confirmed_epoch` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`account_id`, `vault_id`, `item_id`)
                    )
                    """.trimIndent(),
                )
                // D-39: the new tables must be filled from what v1 already knows,
                // otherwise confirmed deletions lose their history once their
                // journal entry is reconciled and removed.
                backfillItemVersionRecords(db, System.currentTimeMillis())
                backfillDeliveryAttempts(db)
                verifyBackfill(db)
            }
        }

        /**
         * Explicit v2 -> v3 migration (D-45): additive columns recording the
         * user's SIGN_AGAIN decision separately from the original signing
         * outcome, which stays RECONCILIATION_REQUIRED until evidence resolves it.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `signing_operations` ADD COLUMN `user_decision` TEXT")
                db.execSQL("ALTER TABLE `signing_operations` ADD COLUMN `replacement_operation` TEXT")
                db.execSQL("ALTER TABLE `signing_operations` ADD COLUMN `decision_timestamp` INTEGER")
                // D-22 decision #3: durable server-listing sequence boundary (not device clock).
                db.execSQL("ALTER TABLE `deletion_operations` ADD COLUMN `listing_sequence` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Deletion states whose server_version is authoritative deletion evidence. */
        private fun confirmedDeletion(alias: String): String =
            "$alias.state IN ('CONFIRMED', 'RECONCILED') AND $alias.server_version IS NOT NULL " +
                "AND $alias.server_version > 0"

        /**
         * Builds item_version_records from v1 data. Written for SQLite 3.18
         * (minSdk 26), so it avoids UPSERT syntax: create empty rows first,
         * then raise each column to the maximum observed value. Existing rows
         * (e.g. a development build that already had the table) are merged,
         * never lowered. CONFLICT and other unresolved operations are untouched.
         */
        internal fun backfillItemVersionRecords(db: SupportSQLiteDatabase, now: Long) {
            db.execSQL(
                """
                INSERT OR IGNORE INTO `item_version_records`
                    (account_id, vault_id, item_id, highest_live_version,
                     highest_deleted_version, last_confirmed_epoch, updated_at)
                SELECT account_id, vault_id, item_id, 0, 0, 0, ? FROM `vault_items`
                """.trimIndent(),
                arrayOf<Any>(now),
            )
            db.execSQL(
                """
                INSERT OR IGNORE INTO `item_version_records`
                    (account_id, vault_id, item_id, highest_live_version,
                     highest_deleted_version, last_confirmed_epoch, updated_at)
                SELECT DISTINCT d.account_id, d.vault_id, d.item_id, 0, 0, 0, ?
                FROM `deletion_operations` d WHERE ${confirmedDeletion("d")}
                """.trimIndent(),
                arrayOf<Any>(now),
            )
            db.execSQL(
                """
                UPDATE `item_version_records` SET
                    highest_live_version = MAX(
                        highest_live_version,
                        COALESCE((SELECT MAX(v.version) FROM `vault_items` v
                            WHERE v.account_id = item_version_records.account_id
                              AND v.vault_id = item_version_records.vault_id
                              AND v.item_id = item_version_records.item_id), 0),
                        COALESCE((SELECT MAX(d.base_version) FROM `deletion_operations` d
                            WHERE d.account_id = item_version_records.account_id
                              AND d.vault_id = item_version_records.vault_id
                              AND d.item_id = item_version_records.item_id
                              AND ${confirmedDeletion("d")}), 0)
                    ),
                    highest_deleted_version = MAX(
                        highest_deleted_version,
                        COALESCE((SELECT MAX(d.server_version) FROM `deletion_operations` d
                            WHERE d.account_id = item_version_records.account_id
                              AND d.vault_id = item_version_records.vault_id
                              AND d.item_id = item_version_records.item_id
                              AND ${confirmedDeletion("d")}), 0)
                    ),
                    updated_at = ?
                """.trimIndent(),
                arrayOf<Any>(now),
            )
        }

        /**
         * P2-24: v1 kept the latest delivery on the signing operation itself.
         * Copy it in as attempt 1, but only for operations that have no
         * attempt history yet, so an existing history is never duplicated.
         */
        internal fun backfillDeliveryAttempts(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                INSERT OR IGNORE INTO `delivery_attempts`
                    (operation_id, delivery_id, attempt_number, state,
                     provider_message_id, reason_code, reason_message, created_at, updated_at)
                SELECT s.operation_id, s.delivery_id, 1, s.delivery_state,
                       s.provider_message_id, NULL, NULL, s.created_at, s.updated_at
                FROM `signing_operations` s
                WHERE s.delivery_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM `delivery_attempts` a
                                  WHERE a.operation_id = s.operation_id)
                """.trimIndent(),
            )
        }

        /**
         * Refuse to finish the migration if the backfill is incomplete. Throwing
         * here rolls back the whole upgrade, leaving the v1 database untouched.
         */
        internal fun verifyBackfill(db: SupportSQLiteDatabase) {
            fun count(sql: String): Long = db.query(sql).use { c -> c.moveToFirst(); c.getLong(0) }
            val missingLive = count(
                """
                SELECT COUNT(*) FROM `vault_items` v WHERE NOT EXISTS (
                    SELECT 1 FROM `item_version_records` r
                    WHERE r.account_id = v.account_id AND r.vault_id = v.vault_id
                      AND r.item_id = v.item_id AND r.highest_live_version >= v.version)
                """.trimIndent(),
            )
            val missingDeleted = count(
                """
                SELECT COUNT(*) FROM `deletion_operations` d WHERE ${confirmedDeletion("d")}
                AND NOT EXISTS (
                    SELECT 1 FROM `item_version_records` r
                    WHERE r.account_id = d.account_id AND r.vault_id = d.vault_id
                      AND r.item_id = d.item_id AND r.highest_deleted_version >= d.server_version)
                """.trimIndent(),
            )
            check(missingLive == 0L && missingDeleted == 0L) {
                "MIGRATION_1_2 backfill incomplete: $missingLive live, $missingDeleted deleted records missing."
            }
        }

        @Volatile
        private var instance: WebAuthDatabase? = null

        fun getInstance(context: Context): WebAuthDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    WebAuthDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { instance = it }
            }
    }
}
