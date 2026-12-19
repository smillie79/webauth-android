package au.com.webauth.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import au.com.webauth.R
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

object Palette {
    val NAVY = Color.parseColor("#07111C")
    val NAVY_2 = Color.parseColor("#0B1B2B")
    val CARD = Color.parseColor("#0E2138")
    val STROKE = Color.parseColor("#1C3A57")
    val INPUT = Color.parseColor("#0A1726")
    val GOLD = Color.parseColor("#D9A94B")
    val GOLD_LIGHT = Color.parseColor("#F2C96B")
    val PARCHMENT = Color.parseColor("#F2ECDF")
    val SLATE = Color.parseColor("#A9B6C7")
    val MUTED = Color.parseColor("#7F8EA3")
    val GREEN = Color.parseColor("#4FBF7F")
    val RED = Color.parseColor("#E05555")
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
fun Context.dpF(value: Float): Float = value * resources.displayMetrics.density

/** Keep vault, device, pairing, recovery and mailbox screens out of screenshots and recents. */
fun Activity.secureScreen() {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
}

fun Activity.clearSecureScreen() {
    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
}

/** Identifies the most recent in-app copy so an older timer never clears a newer one. */
private var latestCopyId = 0

/**
 * Copy a secret, mark it sensitive, and clear the clipboard after [clearAfterMs].
 *
 * Android 10+ only lets the foreground app read the clipboard, and people copy a
 * password and then switch to the target app. So when the clipboard cannot be read
 * we clear it anyway, because our copy is the latest one made through this app.
 * The timer lives in this process: if Android kills the app first, the clip stays
 * (Android 13+ also hides it from previews).
 */
fun Context.copySensitive(label: String, value: String, clearAfterMs: Long = 30_000) {
    val appContext = applicationContext
    val clipboard = appContext.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, value)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)
    val copyId = ++latestCopyId
    if (clearAfterMs <= 0) return
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
        if (copyId != latestCopyId) return@postDelayed
        val current = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(appContext)?.toString()
        }.getOrNull()
        // null means unreadable (background) or empty; equal means still our value.
        if (current == null || current == value) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }, clearAfterMs)
}

fun Context.screenRoot(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(Palette.NAVY)
    layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )
}


fun Context.dialogRoot(): LinearLayout = screenRoot().apply {
    background = ContextCompat.getDrawable(this@dialogRoot, R.drawable.bg_sheet)
    setPadding(dp(4), dp(4), dp(4), dp(4))
}

fun Context.contentColumn(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(8), dp(20), dp(28))
    layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )
}

fun Context.scrollScreen(): Pair<ScrollView, LinearLayout> {
    val column = contentColumn()
    val scroll = ScrollView(this).apply {
        isFillViewport = true
        clipToPadding = false
        addView(column)
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }
    return scroll to column
}

fun Context.text(
    value: String,
    sizeSp: Float,
    color: Int = Palette.PARCHMENT,
    bold: Boolean = false,
    gravity: Int = Gravity.START,
): TextView = TextView(this).apply {
    text = value
    textSize = sizeSp
    setTextColor(color)
    if (bold) setTypeface(typeface, Typeface.BOLD)
    this.gravity = gravity
    includeFontPadding = false
}

fun Context.icon(
    res: Int,
    sizeDp: Int,
    tint: Int = Palette.GOLD,
    contentDescription: String? = null,
): ImageView =
    ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        // Icons paired with text are decorative. An icon that conveys meaning
        // on its own must pass a description so TalkBack can announce it.
        this.contentDescription = contentDescription
        importantForAccessibility = if (contentDescription == null) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
    }

fun Context.screenHeader(title: String, onBack: (() -> Unit)? = null): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(8), dp(16), dp(8))
        minimumHeight = dp(58)
        if (onBack != null) {
            addView(ImageButton(this@screenHeader).apply {
                setImageResource(R.drawable.ic_arrow_back)
                imageTintList = ColorStateList.valueOf(Palette.PARCHMENT)
                background = null
                contentDescription = "Back"
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setOnClickListener { onBack() }
            })
        }
        addView(text(title, 22f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        })
    }

fun Context.brandHeaderCentered(logoSizeDp: Int = 64, showTagline: Boolean = false): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(18), 0, dp(10))
        addView(ImageView(this@brandHeaderCentered).apply {
            setImageResource(R.drawable.ic_webauth_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(logoSizeDp), dp(logoSizeDp))
        })
        addView(text("WHITE RABBIT", 11f, Palette.GOLD, bold = true, gravity = Gravity.CENTER).apply {
            letterSpacing = 0.18f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        })
        addView(text("WebAuth", 30f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        })
        if (showTagline) {
            addView(text("Secure access to the firm's vault, devices and services", 15f, Palette.SLATE, gravity = Gravity.CENTER).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(18) }
            })
        }
    }

fun Context.card(
    iconRes: Int,
    title: String,
    subtitle: String,
    iconTint: Int = Palette.GOLD,
    onClick: (() -> Unit)? = null,
): MaterialCardView = MaterialCardView(this).apply {
    setCardBackgroundColor(ColorStateList.valueOf(Palette.CARD))
    setStrokeColor(Palette.STROKE)
    setStrokeWidth(dp(1))
    setRadius(dpF(16f))
    setCardElevation(0f)
    isClickable = onClick != null
    isFocusable = onClick != null
    setRippleColor(ColorStateList.valueOf(Color.parseColor("#33D9A94B")))
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = dp(12) }
    val row = LinearLayout(this@card).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(15), dp(12), dp(15))
    }
    row.addView(this@card.icon(iconRes, 30, iconTint).apply {
        layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
    })
    val copy = LinearLayout(this@card).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(14)
        }
    }
    copy.addView(text(title, 17f, Palette.PARCHMENT, bold = true))
    copy.addView(text(subtitle, 13f, Palette.SLATE).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(3) }
    })
    row.addView(copy)
    row.addView(this@card.icon(R.drawable.ic_chevron_right, 20, Palette.SLATE).apply {
        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
    })
    addView(row)
    if (onClick != null) setOnClickListener { onClick() }
}

fun Context.statusCard(title: String, online: Boolean, onClick: (() -> Unit)? = null): MaterialCardView =
    MaterialCardView(this).apply {
        setCardBackgroundColor(ColorStateList.valueOf(Palette.CARD))
        setStrokeColor(Palette.STROKE)
        setStrokeWidth(dp(1))
        setRadius(dpF(16f))
        setCardElevation(0f)
        isClickable = onClick != null
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
        val row = LinearLayout(this@statusCard).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        row.addView(this@statusCard.icon(
            if (online) R.drawable.ic_check_circle else R.drawable.ic_close,
            28,
            if (online) Palette.GREEN else Palette.RED,
        ))
        val copy = LinearLayout(this@statusCard).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14)
            }
        }
        copy.addView(text(title, 16f, Palette.PARCHMENT, bold = true))
        copy.addView(text(if (online) "Online" else "Unavailable", 13f, if (online) Palette.GREEN else Palette.RED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        })
        row.addView(copy)
        addView(row)
        if (onClick != null) setOnClickListener { onClick() }
    }

fun Context.label(value: String): TextView = text(value, 12f, Palette.SLATE, bold = true).apply {
    letterSpacing = 0.02f
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(14); bottomMargin = dp(6) }
}

fun Context.field(
    labelValue: String,
    placeholder: String = "",
    password: Boolean = false,
    numeric: Boolean = false,
    showLabel: Boolean = true,
): Pair<LinearLayout, TextInputEditText> {
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }
    if (showLabel) container.addView(label(labelValue))
    val inputLayout = TextInputLayout(this).apply {
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        boxBackgroundColor = Palette.INPUT
        setBoxStrokeColorStateList(ColorStateList.valueOf(Palette.GOLD))
        setBoxStrokeWidth(dp(1))
        setBoxCornerRadii(dpF(12f), dpF(12f), dpF(12f), dpF(12f))
        setHintEnabled(false)
        if (password) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }
    val edit = TextInputEditText(this).apply {
        hint = placeholder
        setHintTextColor(Palette.MUTED)
        setTextColor(Palette.PARCHMENT)
        textSize = 16f
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = null
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            numeric -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT
        }
        maxLines = 1
        if (password) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }
    inputLayout.addView(edit)
    container.addView(inputLayout)
    return container to edit
}

fun Context.primaryButton(value: String, iconRes: Int? = null, onClick: () -> Unit): MaterialButton =
    MaterialButton(this).apply {
        text = value
        isAllCaps = false
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Palette.NAVY)
        backgroundTintList = ColorStateList.valueOf(Palette.GOLD)
        cornerRadius = dp(14)
        insetTop = 0
        insetBottom = 0
        minHeight = dp(52)
        if (iconRes != null) {
            setIconResource(iconRes)
            iconTint = ColorStateList.valueOf(Palette.NAVY)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(8)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10); bottomMargin = dp(4) }
        setOnClickListener { onClick() }
    }

fun Context.outlineButton(value: String, iconRes: Int? = null, onClick: () -> Unit): MaterialButton =
    MaterialButton(this).apply {
        text = value
        isAllCaps = false
        textSize = 15f
        setTextColor(Palette.GOLD_LIGHT)
        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        strokeColor = ColorStateList.valueOf(Palette.GOLD)
        setStrokeWidth(dp(1))
        cornerRadius = dp(14)
        insetTop = 0
        insetBottom = 0
        minHeight = dp(50)
        if (iconRes != null) {
            setIconResource(iconRes)
            iconTint = ColorStateList.valueOf(Palette.GOLD_LIGHT)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = dp(8)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

fun Context.textButton(value: String, onClick: () -> Unit): MaterialButton =
    MaterialButton(this).apply {
        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        strokeWidth = 0
        text = value
        isAllCaps = false
        textSize = 14f
        setTextColor(Palette.SLATE)
        insetTop = 0
        insetBottom = 0
        minHeight = dp(40)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setOnClickListener { onClick() }
    }


fun Context.textLink(value: String, color: Int = Palette.GOLD_LIGHT, onClick: () -> Unit): TextView =
    text(value, 14f, color, bold = true, gravity = Gravity.CENTER).apply {
        setPadding(dp(12), dp(8), dp(12), dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

fun Context.divider(): View = View(this).apply {
    setBackgroundColor(Palette.STROKE)
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        dp(1),
    ).apply { topMargin = dp(14); bottomMargin = dp(14) }
}

fun Context.greeting(): String {
    val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    return when {
        hour < 12 -> "Good morning"
        hour < 18 -> "Good afternoon"
        else -> "Good evening"
    }
}

fun shortDate(raw: String?): String {
    if (raw.isNullOrBlank()) return "Not recorded"
    return try {
        val instant = Instant.parse(raw)
        DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", Locale.getDefault())
            .withZone(ZoneId.systemDefault())
            .format(instant)
    } catch (_: Exception) {
        raw.replace("T", " ").take(16)
    }
}

fun relativeLastSeen(raw: String?): String {
    if (raw.isNullOrBlank()) return "Last seen unknown"
    return try {
        val instant = Instant.parse(raw)
        val minutes = (System.currentTimeMillis() - instant.toEpochMilli()) / 60000
        when {
            minutes < 1 -> "Last seen just now"
            minutes < 60 -> "Last seen $minutes min ago"
            minutes < 60 * 24 -> "Last seen ${minutes / 60} hr ago"
            minutes < 60 * 48 -> "Last seen yesterday"
            else -> "Last seen ${shortDate(raw)}"
        }
    } catch (_: Exception) {
        "Last seen ${raw.replace("T", " ").take(16)}"
    }
}

fun todayStamp(): String = SimpleDateFormat("d MMM yyyy, h:mm a", Locale.getDefault()).format(Date())
