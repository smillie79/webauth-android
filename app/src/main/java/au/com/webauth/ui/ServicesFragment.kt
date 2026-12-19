package au.com.webauth.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import au.com.webauth.MailLinkActivity
import au.com.webauth.MainActivity
import au.com.webauth.ProfileRefresher
import au.com.webauth.R
import au.com.webauth.ServiceIdentityStore
import au.com.webauth.ServiceStatusActivity

class ServicesFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        val (scroll, column) = context.scrollScreen()

        column.addView(context.screenHeader("Sign-In & Mail") {
            (activity as? MainActivity)?.selectTab(R.id.nav_home)
        })

        column.addView(context.card(R.drawable.ic_key, "Passkeys", "Open Android passkey settings") {
            openPasskeySettings()
        })
        column.addView(context.card(R.drawable.ic_mail, "Link SOGo Mail", "Connect your mailbox (uses your mailbox password only to link)") {
            startActivity(Intent(context, MailLinkActivity::class.java))
        })
        column.addView(context.card(R.drawable.ic_pulse, "Service Status", "Check vault, portal and document services") {
            startActivity(Intent(context, ServiceStatusActivity::class.java))
        })

        addConnectedApps(context, column)

        column.addView(context.text(
            "Passkeys are provided by Android and the firm's credential provider. WebAuth opens the system settings so you can enrol or manage them.",
            12f,
            Palette.MUTED,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(20) }
        })

        return scroll
    }

    /**
     * Only installed/configured companions appear. Comsend remains the messaging
     * and Signal-link authority; WebAuth shows the same state and can start the
     * link, but never holds Signal keys.
     */
    private fun addConnectedApps(context: android.content.Context, column: LinearLayout) {
        val comsendInstalled = isInstalled(context, COMSEND_PACKAGE)
        val identity = ServiceIdentityStore(context).load()
        val signalSummary = ServiceIdentityStore(context).signalSummary()

        column.addView(context.text("CONNECTED APPS", 11f, Palette.GOLD, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = context.dp(22)
                bottomMargin = context.dp(10)
            }
        })

        if (comsendInstalled) {
            val identityLine = buildList {
                if (identity.name.isNotBlank()) add(identity.name)
                if (identity.firm.isNotBlank()) add(identity.firm)
                if (identity.verified) add("verified")
                if (isEmpty()) add("Not synced yet — tap to refresh")
            }.joinToString(" · ")
            column.addView(context.card(
                R.drawable.ic_shield,
                "Comsend identity",
                identityLine,
            ) {
                ProfileRefresher.refreshIfStale(context, force = true)
                android.widget.Toast.makeText(
                    context,
                    "Refreshing identity from WebAuth…",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                Handler(Looper.getMainLooper()).postDelayed({
                    (activity as? MainActivity)?.selectTab(R.id.nav_services)
                }, 1_200L)
            })

            column.addView(context.card(
                R.drawable.ic_phone_android,
                "Signal via Comsend",
                signalSummary,
            ) {
                openComsendSignalLink(context)
            })

            column.addView(context.card(
                R.drawable.ic_services,
                "Comsend app",
                "Installed · identity and Signal status are shared only when you sync",
            ) {
                openPackage(context, COMSEND_PACKAGE)
            })
        } else {
            column.addView(context.card(
                R.drawable.ic_services,
                "Comsend is not installed",
                "Optional. Install Comsend to share your verified identity and signal link.",
            ) {
                openUrl(context, "https://comsend.com.au/app/")
            })
        }
    }

    private fun openComsendSignalLink(context: android.content.Context) {
        if (!isInstalled(context, COMSEND_PACKAGE)) {
            openUrl(context, "https://comsend.com.au/app/")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("comsend://signal/link?via=webauth"))
            .setPackage(COMSEND_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            android.widget.Toast.makeText(
                context,
                "Comsend will send the Signal linking QR",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        } catch (_: Exception) {
            android.widget.Toast.makeText(
                context,
                "Could not open Comsend — update it and try again",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun openPackage(context: android.content.Context, packageName: String): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(launch)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun openUrl(context: android.content.Context, url: String) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            android.widget.Toast.makeText(context, "Could not open link", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun isInstalled(context: android.content.Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Exception) {
        false
    }

    private fun openPasskeySettings() {
        val context = requireContext()
        val candidates = listOf(
            Intent(Settings.ACTION_CREDENTIAL_PROVIDER),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // try the next one
            }
        }
        android.widget.Toast.makeText(context, "Could not open passkey settings", android.widget.Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val COMSEND_PACKAGE = "au.com.comsend.mobile"
    }
}
