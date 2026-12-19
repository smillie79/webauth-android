package au.com.webauth

import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.icon
import au.com.webauth.ui.dp
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.CodeInputView
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.dialogRoot
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ApproveSignInActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_REQUEST_ID = "request_id"
    }

    private lateinit var codeInput: CodeInputView
    private lateinit var status: android.widget.TextView
    private var working = false
    private var requestId = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        val context = this
        val prefs = VaultPrefs(context)
        requestId = intent.getIntExtra(EXTRA_REQUEST_ID, 0)
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Approve Sign-In") { finish() })
        column.addView(context.icon(R.drawable.ic_devices, 82, Palette.SLATE).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(82), context.dp(82)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(24)
            }
        })
        column.addView(context.text(
            "Browser sign-in request",
            21f,
            Palette.PARCHMENT,
            bold = true,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(18) }
        })
        column.addView(context.text(
            if (requestId > 0) "Approve the sign-in sent to this phone"
            else "Enter the six-digit code shown in your browser",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) }
        })

        codeInput = CodeInputView(context).apply {
            configure(6, grouped = false)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(26) }
        }
        column.addView(codeInput)
        if (requestId > 0) codeInput.visibility = android.view.View.GONE

        status = context.text("", 13f, Palette.RED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) }
        }
        column.addView(status)

        column.addView(context.primaryButton("Approve", R.drawable.ic_check) {
            if (requestId > 0) loadRequest() else approve()
        })
        column.addView(context.outlineButton("Deny", R.drawable.ic_close) {
            finish()
        })

        if (prefs.deviceToken == null) {
            status.text = "Pair this device before approving a sign-in."
        }

        setContentView(root)
        if (requestId > 0) {
            loadRequest()
        } else {
            codeInput.focusAndShowKeyboard()
        }
    }

    private fun approve() {
        if (working) return
        val token = VaultPrefs(this).deviceToken
        if (token == null) {
            status.text = "Pair this device before approving a sign-in."
            return
        }
        val code = codeInput.text.trim()
        if (code.length != 6) {
            status.text = "Enter the six-digit code from your browser."
            return
        }
        working = true
        status.setTextColor(Palette.SLATE)
        status.text = "Checking the code…"
        lifecycleScope.launch {
            try {
                val lookup = withContext(Dispatchers.IO) { VaultApi.lookupLinkCode(token, code) }
                val target = if (lookup.service == "webauth") {
                    lookup.deviceName
                } else {
                    "${lookup.serviceLabel} — ${lookup.deviceName}"
                }
                working = false
                if (!isFinishing) {
                    AlertDialog.Builder(this@ApproveSignInActivity)
                        .setTitle("Approve this sign-in?")
                        .setMessage(
                            ApprovalText.confirmMessage(
                                target, code, lookup.requestedFrom, lookup.requestedSecondsAgo,
                            ),
                        )
                        .setNegativeButton("Deny", null)
                        .setPositiveButton("Approve") { _, _ -> confirmThenApprove(token, code, target) }
                        .show()
                }
            } catch (exc: Exception) {
                working = false
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "That code is not valid."
            }
        }
    }

    /** The sign-in is approved only after fingerprint, face or the screen-lock PIN. */
    private fun confirmThenApprove(token: String, code: String, target: String) {
        ApprovalGate.confirm(
            this,
            title = "Confirm it's you",
            subtitle = target,
            onApproved = { doApprove(token, code) },
            onDenied = { message ->
                if (message.isNotEmpty()) {
                    status.setTextColor(Palette.RED)
                    status.text = message
                }
            },
        )
    }

    private fun doApprove(token: String, code: String) {
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) { VaultApi.approveLinkCode(token, code) }
                android.widget.Toast.makeText(
                    this@ApproveSignInActivity,
                    "Approved: $name",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                finish()
            } catch (exc: Exception) {
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "Approval failed."
            }
        }
    }

    /** Push path: the notification supplied a request id, so no code is typed. */
    private fun loadRequest() {
        if (working) return
        val token = VaultPrefs(this).deviceToken
        if (token == null) {
            status.text = "Pair this device before approving a sign-in."
            return
        }
        working = true
        status.setTextColor(Palette.SLATE)
        status.text = "Loading request…"
        lifecycleScope.launch {
            try {
                val detail = withContext(Dispatchers.IO) {
                    VaultApi.getLinkRequest(token, requestId)
                }
                working = false
                if (detail.status != "pending") {
                    status.setTextColor(Palette.RED)
                    status.text = if (detail.status == "expired") {
                        "That request expired."
                    } else {
                        "That request is no longer pending."
                    }
                    return@launch
                }
                val target = if (detail.service == "webauth") {
                    detail.deviceName.ifBlank { "Browser sign-in" }
                } else {
                    "${detail.serviceLabel} — ${detail.deviceName.ifBlank { "Browser sign-in" }}"
                }
                if (!isFinishing) {
                    AlertDialog.Builder(this@ApproveSignInActivity)
                        .setTitle("Approve this sign-in?")
                        .setMessage(
                            ApprovalText.pushMessage(
                                target, detail.requestedFrom, detail.requestedSecondsAgo,
                            ),
                        )
                        .setNegativeButton("Deny", null)
                        .setPositiveButton("Approve") { _, _ ->
                            confirmThenApproveRequest(token, target)
                        }
                        .show()
                }
            } catch (exc: Exception) {
                working = false
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "That request is not available."
            }
        }
    }

    private fun confirmThenApproveRequest(token: String, target: String) {
        ApprovalGate.confirm(
            this,
            title = "Confirm it's you",
            subtitle = target,
            onApproved = { doApproveRequest(token) },
            onDenied = { message ->
                if (message.isNotEmpty()) {
                    status.setTextColor(Palette.RED)
                    status.text = message
                }
            },
        )
    }

    private fun doApproveRequest(token: String) {
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) {
                    VaultApi.approveLinkRequest(token, requestId)
                }
                android.widget.Toast.makeText(
                    this@ApproveSignInActivity,
                    "Approved: $name",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                finish()
            } catch (exc: Exception) {
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "Approval failed."
            }
        }
    }
}
