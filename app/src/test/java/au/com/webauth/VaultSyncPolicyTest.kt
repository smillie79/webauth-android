package au.com.webauth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultSyncPolicyTest {
    @Test
    fun lowerEpochIsARegression() {
        assertTrue(VaultSyncPolicy.epochIsRegression(floor = 4, remote = 3))
        assertFalse(VaultSyncPolicy.epochIsRegression(floor = 4, remote = 4))
        assertFalse(VaultSyncPolicy.epochIsRegression(floor = 4, remote = 5))
    }

    @Test
    fun tombstoneMustAdvancePastTheLiveVersion() {
        assertTrue(VaultSyncPolicy.tombstoneIsInjection(lastLiveVersion = 7, tombstoneVersion = 6))
        assertTrue(VaultSyncPolicy.tombstoneIsInjection(lastLiveVersion = 7, tombstoneVersion = 7))
        assertFalse(VaultSyncPolicy.tombstoneIsInjection(lastLiveVersion = 7, tombstoneVersion = 8))
        assertFalse(VaultSyncPolicy.tombstoneIsInjection(lastLiveVersion = 0, tombstoneVersion = 1))
    }

    @Test
    fun migrationRequiresAPriorSyncFloor() {
        assertFalse(VaultSyncPolicy.canAutoMigrate(emptySet()))
        assertTrue(VaultSyncPolicy.canAutoMigrate(setOf("item-1")))
    }

    @Test
    fun listingMissingAKnownItemIsTruncated() {
        assertTrue(VaultSyncPolicy.listingIsTruncated(setOf("a", "b"), setOf("a")))
    }

    @Test
    fun completeOrLargerListingIsNotTruncated() {
        assertFalse(VaultSyncPolicy.listingIsTruncated(setOf("a", "b"), setOf("a", "b")))
        assertFalse(VaultSyncPolicy.listingIsTruncated(setOf("a"), setOf("a", "b")))
    }

    @Test
    fun deviceWithoutKnownItemsCannotDetectTruncation() {
        assertFalse(VaultSyncPolicy.listingIsTruncated(emptySet(), emptySet()))
        assertFalse(VaultSyncPolicy.listingIsTruncated(emptySet(), setOf("a")))
    }
}
