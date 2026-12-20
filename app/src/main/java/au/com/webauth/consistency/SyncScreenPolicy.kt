package au.com.webauth.consistency

import au.com.webauth.VaultSyncPolicy

/**
 * Decisions the vault screen makes during a sync, kept free of Android so they
 * can be unit tested (screen refactor; D-42). The screen performs the network,
 * crypto and storage calls; this object decides what their results mean.
 */
object SyncScreenPolicy {

    enum class TombstoneVerdict {
        /** Authenticated deletion above the last live version: record it. */
        RECORD,
        /** Unauthenticated, or not above the last live version: integrity warning. */
        INTEGRITY_ISSUE,
    }

    /**
     * Legacy tombstones (format below 2, or no ciphertext) carry nothing to
     * verify; from format 2 a tombstone must decrypt and say it is deleted.
     */
    fun tombstoneNeedsDecryption(format: Int, hasCiphertext: Boolean): Boolean = format >= 2 && hasCiphertext

    /** A decrypted format-2 tombstone authenticates the delete only if it says so. */
    fun decryptedTombstoneAuthenticates(decryptedFormat: Int, deletedFlag: Boolean): Boolean =
        decryptedFormat == 2 && deletedFlag

    fun classifyTombstone(authenticated: Boolean, lastLiveVersion: Int, tombstoneVersion: Int): TombstoneVerdict =
        if (!authenticated || VaultSyncPolicy.tombstoneIsInjection(lastLiveVersion, tombstoneVersion)) {
            TombstoneVerdict.INTEGRITY_ISSUE
        } else {
            TombstoneVerdict.RECORD
        }

    /** An item served below the highest version this device has seen is a rollback. */
    fun isRollback(servedVersion: Int, highWaterVersion: Int): Boolean = servedVersion < highWaterVersion

    /**
     * Rewrite a v1 item as v2 only when it is not already v2 (known or just
     * decoded) and this device has a floor to detect a rolled-back server.
     */
    fun needsFormatMigration(knownV2: Boolean, decodedFormat: Int?, canAutoMigrate: Boolean): Boolean =
        !knownV2 && decodedFormat != 2 && canAutoMigrate

    /**
     * Items that failed verification keep their last known-good copy; one bad
     * row never blocks the rest. Verified items always win; a bad item with no
     * last-good copy is simply absent.
     */
    fun <T> mergeWithLastGood(
        verified: List<T>,
        lastGood: List<T>,
        unverifiedIds: Set<String>,
        idOf: (T) -> String,
    ): List<T> {
        if (unverifiedIds.isEmpty()) return verified
        val byId = LinkedHashMap<String, T>()
        for (item in verified) byId[idOf(item)] = item
        for (item in lastGood) {
            val id = idOf(item)
            if (id in unverifiedIds && id !in byId) byId[id] = item
        }
        return byId.values.toList()
    }

    /** Everything the end-of-sync status line reports. */
    data class SyncSummary(
        val visibleCount: Int,
        val migrated: Int = 0,
        val migrationFailed: Int = 0,
        val unverified: Int = 0,
        val migrationNote: String? = null,
        val storageNote: String? = null,
        val conflicts: Int = 0,
        val awaitingServerCheck: Int = 0,
        val pendingDeletions: Int = 0,
        val cacheRebuilt: Boolean = false,
        val saveFailed: Boolean = false,
        val saveFailureDetail: String? = null,
    )

    fun summaryText(s: SyncSummary): String = buildString {
        append("Synced · ${s.visibleCount} items")
        if (s.migrated > 0) append(" · migrated ${s.migrated} legacy")
        if (s.migrationFailed > 0) append(" · ${s.migrationFailed} kept at v1")
        if (s.unverified > 0) append(" · ${s.unverified} not verified")
        if (s.migrationNote != null) append(" · ${s.migrationNote}")
        if (s.storageNote != null) append(" · ${s.storageNote}")
        if (s.conflicts > 0) append(" · ${s.conflicts} in conflict")
        if (s.awaitingServerCheck > 0) append(" · ${s.awaitingServerCheck} awaiting server check")
        if (s.pendingDeletions > 0) append(" · ${s.pendingDeletions} deletion(s) awaiting confirmation")
        if (s.cacheRebuilt) append(" · local cache rebuilt")
        if (s.saveFailed) {
            append(" · local cache not saved")
            s.saveFailureDetail?.takeIf { it.isNotBlank() }?.let { append(": $it") }
        }
    }

    /** The status line is a warning only when the local save failed. */
    fun summaryIsWarning(s: SyncSummary): Boolean = s.saveFailed

    fun offlineText(migrationNote: String?): String =
        if (migrationNote != null) "$migrationNote · offline · showing cached items" else "Offline · showing cached items"

    const val INTEGRITY_WARNING =
        "Integrity warning: the server returned an incomplete or rolled-back item set; showing the last known-good cache."
}
