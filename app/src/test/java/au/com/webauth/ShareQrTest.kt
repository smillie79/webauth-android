package au.com.webauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareQrTest {
    private val token = "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0U1v"

    @Test
    fun parsesCustomSchemePayload() {
        assertEquals(token, ShareQr.parsePayload("webauth://share/$token"))
        assertEquals(token, ShareQr.parsePayload("WEBAUTH://share/$token?x=1"))
    }

    @Test
    fun parsesWebShareLink() {
        assertEquals(token, ShareQr.parsePayload("https://auth.webauth.com.au/share/$token"))
        assertEquals(token, ShareQr.parsePayload("https://webauth.com.au/share/$token"))
    }

    @Test
    fun rejectsDocumentQrAndUnrelatedLinks() {
        assertNull(ShareQr.parsePayload("https://auth.webauth.com.au/d/879661bf-edaf-4d19-ac09-87353cff834f"))
        assertNull(ShareQr.parsePayload("https://example.com/share/$token"))
        assertNull(ShareQr.parsePayload("webauth://connected-apps"))
        assertNull(ShareQr.parsePayload("short"))
    }
}
