package au.com.webauth

import au.com.webauth.ui.icon
import au.com.webauth.ui.dp
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import au.com.webauth.ui.Palette
import au.com.webauth.ui.card
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.text

class AboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = this
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("About") { finish() })
        column.addView(context.icon(R.drawable.ic_webauth_logo, 92, Palette.PARCHMENT).apply {
            imageTintList = null
            layoutParams = LinearLayout.LayoutParams(context.dp(92), context.dp(92)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(18)
            }
        })
        column.addView(context.text("WebAuth", 28f, Palette.PARCHMENT, bold = true, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12) }
        })
        column.addView(context.text(
            "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            13f,
            Palette.GOLD,
            gravity = Gravity.CENTER,
        ))
        column.addView(context.text(
            "Secure access to the firm's vault, devices and services. WebAuth is for authorised White Rabbit users.",
            14f,
            Palette.SLATE,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) }
        })

        column.addView(context.card(R.drawable.ic_lock, "Privacy policy", "How WebAuth handles your information") {
            open(AppLinks.PRIVACY)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(24) }
        })
        column.addView(context.card(R.drawable.ic_document, "Terms of Service", "The terms that apply to WebAuth") {
            open(AppLinks.WEBAUTH + "webauth-terms.html")
        })
        column.addView(context.card(R.drawable.ic_mail, "Support", AppLinks.SUPPORT_EMAIL) {
            startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${AppLinks.SUPPORT_EMAIL}")))
        })

        column.addView(context.text(
            "White Rabbit Australia · ABN 39 536 710 768",
            12f,
            Palette.MUTED,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(24) }
        })

        setContentView(root)
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "No browser is available.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
