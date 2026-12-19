package au.com.webauth.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import au.com.webauth.BiometricVault
import au.com.webauth.EditItemActivity
import au.com.webauth.KdfConfig
import au.com.webauth.PairDeviceActivity
import au.com.webauth.R
import au.com.webauth.RecoverVaultActivity
import au.com.webauth.RecoveryKitActivity
import au.com.webauth.VaultApi
import au.com.webauth.VaultApiException
import au.com.webauth.VaultCachePolicy
import au.com.webauth.VaultNetworkException
import au.com.webauth.VaultCache
import au.com.webauth.VaultCacheException
import au.com.webauth.VaultCacheWriteGate
import au.com.webauth.VaultCrypto
import au.com.webauth.VaultItem
import au.com.webauth.VaultPrefs
import au.com.webauth.VaultSession
import au.com.webauth.VaultSyncPolicy
import au.com.webauth.consistency.UnlockFlowPolicy
import au.com.webauth.data.MigrationCheck
import au.com.webauth.data.RoomBookkeeping
import au.com.webauth.data.StorageMode
import au.com.webauth.data.VaultRepository
import au.com.webauth.data.VaultStore
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VaultFragment : Fragment() {

    private enum class State { LOADING, PAIR, CREATE, UNLOCK, VAULT, RECOVERY }

    private lateinit var prefs: VaultPrefs
    private lateinit var stateHost: FrameLayout
    private var state = State.LOADING
    private var accountConfig: KdfConfig? = null
    private var allItems: List<VaultItem> = emptyList()
    private var syncJob: Job? = null
    private val cacheGate = VaultCacheWriteGate()
    private var adapter: VaultItemAdapter? = null
    private var searchField: EditText? = null
    private var emptyView: TextView? = null
    private var statusView: TextView? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        prefs = VaultPrefs(context)
        val root = context.screenRoot()
        stateHost = FrameLayout(context)
        root.addView(stateHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (prefs.deviceToken == null && prefs.deviceId == 0) {
            showPair()
        } else {
            loadAccount()
        }
    }

    override fun onResume() {
        super.onResume()
        when {
            state == State.VAULT && VaultSession.vaultKey != null -> refreshItems()
            state == State.UNLOCK && VaultSession.vaultKey != null -> showVault()
            state == State.PAIR && (prefs.deviceToken != null || prefs.deviceId > 0) -> loadAccount()
        }
    }

    // ---------------------------------------------------------------- pairing

    private fun showPair() {
        state = State.PAIR
        val context = requireContext()
        val scroll = ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)

        column.addView(context.brandHeaderCentered(logoSizeDp = 84))
        column.addView(context.text("Pair this device", 25f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(18) }
        })
        column.addView(context.text(
            "Enter the 8-character code from another WebAuth device. " +
                "New here? Request a code at admin@webauth.com.au.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) }
        })
        column.addView(context.primaryButton("Pair New Device", R.drawable.ic_qr_code) {
            startActivity(Intent(context, PairDeviceActivity::class.java))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(24) }
        })
        column.addView(context.text(
            "This code can be used once and will expire shortly.",
            12f,
            Palette.MUTED,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12) }
        })

        stateHost.removeAllViews()
        stateHost.addView(scroll)
    }

    private fun loadAccount() {
        val initialToken = prefs.deviceToken
        val realToken = initialToken?.takeIf { it != "signed-device" }
        if (initialToken == null && prefs.deviceId == 0) return showPair()
        state = State.LOADING
        showLoading("Checking this device…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                var deviceId = prefs.deviceId
                // Learn the device id from the legacy bearer before migration so an
                // interruption after the server revokes the token can still resume.
                if (deviceId == 0 && realToken != null) {
                    VaultApi.setDeviceId(0)
                    try {
                        val legacy = withContext(Dispatchers.IO) { VaultApi.getAccount(realToken) }
                        if (legacy.deviceId > 0) {
                            deviceId = legacy.deviceId
                            prefs.deviceId = deviceId
                        }
                    } catch (_: Exception) {
                        // Migration below will surface a real failure.
                    }
                }

                // Resume an interrupted migration; the server may already have revoked
                // the bearer, so a failed register is followed by a signed probe.
                if (deviceId > 0 && !prefs.deviceKeyRegistered && realToken != null) {
                    VaultApi.setDeviceId(0)
                    try {
                        val id = withContext(Dispatchers.IO) {
                            VaultApi.registerDeviceKey(realToken)
                        }
                        deviceId = id
                        prefs.deviceId = id
                        prefs.deviceKeyRegistered = true
                    } catch (_: Exception) {
                        // Probe with the registered key below.
                    }
                }

                VaultApi.setDeviceId(deviceId)
                val account = withContext(Dispatchers.IO) {
                    VaultApi.getAccount(if (deviceId > 0) "" else (realToken ?: ""))
                }
                if (deviceId > 0) {
                    prefs.deviceId = deviceId
                    prefs.deviceKeyRegistered = true
                    prefs.deviceToken = null
                }
                if (!isAdded) return@launch
                val previousEpoch = prefs.vaultEpoch
                // D-53: guarded epoch write waits on IO, never the UI thread.
                if (!withContext(Dispatchers.IO) { prefs.adoptVaultEpoch(account.vaultEpoch) }) {
                    // A server older than this device's stored floor is a
                    // rollback, not a legitimate state change.
                    prefs.clearBiometricMaterial()
                    BiometricVault.resetKey()
                    VaultSession.lock()
                    statusView?.setTextColor(Palette.RED)
                    statusView?.text = "The server reported an older vault epoch. Unlock refused; check the account before retrying."
                    return@launch
                }
                if (account.vaultEpoch > previousEpoch) {
                    prefs.clearBiometricMaterial()
                    BiometricVault.resetKey()
                }
                prefs.email = account.email.ifBlank { prefs.email }
                if (account.exists && account.kdfConfig != null) {
                    accountConfig = account.kdfConfig
                    prefs.saveKdf(account.kdfConfig)
                    // The view can be rebuilt while the vault is unlocked (navigating
                    // back, or after key rotation on this device). Do not put the
                    // unlock screen over a live session: that led to a stranded
                    // "Deriving key…" when the unlock then saw a key already present.
                    when (
                        UnlockFlowPolicy.afterAccountLoad(
                            sessionHasKey = VaultSession.vaultKey != null,
                            sessionEpoch = VaultSession.vaultEpoch,
                            accountEpoch = account.vaultEpoch,
                        )
                    ) {
                        UnlockFlowPolicy.AfterAccountLoad.SHOW_UNLOCK -> showUnlock()
                        UnlockFlowPolicy.AfterAccountLoad.SHOW_VAULT -> showVault()
                        UnlockFlowPolicy.AfterAccountLoad.RELOCK_AND_UNLOCK -> {
                            // Key changed elsewhere since this session unlocked.
                            VaultSession.lock()
                            showUnlock("The vault key changed. Unlock again.")
                        }
                    }
                } else {
                    showCreate()
                }
            } catch (exc: Exception) {
                if (!isAdded) return@launch
                val cached = prefs.kdfConfig()
                val offlineRoute = UnlockFlowPolicy.afterOfflineAccountLoad(
                    sessionHasKey = VaultSession.vaultKey != null,
                    hasCachedConfig = cached != null,
                )
                if (offlineRoute == UnlockFlowPolicy.AfterAccountLoad.SHOW_VAULT) {
                    // Offline, but this process already holds the vault key: keep the
                    // session and show the locally stored items.
                    accountConfig = cached
                    showVault()
                } else if (offlineRoute == UnlockFlowPolicy.AfterAccountLoad.SHOW_UNLOCK) {
                    accountConfig = cached
                    showUnlock(exc.message ?: "Could not reach the vault. Check your connection.")
                } else {
                    showError(exc.message ?: "Could not reach the vault.", retry = true)
                }
            }
        }
    }

    private fun showCreate() {
        state = State.CREATE
        val context = requireContext()
        val scroll = ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)

        column.addView(context.brandHeaderCentered(logoSizeDp = 72))
        column.addView(context.text("Create your vault", 25f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        val email = prefs.email.orEmpty()
        if (email.isNotBlank()) {
            column.addView(context.text(email, 13f, Palette.GOLD).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(4) }
            })
        }
        column.addView(context.text(
            "Choose a long master passphrase. It never leaves this device. Write it down; there is no server reset yet.",
            13f,
            Palette.SLATE,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) }
        })

        val (passContainer, passField) = context.field("Master passphrase", "At least 12 characters", password = true)
        column.addView(passContainer)
        val (confirmContainer, confirmField) = context.field("Confirm master passphrase", "Repeat the passphrase", password = true)
        column.addView(confirmContainer)

        val status = context.text("", 13f, Palette.RED)
        val create = context.primaryButton("Create Vault", R.drawable.ic_lock) {
            val first = passField.text?.toString().orEmpty()
            val second = confirmField.text?.toString().orEmpty()
            when {
                first.length < 12 -> status.text = "Use at least 12 characters."
                first != second -> status.text = "The passphrases do not match."
                else -> createVault(first, status)
            }
        }
        create.tag = "create_button"
        column.addView(create)
        column.addView(status.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) }
        })

        stateHost.removeAllViews()
        stateHost.addView(scroll)
    }

    private fun createVault(passphrase: String, status: TextView) {
        val token = prefs.deviceToken ?: return showPair()
        val button = stateHost.findViewWithTag<MaterialButton>("create_button")
        button?.isEnabled = false
        status.setTextColor(Palette.SLATE)
        status.text = "Creating your vault. This can take a few seconds."
        val generation = VaultSession.generation
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val email = prefs.email
                val config = KdfConfig(salt = VaultCrypto.randomBytes(16))
                val result = withContext(Dispatchers.IO) {
                    val masterKey = VaultCrypto.deriveMasterKey(passphrase, config)
                    val vaultKey = VaultCrypto.randomBytes(32)
                    val auth = VaultCrypto.authToken(masterKey)
                    val wrapped = VaultCrypto.wrapVaultKey(masterKey, vaultKey)
                    check(VaultSession.generation == generation) { "Vault session ended." }
                    VaultApi.createAccount(token, config, auth, wrapped.ciphertext, wrapped.nonce)
                    Triple(masterKey, vaultKey, config)
                }
                if (VaultSession.generation != generation || VaultSession.vaultKey != null) {
                    result.first.fill(0)
                    result.second.fill(0)
                    if (!isAdded) return@launch
                    // The account was created; the user can still unlock with the
                    // passphrase. Do not restore a session after the app locked.
                    prefs.saveKdf(result.third)
                    accountConfig = result.third
                    showUnlock("Vault created. Unlock with your new passphrase.")
                    return@launch
                }
                if (!isAdded) {
                    result.first.fill(0)
                    result.second.fill(0)
                    return@launch
                }
                VaultSession.masterKey = result.first
                VaultSession.vaultKey = result.second
                VaultSession.vaultEpoch = 0
                VaultSession.email = email
                prefs.saveKdf(result.third)
                accountConfig = result.third
                showVault()
                maybeOfferBiometrics(result.second) { maybeOfferRecoveryKit() }
            } catch (exc: Exception) {
                if (!isAdded) return@launch
                button?.isEnabled = true
                status.setTextColor(Palette.RED)
                status.text = exc.message ?: "Could not create the vault."
            }
        }
    }

    // ----------------------------------------------------------------- unlock

    private fun showUnlock(statusMessage: String? = null) {
        state = State.UNLOCK
        val context = requireContext()
        val scroll = ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)

        column.addView(context.brandHeaderCentered(logoSizeDp = 86))
        column.addView(context.text("Unlock Your Vault", 25f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        column.addView(context.text(prefs.email.orEmpty(), 13f, Palette.GOLD, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4) }
        })

        val (passContainer, passField) = context.field("Master passphrase", "Your master passphrase", password = true)
        passContainer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(14) }
        passField.imeOptions = EditorInfo.IME_ACTION_DONE
        passField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                unlock(passField.text?.toString().orEmpty(), passField)
                true
            } else false
        }
        column.addView(passContainer)

        val status = context.text(statusMessage.orEmpty(), 13f, Palette.RED, gravity = Gravity.CENTER).apply {
            tag = "unlock_status"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(8) }
        }
        val unlockButton = context.primaryButton("Unlock", R.drawable.ic_lock_open) {
            unlock(passField.text?.toString().orEmpty(), passField)
        }
        unlockButton.tag = "unlock_button"
        column.addView(unlockButton)
        column.addView(status)

        column.addView(context.text("Or use biometric after first unlock", 12f, Palette.MUTED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })

        val fingerprint = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(0, context.dp(12), 0, context.dp(12))
        }
        fingerprint.addView(context.icon(R.drawable.ic_fingerprint, 54, Palette.GOLD))
        fingerprint.addView(context.text("Use Fingerprint", 18f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(6) }
        })
        val biometricReady = prefs.biometricEnabled && BiometricVault.available(context)
        if (!biometricReady) {
            fingerprint.alpha = 0.55f
        }
        fingerprint.setOnClickListener {
            if (biometricReady) {
                unlockWithBiometrics(status)
            } else {
                status.setTextColor(Palette.SLATE)
                status.text = "Unlock with your passphrase first to enable biometric unlock."
            }
        }
        column.addView(fingerprint)

        column.addView(context.divider())
        column.addView(context.textLink("Recovery Kit", Palette.PARCHMENT) {
            startActivity(Intent(context, RecoveryKitActivity::class.java))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        })
        column.addView(context.textLink("Recover with recovery code", Palette.GOLD) {
            startActivity(Intent(context, RecoverVaultActivity::class.java))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(2) }
        })

        stateHost.removeAllViews()
        stateHost.addView(scroll)
    }

    private fun unlock(passphrase: String, passField: EditText) {
        if (passphrase.isBlank()) return
        val token = prefs.deviceToken ?: return showPair()
        val config = accountConfig ?: prefs.kdfConfig() ?: return
        val status = stateHost.findViewWithTag<TextView>("unlock_status")
        val button = stateHost.findViewWithTag<MaterialButton>("unlock_button")
        button?.isEnabled = false
        passField.isEnabled = false
        status?.setTextColor(Palette.SLATE)
        status?.text = "Deriving key…"
        val generation = VaultSession.generation

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    fun attempt(input: String, normalize: Boolean): Triple<ByteArray, ByteArray, Int> {
                        val masterKey = VaultCrypto.deriveMasterKey(input, config, normalize)
                        val auth = VaultCrypto.authToken(masterKey)
                        val unlocked = VaultApi.unlock(token, auth)
                        val vaultKey = VaultCrypto.unwrapVaultKey(
                            masterKey,
                            unlocked.wrappedVaultKey,
                            unlocked.wrappedVaultKeyNonce,
                        )
                        return Triple(masterKey, vaultKey, unlocked.vaultEpoch)
                    }
                    // New vaults use NFC. A pre-1.11.4 non-NFC passphrase still
                    // unlocks by retrying the exact bytes after a 401.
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
                fun restoreControls(message: String) {
                    button?.isEnabled = true
                    passField.isEnabled = true
                    status?.setTextColor(Palette.RED)
                    status?.text = message
                }
                // Every outcome leaves the screen usable (QA step 11: no stranded
                // "Deriving key…" after a successful server unlock).
                when (
                    UnlockFlowPolicy.afterUnlockResult(
                        screenAttached = isAdded,
                        generationUnchanged = VaultSession.generation == generation,
                        sessionHasKey = VaultSession.vaultKey != null,
                        sessionEpoch = VaultSession.vaultEpoch,
                        resultEpoch = result.third,
                    )
                ) {
                    UnlockFlowPolicy.AfterUnlockResult.DISCARD_SILENTLY -> {
                        result.first.fill(0)
                        result.second.fill(0)
                        return@launch
                    }
                    UnlockFlowPolicy.AfterUnlockResult.DISCARD_AND_RETRY -> {
                        result.first.fill(0)
                        result.second.fill(0)
                        restoreControls("The vault changed while unlocking. Try again.")
                        return@launch
                    }
                    UnlockFlowPolicy.AfterUnlockResult.USE_LIVE_SESSION -> {
                        result.first.fill(0)
                        result.second.fill(0)
                        showVault()
                        return@launch
                    }
                    UnlockFlowPolicy.AfterUnlockResult.REPLACE_STALE_SESSION -> VaultSession.lock()
                    UnlockFlowPolicy.AfterUnlockResult.ADOPT -> Unit
                }
                if (!withContext(Dispatchers.IO) { prefs.adoptVaultEpoch(result.third) }) {
                    result.first.fill(0)
                    result.second.fill(0)
                    restoreControls("The server reported an older vault epoch. Unlock refused.")
                    return@launch
                }
                VaultSession.masterKey = result.first
                VaultSession.vaultKey = result.second
                VaultSession.vaultEpoch = result.third
                VaultSession.email = prefs.email
                prefs.saveKdf(config)
                showVault()
                maybeOfferBiometrics(result.second) { maybeOfferRecoveryKit() }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                if (!isAdded) return@launch
                button?.isEnabled = true
                passField.isEnabled = true
                status?.setTextColor(Palette.RED)
                status?.text = when {
                    exc is VaultNetworkException ->
                        "You're offline. Connect to the internet and try again."
                    else -> exc.message ?: "Could not unlock the vault."
                }
            }
        }
    }

    // ------------------------------------------------------------------ vault

    private fun maybeOfferRecoveryKit() {
        if (!isAdded || prefs.hasRecovery || prefs.recoveryNudgeShown) return
        prefs.recoveryNudgeShown = true
        AlertDialog.Builder(requireContext())
            .setTitle("Protect your vault")
            .setMessage(
                "Without a recovery kit, a forgotten master passphrase means this vault " +
                    "cannot be recovered. Create one now?"
            )
            .setPositiveButton("Create recovery kit") { _, _ ->
                startActivity(Intent(requireContext(), RecoveryKitActivity::class.java))
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun showVault() {
        val context = requireContext()
        if (VaultSession.vaultKey == null) {
            showUnlock()
            return
        }
        state = State.VAULT
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(8), context.dp(20), 0)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(56)
        }
        header.addView(context.text("Password Vault", 22f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(context.textLink("Lock", Palette.SLATE) {
            lockVault()
        })
        root.addView(header)

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4); bottomMargin = context.dp(10) }
        }
        val search = EditText(context).apply {
            hint = "Search logins..."
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.PARCHMENT)
            textSize = 15f
            setSingleLine(true)
            background = ContextCompat.getDrawable(context, R.drawable.bg_input)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = context.dp(10)
            setCompoundDrawableTintList(ColorStateList.valueOf(Palette.SLATE))
            layoutParams = LinearLayout.LayoutParams(0, context.dp(50), 1f)
        }
        searchField = search
        searchRow.addView(search)
        val add = ImageButton(context).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(Palette.NAVY)
            background = ContextCompat.getDrawable(context, R.drawable.bg_gold_button)
            contentDescription = "Add login"
            setPadding(context.dp(13), context.dp(13), context.dp(13), context.dp(13))
            layoutParams = LinearLayout.LayoutParams(context.dp(50), context.dp(50)).apply {
                marginStart = context.dp(10)
            }
            setOnClickListener {
                startActivity(Intent(context, EditItemActivity::class.java))
            }
        }
        searchRow.addView(add)
        root.addView(searchRow)

        val listFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, context.dp(20))
        }
        val itemAdapter = VaultItemAdapter(
            onClick = { item -> startActivity(EditItemActivity.intent(context, item)) },
            onMenu = { anchor, item -> showItemMenu(anchor, item) },
        )
        adapter = itemAdapter
        recycler.adapter = itemAdapter
        listFrame.addView(recycler, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        val empty = context.text(
            "No passwords yet.\nTap + to add your first login.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        emptyView = empty
        listFrame.addView(empty)
        root.addView(listFrame)

        val status = context.text("", 12f, Palette.MUTED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(4) }
        }
        statusView = status
        root.addView(status)

        search.doAfterTextChanged { filterItems() }

        stateHost.removeAllViews()
        stateHost.addView(root)
        // Cache decryption runs on Dispatchers.IO inside refreshItems().
        allItems = emptyList()
        filterItems()
        refreshItems()
    }

    private fun lockVault() {
        cacheGate.invalidate()
        syncJob?.cancel()
        syncJob = null
        allItems = emptyList()
        searchField?.setText("")
        VaultSession.lock()
    }

    private fun refreshItems() {
        val context = requireContext()
        val token = prefs.deviceToken ?: return
        val operation = VaultSession.currentContext() ?: return
        val key = operation.vaultKey
        val generation = operation.generation
        syncJob?.cancel()
        val cacheRevision = cacheGate.invalidate()
        syncJob = viewLifecycleOwner.lifecycleScope.launch {
            var cacheProblem: String? = null
            var migrationNote: String? = null
            fun isStale(): Boolean =
                !isAdded ||
                    !VaultSession.isCurrent(generation) ||
                    cacheGate.currentRevision() != cacheRevision
            try {
                // D-22: one durable decision per sync about which store is authoritative.
                val store = VaultStore(context)
                val mode = store.resolveModeOrNull(key)
                if (mode == null) {
                    if (isStale()) return@launch
                    // D-50/D-51: fail closed with a recovery screen; never guess
                    // legacy when the database or authority record is unreadable.
                    showStorageRecovery()
                    return@launch
                }
                if (allItems.isEmpty()) {
                    val cached = try {
                        when (mode) {
                            is StorageMode.Legacy -> withContext(Dispatchers.IO) {
                                cacheGate.withRead { VaultCache(context).load(key) }
                            }
                            is StorageMode.Room -> store.repository.eligibleVaultItems(mode.scope, key)
                        }
                    } catch (exc: CancellationException) {
                        throw exc
                    } catch (exc: Exception) {
                        if (mode is StorageMode.Legacy && exc !is VaultCacheException) throw exc
                        cacheProblem = exc.message ?: "The saved local vault could not be read."
                        emptyList()
                    }
                    if (isStale()) return@launch
                    if (allItems.isEmpty() && cached.isNotEmpty()) {
                        allItems = cached
                        filterItems()
                    }
                    if (cacheProblem != null && allItems.isEmpty()) {
                        statusView?.setTextColor(Palette.RED)
                        statusView?.text = cacheProblem
                    }
                }
                if (cacheProblem == null && mode is StorageMode.Legacy) {
                    // Verify a snapshot into the transactional store once per vault
                    // scope. Legacy storage remains authoritative until an explicit
                    // cutover (D-32); the legacy cache is never modified here.
                    migrationNote = withContext(Dispatchers.IO) {
                        try {
                            when (store.coordinator().ensureMigrated(key)) {
                                MigrationCheck.CutoverPending ->
                                    "Local consistency store cutover pending"
                                is MigrationCheck.Failed ->
                                    "Local consistency store migration pending"
                                else -> null
                            }
                        } catch (exc: CancellationException) {
                            throw exc
                        } catch (_: Exception) {
                            "Local consistency store migration pending"
                        }
                    }
                    if (isStale()) return@launch
                }
                // Rollback/truncation bookkeeping lives with the authoritative store.
                val books = store.bookkeeping(mode)
                // D-22 decision #3: persist a monotonic listing boundary before
                // the network fetch; never use the device wall clock.
                val listingSequence = if (mode is StorageMode.Room) {
                    store.repository.beginServerListing(mode.scope)
                } else {
                    0L
                }
                val remote = withContext(Dispatchers.IO) { VaultApi.listItems(token) }
                if (isStale()) return@launch
                var truncationIssue = false
                var tombstoneIssue = false
                val authenticatedTombstones = HashMap<String, Int>()
                val knownIds = books.knownItemIds()
                val remoteIds = remote.map { it.id }.toSet()
                val remoteLiveIds = remote.filterNot { it.deleted }.map { it.id }.toSet()
                if (VaultSyncPolicy.listingIsTruncated(knownIds, remoteIds)) {
                    truncationIssue = true
                }
                // A real deletion increments the version and, from 1.11.3, carries
                // an encrypted tombstone that authenticates the delete.
                withContext(Dispatchers.Default) {
                    for (item in remote) {
                        if (!item.deleted) continue
                        val lastLive = books.itemLiveVersion(item.id)
                        val authenticated = try {
                            if (item.format < 2 || item.ciphertext.isEmpty()) {
                                // Legacy tombstone: no verifiable ciphertext.
                                true
                            } else {
                                val decrypted = VaultCrypto.decryptItemWithFormat(
                                    key,
                                    item.id,
                                    item.type,
                                    item.version,
                                    item.ciphertext,
                                    item.nonce,
                                    allowLegacyV1 = false,
                                )
                                decrypted.format == 2 &&
                                    org.json.JSONObject(decrypted.plaintext).optBoolean("deleted", false)
                            }
                        } catch (_: Exception) {
                            false
                        }
                        if (!authenticated || VaultSyncPolicy.tombstoneIsInjection(lastLive, item.version)) {
                            tombstoneIssue = true
                        } else {
                            // D-49: explicit authenticated deletion evidence, written
                            // atomically with the high-water version under one gate.
                            books.noteItemTombstone(item.id, item.version)
                            authenticatedTombstones[item.id] = item.version
                        }
                    }
                }
                if (isStale()) return@launch
                if (truncationIssue || tombstoneIssue) {
                    // Keep the last known-good cache and surface the discrepancy.
                    // Authenticated tombstone versions are still recorded (as the
                    // legacy path always did) so a later rollback is detectable.
                    if (mode is StorageMode.Room && books is RoomBookkeeping) {
                        store.repository.saveBookkeeping(mode.scope, books)
                    }
                    statusView?.setTextColor(Palette.RED)
                    statusView?.text = "Integrity warning: the server returned an incomplete or rolled-back item set; showing the last known-good cache."
                    return@launch
                }
                val badItemIds = mutableSetOf<String>()
                val formats = mutableMapOf<String, Int>()
                val decrypted = withContext(Dispatchers.Default) {
                    remote.filterNot { it.deleted }.mapNotNull { item ->
                        try {
                            val highWater = books.itemVersionHighWater(item.id)
                            if (item.version < highWater) {
                                throw IllegalStateException("Rollback detected for ${item.id}")
                            }
                            val decryptedItem = VaultCrypto.decryptItemWithFormat(
                                key,
                                item.id,
                                item.type,
                                item.version,
                                item.ciphertext,
                                item.nonce,
                                allowLegacyV1 = !books.itemFormatIsV2(item.id),
                            )
                            // D-49: live/high-water/format are one atomic update.
                            books.noteItemAcceptedVersion(item.id, item.version, decryptedItem.format == 2)
                            formats[item.id] = decryptedItem.format
                            VaultItem.fromJson(item.id, item.version, decryptedItem.plaintext)
                        } catch (_: Exception) {
                            badItemIds.add(item.id)
                            null
                        }
                    }
                }
                if (isStale()) return@launch
                var migrated = 0
                var migrationFailed = 0
                // Never auto-migrate on a device with no floor: a fresh or
                // re-paired client cannot tell a rolled-back server from a
                // legitimate one, and migration would make the rollback permanent.
                val canMigrate = VaultSyncPolicy.canAutoMigrate(knownIds)
                val migratedItems = withContext(Dispatchers.IO) {
                    val result = ArrayList<VaultItem>(decrypted.size)
                    for (item in decrypted) {
                        if (!VaultSession.isCurrent(generation) ||
                            cacheGate.currentRevision() != cacheRevision
                        ) break
                        if (books.itemFormatIsV2(item.id) || formats[item.id] == 2 || !canMigrate) {
                            result.add(item)
                            continue
                        }
                        try {
                            val targetVersion = item.version + 1
                            val encrypted = VaultCrypto.encryptItem(
                                key,
                                item.id,
                                item.type,
                                targetVersion,
                                item.toJson(),
                            )
                            val newVersion = VaultApi.putItem(
                                token,
                                item.id,
                                item.type,
                                encrypted.ciphertext,
                                encrypted.nonce,
                                item.version,
                                operation.epoch,
                            )
                            if (!VaultSession.isCurrent(generation) ||
                                cacheGate.currentRevision() != cacheRevision
                            ) break
                            books.noteItemAcceptedVersion(item.id, newVersion, formatV2 = true)
                            migrated++
                            result.add(item.copy(version = newVersion))
                        } catch (_: Exception) {
                            // Leave the item at v1; do not claim an upgrade that
                            // did not commit, and do not fail the whole sync.
                            migrationFailed++
                            result.add(item)
                        }
                    }
                    result
                }
                if (isStale()) return@launch
                var visibleItems: List<VaultItem> = emptyList()
                var storeFailure: Exception? = null
                var roomCommit: VaultRepository.SyncCommitResult? = null
                var pendingDeletions = 0
                var storageNote: String? = null
                when (mode) {
                    is StorageMode.Legacy -> {
                        // Items that failed verification fall back to their last
                        // known-good cached copy; one bad row no longer blocks the rest.
                        visibleItems = if (badItemIds.isEmpty()) {
                            migratedItems
                        } else {
                            val byId = migratedItems.associateBy { it.id }.toMutableMap()
                            val cachedItems = withContext(Dispatchers.IO) {
                                cacheGate.withRead { VaultCache(context).load(key) }
                            }
                            for (item in cachedItems) {
                                if (item.id in badItemIds) byId[item.id] = item
                            }
                            byId.values.toList()
                        }
                        if (isStale()) return@launch
                        storeFailure = withContext(Dispatchers.IO) {
                            try {
                                cacheGate.saveIfCurrent(
                                    expectedRevision = cacheRevision,
                                    stillValid = { VaultSession.isCurrent(generation) },
                                ) {
                                    VaultCache(context).save(visibleItems, key)
                                }
                                null
                            } catch (exc: Exception) {
                                exc
                            }
                        }
                        // A delete/refresh invalidated this sync while the cache save
                        // was queued or running; its newer cache write must win.
                        if (isStale()) return@launch
                        withContext(Dispatchers.IO) { books.noteKnownItemIds(remoteLiveIds) }
                        // D-22: only after the latest legacy cache is saved can the
                        // final cutover capture it (no-op unless ROOM_CUTOVER_ENABLED).
                        // D-53: tell the user why storage work is briefly paused; all
                        // guarded legacy writes run off the UI thread.
                        statusView?.text = "Upgrading local storage…"
                        storageNote = try {
                            when (val cutover = store.maybeCutover(key)) {
                                null -> null
                                is VaultRepository.CutoverResult.Completed -> "local store upgraded"
                                VaultRepository.CutoverResult.AlreadyAuthoritative -> null
                                else -> "local store upgrade pending (${cutover::class.simpleName})"
                            }
                        } catch (exc: CancellationException) {
                            throw exc
                        } catch (_: Exception) {
                            "local store upgrade pending"
                        }
                    }
                    is StorageMode.Room -> {
                        // Items that failed verification simply keep their Room copy.
                        books.noteKnownItemIds(remoteLiveIds)
                        try {
                            pendingDeletions = store.repository.reconcilePendingDeletions(
                                scope = mode.scope,
                                vaultKey = key,
                                liveServerItems = migratedItems.associateBy { it.id },
                                authenticatedTombstones = authenticatedTombstones,
                                listingSequence = listingSequence,
                            )
                            roomCommit = store.repository.commitServerSync(
                                scope = mode.scope,
                                vaultKey = key,
                                verifiedItems = migratedItems,
                                authenticatedTombstones = authenticatedTombstones,
                                serverItemIds = remoteIds,
                                books = books as RoomBookkeeping,
                                confirmedEpoch = operation.epoch,
                            )
                        } catch (exc: CancellationException) {
                            throw exc
                        } catch (exc: Exception) {
                            storeFailure = exc
                        }
                        if (isStale()) return@launch
                        visibleItems = store.repository.eligibleVaultItems(mode.scope, key)
                        if (storeFailure == null) {
                            // Room has now completed a sync on its own; the legacy
                            // copy is no longer needed as a fallback.
                            try {
                                store.retireLegacyAfterRoomSync(mode.scope)
                            } catch (exc: CancellationException) {
                                throw exc
                            } catch (_: Exception) {
                                // Retirement is retried on the next sync.
                            }
                        }
                    }
                }
                if (isStale()) return@launch
                val cacheFailure: Exception? = storeFailure
                allItems = visibleItems
                filterItems()
                val summary = buildString {
                    append("Synced · ${visibleItems.size} items")
                    if (migrated > 0) append(" · migrated $migrated legacy")
                    if (migrationFailed > 0) append(" · $migrationFailed kept at v1")
                    if (badItemIds.isNotEmpty()) append(" · ${badItemIds.size} not verified")
                    if (migrationNote != null) append(" · $migrationNote")
                    if (storageNote != null) append(" · $storageNote")
                    roomCommit?.let { commit ->
                        if (commit.conflicts.isNotEmpty()) append(" · ${commit.conflicts.size} in conflict")
                        if (commit.awaitingReconciliation > 0) append(" · ${commit.awaitingReconciliation} awaiting server check")
                    }
                    if (pendingDeletions > 0) append(" · $pendingDeletions deletion(s) awaiting confirmation")
                    if (cacheProblem != null) append(" · local cache rebuilt")
                    if (cacheFailure != null) {
                        append(" · local cache not saved")
                        cacheFailure.message?.takeIf { it.isNotBlank() }?.let { append(": $it") }
                    }
                }
                statusView?.setTextColor(if (cacheFailure != null) Palette.RED else Palette.MUTED)
                statusView?.text = summary
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                if (!isAdded || cacheGate.currentRevision() != cacheRevision) return@launch
                if (exc is VaultApiException && exc.status == 409) {
                    VaultSession.lock()
                    return@launch
                }
                if (allItems.isNotEmpty()) {
                    statusView?.setTextColor(Palette.MUTED)
                    statusView?.text = if (migrationNote != null) {
                        "$migrationNote · offline · showing cached items"
                    } else {
                        "Offline · showing cached items"
                    }
                } else {
                    statusView?.setTextColor(Palette.RED)
                    statusView?.text = if (cacheProblem != null) {
                        "$cacheProblem The server could not be reached: ${exc.message ?: "network error"}"
                    } else if (migrationNote != null) {
                        "$migrationNote: ${exc.message ?: "network error"}"
                    } else {
                        exc.message ?: "Could not sync the vault."
                    }
                }
            }
        }
    }

    private fun filterItems() {
        val query = searchField?.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = if (query.isEmpty()) {
            allItems
        } else {
            allItems.filter { item ->
                item.title.lowercase().contains(query) ||
                    item.username.lowercase().contains(query) ||
                    item.url.lowercase().contains(query) ||
                    item.folder.lowercase().contains(query)
            }
        }
        adapter?.submit(filtered)
        emptyView?.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showItemMenu(anchor: View, item: VaultItem) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, "Edit")
        popup.menu.add(0, 2, 1, "Delete")
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> {
                    startActivity(EditItemActivity.intent(requireContext(), item))
                    true
                }
                2 -> {
                    confirmDelete(item)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun confirmDelete(item: VaultItem) {
        AlertDialog.Builder(requireContext())
            .setTitle("Delete login")
            .setMessage("Delete “${item.title}”? It will be removed from synced devices.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> deleteItem(item) }
            .show()
    }

    private fun deleteItem(item: VaultItem) {
        val token = prefs.deviceToken ?: return
        val operation = VaultSession.currentContext() ?: return
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // Stop any in-flight sync and invalidate its cache writes before
                // the server delete, so a stale write cannot resurrect the item.
                syncJob?.cancel()
                syncJob = null
                cacheGate.invalidate()
                // D-22: with Room authoritative, deletes go through the durable journal.
                val store = VaultStore(appContext)
                val mode = store.resolveModeOrNull(operation.vaultKey)
                    ?: run {
                        showStorageRecovery()
                        return@launch
                    }
                if (mode is StorageMode.Room) {
                    deleteItemViaRoom(store, mode, token, operation, item)
                    return@launch
                }
                val newVersion = withContext(Dispatchers.IO) {
                    check(VaultSession.isCurrent(operation.generation)) { "Vault locked." }
                    val operationId = java.util.UUID.randomUUID().toString()
                    val payloadHash = VaultCrypto.sha256(
                        "legacy-delete:${item.id}:${item.type}:${item.version}".toByteArray(Charsets.UTF_8),
                    )
                    VaultApi.deleteItem(
                        token,
                        item.id,
                        item.type,
                        item.version,
                        operationId,
                        payloadHash,
                        operation.vaultKey,
                        operation.epoch,
                    )
                }
                if (!isAdded || !VaultSession.isCurrent(operation.generation)) return@launch
                withContext(Dispatchers.IO) { prefs.noteItemTombstone(item.id, newVersion) }
                val remaining = VaultCachePolicy.withoutItem(allItems, item.id)
                allItems = remaining
                filterItems()
                // Persist the confirmed delete immediately under the cache lock.
                // saveNow invalidates older writers and waits for any in-flight
                // cache write to finish before writing the new list.
                val cacheOutcome = withContext(Dispatchers.IO) {
                    try {
                        val saved = cacheGate.saveNow(
                            stillValid = { VaultSession.isCurrent(operation.generation) },
                        ) {
                            VaultCache(appContext).save(remaining, operation.vaultKey)
                        }
                        if (saved) null else "Vault locked."
                    } catch (exc: Exception) {
                        exc.message ?: "Could not write the cache."
                    }
                }
                if (!isAdded || !VaultSession.isCurrent(operation.generation)) return@launch
                if (cacheOutcome != null) {
                    statusView?.setTextColor(Palette.RED)
                    statusView?.text = "Deleted on the server, but the local cache could not be updated: $cacheOutcome"
                }
                refreshItems()
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                if (!isAdded) return@launch
                android.widget.Toast.makeText(
                    requireContext(),
                    exc.message ?: "Delete failed",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * D-22 delete on the Room path. INTENT and SUBMITTED are durable before the
     * request leaves the device, so a crash or lost response can never leave
     * the app unsure what happened: the next sync settles it from the server.
     */
    private suspend fun deleteItemViaRoom(
        store: VaultStore,
        mode: StorageMode.Room,
        token: String,
        operation: VaultSession.OperationContext,
        item: VaultItem,
    ) {
        check(VaultSession.isCurrent(operation.generation)) { "Vault locked." }
        val result = store.repository.deleteItemDurably(mode.scope, item) { operationId, payloadHash ->
            withContext(Dispatchers.IO) {
                check(VaultSession.isCurrent(operation.generation)) { "Vault locked." }
                VaultApi.deleteItem(
                    token,
                    item.id,
                    item.type,
                    item.version,
                    operationId,
                    payloadHash,
                    operation.vaultKey,
                    operation.epoch,
                )
            }
        }
        if (!isAdded || !VaultSession.isCurrent(operation.generation)) return
        // Show exactly what Room now considers visible (pending deletes stay hidden).
        allItems = store.repository.eligibleVaultItems(mode.scope, operation.vaultKey)
        filterItems()
        when (result) {
            is VaultRepository.DurableDeleteResult.Deleted -> refreshItems()
            is VaultRepository.DurableDeleteResult.ServerAcceptedPersistencePending -> {
                // D-46: server accepted; local finalization is pending and will
                // retry on the next sync. Do not claim the delete is complete.
                statusView?.setTextColor(Palette.RED)
                statusView?.text = "${result.message} It will retry on the next sync."
            }
            is VaultRepository.DurableDeleteResult.LocalPersistencePending -> {
                statusView?.setTextColor(Palette.RED)
                statusView?.text = result.message
            }
            is VaultRepository.DurableDeleteResult.Rejected -> android.widget.Toast.makeText(
                requireContext(),
                "Not deleted: ${result.message}",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            is VaultRepository.DurableDeleteResult.Pending -> {
                statusView?.setTextColor(Palette.RED)
                statusView?.text = "Delete sent but not confirmed (${result.message}). " +
                    "The login stays hidden until the next sync confirms the outcome."
            }
            is VaultRepository.DurableDeleteResult.NotStarted -> android.widget.Toast.makeText(
                requireContext(),
                result.message,
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    // -------------------------------------------------------------- biometrics

    /** Offers fingerprint unlock; [then] runs once the offer is closed (or right away if none is shown). */
    private fun maybeOfferBiometrics(vaultKey: ByteArray, then: () -> Unit = {}) {
        val context = requireContext()
        if (prefs.biometricEnabled || !BiometricVault.available(context)) {
            then()
            return
        }
        var enabling = false
        AlertDialog.Builder(context)
            .setTitle("Enable biometric unlock?")
            .setMessage("Use your fingerprint to open the vault next time. Your master passphrase still works.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Enable") { _, _ ->
                enabling = true
                enableBiometrics(vaultKey)
            }
            // Don't stack a second dialog behind the fingerprint sheet; the
            // recovery nudge is offered on the next unlock instead.
            .setOnDismissListener { if (!enabling) then() }
            .show()
    }

    private fun enableBiometrics(key: ByteArray) {
        val context = requireContext()
        if (!BiometricVault.available(context)) {
            android.widget.Toast.makeText(context, "No strong biometric is enrolled on this device.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val generation = VaultSession.generation
        val cipher = try {
            BiometricVault.encryptCipher()
        } catch (_: Exception) {
            android.widget.Toast.makeText(context, "Biometric setup failed.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val prompt = BiometricPrompt(
            requireActivity(),
            ContextCompat.getMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    try {
                        if (!VaultSession.isCurrent(generation)) return
                        val encrypted = result.cryptoObject?.cipher?.doFinal(key) ?: return
                        prefs.biometricCiphertext = VaultCrypto.b64(encrypted)
                        prefs.biometricNonce = VaultCrypto.b64(cipher.iv)
                        prefs.biometricEnabled = true
                        android.widget.Toast.makeText(context, "Biometric unlock enabled.", android.widget.Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                        android.widget.Toast.makeText(context, "Biometric setup failed.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    android.widget.Toast.makeText(context, errString, android.widget.Toast.LENGTH_SHORT).show()
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock WebAuth vault")
                .setNegativeButtonText("Cancel")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build(),
            BiometricPrompt.CryptoObject(cipher),
        )
    }

    private fun unlockWithBiometrics(status: TextView) {
        val context = requireContext()
        val encrypted = prefs.biometricCiphertext
        val nonce = prefs.biometricNonce
        if (encrypted == null || nonce == null) {
            prefs.biometricEnabled = false
            status.setTextColor(Palette.RED)
            status.text = "Biometric unlock is not set up. Use your passphrase."
            return
        }
        val generation = VaultSession.generation
        val cipher = try {
            BiometricVault.decryptCipher(VaultCrypto.unb64(nonce))
        } catch (_: Exception) {
            status.setTextColor(Palette.RED)
            status.text = "Biometric unlock failed. Use your passphrase."
            return
        }
        val prompt = BiometricPrompt(
            requireActivity(),
            ContextCompat.getMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    try {
                        val key = result.cryptoObject?.cipher?.doFinal(VaultCrypto.unb64(encrypted)) ?: return
                        if (VaultSession.generation == generation && VaultSession.vaultKey != null) {
                            // Already unlocked in this process: use the live session.
                            key.fill(0)
                            showVault()
                            return
                        }
                        if (VaultSession.generation != generation) {
                            key.fill(0)
                            status.setTextColor(Palette.RED)
                            status.text = "The vault changed while unlocking. Try again."
                            return
                        }
                        VaultSession.vaultKey = key
                        VaultSession.masterKey = null
                        VaultSession.vaultEpoch = prefs.vaultEpoch
                        VaultSession.email = prefs.email
                        showVault()
                    } catch (_: Exception) {
                        status.setTextColor(Palette.RED)
                        status.text = "Biometric unlock failed. Use your passphrase."
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    status.setTextColor(Palette.RED)
                    status.text = errString
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock WebAuth vault")
                .setNegativeButtonText("Cancel")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build(),
            BiometricPrompt.CryptoObject(cipher),
        )
    }

    // ----------------------------------------------------------------- helpers

    private fun showLoading(message: String) {
        val context = requireContext()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(24), context.dp(24), context.dp(24), context.dp(24))
        }
        column.addView(ProgressBar(context))
        column.addView(context.text(message, 14f, Palette.SLATE, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        stateHost.removeAllViews()
        stateHost.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    private fun showError(message: String, retry: Boolean) {
        val context = requireContext()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(28), context.dp(28), context.dp(28), context.dp(28))
        }
        column.addView(context.icon(R.drawable.ic_info, 44, Palette.GOLD))
        column.addView(context.text(message, 14f, Palette.SLATE, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        if (retry) {
            column.addView(context.primaryButton("Retry", R.drawable.ic_refresh) { loadAccount() })
        }
        stateHost.removeAllViews()
        stateHost.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }
    /**
     * D-50/D-51 recovery screen: shown when the local database or its storage
     * authority record cannot be read. No writes are attempted from here, and
     * the legacy store is deliberately not offered as a fallback.
     */
    private fun showStorageRecovery() {
        if (!isAdded) return
        state = State.RECOVERY
        val context = requireContext()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(28), context.dp(28), context.dp(28), context.dp(28))
        }
        column.addView(context.icon(R.drawable.ic_info, 44, Palette.GOLD))
        column.addView(context.text("Local storage unavailable", 20f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        column.addView(context.text(
            "WebAuth could not read its local vault database, so it has stopped rather than " +
                "write to an old local store. Your server vault has not been changed. Retry after " +
                "unlocking, or lock and unlock again.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) }
        })
        column.addView(context.primaryButton("Retry", R.drawable.ic_refresh) { loadAccount() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(22) }
        })
        column.addView(context.textLink("Lock vault", Palette.SLATE) {
            lockVault()
            showUnlock()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        })
        stateHost.removeAllViews()
        stateHost.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    override fun onDestroyView() {
        cacheGate.invalidate()
        syncJob?.cancel()
        syncJob = null
        super.onDestroyView()
    }

}
