package au.com.webauth.data

import android.content.Context
import androidx.room.withTransaction
import au.com.webauth.VaultItem
import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeletionStateMachine
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.DeliveryStateMachine
import au.com.webauth.consistency.DocumentRevisionPolicy
import au.com.webauth.consistency.ItemVersionDecision
import au.com.webauth.consistency.ItemVersionPolicy
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.PublicationDecision
import au.com.webauth.consistency.SigningState
import au.com.webauth.consistency.SigningStateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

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

    enum class ItemUpsertResult {
        APPLIED,
        IDEMPOTENT,
        PRESERVED_LOCAL,
        CONFLICT,
    }

    sealed interface PublicationResult {
        data object Published : PublicationResult
        data object Idempotent : PublicationResult
        data object Superseded : PublicationResult
        data object DigestConflict : PublicationResult
        data class PersistenceFailed(val error: Throwable) : PublicationResult
    }

    sealed interface MigrationResult {
        data class Completed(val itemCount: Int) : MigrationResult
        data object AlreadyMigrated : MigrationResult
        data class InvalidSnapshot(val detail: String) : MigrationResult
        data class VerificationFailed(val detail: String) : MigrationResult
        data class PersistenceFailed(val error: Throwable) : MigrationResult
    }

    sealed interface LegacyCleanupResult {
        data object Cleared : LegacyCleanupResult
        data object NotVerified : LegacyCleanupResult
        data class CleanupFailed(val error: Throwable) : LegacyCleanupResult
    }

    /** Aborts a migration transaction so writes roll back before reporting failure. */
    private class MigrationAbort(val failure: MigrationResult) : Exception(failure.toString())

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

    /**
     * Generic setter restricted to intermediate states only. Terminal/transactional
     * states must go through applyDeletionConfirmation(), rejectDeletionAndRestore(),
     * completeDeletionReconciliation(), cancelDeletionBeforeSubmission() or
     * applyAuthoritativeCancellation().
     */
    suspend fun markDeletionState(
        operationId: String,
        target: DeletionState,
        serverVersion: Int? = null,
        reasonCode: String? = null,
        reasonMessage: String? = null,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        val dedicated = setOf(
            DeletionState.CONFIRMED,
            DeletionState.REJECTED,
            DeletionState.RECONCILED,
            DeletionState.CANCELLED,
        )
        val intermediate = setOf(
            DeletionState.SUBMITTED,
            DeletionState.RECONCILIATION_REQUIRED,
            DeletionState.CONFLICT,
        )
        if (target in dedicated || target !in intermediate) {
            return@withContext StateUpdateResult.REJECTED_REGRESSION
        }
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeletionState.valueOf(existing.state)
                    if (current == target) return@withTransaction StateUpdateResult.UNCHANGED
                    if (!DeletionStateMachine.canTransition(current, target)) {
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

    /** Cancel a deletion that has not been submitted to the server yet. */
    suspend fun cancelDeletionBeforeSubmission(
        operationId: String,
        reasonCode: String = "cancelled_before_submission",
        reasonMessage: String? = null,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeletionState.valueOf(existing.state)
                    if (current == DeletionState.CANCELLED) return@withTransaction StateUpdateResult.UNCHANGED
                    if (!DeletionStateMachine.canTransition(current, DeletionState.CANCELLED)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = DeletionState.CANCELLED.name,
                            reasonCode = reasonCode,
                            reasonMessage = reasonMessage ?: existing.reasonMessage,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("deletion_cancel_pre_submit")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    /** Authoritative server confirmation that a submitted deletion did not occur. */
    suspend fun applyAuthoritativeCancellation(
        operationId: String,
        reasonCode: String = "authoritative_cancellation",
        reasonMessage: String? = null,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = DeletionState.valueOf(existing.state)
                    if (current == DeletionState.CANCELLED) return@withTransaction StateUpdateResult.UNCHANGED
                    if (!DeletionStateMachine.canTransition(
                            current,
                            DeletionState.CANCELLED,
                            authoritativeCancellation = true,
                        )
                    ) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = DeletionState.CANCELLED.name,
                            reasonCode = reasonCode,
                            reasonMessage = reasonMessage ?: existing.reasonMessage,
                            updatedAt = clock(),
                        ),
                    )
                    faults.beforeCommit("deletion_cancel_authoritative")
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
                    if (current == DeletionState.CONFIRMED) {
                        val storedVersion = existing.serverVersion
                        if (storedVersion != null && storedVersion != serverVersion) {
                            // Contradictory duplicate confirmation triggers reconciliation.
                            db.deletionOperationDao().upsert(
                                existing.copy(
                                    state = DeletionState.RECONCILIATION_REQUIRED.name,
                                    reasonCode = "conflicting_confirmation",
                                    reasonMessage = "Duplicate confirmation version $serverVersion conflicts with stored confirmation version $storedVersion",
                                    updatedAt = clock(),
                                ),
                            )
                            faults.beforeCommit("deletion_conflicting_confirmation")
                            return@withTransaction StateUpdateResult.UPDATED
                        }
                        if (localItem != null && localItem.version > serverVersion) {
                            return@withTransaction StateUpdateResult.UNCHANGED
                        }
                        db.vaultItemDao().deleteIfVersionAtMost(
                            existing.accountId,
                            existing.vaultId,
                            existing.itemId,
                            serverVersion,
                        )
                        return@withTransaction StateUpdateResult.UNCHANGED
                    }
                    if (localItem != null && localItem.version > serverVersion) {
                        // A newer authoritative item exists than this delayed confirmation.
                        // Preserve it and require reconciliation rather than deleting it.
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
                    if (current == DeletionState.REJECTED || current == DeletionState.CONFLICT) {
                        // Duplicate/conflicting rejection must not overwrite a newer local item.
                        return@withTransaction StateUpdateResult.UNCHANGED
                    }
                    if (current != DeletionState.SUBMITTED && current != DeletionState.RECONCILIATION_REQUIRED) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    var targetState = DeletionState.REJECTED
                    var finalReasonCode = reasonCode
                    var finalReasonMessage = reasonMessage
                    if (authoritativeItem != null) {
                        require(authoritativeItem.accountId == existing.accountId &&
                            authoritativeItem.vaultId == existing.vaultId &&
                            authoritativeItem.itemId == existing.itemId) {
                            "Restored item does not match deletion scope"
                        }
                        val localItem = db.vaultItemDao().find(
                            existing.accountId,
                            existing.vaultId,
                            existing.itemId,
                        )
                        val decision = ItemVersionPolicy.decide(
                            localVersion = localItem?.version,
                            incomingVersion = authoritativeItem.version,
                            sameContent = localItem != null && itemContentFingerprint(localItem) == itemContentFingerprint(authoritativeItem),
                        )
                        when (decision) {
                            ItemVersionDecision.APPLY_INCOMING -> {
                                db.vaultItemDao().upsert(authoritativeItem)
                            }
                            ItemVersionDecision.IDEMPOTENT -> {
                                // Equal version and identical content: no write needed.
                            }
                            ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING -> {
                                targetState = DeletionState.REJECTED
                                finalReasonCode = "local_newer_version_preserved"
                                finalReasonMessage = "Preserved local item version ${localItem!!.version}; rejection carried version ${authoritativeItem.version}"
                            }
                            ItemVersionDecision.CONFLICT_EQUAL_VERSION -> {
                                targetState = DeletionState.CONFLICT
                                finalReasonCode = "authoritative_content_conflict"
                                finalReasonMessage = "Equal item version ${authoritativeItem.version} with different authoritative content"
                            }
                        }
                    }
                    if (!DeletionStateMachine.canTransition(current, targetState)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = targetState.name,
                            reasonCode = finalReasonCode,
                            reasonMessage = finalReasonMessage,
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

    private fun itemContentFingerprint(item: VaultItemEntity): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(item.type.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(item.ciphertext.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(item.nonce.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(item.format.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(item.folder.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun upsertItem(item: VaultItemEntity): ItemUpsertResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                val existing = db.vaultItemDao().find(item.accountId, item.vaultId, item.itemId)
                if (existing == null) {
                    db.vaultItemDao().upsert(item)
                    faults.beforeCommit("vault_item_upsert")
                    return@withTransaction ItemUpsertResult.APPLIED
                }
                val decision = ItemVersionPolicy.decide(
                    localVersion = existing.version,
                    incomingVersion = item.version,
                    sameContent = itemContentFingerprint(existing) == itemContentFingerprint(item),
                )
                when (decision) {
                    ItemVersionDecision.APPLY_INCOMING -> {
                        db.vaultItemDao().upsert(item)
                        faults.beforeCommit("vault_item_upsert")
                        ItemUpsertResult.APPLIED
                    }
                    ItemVersionDecision.IDEMPOTENT -> ItemUpsertResult.IDEMPOTENT
                    ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING -> ItemUpsertResult.PRESERVED_LOCAL
                    ItemVersionDecision.CONFLICT_EQUAL_VERSION -> ItemUpsertResult.CONFLICT
                }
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
            } catch (exc: Exception) {
                StateUpdateResult.PERSISTENCE_FAILED
            }
        }
    }

    private suspend fun recordDeliveryAttempt(
        operationId: String,
        deliveryId: String,
        state: DeliveryState,
        providerMessageId: String?,
        reasonCode: String?,
        reasonMessage: String?,
        now: Long,
    ) {
        val dao = db.deliveryAttemptDao()
        val existing = dao.find(operationId, deliveryId)
        if (existing != null) {
            dao.upsert(
                existing.copy(
                    state = state.name,
                    providerMessageId = existing.providerMessageId ?: providerMessageId,
                    reasonCode = reasonCode ?: existing.reasonCode,
                    reasonMessage = reasonMessage ?: existing.reasonMessage,
                    updatedAt = now,
                ),
            )
        } else {
            val attemptNumber = dao.maxAttemptNumber(operationId) + 1
            dao.upsert(
                DeliveryAttemptEntity(
                    operationId = operationId,
                    deliveryId = deliveryId,
                    attemptNumber = attemptNumber,
                    state = state.name,
                    providerMessageId = providerMessageId,
                    reasonCode = reasonCode,
                    reasonMessage = reasonMessage,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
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
                    // Established delivery identifiers are immutable for this attempt.
                    if (existing.deliveryId != null && deliveryId != null && existing.deliveryId != deliveryId) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    val effectiveDeliveryId = existing.deliveryId ?: deliveryId
                    if (target != DeliveryState.NOT_REQUESTED && effectiveDeliveryId.isNullOrBlank()) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    // Provider acceptance identifiers may be filled if missing, never replaced by a conflicting value.
                    if (existing.providerMessageId != null && providerMessageId != null &&
                        existing.providerMessageId != providerMessageId
                    ) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    val effectiveProviderId = existing.providerMessageId ?: providerMessageId
                    val now = clock()
                    if (current == target) {
                        if (existing.providerMessageId == null && providerMessageId != null) {
                            db.signingOperationDao().upsert(
                                existing.copy(
                                    providerMessageId = providerMessageId,
                                    updatedAt = now,
                                ),
                            )
                            if (!effectiveDeliveryId.isNullOrBlank()) {
                                recordDeliveryAttempt(
                                    operationId, effectiveDeliveryId, target, providerMessageId,
                                    reasonCode, reasonMessage, now,
                                )
                            }
                            faults.beforeCommit("delivery_state_provider_id")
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
                            deliveryId = effectiveDeliveryId,
                            providerMessageId = effectiveProviderId,
                            reasonCode = reasonCode ?: existing.reasonCode,
                            reasonMessage = reasonMessage ?: existing.reasonMessage,
                            updatedAt = now,
                        ),
                    )
                    if (!effectiveDeliveryId.isNullOrBlank()) {
                        recordDeliveryAttempt(
                            operationId, effectiveDeliveryId, target, effectiveProviderId,
                            reasonCode, reasonMessage, now,
                        )
                    }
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

    /**
     * A definitive delivery failure may be retried with a new delivery ID. The
     * previous attempt remains in delivery_attempts; DELIVERY_UNKNOWN must be
     * reconciled, not retried as a new attempt.
     */
    suspend fun startDeliveryRetry(operationId: String, newDeliveryId: String): StateUpdateResult {
        if (newDeliveryId.isBlank()) return StateUpdateResult.REJECTED_REGRESSION
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val existing = db.signingOperationDao().find(operationId)
                            ?: return@withTransaction StateUpdateResult.NOT_FOUND
                        if (existing.signingState != SigningState.SIGNED.name) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        val currentDelivery = DeliveryState.valueOf(existing.deliveryState)
                        if (currentDelivery != DeliveryState.FAILED) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        if (existing.deliveryId == newDeliveryId) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        val now = clock()
                        db.signingOperationDao().upsert(
                            existing.copy(
                                deliveryState = DeliveryState.QUEUED.name,
                                deliveryId = newDeliveryId,
                                providerMessageId = null,
                                reasonCode = null,
                                reasonMessage = null,
                                updatedAt = now,
                            ),
                        )
                        recordDeliveryAttempt(
                            operationId,
                            newDeliveryId,
                            DeliveryState.QUEUED,
                            null,
                            null,
                            null,
                            now,
                        )
                        faults.beforeCommit("delivery_retry")
                        StateUpdateResult.UPDATED
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                StateUpdateResult.PERSISTENCE_FAILED
            }
        }
    }

    suspend fun deliveryAttempts(operationId: String): List<DeliveryAttemptEntity> =
        withContext(Dispatchers.IO) {
            db.deliveryAttemptDao().forOperation(operationId)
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

    /** True once the legacy cache has been imported and verified for this scope. */
    suspend fun migrationVerified(scope: OperationScope): Boolean =
        withContext(Dispatchers.IO) {
            db.syncMetadataDao()
                .find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.MIGRATION_VERIFIED)
                ?.value == LegacyMigrationMetadata.CURRENT_VERSION
        }

    /**
     * Import the legacy encrypted cache and its preference metadata into Room in
     * one transaction.
     *
     * Guarantees:
     * - the legacy store is never modified here;
     * - all item rows, metadata rows and the verified marker commit together or
     *   not at all (a kill/failure rolls the transaction back);
     * - every stored item is decrypted and compared with the legacy input before
     *   the verified marker is written;
     * - re-running after a verified commit is a no-op and cannot overwrite newer
     *   local data;
     * - an unrecognised marker fails closed rather than re-importing.
     */
    suspend fun migrateLegacySnapshot(
        scope: OperationScope,
        vaultKey: ByteArray,
        snapshot: LegacyVaultSnapshot,
    ): MigrationResult {
        if (vaultKey.size != 32) {
            return MigrationResult.InvalidSnapshot("Vault key must be 32 bytes.")
        }
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val marker = db.syncMetadataDao().find(
                            scope.accountId,
                            scope.vaultId,
                            LegacyMigrationMetadata.MIGRATION_VERIFIED,
                        )
                        if (marker != null) {
                            if (marker.value == LegacyMigrationMetadata.CURRENT_VERSION) {
                                return@withTransaction MigrationResult.AlreadyMigrated
                            }
                            throw MigrationAbort(
                                MigrationResult.VerificationFailed(
                                    "Unrecognised migration marker '${marker.value}'.",
                                ),
                            )
                        }

                        val distinct = LinkedHashMap<String, VaultItem>()
                        for (item in snapshot.items) {
                            if (item.id.isBlank()) {
                                throw MigrationAbort(
                                    MigrationResult.InvalidSnapshot("Legacy item id is blank."),
                                )
                            }
                            val previous = distinct.put(item.id, item)
                            if (previous != null && previous != item) {
                                throw MigrationAbort(
                                    MigrationResult.VerificationFailed(
                                        "Duplicate legacy item id ${item.id} with conflicting content.",
                                    ),
                                )
                            }
                        }

                        val now = clock()
                        for (item in distinct.values) {
                            val (ciphertext, nonce) = VaultItemCodec.encrypt(item, vaultKey)
                            db.vaultItemDao().upsert(
                                VaultItemEntity(
                                    accountId = scope.accountId,
                                    vaultId = scope.vaultId,
                                    itemId = item.id,
                                    type = item.type,
                                    ciphertext = ciphertext,
                                    nonce = nonce,
                                    format = VaultItemCodec.LOCAL_FORMAT,
                                    version = item.version,
                                    folder = item.folder,
                                    updatedAt = now,
                                ),
                            )
                            faults.afterWriteBeforeCommit("legacy_migration_item")
                        }

                        val stored = db.vaultItemDao().forScope(scope.accountId, scope.vaultId)
                        if (stored.size != distinct.size) {
                            throw MigrationAbort(
                                MigrationResult.VerificationFailed(
                                    "Expected ${distinct.size} migrated items but found ${stored.size}.",
                                ),
                            )
                        }
                        val seen = HashSet<String>(stored.size)
                        for (entity in stored) {
                            val expected = distinct[entity.itemId]
                                ?: throw MigrationAbort(
                                    MigrationResult.VerificationFailed(
                                        "Migrated store contains unexpected item ${entity.itemId}.",
                                    ),
                                )
                            if (!seen.add(entity.itemId)) {
                                throw MigrationAbort(
                                    MigrationResult.VerificationFailed(
                                        "Migrated store contains duplicate item ${entity.itemId}.",
                                    ),
                                )
                            }
                            val decoded = try {
                                VaultItemCodec.decode(entity, vaultKey)
                            } catch (exc: Exception) {
                                throw MigrationAbort(
                                    MigrationResult.VerificationFailed(
                                        "Migrated item ${entity.itemId} could not be verified: ${exc.message}",
                                    ),
                                )
                            }
                            if (decoded != expected) {
                                throw MigrationAbort(
                                    MigrationResult.VerificationFailed(
                                        "Migrated item ${entity.itemId} does not match the legacy content.",
                                    ),
                                )
                            }
                        }

                        val metadata = LegacyMetadataCodec.encodeMetadata(snapshot.metadata).toSortedMap()
                        for ((key, value) in metadata) {
                            db.syncMetadataDao().upsert(
                                SyncMetadataEntity(
                                    accountId = scope.accountId,
                                    vaultId = scope.vaultId,
                                    metadataKey = key,
                                    value = value,
                                    updatedAt = now,
                                ),
                            )
                        }
                        db.syncMetadataDao().upsert(
                            SyncMetadataEntity(
                                accountId = scope.accountId,
                                vaultId = scope.vaultId,
                                metadataKey = LegacyMigrationMetadata.MIGRATION_VERSION,
                                value = LegacyMigrationMetadata.CURRENT_VERSION,
                                updatedAt = now,
                            ),
                        )
                        db.syncMetadataDao().upsert(
                            SyncMetadataEntity(
                                accountId = scope.accountId,
                                vaultId = scope.vaultId,
                                metadataKey = LegacyMigrationMetadata.MIGRATION_ITEM_COUNT,
                                value = stored.size.toString(),
                                updatedAt = now,
                            ),
                        )
                        // Marker is written last; everything above commits with it.
                        db.syncMetadataDao().upsert(
                            SyncMetadataEntity(
                                accountId = scope.accountId,
                                vaultId = scope.vaultId,
                                metadataKey = LegacyMigrationMetadata.MIGRATION_VERIFIED,
                                value = LegacyMigrationMetadata.CURRENT_VERSION,
                                updatedAt = now,
                            ),
                        )
                        faults.afterWriteBeforeCommit("legacy_migration_metadata")
                        faults.beforeCommit("legacy_migration")
                        MigrationResult.Completed(stored.size)
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (abort: MigrationAbort) {
                abort.failure
            } catch (exc: Exception) {
                MigrationResult.PersistenceFailed(exc)
            }
        }
    }

    /** Decrypt the locally eligible (non-quarantined) items for this vault scope. */
    suspend fun eligibleVaultItems(scope: OperationScope, vaultKey: ByteArray): List<VaultItem> =
        eligibleLocalItems(scope).map { entity -> VaultItemCodec.decode(entity, vaultKey) }

    /**
     * Retire the old cache only after the migration marker is durable. Cleanup is
     * separate and retryable: a cleanup failure never clears the marker and never
     * affects the authoritative Room store.
     */
    suspend fun retireLegacyCache(
        scope: OperationScope,
        clearLegacy: () -> Unit,
    ): LegacyCleanupResult = withContext(Dispatchers.IO) {
        val verified = try {
            migrationVerified(scope)
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            return@withContext LegacyCleanupResult.CleanupFailed(exc)
        }
        if (!verified) return@withContext LegacyCleanupResult.NotVerified
        try {
            clearLegacy()
            LegacyCleanupResult.Cleared
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            LegacyCleanupResult.CleanupFailed(exc)
        }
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
