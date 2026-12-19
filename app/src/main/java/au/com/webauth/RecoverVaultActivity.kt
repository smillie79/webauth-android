package au.com.webauth

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.copySensitive
import au.com.webauth.ui.field
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Arrays
import kotlin.coroutines.resume

/** Restore a vault with the offline recovery code, then set a new master passphrase. */
class RecoverVaultActivity : AppCompatActivity() {

    private lateinit var prefs: VaultPrefs
    private lateinit var content: LinearLayout
    private var recoveryProof: ByteArray? = null
    private var recoveryTicket: String? = null
    private var recoveredVaultKey: ByteArray? = null
    private var keepKeys = false
    private var sessionGeneration = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        prefs = VaultPrefs(this)
        sessionGeneration = VaultSession.generation
        val root = screenRoot()
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        content = contentColumn()
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        showCodeEntry()
    }

    private fun showCodeEntry() {
        content.removeAllViews()
        content.addView(screenHeader("Recover Vault") { finish() })
        content.addView(text(
            "Enter the recovery code from the kit you stored offline. The code is not stored on the server or in the app.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        })

        val (codeContainer, codeField) = field(
            "Recovery code",
            "WRK1 … or the code from your existing kit",
            password = false,
        )
        codeField.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        codeField.isSingleLine = false
        codeField.maxLines = 3
        codeContainer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(18) }
        content.addView(codeContainer)

        val status = text("", 13f, Palette.RED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        content.addView(status)
        content.addView(primaryButton("Continue", R.drawable.ic_check) {
            recover(codeField.text?.toString().orEmpty(), status)
        })
    }

    private fun recover(code: String, status: TextView) {
        val token = prefs.deviceToken ?: run {
            status.text = "This device is not paired. Pair it first, then recover."
            return
        }
        val recoveryKey = VaultCrypto.decodeRecoveryCode(code)
        if (recoveryKey == null) {
            status.text = "That recovery code is not valid. Check the code and try again."
            return
        }
        status.setTextColor(Palette.SLATE)
        status.text = "Checking the recovery code…"
        lifecycleScope.launch {
            try {
                val proof = VaultCrypto.recoveryProof(recoveryKey)
                val recovered = withContext(Dispatchers.IO) { VaultApi.recover(token, proof) }
                val vaultKey = VaultCrypto.unwrapVaultKeyWithRecovery(
                    recoveryKey,
                    recovered.wrappedVaultKey,
                    recovered.wrappedVaultKeyNonce,
                )
                recoveryProof = proof
                recoveryTicket = recovered.ticket
                if (!withContext(Dispatchers.IO) { prefs.adoptVaultEpoch(recovered.vaultEpoch) }) {
                    vaultKey.fill(0)
                    throw IllegalStateException("The server reported an older vault epoch. Recovery refused.")
                }
                recoveredVaultKey = vaultKey
                showNewPassphrase()
            } catch (exc: Exception) {
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "Recovery failed. Check the code and try again."
            } finally {
                Arrays.fill(recoveryKey, 0)
            }
        }
    }

    private fun showNewPassphrase() {
        content.removeAllViews()
        content.addView(screenHeader("Set a new passphrase") { finish() })
        content.addView(text(
            "The recovery code is correct. Choose a new master passphrase. Your existing items stay encrypted with the recovered vault key.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        })

        val (passContainer, passField) = field("New master passphrase", "At least 12 characters", password = true)
        passContainer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) }
        content.addView(passContainer)

        val (confirmContainer, confirmField) = field("Confirm new passphrase", "Repeat the passphrase", password = true)
        confirmContainer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
        content.addView(confirmContainer)

        val status = text("", 13f, Palette.RED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        content.addView(status)
        content.addView(primaryButton("Set new passphrase", R.drawable.ic_lock_open) {
            resetPassphrase(
                passField.text?.toString().orEmpty(),
                confirmField.text?.toString().orEmpty(),
                status,
            )
        })
    }

    private fun resetPassphrase(passphrase: String, confirmation: String, status: TextView) {
        val token = prefs.deviceToken ?: return
        val ticket = recoveryTicket ?: return
        val vaultKey = recoveredVaultKey ?: return
        if (passphrase.length < 12) {
            status.text = "Use at least 12 characters."
            return
        }
        if (passphrase != confirmation) {
            status.text = "The passphrases do not match."
            return
        }
        status.setTextColor(Palette.SLATE)
        status.text = "Saving the new passphrase…"
        lifecycleScope.launch {
            var masterKey: ByteArray? = null
            var epoch = prefs.vaultEpoch
            try {
                val config = KdfConfig(salt = VaultCrypto.randomBytes(16))
                masterKey = withContext(Dispatchers.Default) {
                    VaultCrypto.deriveMasterKey(passphrase, config)
                }
                val auth = VaultCrypto.authToken(masterKey)
                val wrapped = VaultCrypto.wrapVaultKey(masterKey, vaultKey)
                val newRecoveryKey = VaultCrypto.newRecoveryKey()
                var newCode: String? = null
                try {
                    val newProof = VaultCrypto.recoveryProof(newRecoveryKey)
                    val newWrapped = VaultCrypto.wrapVaultKeyWithRecovery(newRecoveryKey, vaultKey)
                    newCode = VaultCrypto.recoveryCode(newRecoveryKey)
                    // The user must store the replacement kit before the server revokes the old one.
                    if (!confirmNewRecoveryCode(newCode)) {
                        masterKey?.fill(0)
                        status.setTextColor(Palette.SLATE)
                        status.text = "Recovery was not changed."
                        return@launch
                    }
                    if (VaultSession.generation != sessionGeneration || VaultSession.vaultKey != null) {
                        masterKey?.fill(0)
                        status.setTextColor(Palette.RED)
                        status.text = "The vault session changed. Start recovery again."
                        return@launch
                    }
                    epoch = withContext(Dispatchers.IO) {
                        VaultApi.rewrap(
                            token = token,
                            recoveryTicket = ticket,
                            newRecoveryProof = newProof,
                            newRecoveryWrappedVaultKey = newWrapped.ciphertext,
                            newRecoveryWrappedVaultKeyNonce = newWrapped.nonce,
                            config = config,
                            authToken = auth,
                            wrappedVaultKey = wrapped.ciphertext,
                            wrappedVaultKeyNonce = wrapped.nonce,
                        )
                    }
                } finally {
                    newRecoveryKey.fill(0)
                }
                if (VaultSession.generation != sessionGeneration || VaultSession.vaultKey != null) {
                    masterKey?.fill(0)
                    status.setTextColor(Palette.RED)
                    status.text = "The vault session changed. Start recovery again."
                    return@launch
                }
                if (!withContext(Dispatchers.IO) { prefs.adoptVaultEpoch(epoch) }) {
                    vaultKey.fill(0)
                    masterKey?.fill(0)
                    status.setTextColor(Palette.RED)
                    status.text = "The server reported an older vault epoch. Recovery refused."
                    return@launch
                }
                prefs.saveKdf(config)
                prefs.hasRecovery = true
                VaultSession.vaultKey = vaultKey
                VaultSession.masterKey = masterKey
                VaultSession.vaultEpoch = epoch
                VaultSession.email = prefs.email
                VaultSession.lastRecoveryCode = newCode ?: ""
                keepKeys = true
                android.widget.Toast.makeText(
                    this@RecoverVaultActivity,
                    "Vault recovered. Keep the new recovery code offline.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                setResult(RESULT_OK)
                finish()
            } catch (exc: Exception) {
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "Could not set the new passphrase."
                masterKey?.fill(0)
            }
        }
    }

    private suspend fun confirmNewRecoveryCode(code: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val value = TextView(this).apply {
                text = code
                textSize = 16f
                setTextColor(Palette.PARCHMENT)
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(dp(20), dp(16), dp(20), dp(16))
                setTextIsSelectable(true)
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("Store the replacement recovery code")
                .setMessage(
                    "The old recovery code still works until you continue. Write this new code down " +
                        "and keep it offline; it cannot be shown again."
                )
                .setView(value)
                .setNeutralButton("Copy", null)
                .setPositiveButton("I've stored it — continue") { _, _ ->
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
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    copySensitive("WebAuth recovery code", code)
                    android.widget.Toast.makeText(
                        this,
                        "Recovery code copied.",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            dialog.show()
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        if (!keepKeys) {
            recoveryProof?.fill(0)
            recoveredVaultKey?.fill(0)
        }
        super.onDestroy()
    }
}
