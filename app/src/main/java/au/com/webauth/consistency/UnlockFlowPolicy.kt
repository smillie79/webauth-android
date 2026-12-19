package au.com.webauth.consistency

/**
 * Decisions for the vault unlock screen, kept free of Android so they can be
 * unit tested. QA trial step 11 found the unlock screen shown over a live
 * session, and a successful unlock then returning silently with the status
 * stuck on "Deriving key…". Every outcome here leaves the screen in a
 * defined, usable state.
 */
object UnlockFlowPolicy {
    enum class AfterAccountLoad {
        /** No key in memory: ask for the passphrase. */
        SHOW_UNLOCK,
        /** Key in memory for the current epoch: keep the live session. */
        SHOW_VAULT,
        /** Key in memory is for an older epoch: lock, then ask again. */
        RELOCK_AND_UNLOCK,
    }

    fun afterAccountLoad(sessionHasKey: Boolean, sessionEpoch: Int, accountEpoch: Int): AfterAccountLoad = when {
        !sessionHasKey -> AfterAccountLoad.SHOW_UNLOCK
        sessionEpoch == accountEpoch -> AfterAccountLoad.SHOW_VAULT
        else -> AfterAccountLoad.RELOCK_AND_UNLOCK
    }

    /** Offline account load: keep a live session; otherwise ask (unlock itself needs the server). */
    fun afterOfflineAccountLoad(sessionHasKey: Boolean, hasCachedConfig: Boolean): AfterAccountLoad? = when {
        hasCachedConfig && sessionHasKey -> AfterAccountLoad.SHOW_VAULT
        hasCachedConfig -> AfterAccountLoad.SHOW_UNLOCK
        else -> null
    }

    enum class AfterUnlockResult {
        /** Screen gone: discard the derived keys, touch nothing. */
        DISCARD_SILENTLY,
        /** Session changed while deriving: discard keys, re-enable controls with a message. */
        DISCARD_AND_RETRY,
        /** Already unlocked with the same epoch: discard the duplicate keys, show the vault. */
        USE_LIVE_SESSION,
        /** Live session holds an out-of-date key: lock it, then adopt the new keys. */
        REPLACE_STALE_SESSION,
        /** Normal case: adopt the new keys. */
        ADOPT,
    }

    fun afterUnlockResult(
        screenAttached: Boolean,
        generationUnchanged: Boolean,
        sessionHasKey: Boolean,
        sessionEpoch: Int,
        resultEpoch: Int,
    ): AfterUnlockResult = when {
        !screenAttached -> AfterUnlockResult.DISCARD_SILENTLY
        !generationUnchanged -> AfterUnlockResult.DISCARD_AND_RETRY
        sessionHasKey && sessionEpoch == resultEpoch -> AfterUnlockResult.USE_LIVE_SESSION
        sessionHasKey -> AfterUnlockResult.REPLACE_STALE_SESSION
        else -> AfterUnlockResult.ADOPT
    }
}
