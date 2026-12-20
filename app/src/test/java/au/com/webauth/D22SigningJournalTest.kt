package au.com.webauth

import au.com.webauth.data.FileDigest
import au.com.webauth.data.PriorSigning
import au.com.webauth.data.SignResponse
import au.com.webauth.data.VaultScopeIdentity
import org.junit.Assert.assertNotEquals
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** D-22 signing journal: response reading, digests and duplicate classification. */
class D22SigningJournalTest {

    @Test
    fun flatResponseWithResultIsComplete() {
        val r = SignResponse.parse(
            JSONObject().put("id", "doc-1").put("sha256", "ab12").put("verify_url", "https://v/1").put("emailed", true),
        )
        assertEquals("doc-1", r.documentId)
        assertEquals("ab12", r.resultHash)
        assertEquals("https://v/1", r.verifyUrl)
        assertEquals(true, r.emailed)
        assertTrue(r.hasResult)
    }

    @Test
    fun nestedDocumentObjectIsRead() {
        val r = SignResponse.parse(
            JSONObject()
                .put("emailed", false)
                .put("document", JSONObject().put("id", "doc-2").put("document_sha256", "cd34").put("verify_url", "https://v/2")),
        )
        assertEquals("doc-2", r.documentId)
        assertEquals("cd34", r.resultHash)
        assertEquals(false, r.emailed)
        assertTrue(r.hasResult)
    }

    @Test
    fun missingResultDetailsCannotBeRecordedAsSigned() {
        val r = SignResponse.parse(JSONObject().put("id", "doc-3").put("emailed", true))
        assertFalse("without hash and URL, SIGNED must not be recorded (D-17)", r.hasResult)
    }

    @Test
    fun absentEmailFlagStaysUnknown() {
        assertNull(SignResponse.parse(JSONObject().put("id", "x")).emailed)
    }

    @Test
    fun blankValuesAreIgnored() {
        val r = SignResponse.parse(JSONObject().put("document_id", " ").put("id", "doc-4"))
        assertEquals("doc-4", r.documentId)
    }

    @Test
    fun fileDigestMatchesKnownSha256() {
        val file = Files.createTempFile("digest", ".bin").toFile()
        try {
            file.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                FileDigest.sha256Hex(file),
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun onlySignedIsDefinitelySignedD48() {
        assertTrue(PriorSigning("a", "SIGNED", "d", 1).definitelySigned)
        // D-48: PROCESSING (including result-metadata-missing) is awaiting
        // confirmation, not evidence that a signature exists.
        assertFalse(PriorSigning("a", "PROCESSING", null, 1).definitelySigned)
        assertFalse(PriorSigning("a", "RECONCILIATION_REQUIRED", null, 1).definitelySigned)
        assertFalse(PriorSigning("a", "PREPARED", null, 1).definitelySigned)
    }

    @Test
    fun outcomeMessagesMatchServerEvidenceD48() {
        assertEquals("Signed. A copy was emailed to you.", au.com.webauth.data.SigningOutcomeMessages.signed(true))
        assertEquals("Signed. Email delivery failed; use Download.", au.com.webauth.data.SigningOutcomeMessages.signed(false))
        assertEquals("Signed. Delivery status unavailable; use Download.", au.com.webauth.data.SigningOutcomeMessages.signed(null))
        assertTrue(
            au.com.webauth.data.SigningOutcomeMessages.ACCEPTED_AWAITING_CONFIRMATION
                .startsWith("Signing request accepted. Awaiting confirmation."),
        )
        assertFalse(au.com.webauth.data.SigningOutcomeMessages.acceptedWithoutResult().startsWith("Signed"))
    }

    // ---- Q-7: signing records belong to the account, not the vault key ----

    @Test
    fun signingScopeDoesNotDependOnTheVaultKey() {
        val oldKey = ByteArray(32) { 1 }
        val newKey = ByteArray(32) { 2 }
        val signing = VaultScopeIdentity.forSigning("Ian@Example.com ")!!
        assertEquals("ian@example.com", signing.accountId)
        assertEquals(signing, VaultScopeIdentity.forSigning("ian@example.com"))
        // Vault scopes change with the key; the signing scope never does.
        assertNotEquals(VaultScopeIdentity.forVault("ian@example.com", oldKey), VaultScopeIdentity.forVault("ian@example.com", newKey))
        assertNotEquals(signing.vaultId, VaultScopeIdentity.forVault("ian@example.com", oldKey)!!.vaultId)
        assertNotEquals(signing.vaultId, VaultScopeIdentity.forVault("ian@example.com", newKey)!!.vaultId)
    }

    @Test
    fun noAccountMeansNoSigningScope() {
        assertNull(VaultScopeIdentity.forSigning(null))
        assertNull(VaultScopeIdentity.forSigning("  "))
    }

    @Test
    fun outboxDeliveryFieldsAreReadFromResponse() {
        val r = SignResponse.parse(
            JSONObject()
                .put("id", "doc-outbox")
                .put("sha256", "ab12")
                .put("verify_url", "https://v/3")
                .put("emailed", JSONObject.NULL)
                .put("delivery_state", "queued")
                .put("delivery_id", "server-delivery-1")
                .put("delivery_status", "queued")
                .put("provider_message_id", "Q123"),
        )
        assertEquals("QUEUED", r.deliveryState)
        assertEquals("server-delivery-1", r.deliveryId)
        assertEquals("queued", r.deliveryStatus)
        assertEquals("Q123", r.providerMessageId)
        assertNull(r.emailed)
        assertTrue(r.hasResult)
    }

    @Test
    fun outcomeMessagesFollowOutboxDeliveryState() {
        assertEquals(
            "Signed. Your copy is queued for email; use Download if it doesn't arrive.",
            au.com.webauth.data.SigningOutcomeMessages.signed(null, "QUEUED"),
        )
        assertEquals(
            "Signed. Email delivery is uncertain; use Download.",
            au.com.webauth.data.SigningOutcomeMessages.signed(null, "DELIVERY_UNKNOWN"),
        )
        assertEquals(
            "Signed. Email delivery failed; use Download.",
            au.com.webauth.data.SigningOutcomeMessages.signed(false, "FAILED"),
        )
    }
}
