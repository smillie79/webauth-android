package au.com.webauth

import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.icon
import au.com.webauth.ui.dpF
import au.com.webauth.ui.dp
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.dialogRoot
import au.com.webauth.ui.field
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MailLinkActivity : AppCompatActivity() {

    private lateinit var prefs: VaultPrefs
    private lateinit var host: LinearLayout
    private var emailField: TextInputEditText? = null
    private var passwordField: TextInputEditText? = null
    private var linkButton: com.google.android.material.button.MaterialButton? = null
    private var status: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        prefs = VaultPrefs(this)
        val context = this
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Link SOGo Mail") { finish() })
        column.addView(context.icon(R.drawable.ic_mail, 84, Palette.PARCHMENT).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(84), context.dp(84)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(16)
            }
        })
        column.addView(context.text(
            "Link Your Mailbox",
            22f,
            Palette.PARCHMENT,
            bold = true,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(16) }
        })
        column.addView(context.text(
            "Enter your SOGo mailbox password to link this device. The password is used only for the link and is not stored.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) }
        })

        host = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(host, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(16) })

        column.addView(context.text(
            "Your password is not saved.",
            12f,
            Palette.MUTED,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12) }
        })

        setContentView(root)
        refresh()
    }

    private fun refresh() {
        val context = this
        host.removeAllViews()
        emailField = null
        passwordField = null
        linkButton = null
        status = null

        val token = prefs.deviceToken
        if (token == null) {
            host.addView(context.text(
                "Pair this device before linking a mailbox.",
                14f,
                Palette.SLATE,
            ))
            host.addView(context.primaryButton("Pair New Device", R.drawable.ic_qr_code) {
                startActivity(Intent(context, PairDeviceActivity::class.java))
            })
            return
        }

        val (emailContainer, emailInput) = context.field("Mailbox", "lawyer@firm.com.au")
        emailInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        emailField = emailInput
        host.addView(emailContainer)

        val (passwordContainer, passwordInput) = context.field("Mailbox Password", "Mailbox password", password = true)
        passwordField = passwordInput
        host.addView(passwordContainer)

        val error = context.text("", 13f, Palette.RED, gravity = Gravity.CENTER)
        status = error
        host.addView(error)

        val link = context.primaryButton("Link Mailbox", R.drawable.ic_mail) {
            linkMail()
        }
        linkButton = link
        host.addView(link)

        lifecycleScope.launch {
            try {
                val linked = withContext(Dispatchers.IO) { VaultApi.getMailLink(token) }
                if (isFinishing) return@launch
                if (linked.linked) {
                    showLinked(linked.mailbox)
                } else {
                    error.text = "No mail account linked."
                    error.setTextColor(Palette.SLATE)
                }
            } catch (exc: Exception) {
                error.text = exc.message ?: "Could not read the mailbox link."
            }
        }
    }

    private fun showLinked(mailbox: String) {
        val context = this
        host.removeAllViews()
        val card = MaterialCardView(context).apply {
            setCardBackgroundColor(ColorStateList.valueOf(Palette.NAVY_2))
            setStrokeColor(Palette.GREEN)
            setStrokeWidth(context.dp(1))
            setRadius(context.dpF(14f))
            setCardElevation(0f)
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        }
        row.addView(context.icon(R.drawable.ic_check_circle, 30, Palette.GREEN))
        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            }
        }
        copy.addView(context.text("Mailbox linked", 15f, Palette.PARCHMENT, bold = true))
        copy.addView(context.text(mailbox, 13f, Palette.GREEN))
        row.addView(copy)
        card.addView(row)
        host.addView(card)
        host.addView(context.outlineButton("Unlink Mailbox", R.drawable.ic_close) {
            confirmUnlink()
        })
    }

    private fun linkMail() {
        val token = prefs.deviceToken ?: return refresh()
        val address = emailField?.text?.toString()?.trim().orEmpty()
        val password = passwordField?.text?.toString().orEmpty()
        if (address.isBlank() || password.isBlank()) {
            status?.setTextColor(Palette.RED)
            status?.text = "Enter the mailbox address and password."
            return
        }
        linkButton?.isEnabled = false
        status?.setTextColor(Palette.SLATE)
        status?.text = "Verifying mailbox…"
        lifecycleScope.launch {
            try {
                val mailbox = withContext(Dispatchers.IO) { VaultApi.linkMail(token, address, password) }
                passwordField?.text?.clear()
                if (!isFinishing) showLinked(mailbox)
            } catch (exc: Exception) {
                linkButton?.isEnabled = true
                status?.setTextColor(Palette.RED)
                status?.text = exc.message ?: "Could not link the mailbox."
            }
        }
    }

    private fun confirmUnlink() {
        AlertDialog.Builder(this)
            .setTitle("Unlink this mailbox?")
            .setMessage("The mailbox stays with the firm; only the WebAuth link is removed.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unlink") { _, _ -> unlink() }
            .show()
    }

    private fun unlink() {
        val token = prefs.deviceToken ?: return
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { VaultApi.unlinkMail(token) }
                refresh()
            } catch (exc: Exception) {
                android.widget.Toast.makeText(this@MailLinkActivity, exc.message ?: "Could not unlink the mailbox.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}
