package au.com.webauth

import au.com.webauth.consistency.UnlockFlowPolicy
import au.com.webauth.consistency.UnlockFlowPolicy.AfterAccountLoad
import au.com.webauth.consistency.UnlockFlowPolicy.AfterUnlockResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** QA trial 2026-12-19, steps 9 and 11: unlock screen decisions. */
class UnlockFlowPolicyTest {

    @Test
    fun liveSessionIsNeverCoveredByTheUnlockScreen() {
        // Step 11: after rotation on this device the session holds the new key and epoch.
        assertEquals(AfterAccountLoad.SHOW_VAULT, UnlockFlowPolicy.afterAccountLoad(true, 7, 7))
    }

    @Test
    fun noKeyAsksForThePassphrase() {
        assertEquals(AfterAccountLoad.SHOW_UNLOCK, UnlockFlowPolicy.afterAccountLoad(false, 0, 7))
    }

    @Test
    fun keyFromAnOlderEpochIsRelocked() {
        // Rotated on another device since this session unlocked.
        assertEquals(AfterAccountLoad.RELOCK_AND_UNLOCK, UnlockFlowPolicy.afterAccountLoad(true, 6, 7))
    }

    @Test
    fun offlineKeepsALiveSessionButCannotUnlockWithoutTheServer() {
        assertEquals(AfterAccountLoad.SHOW_VAULT, UnlockFlowPolicy.afterOfflineAccountLoad(true, true))
        assertEquals(AfterAccountLoad.SHOW_UNLOCK, UnlockFlowPolicy.afterOfflineAccountLoad(false, true))
        assertNull(UnlockFlowPolicy.afterOfflineAccountLoad(false, false))
    }

    @Test
    fun successfulUnlockOverLiveSessionShowsTheVaultInsteadOfStalling() {
        // The exact stall: server unlock 200 while a key was already present.
        assertEquals(AfterUnlockResult.USE_LIVE_SESSION, UnlockFlowPolicy.afterUnlockResult(true, true, true, 7, 7))
    }

    @Test
    fun staleLiveSessionIsReplacedByTheNewKey() {
        assertEquals(AfterUnlockResult.REPLACE_STALE_SESSION, UnlockFlowPolicy.afterUnlockResult(true, true, true, 6, 7))
    }

    @Test
    fun sessionChangeDuringDerivationRestoresControls() {
        assertEquals(AfterUnlockResult.DISCARD_AND_RETRY, UnlockFlowPolicy.afterUnlockResult(true, false, false, 0, 7))
        assertEquals(AfterUnlockResult.DISCARD_AND_RETRY, UnlockFlowPolicy.afterUnlockResult(true, false, true, 7, 7))
    }

    @Test
    fun detachedScreenDiscardsQuietlyAndNormalUnlockAdopts() {
        assertEquals(AfterUnlockResult.DISCARD_SILENTLY, UnlockFlowPolicy.afterUnlockResult(false, true, false, 0, 7))
        assertEquals(AfterUnlockResult.ADOPT, UnlockFlowPolicy.afterUnlockResult(true, true, false, 0, 7))
    }
}
