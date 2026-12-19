package au.com.webauth.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Encrypted vault item record. Sensitive payload fields are stored only as
 * ciphertext/nonce; titles/usernames/passwords never appear as plaintext columns.
 */
@Entity(tableName = "vault_items", primaryKeys = ["account_id", "vault_id", "item_id"])
data class VaultItemEntity(
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "vault_id") val vaultId: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "ciphertext") val ciphertext: String,
    @ColumnInfo(name = "nonce") val nonce: String,
    @ColumnInfo(name = "format") val format: Int,
    @ColumnInfo(name = "version") val version: Int,
    @ColumnInfo(name = "folder") val folder: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(tableName = "deletion_operations")
data class DeletionOperationEntity(
    @PrimaryKey @ColumnInfo(name = "operation_id") val operationId: String,
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "vault_id") val vaultId: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "item_type") val itemType: String,
    @ColumnInfo(name = "base_version") val baseVersion: Int,
    @ColumnInfo(name = "payload_hash") val payloadHash: String,
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "server_version") val serverVersion: Int? = null,
    @ColumnInfo(name = "reason_code") val reasonCode: String? = null,
    @ColumnInfo(name = "reason_message") val reasonMessage: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** D-22 decision #3: durable listing sequence observed when the intent was recorded. */
    @ColumnInfo(name = "listing_sequence", defaultValue = "0") val listingSequence: Long = 0L,
)

@Entity(tableName = "signing_operations")
data class SigningOperationEntity(
    @PrimaryKey @ColumnInfo(name = "operation_id") val operationId: String,
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "vault_id") val vaultId: String,
    @ColumnInfo(name = "payload_hash") val payloadHash: String,
    @ColumnInfo(name = "document_digest") val documentDigest: String,
    @ColumnInfo(name = "photo_digest") val photoDigest: String,
    @ColumnInfo(name = "encrypted_metadata") val encryptedMetadata: String,
    @ColumnInfo(name = "staged_document_path") val stagedDocumentPath: String? = null,
    @ColumnInfo(name = "staged_selfie_path") val stagedSelfiePath: String? = null,
    @ColumnInfo(name = "signing_state") val signingState: String,
    @ColumnInfo(name = "delivery_state") val deliveryState: String,
    @ColumnInfo(name = "delivery_id") val deliveryId: String? = null,
    @ColumnInfo(name = "provider_message_id") val providerMessageId: String? = null,
    @ColumnInfo(name = "document_id") val documentId: String? = null,
    @ColumnInfo(name = "result_hash") val resultHash: String? = null,
    @ColumnInfo(name = "verify_url") val verifyUrl: String? = null,
    @ColumnInfo(name = "reason_code") val reasonCode: String? = null,
    @ColumnInfo(name = "reason_message") val reasonMessage: String? = null,
    /** D-45: explicit user decision; never rewrites the signing outcome. */
    @ColumnInfo(name = "user_decision") val userDecision: String? = null,
    @ColumnInfo(name = "replacement_operation") val replacementOperation: String? = null,
    @ColumnInfo(name = "decision_timestamp") val decisionTimestamp: Long? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "document_publications",
    primaryKeys = ["account_id", "vault_id", "document_id"],
)
data class DocumentPublicationEntity(
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "vault_id") val vaultId: String,
    @ColumnInfo(name = "document_id") val documentId: String,
    @ColumnInfo(name = "revision") val revision: Int,
    @ColumnInfo(name = "content_digest") val contentDigest: String,
    @ColumnInfo(name = "local_path") val localPath: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "sync_metadata",
    primaryKeys = ["account_id", "vault_id", "metadata_key"],
)
data class SyncMetadataEntity(
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "vault_id") val vaultId: String,
    @ColumnInfo(name = "metadata_key") val metadataKey: String,
    @ColumnInfo(name = "value") val value: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)


/** Immutable history of delivery attempts for a signing operation. */
@Entity(
    tableName = "delivery_attempts",
    primaryKeys = ["operation_id", "delivery_id"],
)
data class DeliveryAttemptEntity(
    @ColumnInfo(name = "operation_id") val operationId: String,
    @ColumnInfo(name = "delivery_id") val deliveryId: String,
    @ColumnInfo(name = "attempt_number") val attemptNumber: Int,
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "provider_message_id") val providerMessageId: String? = null,
    @ColumnInfo(name = "reason_code") val reasonCode: String? = null,
    @ColumnInfo(name = "reason_message") val reasonMessage: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

/**
 * Persistent per-item version history, independent of the deletion journal.
 * A completed deletion removes the journal row but this record remains, so a
 * delayed sync response at or below the deleted version cannot resurrect the
 * item (D-28).
 */
@Entity(
    tableName = "item_version_records",
    primaryKeys = ["account_id", "vault_id", "item_id"],
)
data class ItemVersionRecordEntity(
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "vault_id") val vaultId: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    @ColumnInfo(name = "highest_live_version") val highestLiveVersion: Int,
    @ColumnInfo(name = "highest_deleted_version") val highestDeletedVersion: Int,
    @ColumnInfo(name = "last_confirmed_epoch") val lastConfirmedEpoch: Int,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
