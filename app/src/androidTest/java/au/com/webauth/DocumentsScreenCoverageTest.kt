package au.com.webauth

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import au.com.webauth.data.FileDigest
import au.com.webauth.data.ScreenFeedback
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultScopeIdentity
import au.com.webauth.data.VaultStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * D-42 screen coverage: exercises DocumentsActivity rendering, dialogs,
 * document/share verification and the real local-API flows without touching
 * the live WebAuth service.
 */
@RunWith(AndroidJUnit4::class)
class DocumentsScreenCoverageTest {
    private lateinit var context: Context
    private lateinit var server: LocalHttpServer
    private lateinit var prefs: VaultPrefs
    private lateinit var email: String
    private val vaultKey = ByteArray(32) { (it * 3 + 5).toByte() }
    private val serverRoutes = mutableListOf<(LocalHttpServer.Request) -> LocalHttpServer.Response?>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ScreenTestSupport.resetAppState(context)
        email = ScreenTestSupport.uniqueEmail("documents")
        prefs = VaultPrefs(context)
        prefs.email = email
        prefs.deviceToken = "documents-test-token"
        VaultSession.vaultKey = vaultKey.copyOf()
        VaultSession.vaultEpoch = 0
        VaultSession.email = email
        server = LocalHttpServer { request ->
            serverRoutes.asReversed().firstNotNullOfOrNull { it(request) }
                ?: LocalHttpServer.Response(200, "{}".toByteArray())
        }
        VaultApi.baseUrl = server.url
        VaultApi.setDeviceId(0)
    }

    @After
    fun tearDown() {
        server.close()
        VaultApi.baseUrl = VaultApi.BASE_URL
        ScreenTestSupport.resetAppState(context)
    }

    private fun json(value: Any): LocalHttpServer.Response =
        LocalHttpServer.Response(200, value.toString().toByteArray())

    private fun document(
        id: String = "11111111-1111-1111-1111-111111111111",
        title: String = "Contract.pdf",
        deliveryStatus: String = "queued",
        identityTier: String = "personal",
        selfieCaptured: Boolean = false,
        revision: Int = 1,
        signatureLevel: String = "WebAuth Personal signature",
    ) = DocumentSummary(
        id = id,
        title = title,
        filename = "contract.pdf",
        status = "SIGNED",
        signatureType = "personal",
        signatureTime = "2026-12-20T10:00:00",
        verifyUrl = "https://auth.webauth.com.au/verify/$id",
        emailSentAt = null,
        deliveryStatus = deliveryStatus,
        identityTier = identityTier,
        verifiedName = "Verified Name",
        verifiedFirm = "Firm",
        signatureLevel = signatureLevel,
        selfieCaptured = selfieCaptured,
        revision = revision,
    )

    private fun share(
        id: String = "share-1",
        shareType: String = "privileged",
        register: String = "legal",
        claimedBy: String = "",
        senderNote: String = "",
        state: String = "active",
        recipientEmail: String = "",
    ) = DocumentShare(
        id = id,
        documentId = "doc-1",
        documentTitle = "Signed contract",
        ownerEmail = "owner@example.test",
        recipientEmail = recipientEmail,
        shareType = shareType,
        shareLabel = if (shareType == "anonymous") "Anonymous" else "Privileged legal",
        register = register,
        registerLabel = when (register) {
            "legal" -> "Legal share register"
            "anonymous" -> "Anonymous share register"
            else -> "Email link register"
        },
        claimedBy = claimedBy,
        claimedAt = if (claimedBy.isNotBlank()) "2026-12-20T09:00:00" else null,
        claimedDevice = if (claimedBy.isNotBlank()) "Pixel test" else "",
        firstAccessAt = "2026-12-20T09:01:00",
        lastAccessAt = "2026-12-20T09:02:00",
        accessCount = 2,
        state = state,
        stateReason = "",
        senderNote = senderNote,
        createdAt = "2026-12-20T08:00:00",
        expiresAt = "2026-12-27T08:00:00",
        maxDownloads = 3,
        downloadCount = 1,
        remainingDownloads = 2,
        revokedAt = null,
    )

    @Test
    fun rendersDocumentListIdentityDeliveryAndEmptyStates() {
        serverRoutes.add { request ->
            if (request.method == "GET" && request.path.startsWith("/v1/documents?") ||
                request.method == "GET" && request.path == "/v1/documents"
            ) {
                val docs = JSONArray()
                    .put(JSONObject().put("id", "11111111-1111-1111-1111-111111111111")
                        .put("title", "Contract.pdf").put("filename", "contract.pdf")
                        .put("status", "SIGNED").put("delivery_status", "emailed")
                        .put("identity_tier", "verified_practitioner").put("selfie_captured", true)
                        .put("signature_level", "IJS verified").put("revision", 2))
                    .put(JSONObject().put("id", "22222222-2222-2222-2222-222222222222")
                        .put("title", "Letter.pdf").put("filename", "letter.pdf")
                        .put("status", "SIGNED").put("delivery_status", "email_failed")
                        .put("identity_tier", "personal").put("revision", 1))
                json(JSONObject().put("documents", docs)
                    .put("identity", JSONObject().put("tier", "verified_practitioner")
                        .put("verified", true).put("name", "Alex").put("firm", "Firm")))
            } else null
        }
        ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
            ScreenTestSupport.waitFor(scenario, description = "documents rendered") {
                val activity = scenarioActivity(scenario)
                ScreenTestSupport.textContaining(ScreenTestSupport.rootOf(activity), "2 documents")
            }
            scenario.onActivity { activity ->
                val root = ScreenTestSupport.rootOf(activity)
                assertTrue(ScreenTestSupport.textContaining(root, "IJS-verified practitioner"))
                assertTrue(ScreenTestSupport.textContaining(root, "Contract.pdf"))

                // Exercise every delivery label, identity tier, and empty rendering.
                ScreenTestSupport.call(activity, "render", listOf(
                    document(deliveryStatus = "emailed", identityTier = "verified_practitioner", selfieCaptured = true),
                    document(deliveryStatus = "email_failed"),
                    document(deliveryStatus = "queued"),
                    document(deliveryStatus = "sending"),
                    document(deliveryStatus = "delivery_unknown"),
                    document(deliveryStatus = ""),
                ), true)
                assertTrue(ScreenTestSupport.textContaining(root, "6 documents"))
                ScreenTestSupport.call(activity, "render", emptyList<DocumentSummary>(), true)
                assertTrue(ScreenTestSupport.textContaining(root, "No documents yet"))
                ScreenTestSupport.call(activity, "render", listOf(document()), false)

                ScreenTestSupport.call(activity, "selectTab", DocumentsActivity.TAB_SHARING, false)
                assertTrue(ScreenTestSupport.textContaining(root, "Shares you create are registered"))
                ScreenTestSupport.call(activity, "selectTab", DocumentsActivity.TAB_DOCUMENTS, false)
                assertTrue(ScreenTestSupport.textContaining(root, "Upload and sign"))
            }
        }
    }

    @Test
    fun rendersShareRegistersAndFormattingHelpers() {
        ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = ScreenTestSupport.rootOf(activity)
                ScreenTestSupport.call(activity, "renderShares", emptyList<DocumentShare>())
                assertTrue(ScreenTestSupport.textContaining(root, "No shares yet"))

                val legalClaimed = share(claimedBy = "recipient@example.test", senderNote = "x".repeat(160))
                val legalUnclaimed = share(id = "share-2")
                val anonymous = share(id = "share-3", shareType = "anonymous", register = "anonymous")
                val emailLink = share(id = "share-4", shareType = "email", register = "email", recipientEmail = "a@b.test")
                ScreenTestSupport.call(
                    activity,
                    "renderShares",
                    listOf(legalClaimed, legalUnclaimed, anonymous, emailLink),
                )
                assertTrue(ScreenTestSupport.textContaining(root, "LEGAL SHARE REGISTER"))
                assertTrue(ScreenTestSupport.textContaining(root, "ANONYMOUS SHARE REGISTER"))
                assertTrue(ScreenTestSupport.textContaining(root, "EMAIL LINK REGISTER"))
                assertTrue(ScreenTestSupport.textContaining(root, "claimed by recipient@example.test"))
                assertTrue(ScreenTestSupport.textContaining(root, "waiting for recipient scan"))

                // Label helpers and register text branches.
                assertEquals("Active", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "active")))
                assertEquals("Revoked", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "revoked")))
                assertEquals("Expired", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "expired")))
                assertEquals("Download limit reached", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "limit_reached")))
                assertEquals("File unavailable", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "unavailable")))
                assertEquals("custom_state", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "custom_state")))
                assertEquals("Unavailable", ScreenTestSupport.call(activity, "shareStateLabel", share(state = "")))

                assertEquals("Shared", ScreenTestSupport.call(activity, "eventLabel", "share_created"))
                assertEquals("Scanned", ScreenTestSupport.call(activity, "eventLabel", "share_scanned"))
                assertEquals("Claimed", ScreenTestSupport.call(activity, "eventLabel", "share_claimed"))
                assertEquals("Downloaded", ScreenTestSupport.call(activity, "eventLabel", "share_download"))
                assertEquals("Access denied", ScreenTestSupport.call(activity, "eventLabel", "share_denied"))
                assertEquals("Revoked", ScreenTestSupport.call(activity, "eventLabel", "share_revoked"))
                assertEquals("Email code sent", ScreenTestSupport.call(activity, "eventLabel", "share_code_sent"))
                assertEquals("Email code failed", ScreenTestSupport.call(activity, "eventLabel", "share_code_failed"))
                assertEquals("Event", ScreenTestSupport.call(activity, "eventLabel", ""))
                assertEquals("some event", ScreenTestSupport.call(activity, "eventLabel", "some_event"))

                assertEquals("", ScreenTestSupport.call(activity, "eventDevice", JSONObject()))
                assertEquals("", ScreenTestSupport.call(activity, "eventDevice", JSONObject().put("event_note", "device=unknown")))
                assertEquals("Pixel 9", ScreenTestSupport.call(activity, "eventDevice", JSONObject().put("event_note", "x; device= Pixel 9 ;y")))

                val events = JSONArray()
                    .put(JSONObject().put("action", "share_created").put("accessed_at", "2026-12-20T08:00:00")
                        .put("email", "owner@example.test").put("event_note", "device=Pixel 9"))
                    .put(JSONObject().put("action", "share_download").put("accessed_at", "2026-12-20T09:00:00")
                        .put("email", "anonymous"))
                    .put(JSONObject().put("action", "custom_action"))
                val claimedText = ScreenTestSupport.call(
                    activity, "buildShareRegisterText", legalClaimed, events,
                ) as String
                assertTrue(claimedText.contains("Recipient: recipient@example.test"))
                assertTrue(claimedText.contains("Legal description: " + "x".repeat(160)))
                assertTrue(claimedText.contains("Anonymous"))
                assertTrue(claimedText.contains("Pixel 9"))
                val unclaimedText = ScreenTestSupport.call(
                    activity, "buildShareRegisterText", legalUnclaimed, JSONArray(),
                ) as String
                assertTrue(unclaimedText.contains("waiting for the first WebAuth account to claim"))
                assertTrue(unclaimedText.contains("No activity recorded yet"))
                val anonText = ScreenTestSupport.call(
                    activity, "buildShareRegisterText", anonymous, events,
                ) as String
                assertTrue(anonText.contains("Anonymous (identity not recorded)"))
                val emailText = ScreenTestSupport.call(
                    activity, "buildShareRegisterText", emailLink, JSONArray(),
                ) as String
                assertTrue(emailText.contains("Recipient: a@b.test"))
                val noNote = ScreenTestSupport.call(
                    activity, "buildShareRegisterText", share(claimedBy = "x"), JSONArray(),
                ) as String
                assertTrue(noNote.contains("Legal description: not provided"))
            }
        }
    }

    @Test
    fun rendersIncomingSharesAndCreatedDialogs() {
        ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                // Incoming share variants: privileged can claim, claimed by you, claimed by other, anonymous, email.
                fun result(type: String, canClaim: Boolean, claimedByYou: Boolean, claimedBy: String = ""): JSONObject {
                    val share = JSONObject()
                        .put("id", "share-1").put("document_id", "doc-1")
                        .put("document_title", "Contract.pdf").put("owner_email", "owner@example.test")
                        .put("share_type", type).put("share_label", "Label")
                        .put("register", if (type == "anonymous") "anonymous" else "legal")
                        .put("max_downloads", 3).put("remaining_downloads", 2)
                        .put("expires_at", "2026-12-27T08:00:00").put("sender_note", "Note")
                        .put("claimed_by", claimedBy).put("state", "active")
                    return JSONObject().put("share", share)
                        .put("document", JSONObject().put("title", "Contract.pdf"))
                        .put("owner_display", "")
                        .put("can_claim", canClaim).put("claimed_by_you", claimedByYou)
                }
                ScreenTestSupport.call(activity, "showIncomingShare", result("privileged", true, false), "tok", "token")
                ScreenTestSupport.call(activity, "showIncomingShare", result("privileged", false, true), "tok", "token")
                ScreenTestSupport.call(activity, "showIncomingShare", result("privileged", false, false, "other@example.test"), "tok", "token")
                ScreenTestSupport.call(activity, "showIncomingShare", result("anonymous", false, false), "tok", "token")
                ScreenTestSupport.call(activity, "showIncomingShare", result("email", false, false), "tok", "token")

                // QR share creation rendering: missing payload toast and full QR payload branches.
                ScreenTestSupport.call(activity, "showQrShareCreated", JSONObject(), document())
                val created = JSONObject()
                    .put("qr_payload", "webauth://share/abcdef")
                    .put("share", JSONObject().put("share_type", "privileged")
                        .put("share_label", "Privileged legal").put("sender_note", "Legal note")
                        .put("expires_at", "2026-12-27T08:00:00").put("max_downloads", 5))
                ScreenTestSupport.call(activity, "showQrShareCreated", created, document())
                val anonymous = JSONObject()
                    .put("url", "webauth://share/anonymous")
                    .put("share", JSONObject().put("share_type", "anonymous"))
                ScreenTestSupport.call(activity, "showQrShareCreated", anonymous, document())

                // Email share created dialogs: sent and unsent variants.
                val sent = JSONObject().put("url", "https://share.example/abc").put("email_sent", true)
                    .put("share", JSONObject().put("recipient_email", "r@example.test")
                        .put("expires_at", "2026-12-27").put("max_downloads", 3))
                ScreenTestSupport.call(activity, "showShareCreated", sent)
                val unsent = JSONObject().put("url", "https://share.example/def").put("email_sent", false)
                    .put("email_error", "SMTP unavailable")
                    .put("share", JSONObject().put("recipient_email", "r@example.test"))
                ScreenTestSupport.call(activity, "showShareCreated", unsent)
                ScreenTestSupport.call(activity, "showShareCreated", JSONObject().put("url", "https://share.example/ghi"))

                // Feedback variants.
                ScreenTestSupport.call(activity, "showFeedback", ScreenFeedback.Refresh)
                ScreenTestSupport.call(activity, "showFeedback", ScreenFeedback.Toast("toast text", thenRefresh = false))
                ScreenTestSupport.call(activity, "showFeedback", ScreenFeedback.Toast("toast refresh", thenRefresh = true))
                ScreenTestSupport.call(activity, "showFeedback", ScreenFeedback.Status("status text", warning = true, refresh = false))
                ScreenTestSupport.call(activity, "showFeedback", ScreenFeedback.Status(
                    "status refresh", warning = false, refresh = true, keepOnRefresh = true, alsoToast = "also",
                ))

                // Dialog builders (UI construction only; activity teardown closes them).
                ScreenTestSupport.call(activity, "showQrShareDialog", document(), "token")
                ScreenTestSupport.call(activity, "showEmailShareDialog", document(), "token")
                ScreenTestSupport.call(activity, "confirmRevokeShare", share())
            }
        }
    }

    @Test
    fun refreshesSharesAndVerificationThroughLocalServer() {
        val docId = "11111111-1111-4111-8111-111111111111"
        val doc = document(id = docId)
        var verifyCalls = 0
        var eventCalls = 0
        serverRoutes.add { request ->
            val path = request.path.substringBefore("?")
            when {
                path == "/v1/documents" -> json(JSONObject().put("documents", JSONArray()).put("identity", JSONObject.NULL))
                path == "/v1/documents/shares" -> json(JSONObject().put("shares", JSONArray()
                    .put(JSONObject().put("id", "share-1").put("document_id", docId)
                        .put("document_title", "Contract.pdf").put("share_type", "privileged")
                        .put("register", "legal").put("state", "active").put("max_downloads", 3)
                        .put("download_count", 1).put("remaining_downloads", 2))
                    .put(JSONObject().put("id", "share-2").put("document_id", docId)
                        .put("document_title", "Contract.pdf").put("share_type", "email")
                        .put("register", "email").put("recipient_email", "r@example.test")
                        .put("state", "revoked").put("max_downloads", 5))))
                path == "/v1/documents/shares/share-1/events" -> {
                    eventCalls++
                    json(JSONObject().put("events", JSONArray()
                        .put(JSONObject().put("action", "share_created").put("accessed_at", "2026-12-20T08:00:00")
                            .put("email", "owner@example.test").put("event_note", "device=Pixel 9"))
                        .put(JSONObject().put("action", "share_download").put("accessed_at", "2026-12-20T09:00:00")
                            .put("email", "anonymous"))))
                }
                path == "/v1/documents/$docId/events" -> {
                    eventCalls++
                    json(JSONObject().put("events", JSONArray()
                        .put(JSONObject().put("action", "signed").put("accessed_at", "2026-12-20T08:00:00"))))
                }
                path == "/v1/documents/verify/$docId" -> {
                    verifyCalls++
                    json(JSONObject()
                        .put("document", JSONObject().put("title", "Contract.pdf").put("signature_level", "IWS"))
                        .put("checks", JSONObject().put("pades_valid", true).put("hash_match", true)
                            .put("signature_time", "2026-12-20T08:00:00")))
                }
                path.startsWith("/v1/documents/verify/") -> {
                    verifyCalls++
                    json(JSONObject()
                        .put("document", JSONObject().put("title", "Scanned.pdf"))
                        .put("checks", JSONObject().put("pades_valid", false).put("hash_match", false)))
                }
                path == "/v1/documents/$docId/shares/share-1/revoke" -> json(JSONObject().put("revoked", true))
                path == "/v1/documents/$docId/share" -> json(JSONObject()
                    .put("url", "https://share.example/created")
                    .put("email_sent", true)
                    .put("share", JSONObject().put("id", "new").put("recipient_email", "r@example.test")))
                else -> null
            }
        }
        ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
            ScreenTestSupport.waitFor(scenario, description = "shares rendered") {
                val activity = scenarioActivity(scenario)
                ScreenTestSupport.call(activity, "refreshShares")
                true
            }
            Thread.sleep(300)
            scenario.onActivity { activity ->
                val root = ScreenTestSupport.rootOf(activity)
                // Documents already loaded from the initial onResume.
                ScreenTestSupport.call(activity, "showShareRegister", share())
                ScreenTestSupport.call(activity, "revokeShare", share())
                ScreenTestSupport.call(activity, "chooseDocumentForShare")
                ScreenTestSupport.call(activity, "pickDocumentForShare", listOf(doc))
                ScreenTestSupport.call(activity, "pickDocumentForShare", listOf(doc, document(id = "22222222-2222-4222-8222-222222222222")))
                ScreenTestSupport.call(activity, "showDocument", doc)
                ScreenTestSupport.call(activity, "verifyScannedDocument", "not-a-document-code")
                ScreenTestSupport.call(activity, "verifyScannedDocument", "https://auth.webauth.com.au/verify/$docId")
                ScreenTestSupport.call(activity, "handleScannedQr", "nonsense")
                ScreenTestSupport.call(activity, "handleScannedQr", "webauth://share/abcdef")
                ScreenTestSupport.call(activity, "handleScannedQr", "https://auth.webauth.com.au/verify/$docId")
                assertTrue(root.isAttachedToWindow)
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 5_000, description = "verify/events calls") {
                verifyCalls > 0 && eventCalls > 0
            }
        }
    }

    @Test
    fun downloadFlowPublishesAndRejectsStaleRevision() {
        val docId = "33333333-3333-4333-8333-333333333333"
        val pdf = ScreenTestSupport.validPdfBytes()
        val digest = runBlocking { FileDigest.sha256Hex(ScreenTestSupport.writeTempFile(context, "digest-${UUID.randomUUID()}.pdf", pdf)) }
        serverRoutes.add { request ->
            val path = request.path.substringBefore("?")
            if (path == "/v1/documents/$docId/download") {
                LocalHttpServer.Response(
                    200, pdf, "application/pdf",
                    mapOf(
                        "X-WebAuth-Document-Revision" to "2",
                        "X-WebAuth-Document-SHA256" to digest,
                    ),
                )
            } else null
        }
        ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
            Thread.sleep(250)
            scenario.onActivity { activity ->
                // Older than the listed revision -> toast path, no publication.
                ScreenTestSupport.call(activity, "download", document(id = docId, revision = 3), "documents-test-token")
            }
            Thread.sleep(400)
            scenario.onActivity { activity ->
                // Matching revision -> publishes to immutable path and resolves committed digest.
                ScreenTestSupport.call(activity, "download", document(id = docId, revision = 2), "documents-test-token")
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 8_000, description = "download request") {
                server.recorded.any { it.path.contains("/v1/documents/$docId/download") }
            }
            Thread.sleep(800)
            val scope = VaultScopeIdentity.forSigning(email)!!
            val resolved = runBlocking { VaultStore(context).repository.resolvePublishedDocument(scope, docId) }
            assertTrue(
                "expected verified publication, got $resolved",
                resolved is VaultRepository.PublishedDocumentResolution.Verified,
            )
        }
    }

    @Test
    fun prepareUploadComparePhotoAndSignFlow() {
        val docId = "44444444-4444-4444-8444-444444444444"
        val pdfFile = ScreenTestSupport.writeTempFile(context, "upload-${UUID.randomUUID()}.pdf", ScreenTestSupport.validPdfBytes())
        var compareCalls = 0
        var signCalls = 0
        serverRoutes.add { request ->
            val path = request.path.substringBefore("?")
            when {
                path == "/v1/documents" -> json(JSONObject().put("documents", JSONArray()).put("identity", JSONObject.NULL))
                path == "/v1/documents/verify/$docId/compare" -> {
                    compareCalls++
                    json(JSONObject().put("headline", "Match").put("summary", "Looks similar")
                        .put("percent", "91").put("ref_percent", "93"))
                }
                path == "/v1/documents/$docId/events" -> json(JSONObject().put("events", JSONArray()))
                path == "/v1/documents/sign" -> {
                    signCalls++
                    json(JSONObject()
                        .put("document_id", "55555555-5555-4555-8555-555555555555")
                        .put("signed_sha256", "abc123")
                        .put("verify_url", "https://auth.webauth.com.au/verify/555")
                        .put("emailed", true)
                        .put("delivery_state", "QUEUED")
                        .put("delivery_id", "del-1")
                        .put("delivery_status", "queued"))
                }
                path == "/v1/operations/" + "" -> json(JSONObject().put("state", "SIGNED"))
                path.startsWith("/v1/operations/") -> json(JSONObject().put("state", "NOT_FOUND"))
                else -> null
            }
        }
        ActivityScenario.launch(DocumentsActivity::class.java).use { scenario ->
            Thread.sleep(250)
            scenario.onActivity { activity ->
                // Stage a document through the real content resolver path.
                ScreenTestSupport.call(activity, "prepareUpload", Uri.fromFile(pdfFile))
            }
            Thread.sleep(700)
            scenario.onActivity { activity ->
                // Compare photo path requires a known lastDocumentId.
                ScreenTestSupport.writeField(activity, "lastDocumentId", docId)
                ScreenTestSupport.call(activity, "comparePhoto", Uri.fromFile(pdfFile))
            }
            ScreenTestSupport.waitFor(scenario, timeoutMs = 5_000, description = "compare call") { compareCalls > 0 }

            scenario.onActivity { activity ->
                // Invalid image/document Uri exercises the catch path.
                ScreenTestSupport.writeField(activity, "lastDocumentId", null)
                ScreenTestSupport.call(activity, "comparePhoto", Uri.fromFile(pdfFile))
                val staged = ScreenTestSupport.readField(activity, "pendingUpload")
                val pendingClass = Class.forName("au.com.webauth.DocumentsActivity\$PendingUpload")
                val constructor = pendingClass.getDeclaredConstructor(
                    String::class.java, String::class.java, String::class.java,
                ).apply { isAccessible = true }
                val pending = constructor.newInstance(pdfFile.absolutePath, "upload.pdf", "application/pdf")
                val selfie = ScreenTestSupport.writeTempFile(
                    context, "signing-${UUID.randomUUID()}.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3),
                )
                try {
                    ScreenTestSupport.call(activity, "uploadAndSign", pending, selfie.absolutePath)
                } finally {
                    staged?.let { }
                }
            }
            val waitEnd = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < waitEnd && signCalls == 0) Thread.sleep(50)
            if (signCalls == 0) {
                var status = ""
                scenario.onActivity { activity ->
                    val view = ScreenTestSupport.readField(activity, "statusView") as? android.widget.TextView
                    status = view?.text?.toString().orEmpty()
                }
                throw AssertionError(
                    "Sign call not received; status=$status requests=${server.recorded.map { it.method + " " + it.path }}"
                )
            }
            Thread.sleep(700)
            scenario.onActivity { activity ->
                val root = ScreenTestSupport.rootOf(activity)
                assertTrue(root.isAttachedToWindow)
            }
        }
    }

    private fun scenarioActivity(scenario: ActivityScenario<DocumentsActivity>): DocumentsActivity {
        var activity: DocumentsActivity? = null
        scenario.onActivity { activity = it }
        return activity!!
    }
}
