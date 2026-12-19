package au.com.webauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultLockPolicyTest {
    @Test
    fun immediateTimeoutHasZeroDelay() {
        assertEquals(0L, VaultLockPolicy.delayMillis(0))
        assertEquals(0L, VaultLockPolicy.delayMillis(-1))
    }

    @Test
    fun minutesConvertToMonotonicMilliseconds() {
        assertEquals(60_000L, VaultLockPolicy.delayMillis(1))
        assertEquals(300_000L, VaultLockPolicy.delayMillis(5))
        assertEquals(1_800_000L, VaultLockPolicy.delayMillis(30))
    }

    @Test
    fun deadlineExpiresAtOrAfterBoundary() {
        assertFalse(VaultLockPolicy.expired(1_000L, 999L))
        assertTrue(VaultLockPolicy.expired(1_000L, 1_000L))
        assertTrue(VaultLockPolicy.expired(1_000L, 1_001L))
        assertFalse(VaultLockPolicy.expired(0L, 5_000L))
    }
}
