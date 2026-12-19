package au.com.webauth.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        VaultItemEntity::class,
        DeletionOperationEntity::class,
        SigningOperationEntity::class,
        DocumentPublicationEntity::class,
        SyncMetadataEntity::class,
        DeliveryAttemptEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class WebAuthDatabase : RoomDatabase() {
    abstract fun vaultItemDao(): VaultItemDao
    abstract fun deletionOperationDao(): DeletionOperationDao
    abstract fun signingOperationDao(): SigningOperationDao
    abstract fun documentPublicationDao(): DocumentPublicationDao
    abstract fun syncMetadataDao(): SyncMetadataDao
    abstract fun deliveryAttemptDao(): DeliveryAttemptDao

    companion object {
        const val DATABASE_NAME = "webauth_consistency.db"

        @Volatile
        private var instance: WebAuthDatabase? = null

        fun getInstance(context: Context): WebAuthDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    WebAuthDatabase::class.java,
                    DATABASE_NAME,
                ).build().also { instance = it }
            }
    }
}
