package au.com.webauth.ui

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import au.com.webauth.R

/**
 * View construction for the pairing, create-vault and unlock states. Extracted
 * from VaultFragment so the fragment owns state and orchestration only.
 */
object VaultAuthScreens {
    fun showPair(context: Context, host: ViewGroup, onPair: () -> Unit) {
        host.removeAllViews()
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
        column.addView(context.primaryButton("Pair New Device", R.drawable.ic_qr_code, onPair).apply {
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
        host.addView(scroll)
    }

    fun showCreate(
        context: Context,
        host: ViewGroup,
        email: String,
        onCreateVault: (String, TextView) -> Unit,
    ) {
        host.removeAllViews()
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
                else -> onCreateVault(first, status)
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
        host.addView(scroll)
    }

    fun showUnlock(
        context: Context,
        host: ViewGroup,
        email: String,
        statusMessage: String?,
        biometricReady: Boolean,
        onUnlock: (String, EditText) -> Unit,
        onBiometric: (TextView) -> Unit,
        onRecoveryKit: () -> Unit,
        onRecoverWithCode: () -> Unit,
    ) {
        host.removeAllViews()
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
        column.addView(context.text(email, 13f, Palette.GOLD, gravity = Gravity.CENTER).apply {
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
                onUnlock(passField.text?.toString().orEmpty(), passField)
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
            onUnlock(passField.text?.toString().orEmpty(), passField)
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
        if (!biometricReady) fingerprint.alpha = 0.55f
        fingerprint.setOnClickListener {
            if (biometricReady) {
                onBiometric(status)
            } else {
                status.setTextColor(Palette.SLATE)
                status.text = "Unlock with your passphrase first to enable biometric unlock."
            }
        }
        column.addView(fingerprint)

        column.addView(context.divider())
        column.addView(context.textLink("Recovery Kit", Palette.PARCHMENT, onRecoveryKit).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        })
        column.addView(context.textLink("Recover with recovery code", Palette.GOLD, onRecoverWithCode).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(2) }
        })
        host.addView(scroll)
    }
}
