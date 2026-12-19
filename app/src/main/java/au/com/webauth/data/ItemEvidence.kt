package au.com.webauth.data

import au.com.webauth.VaultItem

/**
 * D-38: what we actually know about an item that is missing from a snapshot.
 * Being missing is NOT evidence of deletion. Only these two outcomes exist:
 */
sealed interface AbsentItemEvidence {
    /** The server confirmed a deletion at [deletedVersion]. Safe to set a deletion floor. */
    data class ConfirmedDeletion(
        val deletedVersion: Int,
        val lastLiveVersion: Int,
        val source: Source,
    ) : AbsentItemEvidence

    /** No proof either way. Keep no deletion floor; ask the server on next sync. */
    data class ReconciliationRequired(val lastKnownLiveVersion: Int) : AbsentItemEvidence

    enum class Source { DELETION_JOURNAL, LEGACY_AUTHENTICATED_TOMBSTONE }
}

/**
 * Pure classification, kept free of Room/Android so it can be unit tested.
 *
 * Accepted deletion evidence:
 * 1. A CONFIRMED/RECONCILED deletion operation with a server version above the
 *    last live version (Room journal).
 * 2. The legacy app's own record. Legacy code only raises `item_versions`
 *    above `item_live_versions` in two places: after the server confirms a
 *    delete (VaultFragment delete path) and after an *authenticated* server
 *    tombstone (sync path). So `recorded > live` is real evidence, but only
 *    when the live version is actually known. Equal values (the reviewer's
 *    10/10 case), or an install that never tracked live versions, prove nothing.
 */
object AbsentItemClassifier {
    fun classify(
        itemId: String,
        legacyRecordedVersions: Map<String, Int>,
        legacyLiveVersions: Map<String, Int>,
        confirmedJournalDeletedVersion: Int?,
        roomLiveVersion: Int = 0,
    ): AbsentItemEvidence {
        val legacyLive = legacyLiveVersions[itemId]
        val legacyRecorded = legacyRecordedVersions[itemId]
        val lastLive = maxOf(legacyLive ?: 0, roomLiveVersion)

        if (confirmedJournalDeletedVersion != null && confirmedJournalDeletedVersion > lastLive) {
            return AbsentItemEvidence.ConfirmedDeletion(
                deletedVersion = confirmedJournalDeletedVersion,
                lastLiveVersion = lastLive,
                source = AbsentItemEvidence.Source.DELETION_JOURNAL,
            )
        }
        // The live version may come from legacy's own record, or from Room's copy
        // of the item when this install tracks live versions at all.
        val liveVersionKnown = legacyLive != null ||
            (roomLiveVersion > 0 && legacyLiveVersions.isNotEmpty())
        if (liveVersionKnown && legacyRecorded != null && legacyRecorded > lastLive) {
            return AbsentItemEvidence.ConfirmedDeletion(
                deletedVersion = legacyRecorded,
                lastLiveVersion = lastLive,
                source = AbsentItemEvidence.Source.LEGACY_AUTHENTICATED_TOMBSTONE,
            )
        }
        return AbsentItemEvidence.ReconciliationRequired(lastKnownLiveVersion = lastLive)
    }
}

/**
 * D-41: one equivalence rule for migration, restore and sync.
 *
 * Two encryptions of the same item have different nonces and ciphertext, so
 * byte comparison alone gives false conflicts. When a vault key is available
 * we decrypt both (which also authenticates them) and compare the content.
 * Anything that fails to decrypt is treated as different, so real conflicts
 * and tampered rows are still reported as conflicts.
 */
object ItemEquivalence {
    fun sameStoredContent(
        existing: VaultItemEntity,
        incoming: VaultItemEntity,
        vaultKey: ByteArray?,
    ): Boolean {
        if (!sameEnvelope(existing, incoming.itemId, incoming.type, incoming.folder, incoming.version)) return false
        if (existing.format == incoming.format &&
            existing.ciphertext == incoming.ciphertext &&
            existing.nonce == incoming.nonce
        ) {
            return true
        }
        val key = vaultKey ?: return false
        return runCatching {
            VaultItemCodec.decode(existing, key) == VaultItemCodec.decode(incoming, key)
        }.getOrDefault(false)
    }

    fun sameAsItem(existing: VaultItemEntity, item: VaultItem, vaultKey: ByteArray): Boolean {
        if (!sameEnvelope(existing, item.id, item.type, item.folder, item.version)) return false
        return runCatching { VaultItemCodec.decode(existing, vaultKey) == item }.getOrDefault(false)
    }

    private fun sameEnvelope(e: VaultItemEntity, id: String, type: String, folder: String, version: Int) =
        e.itemId == id && e.type == type && e.folder == folder && e.version == version
}
