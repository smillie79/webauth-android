package au.com.webauth.data

import android.content.Context
import androidx.room.withTransaction
import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeletionStateMachine
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.DeliveryStateMachine
import au.com.webauth.consistency.DocumentRevisionPolicy
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.PublicationDecision
import au.com.webauth.consistency.SigningState
import au.com.webauth.consistency.SigningStateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Injected fault hooks used by tests to simulate process death / storage failure
 * at transaction boundaries. Production uses NONE.
 */
interface ConsistencyFaults {
    fun beforeCommit(kind: String) {}
    fun afterWriteBeforeCommit(kind: String) {}

    companion object {
        val NONE = object : ConsistencyFaults {}
    }
}

class VaultRepository(
    private val db: WebAuthDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val faults: ConsistencyFaults = ConsistencyFaults.NONE,
) {
    private val mutex = Mutex()

    companion object {
        @Volatile
        private var instance: VaultRepository? = null

        fun getInstance(context: Context): VaultRepository =
            instance ?: synchronized(this) {
                instance ?: VaultRepository(WebAuthDatabase.getInstance(context)).also { instance = it }
            }
    }

    sealed interface DeletionIntentResult {
        data object Persisted : DeletionIntentResult
        data object AlreadyExists : DeletionIntentResult
        data class PayloadMismatch(val existingPayloadHash: String) : DeletionIntentResult
        data class PersistenceFailed(val error: Throwable) : DeletionIntentResult
    }

    sealed interface SigningCreateResult {
        data object Persisted : SigningCreateResult
        data class AlreadyExists(val operation: SigningOperationEntity) : SigningCreateResult
        data class PayloadMismatch(val existingPayloadHash: String) : SigningCreateResult
        data class PersistenceFailed(val error: Throwable) : SigningCreateResult
    }

    enum class StateUpdateResult {
        UPDATED,
        UNCHANGED,
        REJECTED_REGRESSION,
        NOT_FOUND,
        PERSISTENCE_FAILED,
    }

    sealed interface PublicationResult {
        data object Published : PublicationResult
        data object Idempotent : PublicationResult
        data object Superseded : PublicationResult
        data object DigestConflict : PublicationResult
        data class PersistenceFailed(val error: Throwable) : PublicationResult
    }

    /**
     * Record a deletion intent durably BEFORE submitting to the server. If this
     * returns PersistenceFailed, callers must not submit the deletion.
     */
    suspend fun recordDeletionIntent(
        scope: OperationScope,
        operationId: String,
        itemId: String,
        itemType: String,
        baseVersion: Int,
        payloadHash: String,
    ): DeletionIntentResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                    if (existing != null) {
                        if (existing.accountId != scope.accountId ||
                            existing.vaultId != scope.vaultId ||
                            existing.itemId != itemId ||
                            existing.payloadHash != payloadHash
                        ) {
                            return@withTransaction DeletionIntentResult.PayloadMismatch(existing.payloadHash)
                        }
                        return@withTransaction DeletionIntentResult.AlreadyExists
                    }
                    val now = clock()
                    db.deletionOperationDao().upsert(
                        DeletionOperationEntity(
                            operationId = operationId,
                            accountId = scope.accountId,
                            vaultId = scope.vaultId,
                            itemId = itemId,
                            itemType = itemType,
                            baseVersion = baseVersion,
                            payloadHash = payloadHash,
                            state = DeletionState.INTENT.name,
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                    faults.afterWriteBeforeCommit("deletion_intent")
                    faults.beforeCommit("deletion_intent")
                    DeletionIntentResult.Persisted
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            DeletionIntentResult.PersistenceFailed(exc)
        }
    }

    suspend fun markDeletionState(
        operationId: String,
        target: DeletionState,
        serverVersion: Int? = null,
        reasonCode: String? = null,
        reasonMessage: String? = null,
        authoritativeCancellation: Boolean = false,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeletionState.valueOf(existing.state)
                    if (current == target) return@withTransaction StateUpdateResult.UNCHANGED
                    if (!DeletionStateMachine.canTransition(current, target, authoritativeCancellation)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = target.name,
                            serverVersion = serverVersion ?: existing.serverVersion,
                            reasonCode = reasonCode ?: existing.reasonCode,
                            reasonMessage = reasonMessage ?: existing.reasonMessage,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("deletion_state")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    /**
     * Apply a confirmed server deletion transactionally: remove the item and
     * record the confirmed tombstone version in one transaction. Safe to call
     * after a process restart because the INTENT/SUBMITTED row remains durable.
     */
    suspend fun applyDeletionConfirmation(
        operationId: String,
        serverVersion: Int,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeletionState.valueOf(existing.state)
                    val localItem = db.vaultItemDao().find(
                        existing.accountId,
                        existing.vaultId,
                        existing.itemId,
                    )
                    if (localItem != null && localItem.version > serverVersion) {
                        // A newer authoritative item exists than this delayed confirmation.
                        // Preserve it and require reconciliation rather than deleting it.
                        if (current == DeletionState.CONFIRMED) {
                            return@withTransaction StateUpdateResult.UNCHANGED
                        }
                        if (!DeletionStateMachine.canTransition(current, DeletionState.RECONCILIATION_REQUIRED)) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        db.deletionOperationDao().upsert(
                            existing.copy(
                                state = DeletionState.RECONCILIATION_REQUIRED.name,
                                serverVersion = serverVersion,
                                reasonCode = "newer_local_version",
                                reasonMessage = "Local item version ${localItem.version} is newer than confirmed deletion version $serverVersion",
                                updatedAt = clock(),
                            ),
                        )
                        faults.beforeCommit("deletion_confirm_preserve_newer")
                        return@withTransaction StateUpdateResult.UPDATED
                    }
                    if (current == DeletionState.CONFIRMED) {
                        db.vaultItemDao().deleteIfVersionAtMost(
                            existing.accountId,
                            existing.vaultId,
                            existing.itemId,
                            serverVersion,
                        )
                        return@withTransaction StateUpdateResult.UNCHANGED
                    }
                    if (!DeletionStateMachine.canTransition(current, DeletionState.CONFIRMED)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    // Version-aware: an item newer than the confirmed deletion version is never removed.
                    db.vaultItemDao().deleteIfVersionAtMost(
                        existing.accountId,
                        existing.vaultId,
                        existing.itemId,
                        serverVersion,
                    )
                    faults.afterWriteBeforeCommit("deletion_confirm")
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = DeletionState.CONFIRMED.name,
                            serverVersion = serverVersion,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("deletion_confirm")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    /**
     * Server definitively rejected the deletion. Record the reason and restore the
     * authoritative item in the same transaction so the item cannot remain hidden.
     */
    suspend fun rejectDeletionAndRestore(
        operationId: String,
        authoritativeItem: VaultItemEntity?,
        reasonCode: String,
        reasonMessage: String,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeletionState.valueOf(existing.state)
                    if (current == DeletionState.REJECTED) return@withTransaction StateUpdateResult.UNCHANGED
                    if (!DeletionStateMachine.canTransition(current, DeletionState.REJECTED)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    if (authoritativeItem != null) {
                        require(authoritativeItem.accountId == existing.accountId &&
                            authoritativeItem.vaultId == existing.vaultId &&
                            authoritativeItem.itemId == existing.itemId) {
                            "Restored item does not match deletion scope"
                        }
                        db.vaultItemDao().upsert(authoritativeItem)
                    }
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = DeletionState.REJECTED.name,
                            reasonCode = reasonCode,
                            reasonMessage = reasonMessage,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("deletion_reject_restore")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    /** Mark a resolved deletion as reconciled and remove the completed journal row. */
    suspend fun completeDeletionReconciliation(operationId: String): StateUpdateResult =
        withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val existing = db.deletionOperationDao().find(operationId)
                            ?: return@withTransaction StateUpdateResult.NOT_FOUND
                        val current = DeletionState.valueOf(existing.state)
                        if (current != DeletionState.RECONCILED) {
                            if (!DeletionStateMachine.canTransition(current, DeletionState.RECONCILED)) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            db.deletionOperationDao().upsert(
                                existing.copy(state = DeletionState.RECONCILED.name, updatedAt = clock()),
                            )
                        }
                        faults.beforeCommit("deletion_reconciled")
                        db.deletionOperationDao().delete(operationId)
                        StateUpdateResult.UPDATED
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                StateUpdateResult.PERSISTENCE_FAILED
            }
        }

    private fun deletionStateOrNull(op: DeletionOperationEntity): DeletionState? =
        runCatching { DeletionState.valueOf(op.state) }.getOrNull()

    /**
     * Load local items usable offline in one Room transaction. Only items affected
     * by unresolved deletion operations are quarantined; unknown/corrupt journal
     * states fail closed (quarantined) and are exposed via [unknownDeletionStates].
     */
    suspend fun eligibleLocalItems(scope: OperationScope): List<VaultItemEntity> =
        withContext(Dispatchers.IO) {
            db.withTransaction {
                val ops = db.deletionOperationDao().forScope(scope.accountId, scope.vaultId)
                val quarantined = ops.filter { op ->
                    val state = deletionStateOrNull(op)
                    state == null || state.requiresQuarantine
                }.map { it.itemId }.toSet()
                db.vaultItemDao()
                    .forScope(scope.accountId, scope.vaultId)
                    .filterNot { it.itemId in quarantined }
            }
        }

    suspend fun quarantinedItemIds(scope: OperationScope): Set<String> =
        withContext(Dispatchers.IO) {
            db.withTransaction {
                db.deletionOperationDao()
                    .forScope(scope.accountId, scope.vaultId)
                    .filter { op ->
                        val state = deletionStateOrNull(op)
                        state == null || state.requiresQuarantine
                    }
                    .map { it.itemId }
                    .toSet()
            }
        }

    suspend fun unresolvedDeletions(scope: OperationScope): List<DeletionOperationEntity> =
        withContext(Dispatchers.IO) {
            db.deletionOperationDao().forScope(scope.accountId, scope.vaultId).filter {
                val state = deletionStateOrNull(it)
                state == null || (state != DeletionState.RECONCILED &&
                    state != DeletionState.REJECTED &&
                    state != DeletionState.CANCELLED)
            }
        }

    /** Explicit recovery indicator for corrupt/unrecognised deletion journal states. */
    suspend fun unknownDeletionStates(scope: OperationScope): List<DeletionOperationEntity> =
        withContext(Dispatchers.IO) {
            db.deletionOperationDao()
                .forScope(scope.accountId, scope.vaultId)
                .filter { deletionStateOrNull(it) == null }
        }

    suspend fun upsertItem(item: VaultItemEntity) = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                db.vaultItemDao().upsert(item)
                faults.beforeCommit("vault_item_upsert")
            }
        }
    }

    suspend fun createSigningOperation(operation: SigningOperationEntity): SigningCreateResult =
        withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val existing = db.signingOperationDao().find(operation.operationId)
                        if (existing != null) {
                            if (existing.accountId != operation.accountId ||
                                existing.vaultId != operation.vaultId ||
                                existing.payloadHash != operation.payloadHash
                            ) {
                                return@withTransaction SigningCreateResult.PayloadMismatch(existing.payloadHash)
                            }
                            return@withTransaction SigningCreateResult.AlreadyExists(existing)
                        }
                        require(operation.signingState == SigningState.PREPARED.name) {
                            "New signing operation must start PREPARED"
                        }
                        require(operation.deliveryState == DeliveryState.NOT_REQUESTED.name) {
                            "New signing operation must start NOT_REQUESTED"
                        }
                        db.signingOperationDao().upsert(operation)
                        faults.afterWriteBeforeCommit("signing_prepare")
                        faults.beforeCommit("signing_prepare")
                        SigningCreateResult.Persisted
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                SigningCreateResult.PersistenceFailed(exc)
            }
        }

    suspend fun updateSigningState(
        operationId: String,
        target: SigningState,
        reasonCode: String? = null,
        reasonMessage: String? = null,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.signingOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = SigningState.valueOf(existing.signingState)
                    if (current == target) return@withTransaction StateUpdateResult.UNCHANGED
                    if (target == SigningState.SIGNED) {
                        // SIGNED requires transactional result metadata via completeSigning().
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    if (!SigningStateMachine.canTransition(current, target)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.signingOperationDao().upsert(
                        existing.copy(
                            signingState = target.name,
                            reasonCode = reasonCode ?: existing.reasonCode,
                            reasonMessage = reasonMessage ?: existing.reasonMessage,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("signing_state")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    /**
     * Complete signing atomically with its result metadata. SIGNED is never
     * recorded without documentId, resultHash and verificationUrl.
     */
    suspend fun completeSigning(
        operationId: String,
        documentId: String,
        resultHash: String,
        verificationUrl: String,
    ): StateUpdateResult {
        if (documentId.isBlank() || resultHash.isBlank() || verificationUrl.isBlank()) {
            return StateUpdateResult.REJECTED_REGRESSION
        }
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val existing = db.signingOperationDao().find(operationId)
                            ?: return@withTransaction StateUpdateResult.NOT_FOUND
                        val current = SigningState.valueOf(existing.signingState)
                        if (current == SigningState.SIGNED) {
                            val same = existing.documentId == documentId &&
                                existing.resultHash == resultHash &&
                                existing.verifyUrl == verificationUrl
                            return@withTransaction if (same) {
                                StateUpdateResult.UNCHANGED
                            } else {
                                StateUpdateResult.REJECTED_REGRESSION
                            }
                        }
                        if (!SigningStateMachine.canTransition(current, SigningState.SIGNED)) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        db.signingOperationDao().upsert(
                            existing.copy(
                                signingState = SigningState.SIGNED.name,
                                documentId = documentId,
                                resultHash = resultHash,
                                verifyUrl = verificationUrl,
                                updatedAt = clock(),
                            ),
                        )
                        faults.beforeCommit("signing_complete")
                        StateUpdateResult.UPDATED
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                StateUpdateResult.PERSISTENCE_FAILED
            }
        }
    }

    suspend fun updateDeliveryState(
        operationId: String,
        target: DeliveryState,
        deliveryId: String? = null,
        providerMessageId: String? = null,
        reasonCode: String? = null,
        reasonMessage: String? = null,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.signingOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeliveryState.valueOf(existing.deliveryState)
                    val signingState = runCatching { SigningState.valueOf(existing.signingState) }.getOrNull()
                    if (target != DeliveryState.NOT_REQUESTED && signingState != SigningState.SIGNED) {
                        // Delivery cannot progress until signing has completed with a result.
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    if (current == target) {
                        if (providerMessageId != null && existing.providerMessageId != providerMessageId) {
                            db.signingOperationDao().upsert(
                                existing.copy(providerMessageId = providerMessageId, updatedAt = clock()),
                            )
                            return@withTransaction StateUpdateResult.UPDATED
                        }
                        return@withTransaction StateUpdateResult.UNCHANGED
                    }
                    if (!DeliveryStateMachine.canTransition(current, target)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.signingOperationDao().upsert(
                        existing.copy(
                            deliveryState = target.name,
                            deliveryId = deliveryId ?: existing.deliveryId,
                            providerMessageId = providerMessageId ?: existing.providerMessageId,
                            reasonCode = reasonCode ?: existing.reasonCode,
                            reasonMessage = reasonMessage ?: existing.reasonMessage,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("delivery_state")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    suspend fun signingOperation(operationId: String): SigningOperationEntity? =
        withContext(Dispatchers.IO) { db.signingOperationDao().find(operationId) }

    /**
     * Atomically check the authoritative document revision and publish metadata
     * only if the incoming download is not superseded/conflicting.
     */
    suspend fun publishDocument(
        scope: OperationScope,
        documentId: String,
        revision: Int,
        digest: String,
        localPath: String,
    ): PublicationResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.documentPublicationDao().find(scope.accountId, scope.vaultId, documentId)
                    when (DocumentRevisionPolicy.decide(existing?.revision, revision, existing?.contentDigest, digest)) {
                        PublicationDecision.Superseded -> PublicationResult.Superseded
                        PublicationDecision.DigestConflict -> PublicationResult.DigestConflict
                        PublicationDecision.Idempotent -> PublicationResult.Idempotent
                        PublicationDecision.Publish -> {
                            db.documentPublicationDao().upsert(
                                DocumentPublicationEntity(
                                    accountId = scope.accountId,
                                    vaultId = scope.vaultId,
                                    documentId = documentId,
                                    revision = revision,
                                    contentDigest = digest,
                                    localPath = localPath,
                                    updatedAt = clock(),
                                ),
                            )
                            faults.beforeCommit("document_publish")
                            PublicationResult.Published
                        }
                    }
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            PublicationResult.PersistenceFailed(exc)
        }
    }

    suspend fun publishedDocument(scope: OperationScope, documentId: String): DocumentPublicationEntity? =
        withContext(Dispatchers.IO) {
            db.documentPublicationDao().find(scope.accountId, scope.vaultId, documentId)
        }

    suspend fun putMetadata(scope: OperationScope, key: String, value: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                db.withTransaction {
                    db.syncMetadataDao().upsert(
                        SyncMetadataEntity(
                            accountId = scope.accountId,
                            vaultId = scope.vaultId,
                            metadataKey = key,
                            value = value,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("metadata_put")
                }
            }
        }

    suspend fun metadata(scope: OperationScope, key: String): String? =
        withContext(Dispatchers.IO) {
            db.syncMetadataDao().find(scope.accountId, scope.vaultId, key)?.value
        }

    /** Test/maintenance helper; production singleton keeps the database open. */
    suspend fun clearAllForTests() = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                db.vaultItemDao().clearScope("", "")
            }
        }
    }
}
