package au.com.webauth

import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.icon
import au.com.webauth.ui.dp
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.CodeInputView
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.dialogRoot
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PairDeviceActivity : AppCompatActivity() {

    private lateinit var codeInput: CodeInputView
    private lateinit var status: android.widget.TextView
    private var pairing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        val context = this
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Pair New Device") { finish() })
        column.addView(context.icon(R.drawable.ic_qr_code, 84, Palette.PARCHMENT).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(84), context.dp(84)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(18)
            }
        })
        column.addView(context.text(
            "Enter the code from your other device",
            18f,
            Palette.PARCHMENT,
            bold = true,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(20) }
        })
        column.addView(context.text(
            "On a device that is already signed in, open Devices → Link Another Device, then " +
                "enter the 8-character code shown there. New users can request a pairing code " +
                "from admin@webauth.com.au.",
            13f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(6) }
        })

        codeInput = CodeInputView(context).apply {
            configure(8, grouped = true)
            onComplete = { }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(26) }
        }
        column.addView(codeInput)

        status = context.text("", 13f, Palette.RED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12) }
        }
        column.addView(status)

        column.addView(context.primaryButton("Pair Device", R.drawable.ic_check) {
            pair()
        })

        column.addView(context.text(
            "The code expires after 30 minutes and can be used once.",
            12f,
            Palette.MUTED,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(16) }
        })

        setContentView(root)
        codeInput.focusAndShowKeyboard()
    }

    private fun pair() {
        if (pairing) return
        val code = codeInput.text.trim()
        if (code.length != 8) {
            status.text = "Enter the 8-character pairing code."
            return
        }
        pairing = true
        status.setTextColor(Palette.SLATE)
        status.text = "Pairing…"
        val deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android device"
        lifecycleScope.launch {
            try {
                val enrolled = withContext(Dispatchers.IO) { VaultApi.enroll(code, deviceName) }
                val prefs = VaultPrefs(this@PairDeviceActivity)
                prefs.deviceToken = enrolled.deviceToken
                prefs.deviceId = enrolled.deviceId
                prefs.deviceKeyRegistered = enrolled.deviceId > 0
                VaultApi.setDeviceId(enrolled.deviceId)
                prefs.email = enrolled.email
                VaultSession.email = enrolled.email
                android.widget.Toast.makeText(
                    this@PairDeviceActivity,
                    "Device paired.",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                finish()
            } catch (exc: Exception) {
                pairing = false
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "Pairing failed. Check the code and try again."
            }
        }
    }
}
