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
    version = 2,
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
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}
