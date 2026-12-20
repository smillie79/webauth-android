package au.com.webauth.data

import android.content.Context
import androidx.room.withTransaction
import au.com.webauth.LegacyVaultSource
import au.com.webauth.VaultApiException
import au.com.webauth.VaultItem
import au.com.webauth.consistency.DeletionState
import au.com.webauth.consistency.DeletionStateMachine
import au.com.webauth.consistency.DeliveryState
import au.com.webauth.consistency.DeliveryStateMachine
import au.com.webauth.consistency.DocumentIdentifierPolicy
import au.com.webauth.consistency.DocumentRevisionPolicy
import au.com.webauth.consistency.ItemVersionDecision
import au.com.webauth.consistency.ItemVersionPolicy
import au.com.webauth.consistency.OperationPayload
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.OperationType
import au.com.webauth.consistency.PublicationDecision
import au.com.webauth.consistency.SigningState
import au.com.webauth.consistency.SigningStateMachine
import au.com.webauth.consistency.StorageAuthorityState
import au.com.webauth.consistency.StorageAuthorityStateMachine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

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

    /** D-22: deletions whose server call is running in this process right now. */
    private val inFlightDeletions: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    companion object {
        /** D-45: user decision stored separately from the unresolved signing outcome. */
        const val USER_DECISION_SIGN_AGAIN = "SIGN_AGAIN"
        /** D-22 decision #3: monotonic durable server-listing sequence metadata key. */
        const val LISTING_SEQUENCE_KEY = "server_listing_sequence_v1"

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
        /** Incoming version is at or below the persisted deleted version (D-28). */
        REJECTED_DELETED,
    }

    enum class DeletionConflictOutcome {
        /** Authoritative server result shows the item still exists. */
        ITEM_EXISTS_ON_SERVER,
        /** Authoritative server result confirms the deletion. */
        DELETION_CONFIRMED_ON_SERVER,
    }

    sealed interface PublicationResult {
        data object Published : PublicationResult
        data object Idempotent : PublicationResult
        data object Superseded : PublicationResult
        data object DigestConflict : PublicationResult
        data class PersistenceFailed(val error: Throwable) : PublicationResult
    }

    /** D-55: a committed publication is only safe to share after its file digest is verified. */
    sealed interface PublishedDocumentResolution {
        data class Verified(
            val localPath: String,
            val revision: Int,
            val contentDigest: String,
        ) : PublishedDocumentResolution

        data object NotFound : PublishedDocumentResolution
        data class IntegrityFailure(val reason: String) : PublishedDocumentResolution
    }

    sealed interface MigrationResult {
        data class Completed(val itemCount: Int) : MigrationResult
        data object AlreadyVerified : MigrationResult
        data class CutoverPending(val pendingDigest: String) : MigrationResult
        data object AlreadyAuthoritative : MigrationResult
        data class InvalidSnapshot(val detail: String) : MigrationResult
        data class VerificationFailed(val detail: String) : MigrationResult
        /** Legacy source revision changed before commit; caller must recapture and retry (D-35). */
        data object SourceChanged : MigrationResult
        data class PersistenceFailed(val error: Throwable) : MigrationResult
    }

    sealed interface CutoverResult {
        data class Completed(val itemCount: Int, val deletedCount: Int) : CutoverResult
        data object AlreadyAuthoritative : CutoverResult
        data class NotReady(val state: StorageAuthorityState) : CutoverResult
        data class VerificationFailed(val detail: String) : CutoverResult
        /** Legacy source revision changed before commit; caller must recapture and retry. */
        data object SourceChanged : CutoverResult
        /** Caller did not hold the cutover ticket (D-40); nothing was changed. */
        data object CutoverNotHeld : CutoverResult
        data class PersistenceFailed(val error: Throwable) : CutoverResult
    }

    sealed interface LegacyCleanupResult {
        data object Cleared : LegacyCleanupResult
        data class NotAuthoritative(val state: StorageAuthorityState) : LegacyCleanupResult
        data class CleanupFailed(val error: Throwable) : LegacyCleanupResult
    }

    /** Aborts a migration transaction so writes roll back before reporting failure. */
    private class MigrationAbort(val failure: MigrationResult) : Exception(failure.toString())

    /** Aborts a cutover transaction so writes roll back before reporting failure. */
    private class CutoverAbort(val failure: CutoverResult) : Exception(failure.toString())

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
                    val listingSequence = db.syncMetadataDao()
                        .find(scope.accountId, scope.vaultId, LISTING_SEQUENCE_KEY)
                        ?.value?.toLongOrNull() ?: 0L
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
                            listingSequence = listingSequence,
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
                        recordVersionState(
                            accountId = existing.accountId,
                            vaultId = existing.vaultId,
                            itemId = existing.itemId,
                            liveVersion = localItem?.version ?: 0,
                            deletedVersion = serverVersion,
                            epoch = 0,
                            now = clock(),
                        )
                        return@withTransaction StateUpdateResult.UNCHANGED
                    }
                    if (localItem != null && localItem.version > serverVersion) {
                        // A newer authoritative item exists than this delayed confirmation.
                        // Preserve it and require reconciliation rather than deleting it.
                        if (!DeletionStateMachine.canTransition(current, DeletionState.RECONCILIATION_REQUIRED)) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        recordVersionState(
                            accountId = existing.accountId,
                            vaultId = existing.vaultId,
                            itemId = existing.itemId,
                            liveVersion = localItem.version,
                            deletedVersion = 0,
                            epoch = 0,
                            now = clock(),
                        )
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
                    // Persist the deletion version independently of the journal row (D-28).
                    recordVersionState(
                        accountId = existing.accountId,
                        vaultId = existing.vaultId,
                        itemId = existing.itemId,
                        liveVersion = localItem?.version ?: 0,
                        deletedVersion = serverVersion,
                        epoch = 0,
                        now = clock(),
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
        vaultKey: ByteArray? = null,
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
                            sameContent = localItem != null &&
                                ItemEquivalence.sameStoredContent(localItem, authoritativeItem, vaultKey),
                        )
                        when (decision) {
                            ItemVersionDecision.APPLY_INCOMING -> {
                                db.vaultItemDao().upsert(authoritativeItem)
                                recordVersionState(
                                    accountId = existing.accountId,
                                    vaultId = existing.vaultId,
                                    itemId = existing.itemId,
                                    liveVersion = authoritativeItem.version,
                                    deletedVersion = 0,
                                    epoch = 0,
                                    now = clock(),
                                )
                            }
                            ItemVersionDecision.IDEMPOTENT -> {
                                // Equal version and identical content: no write needed.
                                recordVersionState(
                                    accountId = existing.accountId,
                                    vaultId = existing.vaultId,
                                    itemId = existing.itemId,
                                    liveVersion = authoritativeItem.version,
                                    deletedVersion = 0,
                                    epoch = 0,
                                    now = clock(),
                                )
                            }
                            ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING -> {
                                targetState = DeletionState.REJECTED
                                finalReasonCode = "local_newer_version_preserved"
                                finalReasonMessage = "Preserved local item version ${localItem!!.version}; rejection carried version ${authoritativeItem.version}"
                                recordVersionState(
                                    accountId = existing.accountId,
                                    vaultId = existing.vaultId,
                                    itemId = existing.itemId,
                                    liveVersion = localItem.version,
                                    deletedVersion = 0,
                                    epoch = 0,
                                    now = clock(),
                                )
                            }
                            ItemVersionDecision.CONFLICT_EQUAL_VERSION -> {
                                targetState = DeletionState.CONFLICT
                                finalReasonCode = "authoritative_content_conflict"
                                finalReasonMessage = "Equal item version ${authoritativeItem.version} with different authoritative content"
                                recordVersionState(
                                    accountId = existing.accountId,
                                    vaultId = existing.vaultId,
                                    itemId = existing.itemId,
                                    liveVersion = localItem?.version ?: authoritativeItem.version,
                                    deletedVersion = 0,
                                    epoch = 0,
                                    now = clock(),
                                )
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

    /**
     * Mark a resolved deletion as reconciled and remove the completed journal
     * row. Unresolved states (CONFLICT, RECONCILIATION_REQUIRED, SUBMITTED,
     * INTENT) cannot be reconciled directly (D-29); they must first go through
     * resolveDeletionConflict() with an authoritative server result.
     */
    suspend fun completeDeletionReconciliation(operationId: String): StateUpdateResult =
        withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val existing = db.deletionOperationDao().find(operationId)
                            ?: return@withTransaction StateUpdateResult.NOT_FOUND
                        val current = deletionStateOrNull(existing)
                            ?: return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        if (current != DeletionState.RECONCILED) {
                            if (current != DeletionState.CONFIRMED && current != DeletionState.REJECTED) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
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

    /**
     * Dedicated conflict-resolution transaction (D-29). Requires an authoritative
     * server result, validates account/vault/item scope, applies version ordering,
     * updates the local item or deletion marker and records the resolution.
     * Quarantine is released only after this transaction commits.
     */
    suspend fun resolveDeletionConflict(
        operationId: String,
        outcome: DeletionConflictOutcome,
        authoritativeItem: VaultItemEntity? = null,
        serverVersion: Int? = null,
        confirmedEpoch: Int = 0,
        vaultKey: ByteArray? = null,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.deletionOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    val current = deletionStateOrNull(existing)
                        ?: return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    if (current != DeletionState.CONFLICT) {
                        val resolvedEarlier = (current == DeletionState.REJECTED || current == DeletionState.CONFIRMED) &&
                            existing.reasonCode?.startsWith("conflict_resolved_") == true
                        return@withTransaction if (resolvedEarlier) {
                            StateUpdateResult.UNCHANGED
                        } else {
                            StateUpdateResult.REJECTED_REGRESSION
                        }
                    }
                    if (!DeletionStateMachine.canTransition(DeletionState.CONFLICT, DeletionState.RECONCILIATION_REQUIRED)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    val now = clock()
                    val targetState: DeletionState
                    val resolutionCode: String
                    val resolutionMessage: String
                    val effectiveServerVersion: Int?
                    when (outcome) {
                        DeletionConflictOutcome.ITEM_EXISTS_ON_SERVER -> {
                            val item = authoritativeItem
                                ?: return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            if (item.accountId != existing.accountId ||
                                item.vaultId != existing.vaultId ||
                                item.itemId != existing.itemId
                            ) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            if (serverVersion != null && serverVersion != item.version) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            val record = db.itemVersionRecordDao().find(
                                existing.accountId, existing.vaultId, existing.itemId,
                            )
                            if (record != null && record.highestDeletedVersion > 0 &&
                                item.version <= record.highestDeletedVersion
                            ) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            val localItem = db.vaultItemDao().find(
                                existing.accountId, existing.vaultId, existing.itemId,
                            )
                            val decision = ItemVersionPolicy.decide(
                                localVersion = localItem?.version,
                                incomingVersion = item.version,
                                sameContent = localItem != null &&
                                    ItemEquivalence.sameStoredContent(localItem, item, vaultKey),
                            )
                            when (decision) {
                                ItemVersionDecision.APPLY_INCOMING -> db.vaultItemDao().upsert(item)
                                ItemVersionDecision.IDEMPOTENT -> Unit
                                ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING,
                                ItemVersionDecision.CONFLICT_EQUAL_VERSION,
                                -> return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            recordVersionState(
                                accountId = existing.accountId,
                                vaultId = existing.vaultId,
                                itemId = existing.itemId,
                                liveVersion = maxOf(item.version, localItem?.version ?: 0),
                                deletedVersion = 0,
                                epoch = confirmedEpoch,
                                now = now,
                            )
                            targetState = DeletionState.REJECTED
                            resolutionCode = "conflict_resolved_item_exists"
                            resolutionMessage = "Authoritative server item version ${item.version} restored"
                            effectiveServerVersion = item.version
                        }
                        DeletionConflictOutcome.DELETION_CONFIRMED_ON_SERVER -> {
                            val version = serverVersion
                            if (version == null || version <= 0 || authoritativeItem != null) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            val localItem = db.vaultItemDao().find(
                                existing.accountId, existing.vaultId, existing.itemId,
                            )
                            if (localItem != null && localItem.version > version) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            db.vaultItemDao().deleteIfVersionAtMost(
                                existing.accountId, existing.vaultId, existing.itemId, version,
                            )
                            recordVersionState(
                                accountId = existing.accountId,
                                vaultId = existing.vaultId,
                                itemId = existing.itemId,
                                liveVersion = localItem?.version ?: 0,
                                deletedVersion = version,
                                epoch = confirmedEpoch,
                                now = now,
                            )
                            targetState = DeletionState.CONFIRMED
                            resolutionCode = "conflict_resolved_deletion_confirmed"
                            resolutionMessage = "Authoritative server confirmed deletion at version $version"
                            effectiveServerVersion = version
                        }
                    }
                    if (!DeletionStateMachine.canTransition(DeletionState.RECONCILIATION_REQUIRED, targetState)) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    db.deletionOperationDao().upsert(
                        existing.copy(
                            state = targetState.name,
                            serverVersion = effectiveServerVersion ?: existing.serverVersion,
                            reasonCode = resolutionCode,
                            reasonMessage = resolutionMessage,
                            updatedAt = now,
                        ),
                    )
                    faults.beforeCommit("deletion_conflict_resolve")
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

    // ---- D-38: items missing from a snapshot without deletion evidence ----

    /** Item ids that were missing locally with no proof of deletion; resolve on next sync. */
    suspend fun itemsAwaitingReconciliation(scope: OperationScope): Set<String> =
        withContext(Dispatchers.IO) { readReconciliationSet(scope.accountId, scope.vaultId) }

    /**
     * The server says this item is deleted at [serverDeletedVersion]. This is
     * authoritative evidence, so the deletion floor is recorded here.
     */
    suspend fun resolveReconciliationAsDeleted(
        scope: OperationScope,
        itemId: String,
        serverDeletedVersion: Int,
        epoch: Int = 0,
    ) = withContext(Dispatchers.IO) {
        require(serverDeletedVersion > 0) { "Server deletion version must be positive." }
        mutex.withLock {
            db.withTransaction {
                db.vaultItemDao().deleteIfVersionAtMost(scope.accountId, scope.vaultId, itemId, serverDeletedVersion)
                recordVersionState(scope.accountId, scope.vaultId, itemId, 0, serverDeletedVersion, epoch, clock())
                removeFromReconciliation(scope.accountId, scope.vaultId, itemId)
            }
        }
    }

    private suspend fun readReconciliationSet(accountId: String, vaultId: String): MutableSet<String> {
        val raw = db.syncMetadataDao()
            .find(accountId, vaultId, LegacyMigrationMetadata.RECONCILIATION_REQUIRED_ITEM_IDS)
            ?.value ?: return sortedSetOf<String>()
        // Corrupt JSON throws, which fails the surrounding transaction closed.
        val array = org.json.JSONArray(raw)
        return (0 until array.length()).mapTo(sortedSetOf<String>()) { array.getString(it) }
    }

    private suspend fun writeReconciliationSet(accountId: String, vaultId: String, ids: Set<String>) {
        val key = LegacyMigrationMetadata.RECONCILIATION_REQUIRED_ITEM_IDS
        if (ids.isEmpty()) {
            db.syncMetadataDao().delete(accountId, vaultId, key)
        } else {
            db.syncMetadataDao().upsert(
                SyncMetadataEntity(
                    accountId = accountId,
                    vaultId = vaultId,
                    metadataKey = key,
                    value = org.json.JSONArray(ids.sorted()).toString(),
                    updatedAt = clock(),
                ),
            )
        }
    }

    /** Must be called inside a Room transaction. */
    private suspend fun markReconciliationRequired(accountId: String, vaultId: String, itemIds: Collection<String>) {
        if (itemIds.isEmpty()) return
        val current = readReconciliationSet(accountId, vaultId)
        if (current.addAll(itemIds)) writeReconciliationSet(accountId, vaultId, current)
    }

    /** Must be called inside a Room transaction. */
    private suspend fun removeFromReconciliation(accountId: String, vaultId: String, itemId: String) {
        val current = readReconciliationSet(accountId, vaultId)
        if (current.remove(itemId)) writeReconciliationSet(accountId, vaultId, current)
    }

    /** CONFIRMED/RECONCILED deletion journal entries: authoritative deletion versions by item. */
    private suspend fun confirmedJournalDeletions(scope: OperationScope): Map<String, Int> =
        db.deletionOperationDao()
            .forScope(scope.accountId, scope.vaultId)
            .filter { op ->
                val state = deletionStateOrNull(op)
                (state == DeletionState.CONFIRMED || state == DeletionState.RECONCILED) &&
                    (op.serverVersion ?: 0) > 0
            }
            .groupBy { it.itemId }
            .mapValues { (_, ops) -> ops.maxOf { it.serverVersion ?: 0 } }

    /** Merge and persist the persistent per-item live/deleted version record (D-28). */
    private suspend fun recordVersionState(
        accountId: String,
        vaultId: String,
        itemId: String,
        liveVersion: Int,
        deletedVersion: Int,
        epoch: Int,
        now: Long,
    ) {
        val dao = db.itemVersionRecordDao()
        val existing = dao.find(accountId, vaultId, itemId)
        val mergedLive = maxOf(existing?.highestLiveVersion ?: 0, liveVersion)
        val mergedDeleted = maxOf(existing?.highestDeletedVersion ?: 0, deletedVersion)
        val mergedEpoch = maxOf(existing?.lastConfirmedEpoch ?: 0, epoch)
        if (existing == null ||
            mergedLive != existing.highestLiveVersion ||
            mergedDeleted != existing.highestDeletedVersion ||
            mergedEpoch != existing.lastConfirmedEpoch
        ) {
            dao.upsert(
                ItemVersionRecordEntity(
                    accountId = accountId,
                    vaultId = vaultId,
                    itemId = itemId,
                    highestLiveVersion = mergedLive,
                    highestDeletedVersion = mergedDeleted,
                    lastConfirmedEpoch = mergedEpoch,
                    updatedAt = now,
                ),
            )
        }
    }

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
                val deletedVersions = db.itemVersionRecordDao()
                    .forScope(scope.accountId, scope.vaultId)
                    .associate { it.itemId to it.highestDeletedVersion }
                db.vaultItemDao()
                    .forScope(scope.accountId, scope.vaultId)
                    .filterNot { it.itemId in quarantined }
                    .filterNot { entity ->
                        val deleted = deletedVersions[entity.itemId] ?: 0
                        deleted > 0 && entity.version <= deleted
                    }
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

    /**
     * Apply an item from the server. Pass [vaultKey] so that an independently
     * re-encrypted copy of the same content is recognised as identical
     * (D-41); without a key only byte-identical copies count as identical.
     */
    suspend fun upsertItem(
        item: VaultItemEntity,
        confirmedEpoch: Int = 0,
        vaultKey: ByteArray? = null,
    ): ItemUpsertResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                db.withTransaction { upsertItemLocked(item, confirmedEpoch, vaultKey) }
            }
        }

    /** Core of [upsertItem]. Caller must hold [mutex] and be inside a Room transaction. */
    private suspend fun upsertItemLocked(
        item: VaultItemEntity,
        confirmedEpoch: Int,
        vaultKey: ByteArray?,
    ): ItemUpsertResult {
        val record = db.itemVersionRecordDao().find(
            item.accountId,
            item.vaultId,
            item.itemId,
        )
        // D-28: a persisted deletion version survives journal removal and
        // rejects any stale sync response at or below it.
        if (record != null && record.highestDeletedVersion > 0 &&
            item.version <= record.highestDeletedVersion
        ) {
            return ItemUpsertResult.REJECTED_DELETED
        }
        val existing = db.vaultItemDao().find(item.accountId, item.vaultId, item.itemId)
        val result = if (existing == null) {
            db.vaultItemDao().upsert(item)
            faults.beforeCommit("vault_item_upsert")
            ItemUpsertResult.APPLIED
        } else {
            val decision = ItemVersionPolicy.decide(
                localVersion = existing.version,
                incomingVersion = item.version,
                sameContent = ItemEquivalence.sameStoredContent(existing, item, vaultKey),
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
        if (result == ItemUpsertResult.APPLIED || result == ItemUpsertResult.IDEMPOTENT) {
            val live = maxOf(
                record?.highestLiveVersion ?: 0,
                item.version,
                existing?.version ?: 0,
            )
            val epoch = maxOf(record?.lastConfirmedEpoch ?: 0, confirmedEpoch)
            if (record == null ||
                live != record.highestLiveVersion ||
                epoch != record.lastConfirmedEpoch
            ) {
                db.itemVersionRecordDao().upsert(
                    ItemVersionRecordEntity(
                        accountId = item.accountId,
                        vaultId = item.vaultId,
                        itemId = item.itemId,
                        highestLiveVersion = live,
                        highestDeletedVersion = record?.highestDeletedVersion ?: 0,
                        lastConfirmedEpoch = epoch,
                        updatedAt = clock(),
                    ),
                )
            }
            // The server has shown us this item is live: it no longer
            // needs reconciliation (D-38).
            removeFromReconciliation(item.accountId, item.vaultId, item.itemId)
        }
        return result
    }

    // =====================================================================
    // D-22: screen-facing operations used while Room is authoritative.
    // =====================================================================

    /** Outcome of committing one server sync into Room. */
    data class SyncCommitResult(
        val applied: Int,
        val unchanged: Int,
        val preservedLocal: List<String>,
        val conflicts: List<String>,
        val rejectedDeleted: List<String>,
        val tombstonesApplied: Int,
        val awaitingReconciliation: Int,
    )

    /** Outcome of a durable, journalled item deletion. */
    sealed interface DurableDeleteResult {
        /** Server confirmed; item removed and deletion floor recorded. */
        data class Deleted(val serverVersion: Int) : DurableDeleteResult
        /**
         * D-46: the server accepted/confirmed the delete but the local
         * confirmation or reconciliation transaction did not complete. The
         * operation stays unresolved and the next sync retries it; never report
         * this as fully Deleted.
         */
        data class ServerAcceptedPersistencePending(
            val serverVersion: Int,
            val message: String,
        ) : DurableDeleteResult
        /**
         * D-46: server definitively refused, but the local restore/reconcile
         * transaction did not complete. Journal remains for retry; never claim
         * the item is visible/complete until local persistence succeeds.
         */
        data class LocalPersistencePending(val message: String) : DurableDeleteResult
        /** Server definitively refused; the item stays visible. */
        data class Rejected(val status: Int, val message: String) : DurableDeleteResult
        /** Outcome unknown (network). Item stays hidden until the next sync reconciles it. */
        data class Pending(val message: String) : DurableDeleteResult
        /** Nothing was sent: the intent could not be recorded. */
        data class NotStarted(val message: String) : DurableDeleteResult
    }

    private suspend fun requireRoomAuthority(scope: OperationScope) {
        val authority = readAuthorityState(scope)
        check(authority is AuthorityStateResult.Known && authority.state.roomAuthoritative) {
            "Room is not authoritative for this vault (state: $authority)."
        }
    }

    private suspend fun readBookkeepingLocked(scope: OperationScope): RoomBookkeeping {
        val keys = listOf(
            LegacyMigrationMetadata.KNOWN_ITEM_IDS,
            LegacyMigrationMetadata.ITEM_VERSIONS,
            LegacyMigrationMetadata.ITEM_LIVE_VERSIONS,
            LegacyMigrationMetadata.ITEM_DELETED_VERSIONS,
            LegacyMigrationMetadata.ITEM_FORMATS_V2,
        )
        val rows = HashMap<String, String?>()
        for (key in keys) rows[key] = db.syncMetadataDao().find(scope.accountId, scope.vaultId, key)?.value
        return RoomBookkeeping.decode { key -> rows[key] }
    }

    private suspend fun writeBookkeepingLocked(scope: OperationScope, books: RoomBookkeeping) {
        if (!books.isDirty()) return
        val now = clock()
        for ((key, value) in books.encodedRows()) upsertMetadataRow(scope, key, value, now)
        books.markClean()
    }

    /** Load the Room copy of sync bookkeeping. Throws if a row is corrupt (fail closed). */
    suspend fun loadBookkeeping(scope: OperationScope): RoomBookkeeping = withContext(Dispatchers.IO) {
        db.withTransaction { readBookkeepingLocked(scope) }
    }

    /** Persist bookkeeping alone, e.g. when sync stops at an integrity warning. */
    suspend fun saveBookkeeping(scope: OperationScope, books: RoomBookkeeping) = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                requireRoomAuthority(scope)
                writeBookkeepingLocked(scope, books)
            }
        }
    }

    private fun entityFor(scope: OperationScope, item: VaultItem, vaultKey: ByteArray): VaultItemEntity {
        val (ciphertext, nonce) = VaultItemCodec.encrypt(item, vaultKey)
        return VaultItemEntity(
            accountId = scope.accountId,
            vaultId = scope.vaultId,
            itemId = item.id,
            type = item.type,
            ciphertext = ciphertext,
            nonce = nonce,
            format = VaultItemCodec.LOCAL_FORMAT,
            version = item.version,
            folder = item.folder,
            updatedAt = clock(),
        )
    }

    /**
     * Commit one verified server sync in a single transaction: bookkeeping,
     * authenticated tombstones (as deletion floors), and every verified item
     * through the same version policy as [upsertItem].
     *
     * [serverItemIds] is every id the server listed (live and deleted,
     * including ones that failed verification). A local item the server did
     * not list at all gets no deletion floor (D-38); it is flagged for
     * reconciliation instead.
     */
    suspend fun commitServerSync(
        scope: OperationScope,
        vaultKey: ByteArray,
        verifiedItems: List<VaultItem>,
        authenticatedTombstones: Map<String, Int>,
        serverItemIds: Set<String>,
        books: RoomBookkeeping,
        confirmedEpoch: Int,
    ): SyncCommitResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                requireRoomAuthority(scope)
                writeBookkeepingLocked(scope, books)
                val now = clock()
                var tombstonesApplied = 0
                for ((itemId, deletedVersion) in authenticatedTombstones) {
                    if (deletedVersion <= 0) continue
                    if (db.vaultItemDao().deleteIfVersionAtMost(scope.accountId, scope.vaultId, itemId, deletedVersion) > 0) {
                        tombstonesApplied++
                    }
                    recordVersionState(scope.accountId, scope.vaultId, itemId, 0, deletedVersion, confirmedEpoch, now)
                    removeFromReconciliation(scope.accountId, scope.vaultId, itemId)
                }
                var applied = 0
                var unchanged = 0
                val preserved = ArrayList<String>()
                val conflicts = ArrayList<String>()
                val rejected = ArrayList<String>()
                for (item in verifiedItems) {
                    when (upsertItemLocked(entityFor(scope, item, vaultKey), confirmedEpoch, vaultKey)) {
                        ItemUpsertResult.APPLIED -> applied++
                        ItemUpsertResult.IDEMPOTENT -> unchanged++
                        ItemUpsertResult.PRESERVED_LOCAL -> preserved += item.id
                        ItemUpsertResult.CONFLICT -> conflicts += item.id
                        ItemUpsertResult.REJECTED_DELETED -> rejected += item.id
                    }
                }
                val unlisted = db.vaultItemDao()
                    .forScope(scope.accountId, scope.vaultId)
                    .map { it.itemId }
                    .filter { it !in serverItemIds }
                markReconciliationRequired(scope.accountId, scope.vaultId, unlisted)
                faults.beforeCommit("server_sync_commit")
                SyncCommitResult(
                    applied = applied,
                    unchanged = unchanged,
                    preservedLocal = preserved,
                    conflicts = conflicts,
                    rejectedDeleted = rejected,
                    tombstonesApplied = tombstonesApplied,
                    awaitingReconciliation = readReconciliationSet(scope.accountId, scope.vaultId).size,
                )
            }
        }
    }

    /**
     * Record an item the server has just accepted (edit or create), together
     * with its bookkeeping, in one transaction.
     */
    suspend fun recordServerAcceptedItem(
        scope: OperationScope,
        vaultKey: ByteArray,
        item: VaultItem,
        confirmedEpoch: Int,
    ): ItemUpsertResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                requireRoomAuthority(scope)
                val books = readBookkeepingLocked(scope)
                books.noteItemAcceptedVersion(item.id, item.version, formatV2 = true)
                writeBookkeepingLocked(scope, books)
                upsertItemLocked(entityFor(scope, item, vaultKey), confirmedEpoch, vaultKey)
            }
        }
    }

    /**
     * Journalled deletion (the point of D-22 for deletes):
     * INTENT is durable before anything is sent; SUBMITTED is recorded before
     * the network call; the item is hidden from then on. A definitive refusal
     * restores it; an unknown outcome leaves it hidden until the next sync
     * reconciles it via [reconcilePendingDeletions].
     */
    suspend fun deleteItemDurably(
        scope: OperationScope,
        item: VaultItem,
        submit: suspend (operationId: String, payloadHash: String) -> Int,
    ): DurableDeleteResult {
        val operationId = UUID.randomUUID().toString()
        val payloadHash = OperationPayload(
            scope = scope,
            type = OperationType.DELETE_ITEM,
            objectId = item.id,
            parameters = mapOf("item_type" to item.type),
            baseVersion = item.version,
        ).sha256Hex()
        val intent = recordDeletionIntent(scope, operationId, item.id, item.type, item.version, payloadHash)
        if (intent != DeletionIntentResult.Persisted) {
            return DurableDeleteResult.NotStarted("The deletion could not be recorded locally ($intent).")
        }
        inFlightDeletions.add(operationId)
        try {
            return submitRecordedDeletion(operationId, payloadHash, submit)
        } finally {
            inFlightDeletions.remove(operationId)
        }
    }

    private suspend fun submitRecordedDeletion(
        operationId: String,
        payloadHash: String,
        submit: suspend (operationId: String, payloadHash: String) -> Int,
    ): DurableDeleteResult {
        if (markDeletionState(operationId, DeletionState.SUBMITTED) != StateUpdateResult.UPDATED) {
            cancelDeletionBeforeSubmission(operationId, "submission_not_recorded")
            return DurableDeleteResult.NotStarted("The deletion could not be recorded locally.")
        }
        val serverVersion = try {
            submit(operationId, payloadHash)
        } catch (exc: CancellationException) {
            // May or may not have reached the server: stays SUBMITTED for reconciliation.
            throw exc
        } catch (exc: VaultApiException) {
            if (DeletionFailurePolicy.isDefinitiveRefusal(exc.status)) {
                val rejected = rejectDeletionAndRestore(
                    operationId,
                    authoritativeItem = null,
                    reasonCode = "server_refused_${exc.status}",
                    reasonMessage = exc.message ?: "Server refused the deletion.",
                )
                if (rejected != StateUpdateResult.UPDATED && rejected != StateUpdateResult.UNCHANGED) {
                    return DurableDeleteResult.LocalPersistencePending(
                        "The server refused the deletion, but the local record could not be updated ($rejected).",
                    )
                }
                completeDeletionReconciliation(operationId)
                return DurableDeleteResult.Rejected(exc.status, exc.message ?: "Server refused the deletion.")
            }
            return DurableDeleteResult.Pending(exc.message ?: "Deletion outcome unknown.")
        } catch (exc: Exception) {
            return DurableDeleteResult.Pending(exc.message ?: "Deletion outcome unknown.")
        }
        val confirmed = applyDeletionConfirmation(operationId, serverVersion)
        if (confirmed != StateUpdateResult.UPDATED && confirmed != StateUpdateResult.UNCHANGED) {
            // D-46: the server accepted the delete; the journal row remains
            // SUBMITTED/RECONCILIATION_REQUIRED so the next sync retries it.
            return DurableDeleteResult.ServerAcceptedPersistencePending(
                serverVersion,
                "The server deleted this login, but the local confirmation could not be saved ($confirmed).",
            )
        }
        val reconciled = completeDeletionReconciliation(operationId)
        if (reconciled != StateUpdateResult.UPDATED && reconciled != StateUpdateResult.UNCHANGED) {
            return DurableDeleteResult.ServerAcceptedPersistencePending(
                serverVersion,
                "The server deleted this login, but local reconciliation is still pending ($reconciled).",
            )
        }
        return DurableDeleteResult.Deleted(serverVersion)
    }

    /**
     * Settle journalled deletions against an authoritative server listing.
     * Call before [commitServerSync]. Uses only the existing transactional
     * transitions, so every step keeps the D-16/D-19/D-24/D-29 guarantees.
     *
     * - INTENT (never submitted, e.g. process died): cancelled, item reappears.
     * - CONFIRMED/REJECTED: journal row completed.
     * - SUBMITTED/RECONCILIATION_REQUIRED: confirmed if the server shows an
     *   authenticated tombstone above the base version; restored if the server
     *   still lists the item live; otherwise left hidden.
     * - CONFLICT / unknown states: untouched (need resolveDeletionConflict).
     *
     * Operations still being submitted in this process, or recorded at or
     * after the durable [listingSequence] boundary, are skipped: a listing
     * fetched before the server processed a delete would otherwise "restore"
     * a deleted item. The boundary is a persisted monotonic sequence, never
     * the device wall clock (so clock changes cannot affect reconciliation).
     *
     * Returns the number of operations still unresolved.
     */
    suspend fun beginServerListing(scope: OperationScope): Long = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                val current = db.syncMetadataDao()
                    .find(scope.accountId, scope.vaultId, LISTING_SEQUENCE_KEY)
                    ?.value?.toLongOrNull() ?: 0L
                val next = current + 1
                db.syncMetadataDao().upsert(
                    SyncMetadataEntity(
                        accountId = scope.accountId,
                        vaultId = scope.vaultId,
                        metadataKey = LISTING_SEQUENCE_KEY,
                        value = next.toString(),
                        updatedAt = clock(),
                    ),
                )
                next
            }
        }
    }

    suspend fun reconcilePendingDeletions(
        scope: OperationScope,
        vaultKey: ByteArray,
        liveServerItems: Map<String, VaultItem>,
        authenticatedTombstones: Map<String, Int>,
        listingSequence: Long,
    ): Int {
        var unresolved = 0
        for (op in unresolvedDeletions(scope)) {
            if (op.operationId in inFlightDeletions || op.listingSequence >= listingSequence) {
                unresolved++
                continue
            }
            when (deletionStateOrNull(op)) {
                DeletionState.INTENT -> cancelDeletionBeforeSubmission(op.operationId, "never_submitted")
                DeletionState.CONFIRMED,
                DeletionState.REJECTED,
                -> completeDeletionReconciliation(op.operationId)
                DeletionState.SUBMITTED,
                DeletionState.RECONCILIATION_REQUIRED,
                -> {
                    val tombstone = authenticatedTombstones[op.itemId]
                    val live = liveServerItems[op.itemId]
                    when {
                        tombstone != null && tombstone > op.baseVersion -> {
                            applyDeletionConfirmation(op.operationId, tombstone)
                            completeDeletionReconciliation(op.operationId)
                        }
                        live != null && live.version >= op.baseVersion -> {
                            rejectDeletionAndRestore(
                                op.operationId,
                                authoritativeItem = entityFor(scope, live, vaultKey),
                                reasonCode = "server_item_live",
                                reasonMessage = "The server still lists this item.",
                                vaultKey = vaultKey,
                            )
                            completeDeletionReconciliation(op.operationId)
                        }
                        else -> unresolved++
                    }
                }
                else -> unresolved++
            }
        }
        return unresolved
    }

    /**
     * Remove every Room record for a vault scope. Used after key rotation (the
     * old key's scope is dead: its rows are encrypted with a retired key).
     * Storage authority for the scope is removed with it. Signing records are
     * account-scoped (Q-7, [VaultScopeIdentity.forSigning]) and are NOT touched
     * here; the signing clears below only remove rows an earlier development
     * build stored under a vault scope. [forgetAccount] removes everything.
     */
    suspend fun forgetScope(scope: OperationScope) = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                // Delivery attempts reference signing operations; clear them first.
                db.deliveryAttemptDao().clearScope(scope.accountId, scope.vaultId)
                db.signingOperationDao().clearScope(scope.accountId, scope.vaultId)
                db.documentPublicationDao().clearScope(scope.accountId, scope.vaultId)
                db.vaultItemDao().clearScope(scope.accountId, scope.vaultId)
                db.itemVersionRecordDao().clearScope(scope.accountId, scope.vaultId)
                db.deletionOperationDao().clearScope(scope.accountId, scope.vaultId)
                db.syncMetadataDao().clearScope(scope.accountId, scope.vaultId)
            }
        }
    }

    /** Remove every vault record for an account (all scopes). Used after account deletion. */
    suspend fun forgetAccount(accountId: String) = withContext(Dispatchers.IO) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        mutex.withLock {
            db.withTransaction {
                // Delivery attempts reference signing operations; clear them first.
                db.deliveryAttemptDao().clearAccount(accountId)
                db.signingOperationDao().clearAccount(accountId)
                db.documentPublicationDao().clearAccount(accountId)
                db.vaultItemDao().clearAccount(accountId)
                db.itemVersionRecordDao().clearAccount(accountId)
                db.deletionOperationDao().clearAccount(accountId)
                db.syncMetadataDao().clearAccount(accountId)
            }
        }
    }

    /**
     * After this process has retired legacy storage, a brand-new scope (e.g.
     * after key rotation) has no legacy data to migrate. Start it directly on
     * Room through the normal, legal authority transitions in one
     * transaction. Returns true when the scope is (now) Room-authoritative.
     */
    suspend fun initializeRoomNativeScope(scope: OperationScope): Boolean = withContext(Dispatchers.IO) {
        if (!LegacyVaultSource.isRetired()) return@withContext false
        mutex.withLock {
            db.withTransaction {
                val authority = readAuthorityState(scope)
                if (authority is AuthorityStateResult.Known && authority.state.roomAuthoritative) {
                    return@withTransaction true
                }
                if (authority != AuthorityStateResult.NotStarted) return@withTransaction false
                if (db.vaultItemDao().forScope(scope.accountId, scope.vaultId).isNotEmpty()) {
                    return@withTransaction false
                }
                val path = listOf(
                    StorageAuthorityState.NOT_STARTED,
                    StorageAuthorityState.SNAPSHOT_VERIFIED,
                    StorageAuthorityState.ROOM_AUTHORITATIVE,
                    StorageAuthorityState.LEGACY_RETIRED,
                )
                for (index in 1 until path.size) {
                    check(StorageAuthorityStateMachine.canTransition(path[index - 1], path[index])) {
                        "Illegal authority transition ${path[index - 1]} -> ${path[index]}"
                    }
                }
                val now = clock()
                upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_VERSION, LegacyMigrationMetadata.CURRENT_VERSION, now)
                upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_ITEM_COUNT, "0", now)
                upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_VERIFIED, LegacyMigrationMetadata.CURRENT_VERSION, now)
                upsertMetadataRow(
                    scope,
                    LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE,
                    StorageAuthorityState.LEGACY_RETIRED.name,
                    now,
                )
                true
            }
        }
    }

    // =====================================================================
    // D-22: durable signing journal used by DocumentsActivity.
    // =====================================================================

    sealed interface DurableSignResult {
        /** Signed with full result metadata recorded (SIGNED). */
        data class Signed(val response: SignResponse) : DurableSignResult
        /** Server returned success but without result metadata; recorded as PROCESSING. */
        data class AcceptedWithoutResult(val response: SignResponse) : DurableSignResult
        /**
         * D-46: the server accepted the signing, but the local transaction that
         * records the result/delivery did not complete. The operation is marked
         * for reconciliation (or left for the server status query) and must
         * never be reported as fully Signed/Confirmed.
         */
        data class ServerAcceptedPersistencePending(
            val response: SignResponse,
            val message: String,
        ) : DurableSignResult
        /** D-46: server outcome known but local journal update failed; retry later. */
        data class LocalPersistencePending(val message: String) : DurableSignResult
        /** Server definitively refused; nothing was signed (FAILED). */
        data class Refused(val status: Int, val message: String) : DurableSignResult
        /** Outcome unknown (network): RECONCILIATION_REQUIRED, never auto-resubmitted. */
        data class Unknown(val message: String) : DurableSignResult
        /** The record could not be written, so nothing was sent. */
        data class NotStarted(val message: String) : DurableSignResult
    }

    private fun signingPayloadHash(
        scope: OperationScope,
        documentDigest: String,
        photoDigest: String,
        title: String,
        location: String,
    ): String = OperationPayload(
        scope = scope,
        type = OperationType.SIGN_DOCUMENT,
        objectId = documentDigest,
        contentDigests = mapOf("document" to documentDigest, "photo" to photoDigest),
        parameters = mapOf("title" to title, "location" to location),
    ).sha256Hex()

    /**
     * Earlier signings of the same document bytes in this scope that did not
     * definitively fail. A non-empty result means signing again could produce
     * a duplicate signature; the user must decide (contract P1-19).
     */
    suspend fun priorSignings(scope: OperationScope, documentDigest: String): List<PriorSigning> =
        withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        migrateSigningScopesLocked(scope)
                        db.signingOperationDao()
                            .forScope(scope.accountId, scope.vaultId)
                            .filter {
                                it.documentDigest == documentDigest &&
                                    it.signingState != SigningState.FAILED.name &&
                                    it.userDecision != USER_DECISION_SIGN_AGAIN
                            }
                            .map { PriorSigning(it.operationId, it.signingState, it.documentId, it.createdAt) }
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            }
        }

    /**
     * D-52: pre-Q-7 development builds stored signing rows under the vault-key
     * scope. When the account signing scope is used, move those rows to
     * `signing:v1` (operation id is the primary key, so no collisions).
     */
    private suspend fun migrateSigningScopesLocked(scope: OperationScope) {
        if (scope.vaultId != VaultScopeIdentity.SIGNING_VAULT_ID) return
        db.signingOperationDao().migrateScopesToAccount(scope.accountId, scope.vaultId)
    }

    /**
     * D-45: record the user's explicit SIGN_AGAIN decision on an unresolved
     * signing while preserving its original RECONCILIATION_REQUIRED outcome.
     * The new operation id is stored as [replacement_operation] in the SAME
     * transaction that creates the replacement, so a process kill cannot
     * leave the decision and the replacement out of sync.
     */
    private suspend fun recordUserSignAgainLocked(
        operation: SigningOperationEntity,
        priorDocumentDigest: String,
        now: Long,
    ) {
        migrateSigningScopesLocked(
            OperationScope(operation.accountId, operation.vaultId),
        )
        val rows = db.signingOperationDao()
            .forScope(operation.accountId, operation.vaultId)
            .filter {
                it.operationId != operation.operationId &&
                    it.documentDigest == priorDocumentDigest &&
                    it.signingState != SigningState.SIGNED.name &&
                    it.signingState != SigningState.FAILED.name &&
                    it.userDecision == null
            }
        for (prior in rows) {
            db.signingOperationDao().upsert(
                prior.copy(
                    userDecision = USER_DECISION_SIGN_AGAIN,
                    replacementOperation = operation.operationId,
                    decisionTimestamp = now,
                    updatedAt = now,
                ),
            )
        }
    }

    /**
     * PREPARED is durable before the upload starts. A server answer moves it to
     * PROCESSING and, with full result metadata, SIGNED. A definite refusal is
     * FAILED. Anything else is RECONCILIATION_REQUIRED and is never retried
     * automatically. Delivery (email) is recorded separately and never causes
     * a re-sign.
     */
    suspend fun signDocumentDurably(
        scope: OperationScope,
        documentDigest: String,
        photoDigest: String,
        title: String,
        location: String,
        userConfirmedSignAgain: Boolean = false,
        submit: suspend (operationId: String, payloadHash: String) -> JSONObject,
    ): DurableSignResult {
        val operationId = UUID.randomUUID().toString()
        val payloadHash = signingPayloadHash(scope, documentDigest, photoDigest, title, location)
        val now = clock()
        val created = createSigningOperation(
            SigningOperationEntity(
                operationId = operationId,
                accountId = scope.accountId,
                vaultId = scope.vaultId,
                payloadHash = payloadHash,
                documentDigest = documentDigest,
                photoDigest = photoDigest,
                // No plaintext title or filename is stored locally.
                encryptedMetadata = "",
                signingState = SigningState.PREPARED.name,
                deliveryState = DeliveryState.NOT_REQUESTED.name,
                createdAt = now,
                updatedAt = now,
            ),
            priorDocumentDigest = documentDigest,
            userConfirmedSignAgain = userConfirmedSignAgain,
        )
        if (created != SigningCreateResult.Persisted) {
            return DurableSignResult.NotStarted("The signing record could not be saved locally ($created).")
        }
        val json = try {
            submit(operationId, payloadHash)
        } catch (exc: CancellationException) {
            withContext(NonCancellable) {
                updateSigningState(operationId, SigningState.RECONCILIATION_REQUIRED, "cancelled_during_submit", null)
            }
            throw exc
        } catch (exc: VaultApiException) {
            val message = exc.message ?: "The server refused to sign the document."
            if (SigningFailurePolicy.isDefinitiveRefusal(exc.status)) {
                val updated = updateSigningState(operationId, SigningState.FAILED, "server_refused_${exc.status}", message)
                if (updated != StateUpdateResult.UPDATED && updated != StateUpdateResult.UNCHANGED) {
                    return DurableSignResult.LocalPersistencePending(
                        "The server refused the signing, but the local record could not be updated ($updated). Nothing was signed.",
                    )
                }
                return DurableSignResult.Refused(exc.status, message)
            }
            val updated = updateSigningState(
                operationId,
                SigningState.RECONCILIATION_REQUIRED,
                "server_status_${exc.status}",
                message,
            )
            if (updated != StateUpdateResult.UPDATED && updated != StateUpdateResult.UNCHANGED) {
                return DurableSignResult.LocalPersistencePending(
                    "The signing outcome is unknown and the local record could not be updated ($updated). Check your documents before signing again.",
                )
            }
            return DurableSignResult.Unknown(message)
        } catch (exc: Exception) {
            val message = exc.message ?: "The signing outcome is unknown."
            val updated = updateSigningState(
                operationId,
                SigningState.RECONCILIATION_REQUIRED,
                "transport_failure",
                message,
            )
            if (updated != StateUpdateResult.UPDATED && updated != StateUpdateResult.UNCHANGED) {
                return DurableSignResult.LocalPersistencePending(
                    "The signing outcome is unknown and the local record could not be updated ($updated). Check your documents before signing again.",
                )
            }
            return DurableSignResult.Unknown(message)
        }
        val response = SignResponse.parse(json)
        if (!response.hasResult) {
            // One transition carrying the reason (a same-state update records nothing).
            val updated = updateSigningState(
                operationId,
                SigningState.PROCESSING,
                "result_metadata_missing",
                "The server accepted the document but did not return the signed result details.",
            )
            return when (updated) {
                StateUpdateResult.UPDATED, StateUpdateResult.UNCHANGED ->
                    DurableSignResult.AcceptedWithoutResult(response)
                else -> DurableSignResult.ServerAcceptedPersistencePending(
                    response,
                    "The signing request was accepted, but local confirmation could not be saved ($updated).",
                )
            }
        }
        // D-46: signing state + result metadata + delivery state commit in one
        // Room transaction, and every transition result is checked.
        val persisted = persistSigningOutcome(operationId, response)
        if (persisted == StateUpdateResult.UPDATED || persisted == StateUpdateResult.UNCHANGED) {
            return DurableSignResult.Signed(response)
        }
        // Schedule reconciliation: leave the durable row in a state the next
        // sync/status query can resolve rather than claiming it is signed.
        withContext(NonCancellable) {
            updateSigningState(
                operationId,
                SigningState.RECONCILIATION_REQUIRED,
                "server_accepted_local_persistence_pending",
                "The server accepted the signing, but the local result could not be saved ($persisted).",
            )
        }
        return DurableSignResult.ServerAcceptedPersistencePending(
            response,
            "The signing request was accepted, but local confirmation could not be saved ($persisted) and will be reconciled.",
        )
    }

    /**
     * D-47 / contract 1.2: reconcile unresolved signing operations against the
     * authoritative server status query. Returns the number still unresolved.
     * Never resubmits the signing; only adopts a terminal server outcome.
     */
    suspend fun reconcilePendingSignings(
        scope: OperationScope,
        lookup: suspend (operationId: String) -> JSONObject?,
    ): Int = withContext(Dispatchers.IO) {
        val pending = db.signingOperationDao()
            .forScope(scope.accountId, scope.vaultId)
            .filter {
                val delivery = runCatching { DeliveryState.valueOf(it.deliveryState) }.getOrNull()
                it.signingState == SigningState.RECONCILIATION_REQUIRED.name ||
                    it.signingState == SigningState.PROCESSING.name ||
                    (it.signingState == SigningState.SIGNED.name &&
                        (delivery == DeliveryState.QUEUED ||
                            delivery == DeliveryState.SENDING ||
                            delivery == DeliveryState.DELIVERY_UNKNOWN))
            }
        var unresolved = 0
        for (op in pending) {
            val status = try {
                lookup(op.operationId)
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                null
            }
            if (status == null) {
                unresolved++
                continue
            }
            val state = status.optString("signing_state")
                .ifBlank { status.optString("state") }
                .uppercase(java.util.Locale.ROOT)
            when (state) {
                "SIGNED" -> {
                    val current = db.signingOperationDao().find(op.operationId)
                    val resultJson = status.optJSONObject("result")
                    val response = resultJson?.let { SignResponse.parse(it) }
                    var signed = current?.signingState == SigningState.SIGNED.name
                    if (response != null && response.hasResult) {
                        val updated = persistSigningOutcome(op.operationId, response)
                        if (updated == StateUpdateResult.UPDATED || updated == StateUpdateResult.UNCHANGED) {
                            signed = true
                        } else {
                            unresolved++
                            continue
                        }
                    }
                    if (!signed) {
                        unresolved++
                        continue
                    }
                    if (pickStatusString(status, "delivery_state").isNotEmpty()) {
                        val deliveryUpdate = reconcileSigningDelivery(op.operationId, status)
                        if (deliveryUpdate != StateUpdateResult.UPDATED &&
                            deliveryUpdate != StateUpdateResult.UNCHANGED
                        ) {
                            unresolved++
                            continue
                        }
                    }
                    val finalRow = db.signingOperationDao().find(op.operationId)
                    val finalDelivery = finalRow?.deliveryState?.let {
                        runCatching { DeliveryState.valueOf(it) }.getOrNull()
                    }
                    if (finalRow == null || finalRow.signingState != SigningState.SIGNED.name ||
                        finalDelivery == DeliveryState.QUEUED ||
                        finalDelivery == DeliveryState.SENDING ||
                        finalDelivery == DeliveryState.DELIVERY_UNKNOWN
                    ) {
                        unresolved++
                    }
                }
                "FAILED", "REJECTED" -> {
                    val code = status.optString("error_code").ifBlank { "server_reported_failed" }
                    val message = status.optString("reason").ifBlank { "The server reported that the signing failed." }
                    val updated = updateSigningState(op.operationId, SigningState.FAILED, code, message)
                    if (updated != StateUpdateResult.UPDATED && updated != StateUpdateResult.UNCHANGED) {
                        unresolved++
                    }
                }
                "PROCESSING" -> unresolved++
                else -> unresolved++
            }
        }
        unresolved
    }

    /**
     * D-46: persist a complete signing result in ONE transaction: SIGNED state,
     * documentId/resultHash/verifyUrl, and the delivery outcome/id/attempt.
     * Either all of it commits or none of it does.
     */
    suspend fun persistSigningOutcome(
        operationId: String,
        response: SignResponse,
    ): StateUpdateResult {
        if (!response.hasResult) return StateUpdateResult.REJECTED_REGRESSION
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val existing = db.signingOperationDao().find(operationId)
                            ?: return@withTransaction StateUpdateResult.NOT_FOUND
                        val current = SigningState.valueOf(existing.signingState)
                        val now = clock()
                        var row = existing
                        val alreadySigned = current == SigningState.SIGNED
                        if (alreadySigned) {
                            val same = existing.documentId == response.documentId &&
                                existing.resultHash == response.resultHash &&
                                existing.verifyUrl == response.verifyUrl
                            if (!same) return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        } else {
                            val canComplete = when (current) {
                                SigningState.PREPARED ->
                                    SigningStateMachine.canTransition(SigningState.PREPARED, SigningState.PROCESSING) &&
                                        SigningStateMachine.canTransition(SigningState.PROCESSING, SigningState.SIGNED)
                                SigningState.PROCESSING,
                                SigningState.RECONCILIATION_REQUIRED,
                                -> SigningStateMachine.canTransition(current, SigningState.SIGNED)
                                else -> false
                            }
                            if (!canComplete) return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            row = row.copy(
                                signingState = SigningState.SIGNED.name,
                                documentId = response.documentId,
                                resultHash = response.resultHash,
                                verifyUrl = response.verifyUrl,
                                updatedAt = now,
                            )
                        }
                        var deliveryUpdated = false
                        val deliveryTarget = parseDeliveryState(response.deliveryState)
                            ?: when (response.emailed) {
                                true -> DeliveryState.ACCEPTED
                                false -> DeliveryState.FAILED
                                null -> null
                            }
                        var deliveryAttemptId: String? = null
                        var deliveryReasonCode: String? = null
                        if (deliveryTarget != null) {
                            val currentDelivery = DeliveryState.valueOf(existing.deliveryState)
                            val incomingDeliveryId = response.deliveryId?.takeIf { it.isNotBlank() }
                            val existingDeliveryId = existing.deliveryId
                            val newAttemptAfterFailure =
                                existingDeliveryId != null &&
                                    incomingDeliveryId != null &&
                                    incomingDeliveryId != existingDeliveryId &&
                                    currentDelivery == DeliveryState.FAILED
                            val deliveryId = when {
                                existingDeliveryId != null &&
                                    incomingDeliveryId != null &&
                                    existingDeliveryId != incomingDeliveryId -> {
                                    if (newAttemptAfterFailure) incomingDeliveryId
                                    else return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                                }
                                existingDeliveryId != null -> existingDeliveryId
                                incomingDeliveryId != null -> incomingDeliveryId
                                else -> "local-$operationId"
                            }
                            val incomingProvider = response.providerMessageId?.takeIf { it.isNotBlank() }
                            if (existing.providerMessageId != null && incomingProvider != null &&
                                existing.providerMessageId != incomingProvider
                            ) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            val providerId = existing.providerMessageId ?: incomingProvider
                            val idChanged = existingDeliveryId != deliveryId
                            val stateChanged = currentDelivery != deliveryTarget
                            if (stateChanged && !newAttemptAfterFailure &&
                                !DeliveryStateMachine.canTransition(currentDelivery, deliveryTarget)
                            ) {
                                return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                            }
                            if (stateChanged) {
                                deliveryReasonCode = when (deliveryTarget) {
                                    DeliveryState.FAILED -> "server_reported_not_emailed"
                                    DeliveryState.DELIVERY_UNKNOWN -> "server_reported_delivery_unknown"
                                    else -> existing.reasonCode
                                }
                            }
                            if (stateChanged || idChanged || providerId != existing.providerMessageId) {
                                row = row.copy(
                                    deliveryState = deliveryTarget.name,
                                    deliveryId = deliveryId,
                                    providerMessageId = providerId,
                                    reasonCode = deliveryReasonCode ?: existing.reasonCode,
                                    updatedAt = now,
                                )
                                deliveryUpdated = true
                                deliveryAttemptId = deliveryId
                            }
                        }
                        val changed = row != existing
                        if (changed) {
                            db.signingOperationDao().upsert(row)
                            if (deliveryUpdated && deliveryTarget != null && deliveryAttemptId != null) {
                                recordDeliveryAttempt(
                                    operationId,
                                    deliveryAttemptId,
                                    deliveryTarget,
                                    row.providerMessageId,
                                    deliveryReasonCode ?: row.reasonCode,
                                    existing.reasonMessage,
                                    now,
                                )
                            }
                        }
                        faults.beforeCommit("signing_outcome")
                        if (changed) StateUpdateResult.UPDATED else StateUpdateResult.UNCHANGED
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                StateUpdateResult.PERSISTENCE_FAILED
            }
        }
    }

    private fun parseDeliveryState(raw: String?): DeliveryState? {
        val value = raw?.trim()?.uppercase(java.util.Locale.ROOT) ?: return null
        if (value.isEmpty()) return null
        return runCatching { DeliveryState.valueOf(value) }.getOrNull()
    }

    private fun pickStatusString(status: JSONObject, key: String): String {
        for (source in listOfNotNull(status, status.optJSONObject("result"))) {
            if (source.has(key) && !source.isNull(key)) {
                val value = source.optString(key, "").trim()
                if (value.isNotEmpty()) return value
            }
        }
        return ""
    }

    /**
     * Reconcile only the delivery axis from an authoritative signing-status
     * response. Signing is already SIGNED and is never changed here. A new
     * delivery ID is accepted only after a definitive FAILED outcome (a server
     * retry started a new attempt); DELIVERY_UNKNOWN can only resolve to
     * ACCEPTED or FAILED.
     */
    suspend fun reconcileSigningDelivery(
        operationId: String,
        status: JSONObject,
    ): StateUpdateResult = withContext(Dispatchers.IO) {
        val target = parseDeliveryState(pickStatusString(status, "delivery_state"))
            ?: return@withContext StateUpdateResult.UNCHANGED
        try {
            mutex.withLock {
                db.withTransaction {
                    val existing = db.signingOperationDao().find(operationId)
                        ?: return@withTransaction StateUpdateResult.NOT_FOUND
                    if (existing.signingState != SigningState.SIGNED.name) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    val current = DeliveryState.valueOf(existing.deliveryState)
                    val incomingDeliveryId = pickStatusString(status, "delivery_id")
                        .ifBlank { null }
                    val incomingProvider = pickStatusString(status, "provider_message_id")
                        .ifBlank { null }
                    val newAttemptAfterFailure =
                        existing.deliveryId != null &&
                            incomingDeliveryId != null &&
                            incomingDeliveryId != existing.deliveryId &&
                            current == DeliveryState.FAILED
                    if (existing.deliveryId != null && incomingDeliveryId != null &&
                        incomingDeliveryId != existing.deliveryId && !newAttemptAfterFailure
                    ) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    if (existing.providerMessageId != null && incomingProvider != null &&
                        existing.providerMessageId != incomingProvider
                    ) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    val deliveryId = existing.deliveryId
                        ?: incomingDeliveryId
                        ?: if (target != DeliveryState.NOT_REQUESTED) "local-$operationId" else null
                    val providerId = existing.providerMessageId ?: incomingProvider
                    val stateChanged = current != target
                    if (stateChanged && !newAttemptAfterFailure &&
                        !DeliveryStateMachine.canTransition(current, target)
                    ) {
                        return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                    }
                    val idChanged = existing.deliveryId != deliveryId
                    val providerChanged = existing.providerMessageId != providerId
                    if (!stateChanged && !idChanged && !providerChanged) {
                        return@withTransaction StateUpdateResult.UNCHANGED
                    }
                    val reasonCode = when (target) {
                        DeliveryState.FAILED -> "server_reported_delivery_failed"
                        DeliveryState.DELIVERY_UNKNOWN -> "server_reported_delivery_unknown"
                        else -> existing.reasonCode
                    }
                    val now = clock()
                    val row = existing.copy(
                        deliveryState = target.name,
                        deliveryId = deliveryId,
                        providerMessageId = providerId,
                        reasonCode = reasonCode,
                        updatedAt = now,
                    )
                    db.signingOperationDao().upsert(row)
                    if (!deliveryId.isNullOrBlank()) {
                        recordDeliveryAttempt(
                            operationId,
                            deliveryId,
                            target,
                            providerId,
                            reasonCode,
                            existing.reasonMessage,
                            now,
                        )
                    }
                    faults.beforeCommit("delivery_state")
                    StateUpdateResult.UPDATED
                }
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (_: Exception) {
            StateUpdateResult.PERSISTENCE_FAILED
        }
    }

    suspend fun createSigningOperation(
        operation: SigningOperationEntity,
        priorDocumentDigest: String? = null,
        userConfirmedSignAgain: Boolean = false,
    ): SigningCreateResult =
        withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        migrateSigningScopesLocked(
                            OperationScope(operation.accountId, operation.vaultId),
                        )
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
                        if (userConfirmedSignAgain && priorDocumentDigest != null) {
                            recordUserSignAgainLocked(operation, priorDocumentDigest, clock())
                        }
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
                    // D-30: asynchronous outcome callbacks must identify the exact
                    // attempt they belong to; a delayed callback cannot be attached
                    // to whatever attempt happens to be current.
                    val outcomeCallback = target == DeliveryState.ACCEPTED ||
                        target == DeliveryState.DELIVERY_UNKNOWN ||
                        target == DeliveryState.FAILED
                    if (outcomeCallback) {
                        if (deliveryId.isNullOrBlank()) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
                        val established = existing.deliveryId
                        if (established != null && established != deliveryId) {
                            return@withTransaction StateUpdateResult.REJECTED_REGRESSION
                        }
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
                        // D-30: a delivery ID used by any earlier attempt is immutable
                        // history and cannot be reused for a new attempt.
                        if (db.deliveryAttemptDao().find(operationId, newDeliveryId) != null) {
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

    private fun fileDigestMatches(localPath: String, expectedDigest: String): Boolean {
        if (expectedDigest.isBlank()) return false
        val file = File(localPath)
        if (!file.isFile) return false
        val actual = runCatching { FileDigest.sha256Hex(file) }.getOrNull() ?: return false
        return actual.equals(expectedDigest, ignoreCase = true)
    }

    /**
     * D-26/D-55: revision-guarded publication of a completed download.
     *
     * The caller downloads to a unique temp file and supplies an immutable,
     * revision-specific [localPath]. The validated file is persisted at that
     * path before the database reference commits. If the process dies between
     * file publication and commit, the previous revision record and its file
     * remain intact; the new file is unreferenced and can be cleaned later.
     * [publishFile] is never asked to overwrite a committed revision's path.
     */
    suspend fun publishDownloadedDocument(
        scope: OperationScope,
        documentId: String,
        revision: Int,
        authoritativeRevision: Int,
        digest: String,
        localPath: String,
        publishFile: () -> Unit,
    ): PublicationResult = withContext(Dispatchers.IO) {
        if (revision <= 0) return@withContext PublicationResult.PersistenceFailed(
            IllegalArgumentException("Document revision must be positive."),
        )
        if (!DocumentIdentifierPolicy.isValid(documentId)) return@withContext PublicationResult.PersistenceFailed(
            IllegalArgumentException("Invalid document identifier."),
        )
        if (digest.isBlank()) return@withContext PublicationResult.PersistenceFailed(
            IllegalArgumentException("Document digest must not be blank."),
        )
        try {
            mutex.withLock {
                db.withTransaction {
                    if (authoritativeRevision > revision) {
                        return@withTransaction PublicationResult.Superseded
                    }
                    val existing = db.documentPublicationDao()
                        .find(scope.accountId, scope.vaultId, documentId)
                    when (DocumentRevisionPolicy.decide(existing?.revision, revision, existing?.contentDigest, digest)) {
                        PublicationDecision.Superseded -> PublicationResult.Superseded
                        PublicationDecision.DigestConflict -> PublicationResult.DigestConflict
                        PublicationDecision.Publish -> {
                            if (existing != null && existing.localPath == localPath) {
                                throw IllegalStateException(
                                    "Document publication path must be revision-specific.",
                                )
                            }
                            // D-55: the immutable file is written before the DB
                            // reference commits. A crash here leaves the old
                            // committed file and record untouched.
                            publishFile()
                            if (!fileDigestMatches(localPath, digest)) {
                                throw IllegalStateException(
                                    "Published document digest did not match the validated download.",
                                )
                            }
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
                        PublicationDecision.Idempotent -> {
                            val current = existing ?: throw IllegalStateException(
                                "Document publication record disappeared.",
                            )
                            if (current.localPath == localPath) {
                                // Never trust existence alone: a damaged file must
                                // be repaired from the validated incoming download
                                // before it can be offered for forwarding.
                                if (!fileDigestMatches(localPath, digest)) {
                                    publishFile()
                                    if (!fileDigestMatches(localPath, digest)) {
                                        throw IllegalStateException(
                                            "Published document digest did not match the validated download.",
                                        )
                                    }
                                }
                                PublicationResult.Idempotent
                            } else {
                                // Migrate a legacy/mutable path to the immutable
                                // revision path. Writing the new path cannot touch
                                // the old committed file if the process dies.
                                if (!fileDigestMatches(localPath, digest)) {
                                    publishFile()
                                    if (!fileDigestMatches(localPath, digest)) {
                                        throw IllegalStateException(
                                            "Published document digest did not match the validated download.",
                                        )
                                    }
                                }
                                db.documentPublicationDao().upsert(
                                    current.copy(localPath = localPath, updatedAt = clock()),
                                )
                                faults.beforeCommit("document_publish")
                                PublicationResult.Idempotent
                            }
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

    /** D-55: resolve the committed publication and verify the physical file digest before sharing. */
    suspend fun resolvePublishedDocument(
        scope: OperationScope,
        documentId: String,
    ): PublishedDocumentResolution = withContext(Dispatchers.IO) {
        val record = db.documentPublicationDao().find(scope.accountId, scope.vaultId, documentId)
            ?: return@withContext PublishedDocumentResolution.NotFound
        val file = File(record.localPath)
        if (!file.isFile) {
            return@withContext PublishedDocumentResolution.IntegrityFailure(
                "The committed document file is missing.",
            )
        }
        val actual = runCatching { FileDigest.sha256Hex(file) }.getOrNull()
            ?: return@withContext PublishedDocumentResolution.IntegrityFailure(
                "The committed document file could not be read.",
            )
        if (!actual.equals(record.contentDigest, ignoreCase = true)) {
            return@withContext PublishedDocumentResolution.IntegrityFailure(
                "The committed document file does not match its recorded digest.",
            )
        }
        PublishedDocumentResolution.Verified(record.localPath, record.revision, record.contentDigest)
    }

    /** All publication references for an account, across legacy and account scopes (cleanup safety). */
    suspend fun publishedDocuments(scope: OperationScope): List<DocumentPublicationEntity> =
        withContext(Dispatchers.IO) {
            db.documentPublicationDao().forScope(scope.accountId, scope.vaultId)
        }

    suspend fun publishedDocumentsForAccount(accountId: String): List<DocumentPublicationEntity> =
        withContext(Dispatchers.IO) {
            db.documentPublicationDao().forAccount(accountId)
        }

    /**
     * Every committed publication path on this device, for every account.
     * Startup cleanup walks the whole signed-documents tree, so it must keep
     * files referenced by any account, not only the one currently signed in.
     */
    suspend fun allPublishedDocumentPaths(): Set<String> =
        withContext(Dispatchers.IO) {
            db.documentPublicationDao().allLocalPaths().toSet()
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

    /**
     * True once a legacy snapshot has been verified at least once. This does
     * NOT mean Room is authoritative (D-32); use [authorityState] for that.
     */
    suspend fun migrationVerified(scope: OperationScope): Boolean =
        withContext(Dispatchers.IO) {
            db.syncMetadataDao()
                .find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.MIGRATION_VERIFIED)
                ?.value == LegacyMigrationMetadata.CURRENT_VERSION
        }

    suspend fun authorityState(scope: OperationScope): AuthorityStateResult =
        withContext(Dispatchers.IO) { readAuthorityState(scope) }

    private suspend fun readAuthorityState(scope: OperationScope): AuthorityStateResult {
        val raw = db.syncMetadataDao()
            .find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE)
            ?.value
            ?: return AuthorityStateResult.NotStarted
        val state = runCatching { StorageAuthorityState.valueOf(raw) }.getOrNull()
            ?: return AuthorityStateResult.Corrupt(raw)
        return AuthorityStateResult.Known(state)
    }

    private suspend fun upsertMetadataRow(
        scope: OperationScope,
        key: String,
        value: String,
        now: Long,
    ) {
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

    /**
     * D-35: when the caller supplies the legacy source revision captured with
     * the snapshot, abort before commit if the source changed meanwhile.
     * Callers that pass null (direct repository tests) skip the process gate.
     */
    private inline fun checkSourceRevision(expected: Long?, onChanged: () -> Nothing) {
        if (expected != null && LegacyVaultSource.currentRevision() != expected) onChanged()
    }

    /** Decrypt and compare every stored Room item with the expected snapshot. */
    private suspend fun verifyStoredItems(
        scope: OperationScope,
        vaultKey: ByteArray,
        expected: Map<String, VaultItem>,
    ): String? {
        val stored = db.vaultItemDao().forScope(scope.accountId, scope.vaultId)
        if (stored.size != expected.size) {
            return "Expected ${expected.size} items in the store but found ${stored.size}."
        }
        val seen = HashSet<String>(stored.size)
        for (entity in stored) {
            val expectedItem = expected[entity.itemId]
                ?: return "Store contains unexpected item ${entity.itemId}."
            if (!seen.add(entity.itemId)) {
                return "Store contains duplicate item ${entity.itemId}."
            }
            val decoded = try {
                VaultItemCodec.decode(entity, vaultKey)
            } catch (exc: Exception) {
                return "Stored item ${entity.itemId} could not be verified: ${exc.message}"
            }
            if (decoded != expectedItem) {
                return "Stored item ${entity.itemId} does not match the expected content."
            }
        }
        return null
    }

    /**
     * FIRST PHASE — verify a legacy snapshot into Room without claiming
     * authority. Legacy storage remains authoritative (D-32).
     *
     * Re-running after a verified snapshot:
     * - identical snapshot digest -> AlreadyVerified;
     * - changed snapshot digest -> marks CUTOVER_PENDING without altering the
     *   verified snapshot (the final merge is done by [cutoverLegacySnapshot]).
     *
     * All writes (items, version records, metadata and authority state) commit
     * together or roll back completely.
     */
    suspend fun migrateLegacySnapshot(
        scope: OperationScope,
        vaultKey: ByteArray,
        snapshot: LegacyVaultSnapshot,
        sourceRevision: Long? = null,
    ): MigrationResult {
        if (vaultKey.size != 32) {
            return MigrationResult.InvalidSnapshot("Vault key must be 32 bytes.")
        }
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val authority = readAuthorityState(scope)
                        if (authority is AuthorityStateResult.Corrupt) {
                            throw MigrationAbort(
                                MigrationResult.VerificationFailed(
                                    "Unrecognised storage authority state '${authority.raw}'.",
                                ),
                            )
                        }
                        val state = (authority as? AuthorityStateResult.Known)?.state
                            ?: StorageAuthorityState.NOT_STARTED
                        if (state.roomAuthoritative) {
                            return@withTransaction MigrationResult.AlreadyAuthoritative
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

                        val digest = LegacySnapshotDigest.compute(snapshot)
                        val now = clock()
                        if (state == StorageAuthorityState.SNAPSHOT_VERIFIED ||
                            state == StorageAuthorityState.CUTOVER_PENDING
                        ) {
                            val storedDigest = db.syncMetadataDao()
                                .find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.MIGRATION_SNAPSHOT_DIGEST)
                                ?.value
                            if (state == StorageAuthorityState.SNAPSHOT_VERIFIED && storedDigest == digest) {
                                return@withTransaction MigrationResult.AlreadyVerified
                            }
                            val pendingDigest = db.syncMetadataDao()
                                .find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.MIGRATION_PENDING_DIGEST)
                                ?.value
                            if (state == StorageAuthorityState.CUTOVER_PENDING && pendingDigest == digest) {
                                return@withTransaction MigrationResult.CutoverPending(digest)
                            }
                            if (!StorageAuthorityStateMachine.canTransition(
                                    state,
                                    StorageAuthorityState.CUTOVER_PENDING,
                                ) && state != StorageAuthorityState.CUTOVER_PENDING
                            ) {
                                throw MigrationAbort(
                                    MigrationResult.VerificationFailed(
                                        "Storage authority state $state cannot enter cutover.",
                                    ),
                                )
                            }
                            checkSourceRevision(sourceRevision) { throw MigrationAbort(MigrationResult.SourceChanged) }
                            upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_PENDING_DIGEST, digest, now)
                            upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_SOURCE_REVISION, (sourceRevision ?: 0L).toString(), now)
                            upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_CUTOVER_DETECTED_AT, now.toString(), now)
                            upsertMetadataRow(
                                scope,
                                LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE,
                                StorageAuthorityState.CUTOVER_PENDING.name,
                                now,
                            )
                            faults.beforeCommit("legacy_cutover_pending")
                            return@withTransaction MigrationResult.CutoverPending(digest)
                        }

                        // Initial import (NOT_STARTED or recovery from IMPORTING).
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
                            recordVersionState(
                                accountId = scope.accountId,
                                vaultId = scope.vaultId,
                                itemId = item.id,
                                liveVersion = item.version,
                                deletedVersion = 0,
                                epoch = snapshot.metadata.vaultEpoch,
                                now = now,
                            )
                            faults.afterWriteBeforeCommit("legacy_migration_item")
                        }
                        // D-38: an item missing from the cache is NOT assumed deleted.
                        // Only authoritative evidence creates a deletion floor.
                        val journalDeletions = confirmedJournalDeletions(scope)
                        val needsReconciliation = mutableListOf<String>()
                        for ((itemId, recordedVersion) in snapshot.metadata.itemVersions) {
                            if (distinct.containsKey(itemId) || recordedVersion <= 0) continue
                            val knownFloor = db.itemVersionRecordDao()
                                .find(scope.accountId, scope.vaultId, itemId)
                                ?.highestDeletedVersion ?: 0
                            if (knownFloor >= recordedVersion) continue // already settled
                            when (
                                val evidence = AbsentItemClassifier.classify(
                                    itemId = itemId,
                                    legacyDeletedVersions = snapshot.metadata.itemDeletedVersions,
                                    legacyLiveVersions = snapshot.metadata.itemLiveVersions,
                                    confirmedJournalDeletedVersion = journalDeletions[itemId],
                                )
                            ) {
                                is AbsentItemEvidence.ConfirmedDeletion -> recordVersionState(
                                    accountId = scope.accountId,
                                    vaultId = scope.vaultId,
                                    itemId = itemId,
                                    liveVersion = evidence.lastLiveVersion,
                                    deletedVersion = evidence.deletedVersion,
                                    epoch = snapshot.metadata.vaultEpoch,
                                    now = now,
                                )
                                is AbsentItemEvidence.ReconciliationRequired -> {
                                    recordVersionState(
                                        accountId = scope.accountId,
                                        vaultId = scope.vaultId,
                                        itemId = itemId,
                                        liveVersion = evidence.lastKnownLiveVersion,
                                        deletedVersion = 0,
                                        epoch = snapshot.metadata.vaultEpoch,
                                        now = now,
                                    )
                                    needsReconciliation += itemId
                                }
                            }
                        }
                        markReconciliationRequired(scope.accountId, scope.vaultId, needsReconciliation)
                        verifyStoredItems(scope, vaultKey, distinct)?.let { detail ->
                            throw MigrationAbort(MigrationResult.VerificationFailed(detail))
                        }

                        checkSourceRevision(sourceRevision) { throw MigrationAbort(MigrationResult.SourceChanged) }
                        for ((key, value) in LegacyMetadataCodec.encodeMetadata(snapshot.metadata).toSortedMap()) {
                            upsertMetadataRow(scope, key, value, now)
                        }
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_VERSION, LegacyMigrationMetadata.CURRENT_VERSION, now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_ITEM_COUNT, distinct.size.toString(), now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_SNAPSHOT_DIGEST, digest, now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_SOURCE_REVISION, (sourceRevision ?: 0L).toString(), now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_VERIFIED, LegacyMigrationMetadata.CURRENT_VERSION, now)
                        faults.afterWriteBeforeCommit("legacy_migration_metadata")
                        checkSourceRevision(sourceRevision) { throw MigrationAbort(MigrationResult.SourceChanged) }
                        // Snapshot verified, NOT authoritative (D-32).
                        upsertMetadataRow(
                            scope,
                            LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE,
                            StorageAuthorityState.SNAPSHOT_VERIFIED.name,
                            now,
                        )
                        faults.beforeCommit("legacy_migration")
                        MigrationResult.Completed(distinct.size)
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

    /**
     * FINAL CUTOVER — merge the current legacy snapshot into Room in one
     * transaction, verify every item and deletion tombstone, and only then
     * commit ROOM_AUTHORITATIVE (D-32). Before this commits, legacy storage is
     * the single authoritative store; a process kill rolls back to the prior
     * legacy-authoritative state with the verified snapshot unchanged.
     */
    suspend fun cutoverLegacySnapshot(
        scope: OperationScope,
        vaultKey: ByteArray,
        snapshot: LegacyVaultSnapshot,
        ticket: LegacyVaultSource.CutoverTicket,
    ): CutoverResult {
        if (vaultKey.size != 32) {
            return CutoverResult.VerificationFailed("Vault key must be 32 bytes.")
        }
        // D-40 / P1-37: cutover is only legal while the caller holds the
        // application-wide cutover ticket, which keeps legacy writers out.
        if (!LegacyVaultSource.isHeldBy(ticket)) return CutoverResult.CutoverNotHeld
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    db.withTransaction {
                        val authority = readAuthorityState(scope)
                        if (authority is AuthorityStateResult.Corrupt) {
                            throw CutoverAbort(
                                CutoverResult.VerificationFailed(
                                    "Unrecognised storage authority state '${authority.raw}'.",
                                ),
                            )
                        }
                        val state = (authority as? AuthorityStateResult.Known)?.state
                            ?: StorageAuthorityState.NOT_STARTED
                        when (state) {
                            StorageAuthorityState.ROOM_AUTHORITATIVE,
                            StorageAuthorityState.LEGACY_RETIRED,
                            -> {
                                val digest = LegacySnapshotDigest.compute(snapshot)
                                val stored = db.syncMetadataDao()
                                    .find(scope.accountId, scope.vaultId, LegacyMigrationMetadata.MIGRATION_SNAPSHOT_DIGEST)
                                    ?.value
                                return@withTransaction if (stored == digest) {
                                    CutoverResult.AlreadyAuthoritative
                                } else {
                                    CutoverResult.VerificationFailed(
                                        "Room is already authoritative with a different snapshot.",
                                    )
                                }
                            }
                            StorageAuthorityState.NOT_STARTED,
                            StorageAuthorityState.IMPORTING,
                            -> return@withTransaction CutoverResult.NotReady(state)
                            StorageAuthorityState.SNAPSHOT_VERIFIED,
                            StorageAuthorityState.CUTOVER_PENDING,
                            -> Unit
                        }
                        if (!StorageAuthorityStateMachine.canTransition(
                                state,
                                StorageAuthorityState.ROOM_AUTHORITATIVE,
                            )
                        ) {
                            throw CutoverAbort(
                                CutoverResult.VerificationFailed(
                                    "Storage authority state $state cannot cut over to Room.",
                                ),
                            )
                        }

                        val distinct = LinkedHashMap<String, VaultItem>()
                        for (item in snapshot.items) {
                            if (item.id.isBlank()) {
                                throw CutoverAbort(
                                    CutoverResult.VerificationFailed("Legacy item id is blank."),
                                )
                            }
                            val previous = distinct.put(item.id, item)
                            if (previous != null && previous != item) {
                                throw CutoverAbort(
                                    CutoverResult.VerificationFailed(
                                        "Duplicate legacy item id ${item.id} with conflicting content.",
                                    ),
                                )
                            }
                        }

                        val digest = LegacySnapshotDigest.compute(snapshot)
                        val now = clock()
                        val existingItems = db.vaultItemDao()
                            .forScope(scope.accountId, scope.vaultId)
                            .associateBy { it.itemId }
                        val existingVersions = db.itemVersionRecordDao()
                            .forScope(scope.accountId, scope.vaultId)
                            .associateBy { it.itemId }

                        for (item in distinct.values) {
                            val previousRecord = existingVersions[item.id]
                            if (previousRecord != null &&
                                previousRecord.highestDeletedVersion > 0 &&
                                item.version <= previousRecord.highestDeletedVersion
                            ) {
                                throw CutoverAbort(
                                    CutoverResult.VerificationFailed(
                                        "Legacy item ${item.id} v${item.version} is at or below recorded deletion v${previousRecord.highestDeletedVersion}.",
                                    ),
                                )
                            }
                            val existing = existingItems[item.id]
                            val (ciphertext, nonce) = VaultItemCodec.encrypt(item, vaultKey)
                            val entity = VaultItemEntity(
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
                            )
                            if (existing == null) {
                                db.vaultItemDao().upsert(entity)
                            } else {
                                // Same equivalence rule as upsertItem (D-41).
                                val sameContent = ItemEquivalence.sameAsItem(existing, item, vaultKey)
                                val decision = ItemVersionPolicy.decide(
                                    localVersion = existing.version,
                                    incomingVersion = item.version,
                                    sameContent = sameContent,
                                )
                                when (decision) {
                                    ItemVersionDecision.APPLY_INCOMING -> db.vaultItemDao().upsert(entity)
                                    ItemVersionDecision.IDEMPOTENT -> Unit
                                    ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING ->
                                        throw CutoverAbort(
                                            CutoverResult.VerificationFailed(
                                                "Room item ${item.id} v${existing.version} is newer than legacy v${item.version}.",
                                            ),
                                        )
                                    ItemVersionDecision.CONFLICT_EQUAL_VERSION ->
                                        throw CutoverAbort(
                                            CutoverResult.VerificationFailed(
                                                "Room and legacy item ${item.id} conflict at version ${item.version}.",
                                            ),
                                        )
                                }
                            }
                            recordVersionState(
                                accountId = scope.accountId,
                                vaultId = scope.vaultId,
                                itemId = item.id,
                                liveVersion = maxOf(item.version, existing?.version ?: 0),
                                deletedVersion = 0,
                                epoch = snapshot.metadata.vaultEpoch,
                                now = now,
                            )
                            faults.afterWriteBeforeCommit("legacy_cutover_item")
                        }

                        // D-38: items absent from the final legacy snapshot. Absence alone
                        // is never treated as deletion; only authoritative evidence sets
                        // a deletion floor. Everything else is removed from the live set
                        // WITHOUT a floor and flagged, so the next server sync restores it.
                        var deletedCount = 0
                        val journalDeletions = confirmedJournalDeletions(scope)
                        val needsReconciliation = mutableListOf<String>()
                        val absentIds = LinkedHashSet<String>()
                        existingItems.keys.filterTo(absentIds) { !distinct.containsKey(it) }
                        snapshot.metadata.itemVersions
                            .filter { (id, v) -> v > 0 && !distinct.containsKey(id) }
                            .keys.toCollection(absentIds)
                        for (itemId in absentIds) {
                            val existing = existingItems[itemId]
                            // Already settled: Room holds a deletion floor at or above
                            // anything legacy recorded, and no live copy remains.
                            val knownFloor = existingVersions[itemId]?.highestDeletedVersion ?: 0
                            if (existing == null && knownFloor > 0 &&
                                knownFloor >= (snapshot.metadata.itemVersions[itemId] ?: 0)
                            ) {
                                continue
                            }
                            val evidence = AbsentItemClassifier.classify(
                                itemId = itemId,
                                legacyDeletedVersions = snapshot.metadata.itemDeletedVersions,
                                legacyLiveVersions = snapshot.metadata.itemLiveVersions,
                                confirmedJournalDeletedVersion = journalDeletions[itemId],
                                roomLiveVersion = maxOf(
                                    existing?.version ?: 0,
                                    existingVersions[itemId]?.highestLiveVersion ?: 0,
                                ),
                            )
                            when (evidence) {
                                is AbsentItemEvidence.ConfirmedDeletion -> {
                                    if (existing != null) {
                                        db.vaultItemDao().deleteIfVersionAtMost(
                                            scope.accountId,
                                            scope.vaultId,
                                            itemId,
                                            evidence.deletedVersion,
                                        )
                                        deletedCount++
                                    }
                                    recordVersionState(
                                        accountId = scope.accountId,
                                        vaultId = scope.vaultId,
                                        itemId = itemId,
                                        liveVersion = evidence.lastLiveVersion,
                                        deletedVersion = evidence.deletedVersion,
                                        epoch = snapshot.metadata.vaultEpoch,
                                        now = now,
                                    )
                                }
                                is AbsentItemEvidence.ReconciliationRequired -> {
                                    if (existing != null) {
                                        db.vaultItemDao().deleteIfVersionAtMost(
                                            scope.accountId,
                                            scope.vaultId,
                                            itemId,
                                            existing.version,
                                        )
                                    }
                                    recordVersionState(
                                        accountId = scope.accountId,
                                        vaultId = scope.vaultId,
                                        itemId = itemId,
                                        liveVersion = evidence.lastKnownLiveVersion,
                                        deletedVersion = 0,
                                        epoch = snapshot.metadata.vaultEpoch,
                                        now = now,
                                    )
                                    needsReconciliation += itemId
                                }
                            }
                        }
                        markReconciliationRequired(scope.accountId, scope.vaultId, needsReconciliation)
                        // Verify no floor was invented for an item without evidence.
                        for (itemId in needsReconciliation) {
                            val before = existingVersions[itemId]?.highestDeletedVersion ?: 0
                            val after = db.itemVersionRecordDao()
                                .find(scope.accountId, scope.vaultId, itemId)
                                ?.highestDeletedVersion ?: 0
                            if (after != before) {
                                throw CutoverAbort(
                                    CutoverResult.VerificationFailed(
                                        "Deletion floor for $itemId changed without deletion evidence.",
                                    ),
                                )
                            }
                        }

                        verifyStoredItems(scope, vaultKey, distinct)?.let { detail ->
                            throw CutoverAbort(CutoverResult.VerificationFailed(detail))
                        }
                        for (item in distinct.values) {
                            val record = db.itemVersionRecordDao().find(
                                scope.accountId,
                                scope.vaultId,
                                item.id,
                            ) ?: throw CutoverAbort(
                                CutoverResult.VerificationFailed("Missing version record for ${item.id}."),
                            )
                            if (record.highestLiveVersion < item.version ||
                                record.highestDeletedVersion >= item.version
                            ) {
                                throw CutoverAbort(
                                    CutoverResult.VerificationFailed(
                                        "Version record for ${item.id} is inconsistent with the final snapshot.",
                                    ),
                                )
                            }
                        }

                        for ((key, value) in LegacyMetadataCodec.encodeMetadata(snapshot.metadata).toSortedMap()) {
                            upsertMetadataRow(scope, key, value, now)
                        }
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_VERSION, LegacyMigrationMetadata.CURRENT_VERSION, now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_ITEM_COUNT, distinct.size.toString(), now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_SNAPSHOT_DIGEST, digest, now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_SOURCE_REVISION, ticket.revision.toString(), now)
                        upsertMetadataRow(scope, LegacyMigrationMetadata.MIGRATION_VERIFIED, LegacyMigrationMetadata.CURRENT_VERSION, now)
                        db.syncMetadataDao().delete(
                            scope.accountId,
                            scope.vaultId,
                            LegacyMigrationMetadata.MIGRATION_PENDING_DIGEST,
                        )
                        faults.afterWriteBeforeCommit("legacy_cutover_metadata")
                        // Legacy writers are frozen by the ticket, so the revision cannot
                        // move between this check and the commit (D-40). This is a
                        // belt-and-braces check, not the protection itself.
                        if (!LegacyVaultSource.isHeldBy(ticket)) throw CutoverAbort(CutoverResult.SourceChanged)
                        // Authority flips only here, last, inside the verified transaction.
                        upsertMetadataRow(
                            scope,
                            LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE,
                            StorageAuthorityState.ROOM_AUTHORITATIVE.name,
                            now,
                        )
                        faults.beforeCommit("legacy_cutover")
                        CutoverResult.Completed(distinct.size, deletedCount)
                    }
                }
            } catch (exc: CancellationException) {
                throw exc
            } catch (abort: CutoverAbort) {
                abort.failure
            } catch (exc: Exception) {
                CutoverResult.PersistenceFailed(exc)
            }
        }
    }

    /** Decrypt the locally eligible (non-quarantined) items for this vault scope. */
    suspend fun eligibleVaultItems(scope: OperationScope, vaultKey: ByteArray): List<VaultItem> =
        eligibleLocalItems(scope).map { entity -> VaultItemCodec.decode(entity, vaultKey) }

    /**
     * Retire the old cache ONLY when Room is ROOM_AUTHORITATIVE (D-32). Cleanup
     * must return a checked persistence result and the caller must confirm the
     * legacy store is actually absent afterwards (D-36). Only then is
     * LEGACY_RETIRED recorded. A cleanup failure leaves ROOM_AUTHORITATIVE
     * intact so the cleanup can be retried and never affects the Room store.
     */
    suspend fun retireLegacyCache(
        scope: OperationScope,
        isLegacyPresent: () -> Boolean,
        clearLegacy: () -> Boolean,
    ): LegacyCleanupResult = withContext(Dispatchers.IO) {
        val state = try {
            when (val authority = authorityState(scope)) {
                AuthorityStateResult.NotStarted -> return@withContext LegacyCleanupResult.NotAuthoritative(
                    StorageAuthorityState.NOT_STARTED,
                )
                is AuthorityStateResult.Corrupt -> return@withContext LegacyCleanupResult.CleanupFailed(
                    IllegalStateException("Unrecognised storage authority state '${authority.raw}'."),
                )
                is AuthorityStateResult.Known -> authority.state
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            return@withContext LegacyCleanupResult.CleanupFailed(exc)
        }
        if (state == StorageAuthorityState.LEGACY_RETIRED) return@withContext LegacyCleanupResult.Cleared
        if (state != StorageAuthorityState.ROOM_AUTHORITATIVE) {
            return@withContext LegacyCleanupResult.NotAuthoritative(state)
        }

        val cleared: Boolean
        val stillPresent: Boolean
        try {
            cleared = clearLegacy()
            stillPresent = isLegacyPresent()
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            return@withContext LegacyCleanupResult.CleanupFailed(exc)
        }
        if (!cleared || stillPresent) {
            return@withContext LegacyCleanupResult.CleanupFailed(
                IllegalStateException(
                    "Legacy cache is still present after cleanup; retirement remains pending.",
                ),
            )
        }

        try {
            mutex.withLock {
                db.withTransaction {
                    val current = readAuthorityState(scope)
                    if (current is AuthorityStateResult.Known &&
                        current.state == StorageAuthorityState.LEGACY_RETIRED
                    ) {
                        return@withTransaction LegacyCleanupResult.Cleared
                    }
                    if (current !is AuthorityStateResult.Known ||
                        current.state != StorageAuthorityState.ROOM_AUTHORITATIVE
                    ) {
                        return@withTransaction LegacyCleanupResult.CleanupFailed(
                            IllegalStateException("Storage authority changed during cleanup."),
                        )
                    }
                    if (!StorageAuthorityStateMachine.canTransition(
                            StorageAuthorityState.ROOM_AUTHORITATIVE,
                            StorageAuthorityState.LEGACY_RETIRED,
                        )
                    ) {
                        return@withTransaction LegacyCleanupResult.CleanupFailed(
                            IllegalStateException("Cannot retire legacy storage from ROOM_AUTHORITATIVE."),
                        )
                    }
                    upsertMetadataRow(
                        scope,
                        LegacyMigrationMetadata.STORAGE_AUTHORITY_STATE,
                        StorageAuthorityState.LEGACY_RETIRED.name,
                        clock(),
                    )
                    faults.beforeCommit("legacy_retired")
                    LegacyCleanupResult.Cleared
                }
            }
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
