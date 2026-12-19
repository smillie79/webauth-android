package au.com.webauth.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import au.com.webauth.AboutActivity
import au.com.webauth.AppLinks
import au.com.webauth.MainActivity
import au.com.webauth.R
import au.com.webauth.RecoveryKitActivity
import au.com.webauth.SecurityActivity

class MoreFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        val (scroll, column) = context.scrollScreen()

        column.addView(context.screenHeader("More") {
            (activity as? MainActivity)?.selectTab(R.id.nav_home)
        })

        column.addView(context.card(R.drawable.ic_shield, "Recovery Kit", "Create or view your one-time recovery kit") {
            startActivity(Intent(context, RecoveryKitActivity::class.java))
        })
        column.addView(context.card(R.drawable.ic_lock, "Security", "Biometric, lock time and options") {
            startActivity(Intent(context, SecurityActivity::class.java))
        })
        column.addView(context.card(R.drawable.ic_info, "About", "App version, terms and privacy") {
            startActivity(Intent(context, AboutActivity::class.java))
        })
        column.addView(context.card(R.drawable.ic_mail, "Support", AppLinks.SUPPORT_EMAIL) {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${AppLinks.SUPPORT_EMAIL}")).apply {
                putExtra(Intent.EXTRA_SUBJECT, "WebAuth support")
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                android.widget.Toast.makeText(context, AppLinks.SUPPORT_EMAIL, android.widget.Toast.LENGTH_LONG).show()
            }
        })

        column.addView(context.text(
            "White Rabbit Australia · WebAuth is for authorised firm users.",
            12f,
            Palette.MUTED,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(22) }
        })

        return scroll
    }
}
