package au.com.webauth.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface VaultItemDao {
    @Query("SELECT * FROM vault_items WHERE account_id = :accountId AND vault_id = :vaultId ORDER BY item_id")
    suspend fun forScope(accountId: String, vaultId: String): List<VaultItemEntity>

    @Query("SELECT * FROM vault_items WHERE account_id = :accountId AND vault_id = :vaultId AND item_id = :itemId")
    suspend fun find(accountId: String, vaultId: String, itemId: String): VaultItemEntity?

    @Upsert
    suspend fun upsert(item: VaultItemEntity)

    @Query("DELETE FROM vault_items WHERE account_id = :accountId AND vault_id = :vaultId AND item_id = :itemId")
    suspend fun delete(accountId: String, vaultId: String, itemId: String): Int

    @Query("DELETE FROM vault_items WHERE account_id = :accountId AND vault_id = :vaultId AND item_id = :itemId AND version <= :maxVersion")
    suspend fun deleteIfVersionAtMost(accountId: String, vaultId: String, itemId: String, maxVersion: Int): Int

    @Query("DELETE FROM vault_items WHERE account_id = :accountId AND vault_id = :vaultId")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM vault_items WHERE account_id = :accountId")
    suspend fun clearAccount(accountId: String)
}

@Dao
interface DeletionOperationDao {
    @Query("SELECT * FROM deletion_operations WHERE operation_id = :operationId")
    suspend fun find(operationId: String): DeletionOperationEntity?

    @Query("SELECT * FROM deletion_operations WHERE account_id = :accountId AND vault_id = :vaultId ORDER BY created_at")
    suspend fun forScope(accountId: String, vaultId: String): List<DeletionOperationEntity>

    @Upsert
    suspend fun upsert(operation: DeletionOperationEntity)

    @Query("DELETE FROM deletion_operations WHERE operation_id = :operationId")
    suspend fun delete(operationId: String)

    @Query("DELETE FROM deletion_operations WHERE account_id = :accountId AND vault_id = :vaultId")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM deletion_operations WHERE account_id = :accountId")
    suspend fun clearAccount(accountId: String)
}

@Dao
interface SigningOperationDao {
    @Query("SELECT * FROM signing_operations WHERE operation_id = :operationId")
    suspend fun find(operationId: String): SigningOperationEntity?

    @Query("SELECT * FROM signing_operations WHERE account_id = :accountId AND vault_id = :vaultId ORDER BY created_at")
    suspend fun forScope(accountId: String, vaultId: String): List<SigningOperationEntity>

    /** Q-7/D-52: move pre-account-scope development signing records onto signing:v1. */
    @Query("UPDATE signing_operations SET vault_id = :targetVaultId WHERE account_id = :accountId AND vault_id != :targetVaultId")
    suspend fun migrateScopesToAccount(accountId: String, targetVaultId: String): Int

    @Upsert
    suspend fun upsert(operation: SigningOperationEntity)

    @Query("DELETE FROM signing_operations WHERE account_id = :accountId AND vault_id = :vaultId")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM signing_operations WHERE account_id = :accountId")
    suspend fun clearAccount(accountId: String)
}

@Dao
interface DocumentPublicationDao {
    @Query("SELECT * FROM document_publications WHERE account_id = :accountId AND vault_id = :vaultId AND document_id = :documentId")
    suspend fun find(accountId: String, vaultId: String, documentId: String): DocumentPublicationEntity?

    @Query("SELECT * FROM document_publications WHERE account_id = :accountId AND vault_id = :vaultId ORDER BY document_id")
    suspend fun forScope(accountId: String, vaultId: String): List<DocumentPublicationEntity>

    @Query("SELECT * FROM document_publications WHERE account_id = :accountId ORDER BY vault_id, document_id")
    suspend fun forAccount(accountId: String): List<DocumentPublicationEntity>

    @Query("SELECT local_path FROM document_publications")
    suspend fun allLocalPaths(): List<String>

    @Upsert
    suspend fun upsert(publication: DocumentPublicationEntity)

    @Query("DELETE FROM document_publications WHERE account_id = :accountId AND vault_id = :vaultId")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM document_publications WHERE account_id = :accountId")
    suspend fun clearAccount(accountId: String)
}

@Dao
interface SyncMetadataDao {
    @Query("SELECT * FROM sync_metadata WHERE account_id = :accountId AND vault_id = :vaultId AND metadata_key = :key")
    suspend fun find(accountId: String, vaultId: String, key: String): SyncMetadataEntity?

    @Upsert
    suspend fun upsert(entry: SyncMetadataEntity)

    @Query("DELETE FROM sync_metadata WHERE account_id = :accountId AND vault_id = :vaultId AND metadata_key = :key")
    suspend fun delete(accountId: String, vaultId: String, key: String)

    @Query("DELETE FROM sync_metadata WHERE account_id = :accountId AND vault_id = :vaultId")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM sync_metadata WHERE account_id = :accountId")
    suspend fun clearAccount(accountId: String)
}


@Dao
interface DeliveryAttemptDao {
    @Query("SELECT * FROM delivery_attempts WHERE operation_id = :operationId ORDER BY attempt_number")
    suspend fun forOperation(operationId: String): List<DeliveryAttemptEntity>

    @Query("SELECT * FROM delivery_attempts WHERE operation_id = :operationId AND delivery_id = :deliveryId")
    suspend fun find(operationId: String, deliveryId: String): DeliveryAttemptEntity?

    @Query("SELECT COALESCE(MAX(attempt_number), 0) FROM delivery_attempts WHERE operation_id = :operationId")
    suspend fun maxAttemptNumber(operationId: String): Int

    @Upsert
    suspend fun upsert(attempt: DeliveryAttemptEntity)

    @Query("DELETE FROM delivery_attempts WHERE operation_id IN (SELECT operation_id FROM signing_operations WHERE account_id = :accountId AND vault_id = :vaultId)")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM delivery_attempts WHERE operation_id IN (SELECT operation_id FROM signing_operations WHERE account_id = :accountId)")
    suspend fun clearAccount(accountId: String)
}

@Dao
interface ItemVersionRecordDao {
    @Query("SELECT * FROM item_version_records WHERE account_id = :accountId AND vault_id = :vaultId AND item_id = :itemId")
    suspend fun find(accountId: String, vaultId: String, itemId: String): ItemVersionRecordEntity?

    @Query("SELECT * FROM item_version_records WHERE account_id = :accountId AND vault_id = :vaultId ORDER BY item_id")
    suspend fun forScope(accountId: String, vaultId: String): List<ItemVersionRecordEntity>

    @Upsert
    suspend fun upsert(record: ItemVersionRecordEntity)

    @Query("DELETE FROM item_version_records WHERE account_id = :accountId AND vault_id = :vaultId")
    suspend fun clearScope(accountId: String, vaultId: String)

    @Query("DELETE FROM item_version_records WHERE account_id = :accountId")
    suspend fun clearAccount(accountId: String)
}
