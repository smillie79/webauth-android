package au.com.webauth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushTokenPolicyTest {
    @Test
    fun registersNewTokenWhenNothingWasRegistered() {
        assertTrue(PushTokenPolicy.shouldRegister("token-a", null, null))
    }

    @Test
    fun skipsTokenThatWasAlreadyRegisteredSuccessfully() {
        assertFalse(PushTokenPolicy.shouldRegister("token-a", "token-a", null))
    }

    @Test
    fun skipsDuplicateWhileTheSameTokenIsInFlight() {
        assertFalse(PushTokenPolicy.shouldRegister("token-a", null, "token-a"))
    }

    @Test
    fun registersARotatedToken() {
        assertTrue(PushTokenPolicy.shouldRegister("token-b", "token-a", null))
    }

    @Test
    fun retriesAfterAFailedAttempt() {
        // A failed call clears the in-flight token and does not persist a registered token.
        assertTrue(PushTokenPolicy.shouldRegister("token-a", null, null))
    }

    @Test
    fun ignoresBlankTokens() {
        assertFalse(PushTokenPolicy.shouldRegister("", null, null))
    }
}
