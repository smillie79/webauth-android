package au.com.webauth

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import au.com.webauth.databinding.ActivityPortsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PortsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPortsBinding
    private lateinit var prefs: VaultPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPortsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = VaultPrefs(this)
        binding.refreshPorts.setOnClickListener { load() }
        load()
    }

    private fun load() {
        val token = prefs.deviceToken ?: return finish()
        binding.refreshPorts.isEnabled = false
        binding.portsChecked.text = getString(R.string.ports_loading)
        lifecycleScope.launch {
            try {
                val ports = withContext(Dispatchers.IO) { VaultApi.getPortStatus(token) }
                render(ports)
                binding.portsChecked.text = getString(
                    R.string.ports_checked,
                    SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()),
                )
            } catch (exc: Exception) {
                binding.portsChecked.text = exc.message ?: getString(R.string.ports_failed)
            } finally {
                binding.refreshPorts.isEnabled = true
            }
        }
    }

    private fun render(ports: List<PortInfo>) {
        binding.portList.removeAllViews()
        ports.forEach { info ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = getDrawable(R.drawable.bg_card)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) }
            }
            val title = TextView(this).apply {
                text = label(info.name) + "  :" + info.port
                setTextColor(getColor(R.color.wr_parchment))
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val detail = TextView(this).apply {
                text = modeLabel(info)
                setTextColor(
                    ContextCompat.getColor(
                        this@PortsActivity,
                        if (info.mode == "public") R.color.status_ok else R.color.wr_slate,
                    )
                )
                textSize = 13f
                setPadding(0, dp(5), 0, 0)
            }
            row.addView(title)
            row.addView(detail)
            binding.portList.addView(row)
        }
    }

    private fun label(name: String): String = when (name) {
        "webmail" -> getString(R.string.port_webmail)
        "imaps" -> getString(R.string.port_imaps)
        "submission" -> getString(R.string.port_submission)
        "smtps" -> getString(R.string.port_smtps)
        else -> name
    }

    private fun modeLabel(info: PortInfo): String = when (info.mode) {
        "public" -> getString(R.string.port_public)
        "authorised-only" -> getString(R.string.port_authorised)
        "closed" -> getString(R.string.port_closed)
        else -> info.mode
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
