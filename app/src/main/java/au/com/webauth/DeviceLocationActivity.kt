package au.com.webauth

import au.com.webauth.ui.secureScreen
import au.com.webauth.ui.dpF
import au.com.webauth.ui.dp
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.location.Geocoder
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ui.Palette
import au.com.webauth.ui.contentColumn
import au.com.webauth.ui.icon
import au.com.webauth.ui.primaryButton
import au.com.webauth.ui.screenHeader
import au.com.webauth.ui.screenRoot
import au.com.webauth.ui.shortDate
import au.com.webauth.ui.text
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class DeviceLocationActivity : AppCompatActivity() {

    private var deviceId: Int = -1
    private lateinit var deviceName: String
    private lateinit var detail: LinearLayout
    private lateinit var requestButton: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        secureScreen()
        deviceId = intent.getIntExtra(EXTRA_ID, -1)
        deviceName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val context = this
        val root = context.screenRoot()
        val scroll = android.widget.ScrollView(context).apply { isFillViewport = true; clipToPadding = false }
        val column = context.contentColumn()
        scroll.addView(column)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        column.addView(context.screenHeader("Device Location") { finish() })

        val map = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(250),
            ).apply { topMargin = context.dp(8) }
        }
        map.addView(ImageView(context).apply {
            setImageResource(R.drawable.bg_map)
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.95f
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        map.addView(context.icon(R.drawable.ic_location_pin, 52, Palette.GOLD).apply {
            layoutParams = FrameLayout.LayoutParams(context.dp(52), context.dp(52), Gravity.CENTER)
        })
        map.addView(View(context).apply {
            background = ColorStateList.valueOf(android.graphics.Color.parseColor("#5AB7E8")).let {
                android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.parseColor("#5AB7E8"))
                }
            }
            layoutParams = FrameLayout.LayoutParams(context.dp(12), context.dp(12)).apply {
                gravity = Gravity.CENTER
                leftMargin = context.dp(58)
                bottomMargin = context.dp(58)
            }
        })
        column.addView(map)

        detail = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(detail, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(16) })

        requestButton = context.primaryButton("Request Location Check", R.drawable.ic_refresh) {
            requestLocation()
        }
        column.addView(requestButton)

        setContentView(root)
        loadDevice()
    }

    private fun loadDevice() {
        val context = this
        val token = VaultPrefs(context).deviceToken
        if (token == null || deviceId < 0) {
            renderDevice(null)
            return
        }
        lifecycleScope.launch {
            try {
                val devices = withContext(Dispatchers.IO) { VaultApi.listDevices(token) }
                val device = devices.firstOrNull { it.id == deviceId }
                renderDevice(device)
            } catch (exc: Exception) {
                renderDevice(null, exc.message)
            }
        }
    }

    private fun renderDevice(device: DeviceInfo?, error: String? = null) {
        val context = this
        detail.removeAllViews()
        val card = MaterialCardView(context).apply {
            setCardBackgroundColor(ColorStateList.valueOf(Palette.CARD))
            setStrokeColor(Palette.STROKE)
            setStrokeWidth(context.dp(1))
            setRadius(context.dpF(16f))
            setCardElevation(0f)
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        }
        row.addView(context.icon(R.drawable.ic_devices, 34, Palette.PARCHMENT))
        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(14)
            }
        }
        copy.addView(context.text(device?.name?.takeIf { it.isNotBlank() } ?: deviceName.ifBlank { "Device" }, 17f, Palette.PARCHMENT, bold = true))
        copy.addView(context.text("Last known location", 12f, Palette.SLATE).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(4) }
        })
        val locationText = locationLabel(device)
        copy.addView(context.text(locationText, 15f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(3) }
        })
        val time = device?.recordedAt?.let { shortDate(it) } ?: "No location reported yet"
        copy.addView(context.text(time, 12f, Palette.MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(3) }
        })
        if (error != null) {
            copy.addView(context.text(error, 12f, Palette.RED).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(4) }
            })
        }
        row.addView(copy)
        card.addView(row)
        detail.addView(card)
    }

    private fun locationLabel(device: DeviceInfo?): String {
        val lat = device?.latitude
        val lon = device?.longitude
        if (lat == null || lon == null) return "No location reported"
        val fallback = String.format(Locale.getDefault(), "%.5f, %.5f", lat, lon)
        return try {
            @Suppress("DEPRECATION")
            val addresses = Geocoder(this, Locale.getDefault()).getFromLocation(lat, lon, 1)
            val address = addresses?.firstOrNull() ?: return fallback
            listOfNotNull(address.locality, address.adminArea, address.countryName)
                .filter { it.isNotBlank() }
                .joinToString(", ")
                .ifBlank { fallback }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun requestLocation() {
        val token = VaultPrefs(this).deviceToken
        if (token == null || deviceId < 0) {
            android.widget.Toast.makeText(this, "Pair this device first.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        requestButton.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { VaultApi.locateDevice(token, deviceId) }
                android.widget.Toast.makeText(
                    this@DeviceLocationActivity,
                    "Location requested. Open WebAuth on that device.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } catch (exc: Exception) {
                android.widget.Toast.makeText(
                    this@DeviceLocationActivity,
                    exc.message ?: "Could not request a location.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                requestButton.isEnabled = true
            }
        }
    }

    companion object {
        private const val EXTRA_ID = "device_id"
        private const val EXTRA_NAME = "device_name"

        fun intent(context: Context, id: Int, name: String): Intent =
            Intent(context, DeviceLocationActivity::class.java).apply {
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_NAME, name)
            }
    }
}
