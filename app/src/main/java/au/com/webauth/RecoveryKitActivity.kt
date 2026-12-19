package au.com.webauth

import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.copySensitive
import au.com.webauth.ui.icon
import au.com.webauth.ui.dpF
import au.com.webauth.ui.dp
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.shortDate
import au.com.webauth.ui.text
import au.com.webauth.ui.todayStamp
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext

class RecoveryKitActivity : AppCompatActivity() {

    private lateinit var statusHost: LinearLayout
    private lateinit var viewButton: android.view.View
    private lateinit var generateButton: android.view.View
    private var working = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        val context = this
        val prefs = VaultPrefs(context)
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Recovery Kit") { finish() })
        column.addView(context.icon(R.drawable.ic_shield, 88, Palette.GOLD).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(88), context.dp(88)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(22)
            }
        })
        column.addView(context.text(
            "One-Time Recovery Kit",
            22f,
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
            "Create a recovery kit you can keep in a safe place in case you forget your master passphrase.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) }
        })

        statusHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(statusHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(18) })

        viewButton = context.primaryButton("View / Save Kit") { viewKit() }
        column.addView(viewButton)
        generateButton = context.outlineButton("Generate New Kit", R.drawable.ic_refresh) { generateKit() }
        column.addView(generateButton)

        if (VaultSession.vaultKey == null) {
            column.addView(context.text(
                "Unlock the vault first. Recovery material can only be created while the vault is open.",
                12f,
                Palette.MUTED,
                gravity = Gravity.CENTER,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(14) }
            })
        }

        setContentView(root)
        renderStatus()
    }

    private fun promptForPassphrase(token: String, operation: VaultSession.OperationContext) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Master passphrase"
            setSingleLine(true)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enter your master passphrase")
            .setMessage(
                "Biometric unlock does not retain the master passphrase. Enter it to create " +
                    "recovery material; it is used only on this device."
            )
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val passphrase = input.text?.toString().orEmpty()
                if (passphrase.isBlank()) {
                    input.error = "Enter your passphrase."
                    return@setOnClickListener
                }
                val config = VaultPrefs(this).kdfConfig()
                if (config == null) {
                    android.widget.Toast.makeText(
                        this,
                        "Unlock the vault again, then retry.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    dialog.dismiss()
                    return@setOnClickListener
                }
                val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                positive.isEnabled = false
                lifecycleScope.launch {
                    try {
                        val master = withContext(Dispatchers.IO) {
                            fun attempt(inputText: String, normalize: Boolean): ByteArray {
                                val candidate = VaultCrypto.deriveMasterKey(inputText, config, normalize)
                                val auth = VaultCrypto.authToken(candidate)
                                val unlocked = VaultApi.unlock(token, auth)
                                val vaultKey = VaultCrypto.unwrapVaultKey(
                                    candidate,
                                    unlocked.wrappedVaultKey,
                                    unlocked.wrappedVaultKeyNonce,
                                )
                                check(vaultKey.contentEquals(operation.vaultKey)) {
                                    "Wrong passphrase."
                                }
                                return candidate
                            }
                            val normalized = java.text.Normalizer.normalize(
                                passphrase,
                                java.text.Normalizer.Form.NFC,
                            )
                            try {
                                attempt(normalized, normalize = true)
                            } catch (first: VaultApiException) {
                                if (first.status != 401 || normalized == passphrase) throw first
                                attempt(passphrase, normalize = false)
                            }
                        }
                        if (!VaultSession.isCurrent(operation.generation)) {
                            master.fill(0)
                            dialog.dismiss()
                            return@launch
                        }
                        VaultSession.masterKey = master
                        dialog.dismiss()
                        generateKit()
                    } catch (exc: Exception) {
                        positive.isEnabled = true
                        android.widget.Toast.makeText(
                            this@RecoveryKitActivity,
                            exc.message ?: "Wrong passphrase. Try again.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun renderStatus() {
        val context = this
        val prefs = VaultPrefs(context)
        statusHost.removeAllViews()
        if (prefs.hasRecovery) {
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
            copy.addView(context.text("Recovery kit created", 14f, Palette.PARCHMENT, bold = true))
            val created = prefs.recoveryCreatedAt
            copy.addView(context.text(
                if (created != null) shortDate(created) else "Stored on the server",
                12f,
                Palette.GREEN,
            ))
            row.addView(copy)
            card.addView(row)
            statusHost.addView(card)
        } else {
            statusHost.addView(context.text("No recovery kit has been created yet.", 13f, Palette.SLATE))
        }
        val canGenerate = VaultSession.vaultKey != null
        viewButton.isEnabled = prefs.hasRecovery || VaultSession.lastRecoveryCode != null
        generateButton.isEnabled = canGenerate
    }

    private fun generateKit() {
        if (working) return
        val context = this
        val prefs = VaultPrefs(context)
        val token = prefs.deviceToken
        val masterKey = VaultSession.masterKey
        val operation = VaultSession.currentContext()
        if (token == null || operation == null) {
            AlertDialog.Builder(context)
                .setTitle("Pair this device first")
                .setMessage("Recovery material is stored against your vault account. Pair this device, then try again.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        if (masterKey == null) {
            promptForPassphrase(token, operation)
            return
        }
        working = true
        lifecycleScope.launch {
            val recoveryKey = try {
                VaultCrypto.newRecoveryKey()
            } catch (exc: Exception) {
                working = false
                android.widget.Toast.makeText(context, exc.message ?: "Could not create a recovery kit.", android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            try {
                val proof = VaultCrypto.recoveryProof(recoveryKey)
                val wrapped = VaultCrypto.wrapVaultKeyWithRecovery(recoveryKey, operation.vaultKey)
                val code = VaultCrypto.recoveryCode(recoveryKey)
                if (!confirmRecoveryKitCode(code)) return@launch
                if (!VaultSession.isCurrent(operation.generation)) return@launch
                val auth = VaultCrypto.authToken(masterKey)
                withContext(Dispatchers.IO) {
                    VaultApi.setRecovery(
                        token,
                        auth,
                        proof,
                        wrapped.ciphertext,
                        wrapped.nonce,
                        operation.epoch,
                    )
                }
                if (!VaultSession.isCurrent(operation.generation)) return@launch
                VaultSession.lastRecoveryCode = code
                VaultSession.lastRecoveryCreatedAt = todayStamp()
                prefs.hasRecovery = true
                prefs.recoveryCreatedAt = VaultSession.lastRecoveryCreatedAt
                renderStatus()
                android.widget.Toast.makeText(context, "Recovery kit created.", android.widget.Toast.LENGTH_LONG).show()
            } catch (exc: Exception) {
                android.widget.Toast.makeText(context, exc.message ?: "Could not create a recovery kit.", android.widget.Toast.LENGTH_LONG).show()
            } finally {
                recoveryKey.fill(0)
                working = false
            }
        }
    }

    private suspend fun confirmRecoveryKitCode(code: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val context = this
            val value = TextView(context).apply {
                text = code
                textSize = 18f
                setTextColor(Palette.PARCHMENT)
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(18))
                setTextIsSelectable(true)
            }
            val check = CheckBox(context).apply {
                text = "I have written this code down and stored it offline."
                setTextColor(Palette.PARCHMENT)
                setPadding(context.dp(20), 0, context.dp(20), context.dp(8))
            }
            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(value)
                addView(check)
            }
            val dialog = AlertDialog.Builder(context)
                .setTitle("Store the recovery code")
                .setMessage("The code is installed only after you confirm it. It will not be shown again.")
                .setView(content)
                .setPositiveButton("I've stored it") { _, _ ->
                    if (continuation.isActive) continuation.resume(true)
                }
                .setNegativeButton("Cancel") { _, _ ->
                    if (continuation.isActive) continuation.resume(false)
                }
                .setOnCancelListener {
                    if (continuation.isActive) continuation.resume(false)
                }
                .create()
            dialog.setOnShowListener {
                val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                positive.isEnabled = false
                check.setOnCheckedChangeListener { _, checked -> positive.isEnabled = checked }
            }
            dialog.show()
        }

    private fun viewKit() {
        val code = VaultSession.lastRecoveryCode
        if (code != null) {
            showKit(code, "Your recovery code")
        } else {
            AlertDialog.Builder(this)
                .setTitle("The kit is shown once")
                .setMessage("For your security the recovery code is not stored on the server or in the app. If you did not save it, generate a new kit and write the new code down.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun showKit(code: String, title: String) {
        val context = this
        val value = TextView(context).apply {
            text = code
            textSize = 18f
            setTextColor(Palette.PARCHMENT)
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(18))
            setTextIsSelectable(true)
        }
        val check = CheckBox(context).apply {
            text = "I have written this code down and stored it offline."
            setTextColor(Palette.PARCHMENT)
            setPadding(context.dp(20), 0, context.dp(20), context.dp(8))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(value)
            addView(check)
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(content)
            .setNegativeButton("Close", null)
            .setNeutralButton("Copy", null)
            .setPositiveButton("I've stored it", null)
            .create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            positive.isEnabled = false
            check.setOnCheckedChangeListener { _, checked -> positive.isEnabled = checked }
            neutral.setOnClickListener {
                copySensitive("WebAuth recovery code", code)
                android.widget.Toast.makeText(context, "Recovery code copied.", android.widget.Toast.LENGTH_SHORT).show()
            }
            positive.setOnClickListener {
                if (check.isChecked) dialog.dismiss()
            }
        }
        dialog.show()
    }
}
