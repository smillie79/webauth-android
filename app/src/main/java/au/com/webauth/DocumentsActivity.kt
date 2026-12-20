package au.com.webauth

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputFilter
import android.text.InputType
import android.util.Patterns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import au.com.webauth.consistency.SigningInputPolicy
import au.com.webauth.io.PdfRendererDocumentValidator
import au.com.webauth.ui.Palette
import au.com.webauth.ui.card
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.copySensitive
import au.com.webauth.ui.dp
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.shortDate
import au.com.webauth.ui.text
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import au.com.webauth.data.FileDigest
import au.com.webauth.data.PriorSigning
import au.com.webauth.data.SigningOutcomeMessages
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultStore
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.resume
import au.com.webauth.consistency.DownloadRevisionPolicy
import au.com.webauth.data.ScreenFeedback
import au.com.webauth.data.ScreenFeedbackPolicy

class DocumentsActivity : AppCompatActivity() {
    private lateinit var prefs: VaultPrefs
    private lateinit var scrollView: ScrollView
    private lateinit var documentsPanel: LinearLayout
    private lateinit var sharingPanel: LinearLayout
    private lateinit var docsTab: TextView
    private lateinit var sharingTab: TextView
    private lateinit var listHost: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var tierView: TextView
    private lateinit var shareListHost: LinearLayout
    private lateinit var shareStatusView: TextView
    private var busy = false
    private var currentTab = TAB_DOCUMENTS
    private var documents: List<DocumentSummary> = emptyList()
    private var accountIdentity: DocumentIdentity? = null
    private var pendingUpload: PendingUpload? = null
    private var pendingStage = PendingStage.NONE
    private var pendingCameraActionTag: String? = null
    private var pendingScanMode = SCAN_DOCUMENT
    private var lastDocumentId: String? = null
    private var resumePendingAuth = false
    private val fileStore by lazy { DocumentFileStore(applicationContext) }

    private enum class PendingStage { NONE, AWAITING_AUTH, AWAITING_SELFIE }

    private data class PendingUpload(
        val path: String,
        val name: String,
        val mime: String,
    )

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) prepareUpload(uri)
    }
    private val openPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) comparePhoto(uri)
    }
    private val scanQr = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (!contents.isNullOrBlank()) {
            if (pendingScanMode == SCAN_SHARE) handleScannedQr(contents) else verifyScannedDocument(contents)
        }
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val tag = pendingCameraActionTag
        pendingCameraActionTag = null
        if (granted && tag != null) {
            performCameraAction(tag)
        } else if (!granted) {
            if (tag == CAMERA_SELFIE) {
                pendingUpload?.let { deletePendingFileAsync(it.path) }
                pendingUpload = null
                pendingStage = PendingStage.NONE
            }
            toast("Camera permission is needed for this action.")
        }
    }
    private val selfieCapture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = pendingUpload
        pendingUpload = null
        pendingStage = PendingStage.NONE
        val path = result.data?.getStringExtra(SelfieCaptureActivity.EXTRA_PATH)
        if (result.resultCode != RESULT_OK || pending == null || path.isNullOrBlank()) {
            if (pending != null) deletePendingFileAsync(pending.path)
            if (!path.isNullOrBlank()) deleteSelfieFileAsync(path)
            toast("Signing photo was not captured.")
            return@registerForActivityResult
        }
        uploadAndSign(pending, path)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        prefs = VaultPrefs(this)
        if (VaultSession.vaultKey == null) {
            toast("Unlock the vault first.")
            finish()
            return
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                fileStore.cleanStaleSelfies(now)
                // D-55: keep every file referenced by a committed publication
                // record; clean only unreferenced orphans/stale downloads.
                val store = VaultStore(this@DocumentsActivity)
                val scope = store.signingScope()
                if (scope != null) {
                    val referenced = runCatching {
                        store.repository.publishedDocumentsForAccount(scope.accountId)
                            .map { it.localPath }
                            .toSet()
                    }.getOrNull()
                    if (referenced != null) {
                        fileStore.cleanStaleDocuments(now, referencedPaths = referenced)
                    }
                }
                fileStore.cleanStalePendingUploads(now)
            }
        }
        val context = this
        val root = context.screenRoot()
        scrollView = ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scrollView.addView(column)
        root.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(context.screenHeader("Documents") { finish() })
        column.addView(buildTabBar())
        documentsPanel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        sharingPanel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(documentsPanel)
        column.addView(sharingPanel)
        buildDocumentsPanel(context)
        buildSharingPanel(context)
        setContentView(root)
        if (savedInstanceState != null) {
            restoreState(savedInstanceState)
        } else {
            currentTab = if (intent.getStringExtra(EXTRA_TAB) == TAB_SHARING) TAB_SHARING else TAB_DOCUMENTS
        }
        selectTab(currentTab, load = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CURRENT_TAB, currentTab)
        outState.putString(STATE_PENDING_SCAN_MODE, pendingScanMode)
        lastDocumentId?.let { outState.putString(STATE_LAST_DOCUMENT_ID, it) }
        pendingCameraActionTag?.let { outState.putString(STATE_CAMERA_ACTION, it) }
        pendingUpload?.let { upload ->
            outState.putString(STATE_PENDING_UPLOAD_PATH, upload.path)
            outState.putString(STATE_PENDING_UPLOAD_NAME, upload.name)
            outState.putString(STATE_PENDING_UPLOAD_MIME, upload.mime)
            outState.putString(STATE_PENDING_STAGE, pendingStage.name)
        }
    }

    private fun restoreState(state: Bundle) {
        currentTab = state.getString(STATE_CURRENT_TAB) ?: TAB_DOCUMENTS
        pendingScanMode = state.getString(STATE_PENDING_SCAN_MODE) ?: SCAN_DOCUMENT
        lastDocumentId = state.getString(STATE_LAST_DOCUMENT_ID)
        pendingCameraActionTag = state.getString(STATE_CAMERA_ACTION)
        val path = state.getString(STATE_PENDING_UPLOAD_PATH)
        val name = state.getString(STATE_PENDING_UPLOAD_NAME)
        val mime = state.getString(STATE_PENDING_UPLOAD_MIME)
        val stage = runCatching {
            PendingStage.valueOf(state.getString(STATE_PENDING_STAGE) ?: PendingStage.NONE.name)
        }.getOrDefault(PendingStage.NONE)
        if (!path.isNullOrBlank() && !name.isNullOrBlank() && !mime.isNullOrBlank() &&
            stage != PendingStage.NONE && File(path).isFile
        ) {
            // The device token is intentionally not saved in instance state;
            // uploadAndSign reads the current session token when it needs it.
            pendingUpload = PendingUpload(path, name, mime)
            pendingStage = stage
            resumePendingAuth = stage == PendingStage.AWAITING_AUTH && pendingCameraActionTag == null
        } else if (!path.isNullOrBlank() && File(path).isFile) {
            deletePendingFileAsync(path)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::prefs.isInitialized || VaultSession.vaultKey == null) return
        if (resumePendingAuth && pendingUpload != null &&
            pendingStage == PendingStage.AWAITING_AUTH &&
            pendingCameraActionTag == null && !busy
        ) {
            resumePendingAuth = false
            authenticateForSigning()
        }
        if (currentTab == TAB_SHARING) refreshShares() else refreshDocuments()
    }

    override fun onDestroy() {
        if (isFinishing && !busy) {
            pendingUpload?.let { upload -> Thread { fileStore.deletePendingFile(upload.path) }.start() }
        }
        super.onDestroy()
    }

    private fun buildTabBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(8)
            }
        }
        docsTab = tabView("Documents") { selectTab(TAB_DOCUMENTS) }
        sharingTab = tabView("Sharing") { selectTab(TAB_SHARING) }
        row.addView(docsTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })
        row.addView(sharingTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
        })
        return row
    }

    private fun tabView(label: String, onClick: () -> Unit): TextView =
        text(label, 15f, Palette.SLATE, bold = true, gravity = Gravity.CENTER).apply {
            setPadding(dp(10), dp(12), dp(10), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun selectTab(tab: String, load: Boolean = true) {
        currentTab = if (tab == TAB_SHARING) TAB_SHARING else TAB_DOCUMENTS
        val sharing = currentTab == TAB_SHARING
        documentsPanel.visibility = if (sharing) View.GONE else View.VISIBLE
        sharingPanel.visibility = if (sharing) View.VISIBLE else View.GONE
        docsTab.setTextColor(if (sharing) Palette.SLATE else Palette.GOLD)
        sharingTab.setTextColor(if (sharing) Palette.GOLD else Palette.SLATE)
        docsTab.background = if (sharing) null else ContextCompat.getDrawable(this, R.drawable.bg_pill_gold)
        sharingTab.background = if (sharing) ContextCompat.getDrawable(this, R.drawable.bg_pill_gold) else null
        scrollView.post { scrollView.scrollTo(0, 0) }
        if (load) {
            if (sharing) refreshShares() else refreshDocuments()
        }
    }

    private fun buildDocumentsPanel(context: DocumentsActivity) {
        tierView = context.text(
            "Signing tier is determined from your account and the IJS registry.",
            12f, Palette.GOLD,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4) }
        }
        documentsPanel.addView(tierView)
        documentsPanel.addView(context.primaryButton("Upload and sign", R.drawable.ic_add) {
            openDocument.launch(arrayOf("application/pdf", "image/*"))
        })
        documentsPanel.addView(context.outlineButton("Verify a document QR", R.drawable.ic_qr_code) {
            withCamera(CAMERA_DOC_SCAN) { launchScanner("Scan the WebAuth document QR", SCAN_DOCUMENT) }
        })
        statusView = context.text("", 12f, Palette.MUTED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14); bottomMargin = context.dp(8) }
        }
        documentsPanel.addView(statusView)
        listHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        documentsPanel.addView(listHost)
    }

    private fun buildSharingPanel(context: DocumentsActivity) {
        sharingPanel.addView(context.text(
            "Shares you create are registered here: the type, who scanned or claimed the QR, and each time the file was downloaded.",
            13f, Palette.SLATE,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4); bottomMargin = context.dp(6) }
        })
        sharingPanel.addView(context.primaryButton("Create QR share", R.drawable.ic_share) {
            chooseDocumentForShare()
        })
        sharingPanel.addView(context.outlineButton("Scan share QR", R.drawable.ic_qr_code) {
            withCamera(CAMERA_SHARE_SCAN) { launchScanner("Scan the WebAuth share QR", SCAN_SHARE) }
        })
        shareStatusView = context.text("", 12f, Palette.MUTED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14); bottomMargin = context.dp(8) }
        }
        sharingPanel.addView(shareStatusView)
        shareListHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        sharingPanel.addView(shareListHost)
        sharingPanel.addView(context.text(
            "Privileged legal shares bind to the first signed-in WebAuth account that claims them. Anonymous shares are access-logged without recording the recipient.",
            12f, Palette.MUTED,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(16) }
        })
    }

    private fun token(): String? = prefs.deviceToken

    /**
     * Reload the document list. With [preserveStatus], the current status
     * message (e.g. an unknown signing outcome warning) is left on screen:
     * the list still updates, but neither progress, count nor a load error
     * replaces the message the user needs to read.
     */
    private fun refreshDocuments(preserveStatus: Boolean = false) {
        val token = token() ?: return
        if (!preserveStatus) {
            statusView.setTextColor(Palette.MUTED)
            statusView.text = "Loading documents…"
        }
        lifecycleScope.launch {
            try {
                // D-47: reconcile any unresolved signing before showing history.
                reconcilePendingSignings(token)
                val list = withContext(Dispatchers.IO) { VaultApi.listDocuments(token) }
                accountIdentity = list.identity
                documents = list.documents
                tierView.text = when {
                    list.identity?.verified == true ->
                        "IJS-verified practitioner: ${list.identity.name.ifBlank { prefs.email.orEmpty() }}" +
                            list.identity.firm.takeIf { it.isNotBlank() }?.let { ", $it" }.orEmpty()
                    else ->
                        "WebAuth Personal signature — bound to your account."
                }
                render(list.documents, updateStatus = !preserveStatus)
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                if (!preserveStatus) {
                    statusView.setTextColor(Palette.RED)
                    statusView.text = exc.message ?: "Could not load documents."
                }
            }
        }
    }

    private fun refreshShares() {
        val token = token() ?: return
        shareStatusView.setTextColor(Palette.MUTED)
        shareStatusView.text = "Loading shares…"
        lifecycleScope.launch {
            try {
                val shares = withContext(Dispatchers.IO) { VaultApi.listShares(token) }
                renderShares(shares)
            } catch (exc: Exception) {
                shareStatusView.setTextColor(Palette.RED)
                shareStatusView.text = exc.message ?: "Could not load shares."
            }
        }
    }

    private fun render(docs: List<DocumentSummary>, updateStatus: Boolean = true) {
        listHost.removeAllViews()
        if (docs.isEmpty()) {
            if (updateStatus) statusView.setTextColor(Palette.MUTED)
            if (updateStatus) statusView.text = "No documents yet. Upload one to sign it with your account signing certificate."
            return
        }
        if (updateStatus) statusView.setTextColor(Palette.MUTED)
        if (updateStatus) statusView.text = "${docs.size} document${if (docs.size == 1) "" else "s"}"
        val context = this
        docs.forEach { doc ->
            val status = if (doc.identityTier == "verified_practitioner") {
                "IJS-verified practitioner signature"
            } else {
                "WebAuth Personal signature"
            }
            val delivery = when {
                doc.deliveryStatus.startsWith("emailed") -> " · emailed"
                doc.deliveryStatus == "email_failed" -> " · email failed"
                doc.deliveryStatus == "queued" -> " · email queued"
                doc.deliveryStatus == "sending" -> " · email sending"
                doc.deliveryStatus == "delivery_unknown" -> " · email unconfirmed"
                else -> ""
            } + if (doc.selfieCaptured) " · photo" else ""
            listHost.addView(context.card(R.drawable.ic_document, doc.title, "$status$delivery") {
                showDocument(doc)
            })
        }
    }

    private fun renderShares(shares: List<DocumentShare>) {
        shareListHost.removeAllViews()
        if (shares.isEmpty()) {
            shareStatusView.setTextColor(Palette.MUTED)
            shareStatusView.text = "No shares yet. Create a QR share for a signed PDF, or scan someone else's share QR."
            return
        }
        val legal = shares.filter { it.register == "legal" }
        val anonymous = shares.filter { it.register == "anonymous" }
        val email = shares.filter { it.register == "email" }
        shareStatusView.setTextColor(Palette.MUTED)
        shareStatusView.text = buildString {
            append("${legal.size} legal · ${anonymous.size} anonymous")
            if (email.isNotEmpty()) {
                append(" · ${email.size} email link${if (email.size == 1) "" else "s"}")
            }
        }
        renderShareSection(
            "LEGAL SHARE REGISTER",
            "Privileged legal shares with the sender's description, recorded recipient, time and downloads.",
            legal,
            if (legal.isEmpty()) "No legal shares yet." else "",
        )
        renderShareSection(
            "ANONYMOUS SHARE REGISTER",
            "Kept separate from the legal register. Anonymous shares do not record a recipient identity or legal description.",
            anonymous,
            if (anonymous.isEmpty()) "No anonymous shares yet." else "",
        )
        if (email.isNotEmpty()) {
            renderShareSection(
                "EMAIL LINK REGISTER",
                "Secure links sent by email with a one-time code.",
                email,
                "",
            )
        }
    }

    private fun renderShareSection(
        heading: String,
        explanation: String,
        shares: List<DocumentShare>,
        emptyText: String,
    ) {
        val context = this
        shareListHost.addView(context.text(heading, 11f, Palette.GOLD, bold = true).apply {
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(18); bottomMargin = dp(4) }
        })
        shareListHost.addView(context.text(explanation, 12f, Palette.MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        })
        if (shares.isEmpty()) {
            shareListHost.addView(context.text(emptyText, 12f, Palette.MUTED).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            })
            return
        }
        shares.forEach { share ->
            val who = when (share.shareType) {
                "privileged" -> if (share.claimedBy.isNotBlank()) {
                    "claimed by ${share.claimedBy}"
                } else {
                    "waiting for recipient scan"
                }
                "anonymous" -> "anonymous access"
                else -> share.recipientEmail.ifBlank { "email link" }
            }
            val subtitle = buildString {
                appendLine("${share.shareLabel} · $who")
                if (share.register == "legal" && share.senderNote.isNotBlank()) {
                    val shortNote = if (share.senderNote.length > 140) {
                        share.senderNote.take(140) + "…"
                    } else {
                        share.senderNote
                    }
                    appendLine("Description: $shortNote")
                }
                append("${shareStateLabel(share)} · ${share.downloadCount}/${share.maxDownloads} downloads · ${shortDate(share.createdAt)}")
            }
            shareListHost.addView(context.card(
                if (share.register == "anonymous") R.drawable.ic_qr_code else R.drawable.ic_share,
                share.documentTitle.ifBlank { "Document" },
                subtitle,
            ) {
                showShareRegister(share)
            })
        }
    }

    private fun shareStateLabel(share: DocumentShare): String = when (share.state) {
        "active" -> "Active"
        "revoked" -> "Revoked"
        "expired" -> "Expired"
        "limit_reached" -> "Download limit reached"
        "unavailable" -> "File unavailable"
        else -> share.state.ifBlank { "Unavailable" }
    }

    private fun showShareRegister(share: DocumentShare) {
        val token = token() ?: return
        lifecycleScope.launch {
            try {
                val events = withContext(Dispatchers.IO) { VaultApi.shareEvents(token, share.id) }
                val builder = AlertDialog.Builder(this@DocumentsActivity)
                    .setTitle(share.registerLabel)
                    .setMessage(buildShareRegisterText(share, events))
                    .setPositiveButton("Close", null)
                if (share.state == "active") {
                    builder.setNeutralButton("Revoke") { _, _ -> confirmRevokeShare(share) }
                }
                builder.show()
            } catch (exc: Exception) {
                shareStatusView.setTextColor(Palette.RED)
                shareStatusView.text = exc.message ?: "Could not load the share register."
                toast(exc.message ?: "Could not load the share register.")
            }
        }
    }

    private fun buildShareRegisterText(share: DocumentShare, events: JSONArray): String {
        val lines = mutableListOf<String>()
        lines += share.documentTitle.ifBlank { "Document" }
        lines += ""
        lines += "Register: ${share.registerLabel}"
        lines += "Type: ${share.shareLabel}"
        lines += "Shared by: ${share.ownerEmail.ifBlank { prefs.email.orEmpty() }}"
        lines += "Created: ${shortDate(share.createdAt)}"
        lines += "Expires: ${shortDate(share.expiresAt)}"
        lines += "Status: ${shareStateLabel(share)}"
        when (share.shareType) {
            "privileged" -> if (share.claimedBy.isNotBlank()) {
                val claim = buildString {
                    append("Recipient: ${share.claimedBy}")
                    if (share.claimedAt != null) append(" — claimed ${shortDate(share.claimedAt)}")
                    if (share.claimedDevice.isNotBlank()) append(" (${share.claimedDevice})")
                }
                lines += claim
            } else {
                lines += "Recipient: waiting for the first WebAuth account to claim"
            }
            "anonymous" -> lines += "Recipient: Anonymous (identity not recorded)"
            else -> if (share.recipientEmail.isNotBlank()) lines += "Recipient: ${share.recipientEmail}"
        }
        lines += "Downloads: ${share.downloadCount} of ${share.maxDownloads}"
        if (share.senderNote.isNotBlank()) {
            lines += if (share.register == "legal") {
                "Legal description: ${share.senderNote}"
            } else {
                "Note: ${share.senderNote}"
            }
        } else if (share.register == "legal") {
            lines += "Legal description: not provided"
        }
        lines += ""
        lines += "Activity register:"
        if (events.length() == 0) {
            lines += "• No activity recorded yet."
        }
        val limit = minOf(events.length(), 50)
        for (index in 0 until limit) {
            val event = events.optJSONObject(index) ?: continue
            val whenText = shortDate(event.optString("accessed_at").ifBlank { null })
            val who = event.optString("email").let { if (it.equals("anonymous", ignoreCase = true)) "Anonymous" else it }
            val device = eventDevice(event)
            val line = buildString {
                append("• $whenText — ${eventLabel(event.optString("action"))}")
                if (who.isNotBlank()) append(" — $who")
                if (device.isNotBlank()) append(" ($device)")
            }
            lines += line
        }
        return lines.joinToString("\n")
    }

    private fun eventLabel(action: String): String = when (action) {
        "share_created" -> "Shared"
        "share_scanned" -> "Scanned"
        "share_claimed" -> "Claimed"
        "share_download" -> "Downloaded"
        "share_denied" -> "Access denied"
        "share_revoked" -> "Revoked"
        "share_code_sent" -> "Email code sent"
        "share_code_failed" -> "Email code failed"
        else -> action.ifBlank { "Event" }.replace('_', ' ')
    }

    private fun eventDevice(event: JSONObject): String {
        val note = event.optString("event_note")
        val device = Regex("device=([^;]+)").find(note)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return if (device.isBlank() || device.equals("unknown", ignoreCase = true)) "" else device
    }

    private fun confirmRevokeShare(share: DocumentShare) {
        AlertDialog.Builder(this)
            .setTitle("Revoke share?")
            .setMessage(
                "Revoke the ${share.shareLabel.lowercase()} share of \"${share.documentTitle.ifBlank { "this document" }}\"? " +
                    "Anyone holding the QR code will no longer be able to open it."
            )
            .setNegativeButton("Keep", null)
            .setPositiveButton("Revoke") { _, _ -> revokeShare(share) }
            .show()
    }

    private fun revokeShare(share: DocumentShare) {
        val token = token() ?: return
        lifecycleScope.launch {
            try {
                val revoked = withContext(Dispatchers.IO) {
                    VaultApi.revokeShare(token, share.documentId, share.id)
                }
                toast(if (revoked) "Share revoked." else "The share was already revoked.")
                refreshShares()
            } catch (exc: Exception) {
                toast(exc.message ?: "Could not revoke the share.")
            }
        }
    }

    private fun chooseDocumentForShare() {
        val token = token() ?: return
        if (documents.isNotEmpty()) {
            pickDocumentForShare(documents)
            return
        }
        shareStatusView.setTextColor(Palette.SLATE)
        shareStatusView.text = "Loading documents…"
        lifecycleScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { VaultApi.listDocuments(token) }
                accountIdentity = list.identity
                documents = list.documents
                if (documents.isEmpty()) {
                    shareStatusView.setTextColor(Palette.MUTED)
                    shareStatusView.text = "Upload and sign a document first."
                    toast("Upload and sign a document first.")
                } else {
                    shareStatusView.text = ""
                    pickDocumentForShare(documents)
                }
            } catch (exc: Exception) {
                shareStatusView.setTextColor(Palette.RED)
                shareStatusView.text = exc.message ?: "Could not load documents."
            }
        }
    }

    private fun pickDocumentForShare(docs: List<DocumentSummary>) {
        if (docs.size == 1) {
            showQrShareDialog(docs[0], token() ?: return)
            return
        }
        val titles = docs.map { it.title.ifBlank { it.filename.ifBlank { "Document" } } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose a document to share")
            .setItems(titles) { _, which ->
                val doc = docs.getOrNull(which) ?: return@setItems
                showQrShareDialog(doc, token() ?: return@setItems)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showQrShareDialog(doc: DocumentSummary, authToken: String) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        content.addView(text(
            "Choose how this PDF can be opened. Legal shares record a description and recipient in the legal share register; anonymous shares are kept in a separate register.",
            13f, Palette.MUTED,
        ))
        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val privilegedButton = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Privileged legal"
            textSize = 15f
            setTextColor(Palette.PARCHMENT)
            buttonTintList = ColorStateList.valueOf(Palette.GOLD)
            tag = "privileged"
        }
        val anonymousButton = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Anonymous"
            textSize = 15f
            setTextColor(Palette.PARCHMENT)
            buttonTintList = ColorStateList.valueOf(Palette.GOLD)
            tag = "anonymous"
        }
        radioGroup.addView(privilegedButton)
        radioGroup.addView(anonymousButton)
        privilegedButton.isChecked = true
        content.addView(radioGroup)
        val typeHelp = text(
            "Recipient must scan the QR in WebAuth. The first signed-in account to claim is recorded by email, time and device; only that account can then download the file.",
            12f, Palette.SLATE,
        ).apply { setPadding(0, dp(2), 0, dp(4)) }
        content.addView(typeHelp)
        val noteBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        noteBlock.addView(text("Legal share description", 12f, Palette.SLATE))
        val noteInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = "Explain why this document is being shared"
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.PARCHMENT)
            minLines = 2
            maxLines = 4
            filters = arrayOf(InputFilter.LengthFilter(500))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnFocusChangeListener { _, _ -> Unit }
        }
        noteBlock.addView(noteInput)
        noteBlock.addView(text(
            "Optional. Recorded in the legal share register, the audit log and shown to the recipient.",
            11f, Palette.MUTED,
        ).apply { setPadding(0, dp(4), 0, 0) })
        content.addView(noteBlock)
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val anonymous = checkedId == anonymousButton.id
            typeHelp.text = if (anonymous) {
                "Anyone with the QR can download in WebAuth until it expires or reaches the limit. Access is recorded as Anonymous, so the recipient identity is not recorded."
            } else {
                "Recipient must scan the QR in WebAuth. The first signed-in account to claim is recorded by email, time and device; only that account can then download the file."
            }
            noteBlock.visibility = if (anonymous) View.GONE else View.VISIBLE
        }

        content.addView(text("Expires (days)", 12f, Palette.SLATE).apply {
            setPadding(0, dp(12), 0, dp(4))
        })
        val daysInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("7")
            setSingleLine(true)
        }
        content.addView(daysInput)
        content.addView(text("Downloads", 12f, Palette.SLATE).apply {
            setPadding(0, dp(10), 0, dp(4))
        })
        val downloadsInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("3")
            setSingleLine(true)
        }
        content.addView(downloadsInput)

        val status = text("", 12f, Palette.RED).apply { setPadding(0, dp(8), 0, 0) }
        content.addView(status)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Share by QR — ${doc.title}")
            .setView(content)
            .setNegativeButton("Cancel", null)
            .create()

        lateinit var createButton: android.widget.Button
        createButton = primaryButton("Create QR share", R.drawable.ic_share) {
            val days = daysInput.text.toString().toIntOrNull() ?: 0
            val maxDownloads = downloadsInput.text.toString().toIntOrNull() ?: 0
            if (days !in 1..30) {
                status.text = "Expiry must be 1 to 30 days."
                return@primaryButton
            }
            if (maxDownloads !in 1..20) {
                status.text = "Download limit must be 1 to 20."
                return@primaryButton
            }
            val shareType = if (radioGroup.checkedRadioButtonId == anonymousButton.id) "anonymous" else "privileged"
            val description = if (shareType == "privileged") noteInput.text.toString().trim() else ""
            status.setTextColor(Palette.MUTED)
            status.text = "Creating QR share…"
            createButton.isEnabled = false
            lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        VaultApi.shareDocument(
                            authToken, doc.id, "", days, maxDownloads, description, shareType,
                        )
                    }
                    dialog.dismiss()
                    showQrShareCreated(result, doc)
                    refreshShares()
                } catch (exc: Exception) {
                    createButton.isEnabled = true
                    status.setTextColor(Palette.RED)
                    status.text = exc.message ?: "Could not create the QR share."
                }
            }
        }
        content.addView(createButton)
        dialog.show()
    }

    private fun showQrShareCreated(result: JSONObject, doc: DocumentSummary) {
        val share = result.optJSONObject("share") ?: JSONObject()
        val shareType = share.optString("share_type").ifBlank { "privileged" }
        val shareLabel = share.optString("share_label").ifBlank {
            if (shareType == "anonymous") "Anonymous" else "Privileged legal"
        }
        val payload = result.optString("qr_payload").ifBlank { result.optString("url") }
        if (payload.isBlank()) {
            toast("The share was created but no QR code was returned.")
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        content.addView(text(shareLabel, 16f, Palette.GOLD, bold = true))
        content.addView(text(doc.title, 14f, Palette.PARCHMENT).apply {
            setPadding(0, dp(4), 0, dp(2))
        })
        val description = share.optString("sender_note").trim()
        if (description.isNotBlank()) {
            content.addView(text("Legal description: $description", 12f, Palette.SLATE).apply {
                setPadding(0, dp(2), 0, dp(4))
            })
        }
        val qr = ImageView(this).apply {
            setImageBitmap(ShareQr.encode(payload, 720))
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = "WebAuth share QR code"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(300),
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }
        content.addView(qr)
        val hint = if (shareType == "anonymous") {
            "Anyone with this QR can scan it in WebAuth and download the file until it expires or reaches the limit. Access is recorded as Anonymous."
        } else {
            "Have the recipient open WebAuth → Document Sharing → Scan share QR. The first signed-in account to claim this code is recorded as the recipient and only that account can download the file."
        }
        content.addView(text(hint, 13f, Palette.SLATE))
        content.addView(text(
            "Expires ${shortDate(share.optString("expires_at").ifBlank { null })} · " +
                "${share.optInt("max_downloads", 0)} download(s)",
            12f, Palette.MUTED,
        ).apply { setPadding(0, dp(8), 0, 0) })

        AlertDialog.Builder(this)
            .setTitle("Share QR ready")
            .setView(content)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy code") { _, _ ->
                copySensitive("WebAuth share QR", payload, clearAfterMs = 120_000)
                toast("Share code copied.")
            }
            .show()
    }

    private fun handleScannedQr(contents: String) {
        val shareToken = ShareQr.parsePayload(contents)
        if (shareToken != null) {
            verifyScannedShare(shareToken)
            return
        }
        val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
            .find(contents)?.value
        if (uuid != null) {
            verifyScannedDocument(contents)
            return
        }
        toast("That QR is not a WebAuth document or share code.")
    }

    private fun verifyScannedShare(shareToken: String) {
        val authToken = token() ?: return
        shareStatusView.setTextColor(Palette.SLATE)
        shareStatusView.text = "Checking share…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { VaultApi.scanShare(authToken, shareToken) }
                shareStatusView.text = ""
                showIncomingShare(result, shareToken, authToken)
            } catch (exc: Exception) {
                shareStatusView.setTextColor(Palette.RED)
                shareStatusView.text = exc.message ?: "Could not open the share."
                toast(exc.message ?: "Could not open the share.")
            }
        }
    }

    private fun showIncomingShare(result: JSONObject, shareToken: String, authToken: String) {
        val shareJson = result.optJSONObject("share") ?: JSONObject()
        val docJson = result.optJSONObject("document") ?: JSONObject()
        val share = VaultApi.parseShare(shareJson, docJson.optString("title"))
        val owner = result.optString("owner_display").ifBlank { share.ownerEmail }
        val canClaim = result.optBoolean("can_claim", false)
        val claimedByYou = result.optBoolean("claimed_by_you", false)
        val title = share.documentTitle.ifBlank { docJson.optString("title").ifBlank { "Shared document" } }
        val body = buildString {
            appendLine(title)
            appendLine()
            appendLine("From: ${owner.ifBlank { "WebAuth user" }}")
            appendLine("Type: ${share.shareLabel}")
            appendLine("Expires: ${shortDate(share.expiresAt)}")
            appendLine("Downloads remaining: ${share.remainingDownloads} of ${share.maxDownloads}")
            if (share.senderNote.isNotBlank()) {
                appendLine(
                    if (share.shareType == "privileged") "Legal description: ${share.senderNote}"
                    else "Note: ${share.senderNote}"
                )
            }
            appendLine()
            when (share.shareType) {
                "privileged" -> when {
                    canClaim -> append(
                        "Accepting this privileged legal share binds it to ${prefs.email.orEmpty()} " +
                            "and records the claim time and device. Only this account can then download it."
                    )
                    claimedByYou -> append("This privileged legal share is already claimed by your account.")
                    else -> append(
                        "This privileged legal share is claimed by ${share.claimedBy.ifBlank { "another account" }}."
                    )
                }
                "anonymous" -> append(
                    "This anonymous share can be opened by anyone holding the QR until it expires or reaches the limit. Access is recorded as Anonymous."
                )
                else -> append("This QR is not a WebAuth share.")
            }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (share.shareType == "privileged") "Privileged legal share" else "Anonymous share")
            .setMessage(body)
            .setNegativeButton("Close", null)
        if (share.shareType != "email" && share.state == "active") {
            val buttonLabel = if (canClaim) "Claim and download" else "Download PDF"
            builder.setPositiveButton(buttonLabel) { _, _ ->
                acceptAndDownloadShared(authToken, shareToken, share.id, title)
            }
        }
        builder.show()
    }

    private fun acceptAndDownloadShared(
        authToken: String,
        shareToken: String,
        shareId: String,
        title: String,
    ) {
        shareStatusView.setTextColor(Palette.SLATE)
        shareStatusView.text = "Downloading shared PDF…"
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    // D-57: account-isolated, digest-derived path (no filtered-ID collisions).
                    val account = VaultStore(this@DocumentsActivity).signingScope()?.accountId
                    val target = fileStore.sharedDocumentFile(account, shareId.ifBlank { shareToken })
                    VaultApi.downloadSharedDocumentToFile(authToken, shareToken, target, validator = { PdfRendererDocumentValidator.validate(it) })
                }
                shareStatusView.text = ""
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@DocumentsActivity,
                    "${packageName}.fileprovider",
                    file,
                )
                AlertDialog.Builder(this@DocumentsActivity)
                    .setTitle("Shared PDF downloaded")
                    .setMessage(
                        "$title\n\nThe download was recorded in the share register. " +
                            "Open the PDF now or forward it from here."
                    )
                    .setPositiveButton("Open") { _, _ ->
                        val open = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/pdf")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        try {
                            startActivity(Intent.createChooser(open, "Open shared PDF"))
                        } catch (_: Exception) {
                            toast("No PDF viewer is available.")
                        }
                    }
                    .setNeutralButton("Forward") { _, _ ->
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "application/pdf"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        try {
                            startActivity(Intent.createChooser(send, "Forward shared PDF"))
                        } catch (_: Exception) {
                            toast("No app is available to forward the PDF.")
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
                refreshShares()
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                shareStatusView.setTextColor(Palette.RED)
                shareStatusView.text = exc.message ?: "Could not download the shared PDF."
                toast(exc.message ?: "Could not download the shared PDF.")
            }
        }
    }

    private fun prepareUpload(uri: Uri) {
        if (token() == null || busy) return
        pendingUpload?.let { deletePendingFileAsync(it.path) }
        pendingUpload = null
        pendingStage = PendingStage.NONE
        statusView.setTextColor(Palette.SLATE)
        statusView.text = "Reading document…"
        lifecycleScope.launch {
            try {
                val selected = withContext(Dispatchers.IO) { fileStore.stageDocument(uri) }
                if (isFinishing || isDestroyed) {
                    deletePendingFileAsync(selected.path)
                    return@launch
                }
                statusView.text = ""
                val identity = accountIdentity
                val who = if (identity?.verified == true) {
                    "the IJS-verified practitioner ${identity.name.ifBlank { prefs.email.orEmpty() }}" +
                        identity.firm.takeIf { it.isNotBlank() }?.let { ", $it" }.orEmpty()
                } else {
                    "the personal WebAuth certificate for ${prefs.email.orEmpty()}"
                }
                AlertDialog.Builder(this@DocumentsActivity)
                    .setTitle(if (identity?.verified == true) "Sign as verified practitioner?" else "Sign with your personal certificate?")
                    .setMessage(
                        "This signs the document with $who.\n\n" +
                            "You will take a front-camera signing photo. It is stored privately with the signing " +
                            "evidence for IJS legal/retention purposes and is not shown on the public verification page.\n\n" +
                            "The signed PDF will be emailed to your account with a verification QR/link and can be forwarded."
                    )
                    .setNegativeButton("Cancel") { _, _ -> deletePendingFileAsync(selected.path) }
                    .setOnCancelListener { deletePendingFileAsync(selected.path) }
                    .setPositiveButton("Continue") { _, _ ->
                        pendingUpload = PendingUpload(selected.path, selected.name, selected.mime)
                        pendingStage = PendingStage.AWAITING_AUTH
                        authenticateForSigning()
                    }
                    .show()
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                statusView.text = ""
                toast(exc.message ?: "Could not read that document.")
            }
        }
    }

    private fun withCamera(tag: String, action: () -> Unit) {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingCameraActionTag = tag
            cameraPermission.launch(android.Manifest.permission.CAMERA)
        }
    }

    private fun performCameraAction(tag: String) {
        when (tag) {
            CAMERA_DOC_SCAN -> launchScanner("Scan the WebAuth document QR", SCAN_DOCUMENT)
            CAMERA_SHARE_SCAN -> launchScanner("Scan the WebAuth share QR", SCAN_SHARE)
            CAMERA_SELFIE -> launchSelfie()
        }
    }

    private fun authenticateForSigning() {
        val manager = BiometricManager.from(this)
        if (manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) !=
            BiometricManager.BIOMETRIC_SUCCESS
        ) {
            withCamera(CAMERA_SELFIE) { launchSelfie() }
            return
        }
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    withCamera(CAMERA_SELFIE) { launchSelfie() }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    pendingUpload?.let { deletePendingFileAsync(it.path) }
                    pendingUpload = null
                    pendingStage = PendingStage.NONE
                    toast(errString.toString())
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Confirm document signature")
                .setSubtitle("Use your biometric to confirm this signing event.")
                .setNegativeButtonText("Cancel")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build(),
        )
    }

    private fun launchSelfie() {
        pendingStage = PendingStage.AWAITING_SELFIE
        selfieCapture.launch(Intent(this, SelfieCaptureActivity::class.java))
    }

    private fun uploadAndSign(pending: PendingUpload, selfiePath: String) {
        val authToken = token()
        if (busy || authToken.isNullOrBlank()) {
            deletePendingFileAsync(pending.path)
            deleteSelfieFileAsync(selfiePath)
            if (authToken.isNullOrBlank()) toast("Unlock the vault and try again.")
            return
        }
        busy = true
        statusView.setTextColor(Palette.SLATE)
        statusView.text = "Signing and emailing…"
        lifecycleScope.launch {
            var cleaned = false
            fun cleanUp() {
                if (cleaned) return
                cleaned = true
                fileStore.deletePendingFile(pending.path)
                fileStore.deleteSelfieFile(selfiePath)
            }
            suspend fun cleanUpSafely() {
                if (!cleaned) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { cleanUp() }
                }
            }
            fun sendToServer(operationId: String, payloadHash: String): JSONObject {
                val docFile = File(pending.path)
                val selfieFile = File(selfiePath)
                val tempDir = fileStore.pendingDirectory()
                try {
                    SigningInputPolicy.requireSelfie(selfieFile)
                    return VaultApi.signDocument(
                        authToken,
                        pending.name,
                        pending.mime,
                        docFile,
                        pending.name,
                        "",
                        selfieFile,
                        operationId,
                        payloadHash,
                        tempDir,
                    )
                } finally {
                    cleanUp()
                }
            }
            try {
                // D-22 / Q-7 / D-52: signing goes through the durable journal,
                // recorded against the account (not the vault key) so the
                // duplicate-signing protection survives key rotation. If the
                // account identity/scope cannot be established, refuse to sign
                // rather than sending an unjournalled request.
                val store = VaultStore(this@DocumentsActivity)
                val scope = store.signingScope()
                if (scope == null) {
                    cleanUpSafely()
                    showAccountRecoveryRequired()
                    return@launch
                }
                val (documentDigest, photoDigest) = withContext(Dispatchers.IO) {
                    SigningInputPolicy.requireSelfie(File(selfiePath))
                    FileDigest.sha256Hex(File(pending.path)) to FileDigest.sha256Hex(File(selfiePath))
                }
                // D-47: check authoritative status first so an earlier unknown
                // signing is not misreported and never blindly resubmitted.
                reconcilePendingSignings(authToken)
                val prior = store.repository.priorSignings(scope, documentDigest)
                var signAgainConfirmed = false
                if (prior.isNotEmpty()) {
                    if (!confirmSignAgain(prior)) {
                        cleanUpSafely()
                        statusView.setTextColor(Palette.SLATE)
                        statusView.text = "Signing cancelled."
                        return@launch
                    }
                    signAgainConfirmed = true
                }
                val outcome = store.repository.signDocumentDurably(
                    scope = scope,
                    documentDigest = documentDigest,
                    photoDigest = photoDigest,
                    title = pending.name,
                    location = "",
                    userConfirmedSignAgain = signAgainConfirmed,
                ) { operationId, payloadHash ->
                    withContext(Dispatchers.IO) { sendToServer(operationId, payloadHash) }
                }
                cleanUpSafely()
                // Wording, severity and refresh behaviour of every outcome:
                // ScreenFeedbackPolicy.forSigning (unit tested; D-46/D-48/Q-3).
                showFeedback(ScreenFeedbackPolicy.forSigning(outcome))
            } catch (exc: CancellationException) {
                cleanUpSafely()
                throw exc
            } catch (exc: Exception) {
                cleanUpSafely()
                statusView.setTextColor(Palette.RED)
                statusView.text = exc.message ?: "Could not sign the document."
            } finally {
                busy = false
            }
        }
    }

    /** Render a [ScreenFeedback] decided by pure policy code. */
    private fun showFeedback(feedback: ScreenFeedback) {
        when (feedback) {
            ScreenFeedback.Refresh -> refreshDocuments()
            is ScreenFeedback.Toast -> {
                toast(feedback.text)
                if (feedback.thenRefresh) refreshDocuments()
            }
            is ScreenFeedback.Status -> {
                statusView.setTextColor(if (feedback.warning) Palette.RED else Palette.SLATE)
                statusView.text = feedback.text
                feedback.alsoToast?.let { toast(it) }
                if (feedback.refresh) refreshDocuments(preserveStatus = feedback.keepOnRefresh)
            }
        }
    }

    /**
     * D-47: query authoritative status for any unresolved signing operations
     * and adopt terminal outcomes. Never resubmits a signing.
     */
    private suspend fun reconcilePendingSignings(token: String) {
        val store = VaultStore(this)
        val scope = store.signingScope() ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                store.repository.reconcilePendingSignings(scope) { operationId ->
                    try {
                        VaultApi.signingStatus(token, operationId)
                    } catch (exc: VaultApiException) {
                        if (exc.status == 404) JSONObject().put("state", "NOT_FOUND") else throw exc
                    }
                }
            }
        }
    }

    /** D-52: no account identity/scope means there is nowhere to journal the signing. */
    private fun showAccountRecoveryRequired() {
        statusView.setTextColor(Palette.RED)
        statusView.text = "Account identity unavailable. Unlock or restore this account before signing. " +
            "Nothing was sent."
        toast("Account identity unavailable. Nothing was sent.")
    }

    /**
     * D-22 / P1-19: before signing bytes that were signed before (or may have
     * been), the user decides. Returns true to sign again.
     */
    private suspend fun confirmSignAgain(prior: List<PriorSigning>): Boolean =
        suspendCancellableCoroutine { continuation ->
            val signed = prior.any { it.definitelySigned }
            val message = if (signed) {
                "This exact document has already been signed from this device. Signing again creates a second signature."
            } else {
                "An earlier attempt to sign this exact document did not get a clear answer from the server, " +
                    "so it may already be signed. Check your documents first. Signing again could create a second signature."
            }
            var answered = false
            val dialog = AlertDialog.Builder(this)
                .setTitle(if (signed) "Already signed" else "May already be signed")
                .setMessage(message)
                .setNegativeButton("Cancel") { _, _ ->
                    answered = true
                    if (continuation.isActive) continuation.resume(false)
                }
                .setPositiveButton("Sign again") { _, _ ->
                    answered = true
                    if (continuation.isActive) continuation.resume(true)
                }
                .setOnDismissListener {
                    if (!answered && continuation.isActive) continuation.resume(false)
                }
                .show()
            continuation.invokeOnCancellation { dialog.dismiss() }
        }

    private fun showDocument(doc: DocumentSummary) {
        val token = token() ?: return
        lastDocumentId = doc.id
        statusView.setTextColor(Palette.SLATE)
        statusView.text = "Verifying…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { VaultApi.verifyDocument(token, doc.id) }
                val events = withContext(Dispatchers.IO) { VaultApi.documentEvents(token, doc.id) }
                statusView.text = ""
                val checks = result.optJSONObject("checks")
                val body = buildString {
                    appendLine(doc.title)
                    appendLine()
                    appendLine(if (checks?.optBoolean("pades_valid") == true) "PAdES signature: valid" else "PAdES signature: invalid")
                    appendLine(if (checks?.optBoolean("hash_match") == true) "Document hash: unchanged" else "Document hash: mismatch")
                    appendLine(doc.signatureLevel)
                    if (doc.selfieCaptured) appendLine("Signing photo: captured")
                    checks?.optString("signature_time")?.takeIf { it.isNotBlank() }?.let { appendLine("Signed: $it") }
                    appendLine()
                    appendLine("Recent activity:")
                    val shown = minOf(events.length(), 5)
                    for (index in 0 until shown) {
                        val event = events.optJSONObject(index) ?: continue
                        val action = event.optString("action").ifBlank { "event" }
                        val whenText = event.optString("accessed_at").replace('T', ' ').take(16)
                        appendLine("• $action — $whenText")
                    }
                    appendLine()
                    append("QR/link: ${doc.verifyUrl}")
                }
                val actions = LinearLayout(this@DocumentsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), 0, dp(20), 0)
                }
                val dialog = AlertDialog.Builder(this@DocumentsActivity)
                    .setTitle("Document verification")
                    .setMessage(body)
                    .setView(actions)
                    .setNegativeButton("Close", null)
                    .create()
                actions.addView(outlineButton("Download", R.drawable.ic_document) {
                    dialog.dismiss()
                    download(doc, token)
                })
                actions.addView(outlineButton("Compare photo", R.drawable.ic_eye) {
                    dialog.dismiss()
                    openPhoto.launch("image/*")
                })
                actions.addView(outlineButton("Email secure link", R.drawable.ic_mail) {
                    dialog.dismiss()
                    showEmailShareDialog(doc, token)
                })
                actions.addView(primaryButton("Share by QR", R.drawable.ic_share) {
                    dialog.dismiss()
                    showQrShareDialog(doc, token)
                })
                dialog.show()
            } catch (exc: Exception) {
                statusView.setTextColor(Palette.RED)
                statusView.text = exc.message ?: "Could not verify the document."
            }
        }
    }

    private fun showEmailShareDialog(doc: DocumentSummary, token: String) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        content.addView(text(
            "The recipient gets an email with a link and a one-time code. The shared copy is " +
                "encrypted at rest with a White Rabbit-held key. Expiry and download limits apply.",
            13f, Palette.MUTED,
        ))
        content.addView(text("Recipient email", 12f, Palette.SLATE).apply {
            setPadding(0, dp(14), 0, dp(4))
        })
        val emailInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            hint = "name@example.com"
            setSingleLine(true)
        }
        content.addView(emailInput)

        val limits = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val daysColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        daysColumn.addView(text("Expires (days)", 12f, Palette.SLATE))
        val daysInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("7")
            setSingleLine(true)
        }
        daysColumn.addView(daysInput)
        val downloadsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        downloadsColumn.addView(text("Downloads", 12f, Palette.SLATE))
        val downloadsInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("3")
            setSingleLine(true)
        }
        downloadsColumn.addView(downloadsInput)
        limits.addView(daysColumn)
        limits.addView(downloadsColumn)
        content.addView(limits)

        val status = text("", 12f, Palette.RED).apply { setPadding(0, dp(8), 0, 0) }
        content.addView(status)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Email secure link")
            .setView(content)
            .setNegativeButton("Cancel", null)
            .create()

        lateinit var createButton: android.widget.Button
        createButton = primaryButton("Create link", R.drawable.ic_mail) {
            val recipient = emailInput.text.toString().trim()
            if (!Patterns.EMAIL_ADDRESS.matcher(recipient).matches()) {
                status.text = "Enter a valid recipient email address."
                return@primaryButton
            }
            val days = daysInput.text.toString().toIntOrNull() ?: 0
            val maxDownloads = downloadsInput.text.toString().toIntOrNull() ?: 0
            if (days !in 1..30) {
                status.text = "Expiry must be 1 to 30 days."
                return@primaryButton
            }
            if (maxDownloads !in 1..20) {
                status.text = "Download limit must be 1 to 20."
                return@primaryButton
            }
            status.setTextColor(Palette.MUTED)
            status.text = "Creating link…"
            createButton.isEnabled = false
            lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        VaultApi.shareDocument(
                            token, doc.id, recipient, days, maxDownloads,
                            doc.title, "email",
                        )
                    }
                    dialog.dismiss()
                    showShareCreated(result)
                    refreshShares()
                } catch (exc: Exception) {
                    createButton.isEnabled = true
                    status.setTextColor(Palette.RED)
                    status.text = exc.message ?: "Could not create the share link."
                }
            }
        }
        content.addView(createButton)
        dialog.show()
    }

    private fun showShareCreated(result: JSONObject) {
        val share = result.optJSONObject("share")
        val url = result.optString("url")
        val recipient = share?.optString("recipient_email").orEmpty()
        val expires = share?.optString("expires_at").orEmpty()
        val maxDownloads = share?.optInt("max_downloads", 0) ?: 0
        val sent = result.optBoolean("email_sent", false)
        val emailError = result.optString("email_error").orEmpty()
        val message = buildString {
            if (sent) {
                appendLine("The link and one-time code were emailed to $recipient.")
            } else {
                appendLine("The link was created, but the email could not be sent.")
                if (emailError.isNotBlank()) appendLine(emailError)
            }
            appendLine()
            appendLine(url)
            appendLine()
            append("Expires $expires · $maxDownloads download(s).")
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        content.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setTextIsSelectable(true)
        })
        AlertDialog.Builder(this)
            .setTitle("Secure link created")
            .setView(content)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy link") { _, _ ->
                copyToClipboard(url)
                toast("Link copied.")
            }
            .show()
    }

    private fun copyToClipboard(value: String) {
        copySensitive("WebAuth Secure Share", value, clearAfterMs = 60_000)
    }

    private fun deletePendingFileAsync(path: String?) {
        if (path.isNullOrBlank()) return
        lifecycleScope.launch(Dispatchers.IO) { fileStore.deletePendingFile(path) }
    }

    private fun deleteSelfieFileAsync(path: String?) {
        if (path.isNullOrBlank()) return
        lifecycleScope.launch(Dispatchers.IO) { fileStore.deleteSelfieFile(path) }
    }

    private fun download(doc: DocumentSummary, token: String) {
        lifecycleScope.launch {
            var tempFile: File? = null
            try {
                // D-26/D-55/D-57: never use a server-supplied filename as a
                // path. Download to a unique temp, check the authoritative
                // revision and digest, then publish to an immutable
                // account/document/revision path before committing the record.
                val store = VaultStore(this@DocumentsActivity)
                // R-3: documents belong to the account (like signing records, Q-7),
                // so their publication record must not depend on the vault key.
                val scope = store.signingScope()
                    ?: throw IllegalStateException("Account identity unavailable; cannot save the document.")
                val temp = fileStore.newDownloadTempFile()
                tempFile = temp
                val downloaded = withContext(Dispatchers.IO) {
                    temp.parentFile?.mkdirs()
                    VaultApi.downloadDocumentForPublication(
                        token,
                        doc.id,
                        temp,
                        validator = { PdfRendererDocumentValidator.validate(it) },
                    )
                }
                // D-26 checks: DownloadRevisionPolicy (unit tested).
                val revision = when (val verdict = DownloadRevisionPolicy.check(doc.revision, downloaded.revision)) {
                    is DownloadRevisionPolicy.Verdict.Publish -> verdict.revision
                    DownloadRevisionPolicy.Verdict.OlderThanList -> {
                        toast(DownloadRevisionPolicy.message(verdict).orEmpty())
                        return@launch
                    }
                    else -> throw IllegalStateException(DownloadRevisionPolicy.message(verdict))
                }
                val digest = withContext(Dispatchers.IO) { FileDigest.sha256Hex(downloaded.file) }
                val finalFile = withContext(Dispatchers.IO) {
                    fileStore.publishedDocumentFile(scope, doc.id, revision)
                }
                val outcome = withContext(Dispatchers.IO) {
                    store.repository.publishDownloadedDocument(
                        scope = scope,
                        documentId = doc.id,
                        revision = revision,
                        authoritativeRevision = doc.revision,
                        digest = digest,
                        localPath = finalFile.path,
                    ) {
                        replaceAtomically(temp, finalFile)
                    }
                }
                ScreenFeedbackPolicy.forPublication(outcome)?.let {
                    showFeedback(it)
                    return@launch
                }
                // D-55: resolve the committed database reference and verify the
                // physical file digest before offering it for forwarding. Never
                // share the pre-publication path or trust existence alone.
                val committedFile = withContext(Dispatchers.IO) {
                    when (val resolved = store.repository.resolvePublishedDocument(scope, doc.id)) {
                        is VaultRepository.PublishedDocumentResolution.Verified -> {
                            if (resolved.revision != revision ||
                                !resolved.contentDigest.equals(digest, ignoreCase = true)
                            ) {
                                throw IllegalStateException(
                                    "The committed document changed; download it again.",
                                )
                            }
                            File(resolved.localPath)
                        }
                        VaultRepository.PublishedDocumentResolution.NotFound -> throw IllegalStateException(
                            "The saved document is no longer recorded; download it again.",
                        )
                        is VaultRepository.PublishedDocumentResolution.IntegrityFailure -> throw IllegalStateException(
                            resolved.reason,
                        )
                    }
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    this@DocumentsActivity,
                    "${packageName}.fileprovider",
                    committedFile,
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Open or forward signed PDF"))
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                toast(exc.message ?: "Could not download the document.")
            } finally {
                tempFile?.let { if (it.exists()) it.delete() }
            }
        }
    }

    private fun replaceAtomically(from: File, to: File) {
        try {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun launchScanner(prompt: String, mode: String) {
        pendingScanMode = mode
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(prompt)
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        scanQr.launch(options)
    }

    private fun verifyScannedDocument(contents: String) {
        val match = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}").find(contents)
        val id = match?.value
        if (id == null) {
            toast("That QR is not a WebAuth document code.")
            return
        }
        val token = token() ?: return
        lastDocumentId = id
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { VaultApi.verifyDocument(token, id) }
                val doc = result.optJSONObject("document")
                val checks = result.optJSONObject("checks")
                val title = doc?.optString("title") ?: "Scanned document"
                AlertDialog.Builder(this@DocumentsActivity)
                    .setTitle(if (checks?.optBoolean("pades_valid") == true) "Authentic WebAuth document" else "Document could not be verified")
                    .setMessage(
                        "$title\n\n" +
                            "PAdES: ${if (checks?.optBoolean("pades_valid") == true) "valid" else "invalid"}\n" +
                            "Hash: ${if (checks?.optBoolean("hash_match") == true) "unchanged" else "mismatch"}\n" +
                            (if (doc == null) "WebAuth signature"
                     else "Signature: ${doc.optString("signature_level", "WebAuth signature")}") + "\n\n" +
                            "Use Compare photo to check the printed document itself."
                    )
                    .setNeutralButton("Compare photo") { _, _ -> openPhoto.launch("image/*") }
                    .setPositiveButton("Close", null)
                    .show()
            } catch (exc: Exception) {
                toast(exc.message ?: "Could not verify the document.")
            }
        }
    }

    private fun comparePhoto(uri: Uri) {
        val token = token() ?: return
        val id = lastDocumentId
        if (id == null) {
            toast("Open a document before comparing a photo.")
            return
        }
        statusView.setTextColor(Palette.SLATE)
        statusView.text = "Comparing the photo with the registered document…"
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val tempDir = fileStore.pendingDirectory()
                    val photoFile = fileStore.newPendingFile("compare-")
                    try {
                        val input = contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Could not read that photo.")
                        input.use { BoundedIo.copyToFile(it, photoFile, BoundedIo.MAX_PHOTO_BYTES) }
                        val mime = contentResolver.getType(uri) ?: "image/*"
                        VaultApi.compareDocument(token, id, "photo.jpg", mime, photoFile, tempDir)
                    } finally {
                        runCatching { photoFile.delete() }
                    }
                }
                statusView.text = ""
                AlertDialog.Builder(this@DocumentsActivity)
                    .setTitle(result.optString("headline", "Document comparison"))
                    .setMessage(
                        result.optString("summary") + "\n\n" +
                            "Photo coverage: ${result.optString("percent")}%\n" +
                            "Registered coverage: ${result.optString("ref_percent")}%\n\n" +
                            "OCR evidence only."
                    )
                    .setPositiveButton("Close", null)
                    .show()
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                statusView.setTextColor(Palette.RED)
                statusView.text = exc.message ?: "Could not compare the photo."
            }
        }
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_TAB = "documents_tab"
        const val TAB_DOCUMENTS = "documents"
        const val TAB_SHARING = "sharing"
        private const val SCAN_DOCUMENT = "document"
        private const val SCAN_SHARE = "share"
        private const val CAMERA_DOC_SCAN = "camera_doc_scan"
        private const val CAMERA_SHARE_SCAN = "camera_share_scan"
        private const val CAMERA_SELFIE = "camera_selfie"
        private const val STATE_CURRENT_TAB = "documents_state_tab"
        private const val STATE_PENDING_SCAN_MODE = "documents_state_scan_mode"
        private const val STATE_LAST_DOCUMENT_ID = "documents_state_last_document_id"
        private const val STATE_CAMERA_ACTION = "documents_state_camera_action"
        private const val STATE_PENDING_UPLOAD_PATH = "documents_state_upload_path"
        private const val STATE_PENDING_UPLOAD_NAME = "documents_state_upload_name"
        private const val STATE_PENDING_UPLOAD_MIME = "documents_state_upload_mime"
        private const val STATE_PENDING_STAGE = "documents_state_upload_stage"
    }
}
