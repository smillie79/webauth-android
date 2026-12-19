package au.com.webauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultSessionTest {
    @Test
    fun lockIncrementsGenerationAndClearsKeys() {
        VaultSession.lock()
        val before = VaultSession.generation
        val key = ByteArray(32) { it.toByte() }
        VaultSession.vaultKey = key
        VaultSession.masterKey = ByteArray(32) { 1 }
        assertTrue(VaultSession.isCurrent(before))
        VaultSession.lock()
        assertFalse(VaultSession.isCurrent(before))
        assertNull(VaultSession.vaultKey)
        assertNull(VaultSession.masterKey)
        assertTrue(VaultSession.generation > before)
        assertTrue(key.all { it == 0.toByte() })
    }

    @Test
    fun lockListenerRunsOnlyWhenKeysWerePresent() {
        VaultSession.lock()
        var calls = 0
        val listener = { calls += 1 }
        VaultSession.addLockListener(listener)
        VaultSession.lock()
        assertEquals(0, calls)
        VaultSession.vaultKey = ByteArray(32)
        VaultSession.lock()
        assertEquals(1, calls)
        VaultSession.removeLockListener(listener)
    }
    @Test
    fun invalidatePendingChangesGenerationWithoutKeys() {
        VaultSession.lock()
        val before = VaultSession.generation
        VaultSession.invalidatePending()
        assertTrue(VaultSession.generation > before)
        assertFalse(VaultSession.isCurrent(before))
        assertNull(VaultSession.vaultKey)
    }

}
