package au.com.webauth.consistency

import java.security.MessageDigest

data class OperationScope(
    val accountId: String,
    val vaultId: String,
) {
    init {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(vaultId.isNotBlank()) { "vaultId must not be blank" }
    }
}

enum class OperationType(val wireName: String) {
    DELETE_ITEM("delete_item"),
    SIGN_DOCUMENT("sign_document"),
}

/**
 * Canonical operation payload binding. The server and client bind the operation ID
 * to every field that changes what the operation means; a retry with the same ID
 * and same payload is idempotent, while a materially different payload is a conflict.
 */
data class OperationPayload(
    val scope: OperationScope,
    val type: OperationType,
    val objectId: String,
    val contentDigests: Map<String, String> = emptyMap(),
    val parameters: Map<String, String> = emptyMap(),
    val baseVersion: Int? = null,
) {
    fun canonical(): String {
        val out = StringBuilder("webauth-operation-v1\n")
        fun field(name: String, value: String?) {
            val text = value ?: "<null>"
            out.append(name).append('=').append(text.length).append(':').append(text).append('\n')
        }
        field("account", scope.accountId)
        field("vault", scope.vaultId)
        field("type", type.wireName)
        field("object", objectId)
        field("base_version", baseVersion?.toString())
        contentDigests.toSortedMap().forEach { (key, value) -> field("digest.$key", value) }
        parameters.toSortedMap().forEach { (key, value) -> field("param.$key", value) }
        return out.toString()
    }

    fun sha256Hex(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

sealed interface PayloadBindingResult {
    data object Match : PayloadBindingResult
    data object Mismatch : PayloadBindingResult
}

object OperationIdempotency {
    fun verify(existingPayloadHash: String, incomingPayloadHash: String): PayloadBindingResult =
        if (existingPayloadHash == incomingPayloadHash) PayloadBindingResult.Match else PayloadBindingResult.Mismatch
}

enum class DeletionState {
    INTENT,
    SUBMITTED,
    CONFIRMED,
    RECONCILIATION_REQUIRED,
    REJECTED,
    CONFLICT,
    CANCELLED,
    RECONCILED;

    val requiresQuarantine: Boolean
        get() = this == INTENT || this == SUBMITTED || this == CONFIRMED ||
            this == RECONCILIATION_REQUIRED || this == CONFLICT

    val isTerminal: Boolean
        get() = this == RECONCILED
}

object DeletionStateMachine {
    fun canTransition(
        from: DeletionState,
        to: DeletionState,
        authoritativeCancellation: Boolean = false,
    ): Boolean = when {
        from == to -> true
        from == DeletionState.RECONCILED -> false
        from == DeletionState.INTENT -> to == DeletionState.SUBMITTED || to == DeletionState.CANCELLED
        // After submission a deletion may only be cancelled when the server has
        // authoritatively confirmed that it did not occur. Abandoning a screen is
        // not cancellation.
        to == DeletionState.CANCELLED ->
            authoritativeCancellation &&
                (from == DeletionState.SUBMITTED || from == DeletionState.RECONCILIATION_REQUIRED)
        from == DeletionState.SUBMITTED -> to == DeletionState.CONFIRMED ||
            to == DeletionState.RECONCILIATION_REQUIRED ||
            to == DeletionState.REJECTED ||
            to == DeletionState.CONFLICT
        from == DeletionState.CONFIRMED -> to == DeletionState.RECONCILED
        from == DeletionState.RECONCILIATION_REQUIRED -> to == DeletionState.CONFIRMED ||
            to == DeletionState.REJECTED ||
            to == DeletionState.CONFLICT
        from == DeletionState.REJECTED -> to == DeletionState.RECONCILED
        // A conflict is unresolved until an authoritative server result is applied
        // through resolveDeletionConflict() (D-29). It can never jump straight to RECONCILED.
        from == DeletionState.CONFLICT -> to == DeletionState.RECONCILIATION_REQUIRED
        else -> false
    }
}

/**
 * Storage authority during the legacy-cache -> Room transition (D-32).
 * Legacy storage is authoritative until cutover commits ROOM_AUTHORITATIVE;
 * cleanup/retirement is permitted only after that.
 */
enum class StorageAuthorityState {
    NOT_STARTED,
    IMPORTING,
    SNAPSHOT_VERIFIED,
    CUTOVER_PENDING,
    ROOM_AUTHORITATIVE,
    LEGACY_RETIRED;

    val legacyAuthoritative: Boolean
        get() = this == NOT_STARTED || this == IMPORTING ||
            this == SNAPSHOT_VERIFIED || this == CUTOVER_PENDING

    val roomAuthoritative: Boolean
        get() = this == ROOM_AUTHORITATIVE || this == LEGACY_RETIRED
}

object StorageAuthorityStateMachine {
    fun canTransition(from: StorageAuthorityState, to: StorageAuthorityState): Boolean = when {
        from == to -> true
        from == StorageAuthorityState.NOT_STARTED ->
            to == StorageAuthorityState.IMPORTING || to == StorageAuthorityState.SNAPSHOT_VERIFIED
        from == StorageAuthorityState.IMPORTING ->
            to == StorageAuthorityState.SNAPSHOT_VERIFIED || to == StorageAuthorityState.NOT_STARTED
        from == StorageAuthorityState.SNAPSHOT_VERIFIED ->
            to == StorageAuthorityState.CUTOVER_PENDING || to == StorageAuthorityState.ROOM_AUTHORITATIVE
        from == StorageAuthorityState.CUTOVER_PENDING ->
            to == StorageAuthorityState.ROOM_AUTHORITATIVE
        from == StorageAuthorityState.ROOM_AUTHORITATIVE ->
            to == StorageAuthorityState.LEGACY_RETIRED
        else -> false
    }
}

enum class SigningState {
    PREPARED,
    PROCESSING,
    SIGNED,
    FAILED,
    RECONCILIATION_REQUIRED;

    val isTerminal: Boolean
        get() = this == SIGNED || this == FAILED
}

object SigningStateMachine {
    fun canTransition(from: SigningState, to: SigningState): Boolean = when {
        from == to -> true
        from.isTerminal -> false
        from == SigningState.PREPARED -> to == SigningState.PROCESSING ||
            to == SigningState.RECONCILIATION_REQUIRED ||
            to == SigningState.FAILED
        from == SigningState.PROCESSING -> to == SigningState.SIGNED ||
            to == SigningState.FAILED ||
            to == SigningState.RECONCILIATION_REQUIRED
        from == SigningState.RECONCILIATION_REQUIRED -> to == SigningState.PROCESSING ||
            to == SigningState.SIGNED ||
            to == SigningState.FAILED
        else -> false
    }
}

enum class DeliveryState {
    NOT_REQUESTED,
    QUEUED,
    SENDING,
    ACCEPTED,
    DELIVERY_UNKNOWN,
    FAILED;

    /** ACCEPTED and FAILED are terminal for this delivery attempt. */
    val isTerminal: Boolean
        get() = this == ACCEPTED || this == FAILED
}

object DeliveryStateMachine {
    fun canTransition(from: DeliveryState, to: DeliveryState): Boolean = when {
        from == to -> true
        from.isTerminal -> false
        from == DeliveryState.NOT_REQUESTED -> to == DeliveryState.QUEUED ||
            to == DeliveryState.SENDING ||
            to == DeliveryState.ACCEPTED ||
            to == DeliveryState.DELIVERY_UNKNOWN ||
            to == DeliveryState.FAILED
        from == DeliveryState.QUEUED -> to == DeliveryState.SENDING ||
            to == DeliveryState.ACCEPTED ||
            to == DeliveryState.DELIVERY_UNKNOWN ||
            to == DeliveryState.FAILED
        from == DeliveryState.SENDING -> to == DeliveryState.ACCEPTED ||
            to == DeliveryState.DELIVERY_UNKNOWN ||
            to == DeliveryState.FAILED
        from == DeliveryState.DELIVERY_UNKNOWN -> to == DeliveryState.ACCEPTED ||
            to == DeliveryState.FAILED
        else -> false
    }
}

enum class RemoteOperationLookup {
    FOUND,
    EXPIRED,
    NOT_FOUND,
    HISTORY_UNAVAILABLE,
}

sealed interface RecoveryDecision {
    data object Known : RecoveryDecision
    data class ReconciliationRequired(val reason: String, val autoResubmit: Boolean = false) : RecoveryDecision
}

object OperationRecoveryPolicy {
    /** Proposal for server dedupe evidence retention; policy is documented, not a 30-day cliff. */
    const val MIN_DEDUPE_RETENTION_DAYS = 400

    fun onLookup(lookup: RemoteOperationLookup): RecoveryDecision = when (lookup) {
        RemoteOperationLookup.FOUND -> RecoveryDecision.Known
        RemoteOperationLookup.EXPIRED -> RecoveryDecision.ReconciliationRequired(
            "The server has expired the operation history. WebAuth cannot confirm whether it completed; it will not retry automatically.",
        )
        RemoteOperationLookup.NOT_FOUND -> RecoveryDecision.ReconciliationRequired(
            "The server has no record of this operation. It may never have arrived or history may have been removed; it will not retry automatically.",
        )
        RemoteOperationLookup.HISTORY_UNAVAILABLE -> RecoveryDecision.ReconciliationRequired(
            "Operation history is temporarily unavailable. WebAuth will reconcile later; it will not retry automatically.",
        )
    }
}

sealed interface PublicationDecision {
    data object Publish : PublicationDecision
    data object Superseded : PublicationDecision
    data object Idempotent : PublicationDecision
    data object DigestConflict : PublicationDecision
}

object DocumentRevisionPolicy {
    fun decide(
        currentRevision: Int?,
        incomingRevision: Int,
        currentDigest: String?,
        incomingDigest: String?,
    ): PublicationDecision = when {
        currentRevision == null -> PublicationDecision.Publish
        incomingRevision > currentRevision -> PublicationDecision.Publish
        incomingRevision < currentRevision -> PublicationDecision.Superseded
        currentDigest == incomingDigest -> PublicationDecision.Idempotent
        else -> PublicationDecision.DigestConflict
    }
}


enum class ItemVersionDecision {
    APPLY_INCOMING,
    IDEMPOTENT,
    PRESERVE_LOCAL_OLDER_INCOMING,
    CONFLICT_EQUAL_VERSION,
}

/** Version ordering for restoring/upserting items so stale content never overwrites newer content. */
object ItemVersionPolicy {
    fun decide(
        localVersion: Int?,
        incomingVersion: Int,
        sameContent: Boolean,
    ): ItemVersionDecision = when {
        localVersion == null -> ItemVersionDecision.APPLY_INCOMING
        incomingVersion > localVersion -> ItemVersionDecision.APPLY_INCOMING
        incomingVersion < localVersion -> ItemVersionDecision.PRESERVE_LOCAL_OLDER_INCOMING
        sameContent -> ItemVersionDecision.IDEMPOTENT
        else -> ItemVersionDecision.CONFLICT_EQUAL_VERSION
    }
}
