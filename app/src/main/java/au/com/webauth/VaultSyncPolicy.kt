package au.com.webauth

/**
 * Pure policy checks for sync decisions that must not depend on Android state.
 *
 * Keeping these here makes the rollback and tombstone rules unit-testable:
 * the UI layer calls them, the tests pin them.
 */
object VaultSyncPolicy {
    /** A server epoch below the device's stored floor is a rollback. */
    fun epochIsRegression(floor: Int, remote: Int): Boolean = remote < floor

    /**
     * A real deletion increments the item version. A tombstone at or below the
     * highest version this device decrypted as live is an injection, not a
     * deletion. With no live history there is nothing to compare, so a
     * tombstone is accepted.
     */
    fun tombstoneIsInjection(lastLiveVersion: Int, tombstoneVersion: Int): Boolean =
        lastLiveVersion > 0 && tombstoneVersion <= lastLiveVersion

    /**
     * Auto-migration rewrites v1 ciphertext as v2 and makes the change
     * permanent. Only do that on a device that has synced this account before;
     * a fresh or re-paired device has no floor to detect a rolled-back server.
     */
    fun canAutoMigrate(knownItemIds: Set<String>): Boolean = knownItemIds.isNotEmpty()

    /**
     * A listing is truncated (or rolled back) when it omits any item this
     * device already knows about, live or deleted. A device with no known ids
     * (fresh or re-paired) cannot tell, so it never reports truncation.
     */
    fun listingIsTruncated(knownItemIds: Set<String>, listedItemIds: Set<String>): Boolean =
        knownItemIds.isNotEmpty() && !knownItemIds.all { it in listedItemIds }
}
