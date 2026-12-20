package au.com.webauth

import au.com.webauth.ui.dpF
import au.com.webauth.ui.dp
import android.content.Context
import android.text.InputType
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.divider
import au.com.webauth.ui.outlineButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import au.com.webauth.data.CleanupOutcome
import au.com.webauth.data.VaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun CleanupOutcome.suffix(): String = when (this) {
    CleanupOutcome.Completed -> ""
    CleanupOutcome.PendingRetry -> " Local cleanup will retry."
    CleanupOutcome.SchedulingFailed ->
        " Local cleanup could not be scheduled for retry; free storage and try again."
}

class SecurityActivity : AppCompatActivity() {

    private lateinit var biometricSwitch: SwitchMaterial
    private lateinit var biometricNote: TextView
    private lateinit var prefs: VaultPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = VaultPrefs(this)
        val context = this
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Security") { finish() })

        val biometricCard = MaterialCardView(context).apply {
            setCardBackgroundColor(ColorStateList.valueOf(Palette.CARD))
            setStrokeColor(Palette.STROKE)
            setStrokeWidth(context.dp(1))
            setRadius(context.dpF(16f))
            setCardElevation(0f)
        }
        val biometricRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(12), context.dp(12))
        }
        val biometricCopy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        biometricCopy.addView(context.text("Biometric unlock", 16f, Palette.PARCHMENT, bold = true))
        biometricNote = context.text("", 12f, Palette.SLATE).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(3) }
        }
        biometricCopy.addView(biometricNote)
        biometricRow.addView(biometricCopy)
        biometricSwitch = SwitchMaterial(context).apply {
            buttonTintList = ColorStateList.valueOf(Palette.GOLD)
            isChecked = prefs.biometricEnabled
            isEnabled = VaultSession.vaultKey != null && VaultSession.masterKey != null
            setOnCheckedChangeListener { _, checked ->
                if (checked) enableBiometric() else disableBiometric()
            }
        }
        biometricRow.addView(biometricSwitch)
        biometricCard.addView(biometricRow)
        column.addView(biometricCard)
        updateBiometricNote()

        column.addView(context.text("Lock after", 12f, Palette.SLATE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(20); bottomMargin = context.dp(6) }
        })
        val spinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Immediately", "1 minute", "5 minutes", "15 minutes", "30 minutes"),
            )
            setSelection(
                when (prefs.lockTimeoutMinutes) {
                    0 -> 0
                    1 -> 1
                    15 -> 3
                    30 -> 4
                    else -> 2
                },
                false,
            )
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    prefs.lockTimeoutMinutes = when (position) {
                        0 -> 0
                        1 -> 1
                        3 -> 15
                        4 -> 30
                        else -> 5
                    }
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            })
        }
        column.addView(spinner)

        column.addView(context.divider())
        column.addView(context.outlineButton("Rotate vault key", R.drawable.ic_refresh) {
            confirmVaultKeyRotation()
        })

        column.addView(context.outlineButton("Delete vault account", R.drawable.ic_lock) {
            confirmAccountDeletion()
        })

        column.addView(context.outlineButton("Lock vault now", R.drawable.ic_lock) {
            VaultSession.clear()
            android.widget.Toast.makeText(context, "Vault locked.", android.widget.Toast.LENGTH_SHORT).show()
            finish()
        })

        column.addView(context.text(
            "Biometric unlock uses a strong biometric enrolled on this device. It is set up after the next successful passphrase unlock.",
            12f,
            Palette.MUTED,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(18) }
        })

        setContentView(root)
    }

    private suspend fun confirmRotationRecoveryCode(code: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val value = TextView(this).apply {
                text = code
                textSize = 16f
                setTextColor(Palette.PARCHMENT)
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(dp(20), dp(16), dp(20), dp(16))
                setTextIsSelectable(true)
            }
            val check = CheckBox(this).apply {
                text = "I have written this code down and stored it offline"
                setTextColor(Palette.PARCHMENT)
                setPadding(dp(20), dp(4), dp(20), dp(16))
            }
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(value)
                addView(check)
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("Store the replacement recovery code")
                .setMessage(
                    "The vault key will rotate only after you confirm. Store this new code offline; " +
                        "the old recovery kit will stop working."
                )
                .setView(container)
                .setPositiveButton("I've stored it — rotate", null)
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
                positive.setOnClickListener {
                    if (continuation.isActive) continuation.resume(true)
                    dialog.dismiss()
                }
            }
            dialog.show()
        }

    private fun confirmVaultKeyRotation() {
        val token = prefs.deviceToken
        val master = VaultSession.masterKey
        val oldVaultKey = VaultSession.vaultKey
        if (token == null) {
            android.widget.Toast.makeText(this, "Pair this device first.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (master == null || oldVaultKey == null) {
            android.widget.Toast.makeText(
                this,
                "Enter your master passphrase to rotate the vault key.",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Rotate vault key?")
            .setMessage(
                "Every item will be re-encrypted with a new vault key. Other devices will need to unlock again. " +
                    "If a recovery kit is enabled, you will be shown its replacement code before the rotation commits."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rotate") { _, _ ->
                lifecycleScope.launch {
                    val generation = VaultSession.generation
                    val currentMaster = VaultSession.masterKey
                    val currentVaultKey = VaultSession.vaultKey
                    val currentEpoch = VaultSession.vaultEpoch
                    val currentToken = prefs.deviceToken
                    if (currentToken == null) {
                        android.widget.Toast.makeText(
                            this@SecurityActivity,
                            "Pair this device first.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        return@launch
                    }
                    if (currentMaster == null || currentVaultKey == null) {
                        android.widget.Toast.makeText(
                            this@SecurityActivity,
                            "Enter your master passphrase to rotate the vault key.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        return@launch
                    }
                    // D-22: the old key's Room scope dies with the old key. Compute it
                    // now, before the old key is wiped below.
                    val vaultStore = VaultStore(this@SecurityActivity)
                    val oldScope = vaultStore.scopeFor(currentVaultKey)
                    var newVaultKey: ByteArray? = null
                    var newRecoveryCode: String? = null
                    var wrapped: CipherResult? = null
                    var handedOff = false
                    var cleanupOutcome: CleanupOutcome = CleanupOutcome.Completed
                    try {
                        val account = withContext(Dispatchers.IO) { VaultApi.getAccount(currentToken) }
                        val remote = withContext(Dispatchers.IO) { VaultApi.listItems(currentToken) }
                        newVaultKey = VaultCrypto.randomBytes(32)
                        val rotationKey = newVaultKey
                        var newRecoveryKey: ByteArray? = null
                        var newRecoveryProof: ByteArray? = null
                        var newRecoveryWrapped: CipherResult? = null
                        if (account.hasRecovery) {
                            newRecoveryKey = VaultCrypto.newRecoveryKey()
                            newRecoveryProof = VaultCrypto.recoveryProof(newRecoveryKey)
                            newRecoveryWrapped = VaultCrypto.wrapVaultKeyWithRecovery(newRecoveryKey, rotationKey)
                            newRecoveryCode = VaultCrypto.recoveryCode(newRecoveryKey)
                            if (!confirmRotationRecoveryCode(newRecoveryCode)) {
                                newRecoveryKey.fill(0)
                                newVaultKey.fill(0)
                                return@launch
                            }
                            newRecoveryKey.fill(0)
                            if (VaultSession.generation != generation || VaultSession.vaultKey == null) {
                                newVaultKey.fill(0)
                                throw IllegalStateException("Vault locked during rotation.")
                            }
                        }
                        val rotations = withContext(Dispatchers.Default) {
                            remote.map { item ->
                                val encrypted = if (item.deleted) {
                                    VaultCrypto.encryptItem(
                                        rotationKey,
                                        item.id,
                                        item.type,
                                        item.version,
                                        "{\"deleted\":true}",
                                    )
                                } else {
                                    val plain = VaultCrypto.decryptItem(
                                        currentVaultKey,
                                        item.id,
                                        item.type,
                                        item.version,
                                        item.ciphertext,
                                        item.nonce,
                                        allowLegacyV1 = true,
                                    )
                                    VaultCrypto.encryptItem(
                                        rotationKey,
                                        item.id,
                                        item.type,
                                        item.version,
                                        plain,
                                    )
                                }
                                ItemRotation(item, encrypted.ciphertext, encrypted.nonce)
                            }
                        }
                        if (VaultSession.generation != generation || VaultSession.vaultKey == null) {
                            throw IllegalStateException("Vault locked during rotation.")
                        }
                        wrapped = VaultCrypto.wrapVaultKey(currentMaster, rotationKey)
                        val auth = VaultCrypto.authToken(currentMaster)
                        val epoch = withContext(Dispatchers.IO) {
                            VaultApi.rotateVaultKey(
                                token = currentToken,
                                authToken = auth,
                                baseEpoch = currentEpoch,
                                wrappedVaultKey = wrapped.ciphertext,
                                wrappedVaultKeyNonce = wrapped.nonce,
                                newRecoveryProof = newRecoveryProof,
                                newRecoveryWrappedVaultKey = newRecoveryWrapped?.ciphertext,
                                newRecoveryWrappedVaultKeyNonce = newRecoveryWrapped?.nonce,
                                items = rotations,
                                epoch = currentEpoch,
                            )
                        }
                        if (VaultSession.generation != generation || VaultSession.vaultKey == null) {
                            throw IllegalStateException("Vault locked during rotation.")
                        }
                        VaultSession.vaultKey = rotationKey
                        handedOff = true
                        // The session owns this array now. Clearing it in the
                        // catch block would zero the live vault key.
                        newVaultKey = null
                        VaultSession.vaultEpoch = epoch
                        currentVaultKey.fill(0)
                        try {
                            // D-44/D-53/D-56: guarded preference writes and cleanup
                            // run off the UI thread; cleanup obligations are committed
                            // before the delete attempt.
                            cleanupOutcome = withContext(Dispatchers.IO) {
                                prefs.setVaultEpochSuspending(epoch)
                                prefs.clearBiometricMaterial()
                                BiometricVault.resetKey()
                                VaultCache(this@SecurityActivity).clear()
                                vaultStore.forgetScopeDurably(oldScope)
                            }
                        } catch (_: Exception) {
                            // The rotation is committed. A local cleanup failure
                            // must never be reported as a failed rotation.
                            cleanupOutcome = CleanupOutcome.PendingRetry
                        }
                        if (newRecoveryCode != null) {
                            prefs.hasRecovery = true
                            VaultSession.lastRecoveryCode = newRecoveryCode
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "Vault key rotated and replacement recovery kit installed." + cleanupOutcome.suffix(),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "Vault key rotated." + cleanupOutcome.suffix(),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    } catch (exc: Exception) {
                        if (handedOff) {
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "Vault key rotated.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                            return@launch
                        }
                        val failedKey = newVaultKey
                        val accountAfter = runCatching {
                            withContext(Dispatchers.IO) { VaultApi.getAccount(currentToken) }
                        }.getOrNull()
                        val fingerprint = wrapped?.let {
                            VaultCrypto.sha256(
                                VaultCrypto.b64(it.ciphertext).toByteArray(Charsets.UTF_8)
                            )
                        }
                        // The request may have committed and the response been
                        // lost. The wrapped-VK fingerprint distinguishes our own
                        // rotation from a concurrent rotation by another device.
                        val committed = failedKey != null &&
                            accountAfter != null &&
                            accountAfter.vaultEpoch > currentEpoch &&
                            fingerprint != null &&
                            accountAfter.wrappedVkSha256 == fingerprint
                        if (committed && failedKey != null && accountAfter != null) {
                            val sessionStillLive = VaultSession.generation == generation &&
                                VaultSession.vaultKey != null
                            if (!sessionStillLive) {
                                // The rotation committed while the vault was
                                // locked. Never reinstall the new key into a
                                // locked session; the next unlock fetches the
                                // committed epoch.
                                failedKey.fill(0)
                                var cleanupOutcome: CleanupOutcome = CleanupOutcome.Completed
                                withContext(Dispatchers.IO) {
                                    prefs.adoptVaultEpoch(accountAfter.vaultEpoch)
                                    prefs.clearBiometricMaterial()
                                    runCatching { BiometricVault.resetKey() }
                                    cleanupOutcome = runCatching {
                                        vaultStore.forgetScopeDurably(oldScope)
                                    }.getOrDefault(CleanupOutcome.PendingRetry)
                                }
                                if (newRecoveryCode != null) prefs.hasRecovery = true
                                android.widget.Toast.makeText(
                                    this@SecurityActivity,
                                    "Rotation completed while the vault was locked. Unlock again to use the new key." +
                                        cleanupOutcome.suffix(),
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            } else {
                                VaultSession.vaultKey = failedKey
                                VaultSession.vaultEpoch = accountAfter.vaultEpoch
                                newVaultKey = null
                                currentVaultKey.fill(0)
                                var cleanupOutcome: CleanupOutcome = CleanupOutcome.Completed
                                withContext(Dispatchers.IO) {
                                    cleanupOutcome = runCatching {
                                        prefs.setVaultEpochSuspending(accountAfter.vaultEpoch)
                                        prefs.clearBiometricMaterial()
                                        BiometricVault.resetKey()
                                        VaultCache(this@SecurityActivity).clear()
                                        vaultStore.forgetScopeDurably(oldScope)
                                    }.getOrDefault(CleanupOutcome.PendingRetry)
                                }
                                if (newRecoveryCode != null) {
                                    prefs.hasRecovery = true
                                    VaultSession.lastRecoveryCode = newRecoveryCode
                                    android.widget.Toast.makeText(
                                        this@SecurityActivity,
                                        "Rotation completed. Keep the replacement recovery code." + cleanupOutcome.suffix(),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                } else {
                                    android.widget.Toast.makeText(
                                        this@SecurityActivity,
                                        "Rotation completed." + cleanupOutcome.suffix(),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else if (accountAfter != null && accountAfter.vaultEpoch < currentEpoch) {
                            failedKey?.fill(0)
                            VaultSession.lock()
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "The server reported an older vault epoch. Locked for safety.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        } else if (accountAfter != null && accountAfter.vaultEpoch > currentEpoch) {
                            // Another device won the rotation race. This
                            // device's candidate key was never installed.
                            failedKey?.fill(0)
                            VaultSession.lock()
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "Another device rotated the vault. Unlock again.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        } else if (accountAfter != null) {
                            failedKey?.fill(0)
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "Rotation did not commit. The old recovery kit is still valid.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            failedKey?.fill(0)
                            android.widget.Toast.makeText(
                                this@SecurityActivity,
                                "Could not confirm the rotation. Re-open the app to check the account.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            }
            .create()
            .show()
    }

    private fun confirmAccountDeletion() {
        val input = EditText(this).apply {
            hint = "Master passphrase"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Delete vault account?")
            .setMessage("This deletes the account, every device, all ciphertext and metadata. It cannot be undone.")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val passphrase = input.text?.toString().orEmpty()
                val config = prefs.kdfConfig()
                val token = prefs.deviceToken
                if (passphrase.isEmpty() || config == null || token == null) {
                    android.widget.Toast.makeText(this, "Unlock the vault and enter the passphrase.", android.widget.Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    try {
                        val epoch = VaultSession.vaultEpoch
                        // Passphrases are NFC-normalised since 1.11.4. A vault made earlier
                        // with a non-NFC passphrase is retried with the exact typed bytes.
                        val normalized = java.text.Normalizer.normalize(
                            passphrase, java.text.Normalizer.Form.NFC,
                        )
                        val attempts = if (normalized == passphrase) listOf(true) else listOf(true, false)
                        var deleted = false
                        for ((index, normalize) in attempts.withIndex()) {
                            val master = withContext(Dispatchers.Default) {
                                VaultCrypto.deriveMasterKey(passphrase, config, normalize)
                            }
                            try {
                                val auth = VaultCrypto.authToken(master)
                                withContext(Dispatchers.IO) { VaultApi.deleteAccount(token, auth, epoch) }
                                deleted = true
                                break
                            } catch (exc: VaultApiException) {
                                if (exc.status != 401 || index == attempts.lastIndex) throw exc
                            } finally {
                                master.fill(0)
                            }
                        }
                        check(deleted) { "Could not delete the account." }
                        VaultSession.clear()
                        val accountEmail = prefs.email
                        val cleanupOutcome = withContext(Dispatchers.IO) {
                            VaultCache(this@SecurityActivity).clear()
                            val outcome = VaultStore(this@SecurityActivity).forgetAccountDurably(accountEmail)
                            // The identity shared with Comsend belongs to the deleted
                            // account; stop sharing it (IdentityService also refuses
                            // while unpaired).
                            ServiceIdentityStore(this@SecurityActivity).clear()
                            prefs.clearPairingSuspending()
                            outcome
                        }
                        android.widget.Toast.makeText(
                            this@SecurityActivity,
                            "Vault account deleted." + cleanupOutcome.suffix(),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        finish()
                    } catch (exc: Exception) {
                        android.widget.Toast.makeText(this@SecurityActivity, exc.message ?: "Could not delete the account.", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            .create()
        dialog.show()
    }

    private fun updateBiometricNote() {
        biometricNote.text = when {
            !BiometricVault.available(this) -> "No strong biometric is enrolled on this device."
            VaultSession.vaultKey == null -> "Unlock the vault to change this setting."
            prefs.biometricEnabled -> "Fingerprint unlock is enabled."
            else -> "Fingerprint unlock is off."
        }
    }

    private fun enableBiometric() {
        val key = VaultSession.vaultKey
        if (key == null) {
            biometricSwitch.isChecked = false
            updateBiometricNote()
            return
        }
        val cipher = try {
            BiometricVault.encryptCipher()
        } catch (_: Exception) {
            biometricSwitch.isChecked = false
            updateBiometricNote()
            return
        }
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    try {
                        val encrypted = result.cryptoObject?.cipher?.doFinal(key) ?: return
                        prefs.biometricCiphertext = VaultCrypto.b64(encrypted)
                        prefs.biometricNonce = VaultCrypto.b64(cipher.iv)
                        prefs.biometricEnabled = true
                        updateBiometricNote()
                    } catch (_: Exception) {
                        biometricSwitch.isChecked = false
                        updateBiometricNote()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    biometricSwitch.isChecked = false
                    updateBiometricNote()
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Enable biometric unlock")
                .setNegativeButtonText("Cancel")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build(),
            BiometricPrompt.CryptoObject(cipher),
        )
    }

    private fun disableBiometric() {
        prefs.biometricEnabled = false
        prefs.biometricCiphertext = null
        prefs.biometricNonce = null
        BiometricVault.resetKey()
        updateBiometricNote()
    }
}
