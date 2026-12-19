package au.com.webauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalTextTest {
    @Test
    fun ageIsReadable() {
        assertEquals("", ApprovalText.age(-1))
        assertEquals("just now", ApprovalText.age(2))
        assertEquals("20 seconds ago", ApprovalText.age(20))
        assertEquals("1 minute ago", ApprovalText.age(60))
        assertEquals("1 minute ago", ApprovalText.age(119))
        assertEquals("5 minutes ago", ApprovalText.age(300))
    }

    @Test
    fun originUsesWhatIsKnown() {
        assertEquals("Requested from 203.0.113.7, 20 seconds ago", ApprovalText.origin("203.0.113.7", 20))
        assertEquals("Requested from 203.0.113.7", ApprovalText.origin("203.0.113.7", -1))
        assertEquals("Requested 20 seconds ago", ApprovalText.origin("", 20))
        assertEquals("", ApprovalText.origin("  ", -1))
    }

    @Test
    fun confirmMessageShowsServiceCodeOriginAndTheWarning() {
        val text = ApprovalText.confirmMessage("SOGo webmail — Browser sign-in", "123456", "203.0.113.7", 12)
        assertTrue(text.contains("SOGo webmail"))
        assertTrue(text.contains("Code 123456"))
        assertTrue(text.contains("Requested from 203.0.113.7, 12 seconds ago"))
        assertTrue(text.contains("tap Deny"))
    }

    @Test
    fun oldServersWithoutOriginStillGiveAUsablePrompt() {
        val text = ApprovalText.confirmMessage("Browser sign-in", "654321", "", -1)
        assertFalse(text.contains("Requested"))
        assertTrue(text.contains("Code 654321"))
        assertTrue(text.contains("tap Deny"))
    }
}
