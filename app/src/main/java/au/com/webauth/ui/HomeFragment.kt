package au.com.webauth.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import au.com.webauth.BuildConfig
import au.com.webauth.DocumentsActivity
import au.com.webauth.MainActivity
import au.com.webauth.R
import au.com.webauth.ServiceStatusActivity

class HomeFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        val (scroll, column) = context.scrollScreen()

        column.addView(context.brandHeaderCentered(logoSizeDp = 66))
        column.addView(context.text(context.greeting(), 27f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(12); bottomMargin = context.dp(14) }
        })

        column.addView(context.card(R.drawable.ic_key, "Password Vault", "Your encrypted logins") {
            (activity as? MainActivity)?.selectTab(R.id.nav_vault)
        })
        column.addView(context.card(R.drawable.ic_devices, "Devices", "Manage paired devices") {
            (activity as? MainActivity)?.selectTab(R.id.nav_devices)
        })
        column.addView(context.card(R.drawable.ic_mail, "Sign-In & Mail", "Passkeys, mailbox and services") {
            (activity as? MainActivity)?.selectTab(R.id.nav_services)
        })
        column.addView(context.card(R.drawable.ic_document, "Document Authentication", "Sign and verify documents") {
            startActivity(Intent(context, DocumentsActivity::class.java))
        })
        column.addView(context.card(R.drawable.ic_share, "Document Sharing", "Share by QR and scan a share") {
            startActivity(
                Intent(context, DocumentsActivity::class.java)
                    .putExtra(DocumentsActivity.EXTRA_TAB, DocumentsActivity.TAB_SHARING)
            )
        })
        column.addView(context.card(R.drawable.ic_pulse, "Service Status", "Check system availability") {
            startActivity(Intent(context, ServiceStatusActivity::class.java))
        })

        column.addView(context.text(
            "White Rabbit WebAuth ${BuildConfig.VERSION_NAME}",
            12f,
            Palette.MUTED,
            gravity = Gravity.CENTER,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(26) }
        })

        return scroll
    }
}
