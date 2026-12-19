package au.com.webauth

import au.com.webauth.ui.dp
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.dialogRoot
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.shortDate
import au.com.webauth.ui.statusCard
import au.com.webauth.ui.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

class ServiceStatusActivity : AppCompatActivity() {

    private lateinit var list: LinearLayout
    private lateinit var lastChecked: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = this
        window?.setTitle("")
        supportActionBar?.hide()
        window?.setGravity(Gravity.BOTTOM)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        window?.setDimAmount(0.65f)
        val root = context.dialogRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Service Status"))
        list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(8) })
        column.addView(context.primaryButton("Check Again", R.drawable.ic_refresh) { check() })
        lastChecked = context.text("", 12f, Palette.MUTED, gravity = Gravity.CENTER).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        }
        column.addView(lastChecked)

        setContentView(root)
        check()
    }

    private fun check() {
        val context = this
        list.removeAllViews()
        val checking = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, context.dp(28), 0, context.dp(28))
        }
        checking.addView(ProgressBar(context))
        checking.addView(context.text("Checking services…", 13f, Palette.SLATE, gravity = Gravity.CENTER))
        list.addView(checking)
        lastChecked.text = ""

        lifecycleScope.launch {
            val vault = withContext(Dispatchers.IO) { isReachable(AppLinks.VAULT_API_HEALTH) }
            val portal = withContext(Dispatchers.IO) { isReachable(AppLinks.WEBAUTH_HEALTH) }
            val docs = withContext(Dispatchers.IO) { isReachable(AppLinks.DOCS_HEALTH) }
            if (isFinishing) return@launch
            list.removeAllViews()
            list.addView(context.statusCard("Password Vault", vault))
            list.addView(context.statusCard("WebAuth Portal", portal))
            list.addView(context.statusCard("Document Service", docs))
            lastChecked.text = "Last checked: ${shortDate(Instant.now().toString())}"
        }
    }

    private fun isReachable(url: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.responseCode in 200..399
        } catch (_: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }
}
