package au.com.webauth

import android.Manifest
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import au.com.webauth.databinding.ActivityDevicesBinding
import au.com.webauth.ui.copySensitive
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DevicesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDevicesBinding
    private lateinit var prefs: VaultPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDevicesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = VaultPrefs(this)

        binding.backButton.setOnClickListener { finish() }
        binding.linkDeviceButton.setOnClickListener { createLinkCode() }
        binding.enterCodeButton.setOnClickListener { enterLinkCode() }
        binding.locationPermissionButton.setOnClickListener { requestLocationPermission() }
        binding.locationPermissionButton.visibility =
            if (DeviceLocationReporter.hasPermission(this)) View.GONE else View.VISIBLE
        refresh()
    }

    override fun onResume() {
        super.onResume()
        binding.locationPermissionButton.visibility =
            if (DeviceLocationReporter.hasPermission(this)) View.GONE else View.VISIBLE
        prefs.deviceToken?.let { DeviceLocationReporter.pollAndReport(this, it) }
    }

    private fun refresh() {
        val token = prefs.deviceToken
        if (token == null) {
            binding.devicesStatus.text = getString(R.string.pair_device_first)
            return
        }
        binding.devicesStatus.text = getString(R.string.devices_loading)
        lifecycleScope.launch {
            try {
                val devices = withContext(Dispatchers.IO) { VaultApi.listDevices(token) }
                render(devices)
                binding.devicesStatus.text = getString(R.string.devices_synced, devices.size)
            } catch (exc: Exception) {
                binding.devicesStatus.text = messageOf(exc)
            }
        }
    }

    private fun render(devices: List<DeviceInfo>) {
        binding.deviceList.removeAllViews()
        devices.forEach { device ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
                background = getDrawable(R.drawable.bg_card)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) }
                setOnClickListener { showDeviceActions(device) }
            }
            val title = TextView(this).apply {
                text = device.name + if (device.isCurrent) "  (this device)" else ""
                setTextColor(getColor(R.color.wr_parchment))
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val detail = TextView(this).apply {
                text = buildString {
                    append(if (device.disabled) getString(R.string.device_disabled) else getString(R.string.device_active))
                    append(" · ")
                    append(getString(R.string.device_last_seen, device.lastSeen))
                    if (device.latitude != null && device.longitude != null) {
                        append("\n")
                        append(getString(R.string.device_location, device.latitude, device.longitude))
                    }
                    append("\n")
                    append(getString(R.string.device_actions_hint))
                }
                setTextColor(getColor(R.color.wr_slate))
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(title)
            row.addView(detail)
            binding.deviceList.addView(row)
        }
    }

    private fun showDeviceActions(device: DeviceInfo) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        labels.add(getString(R.string.rename_device))
        actions.add { renameDevice(device) }
        if (!device.isCurrent) {
            labels.add(getString(R.string.locate_device))
            actions.add { locate(device) }
            labels.add(getString(if (device.disabled) R.string.enable_device else R.string.disable_device))
            actions.add { toggleDevice(device) }
            labels.add(getString(R.string.remove_device))
            actions.add { confirmRemove(device) }
        }
        AlertDialog.Builder(this)
            .setTitle(device.name)
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun enterLinkCode() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.link_code_hint)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.enter_link_title)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.link_approve, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.length != 6) {
                    input.error = getString(R.string.link_code_hint)
                    return@setOnClickListener
                }
                dialog.dismiss()
                lookupAndConfirm(code)
            }
        }
        dialog.show()
    }

    private fun lookupAndConfirm(code: String) {
        val token = prefs.deviceToken ?: return
        lifecycleScope.launch {
            try {
                val lookup = withContext(Dispatchers.IO) { VaultApi.lookupLinkCode(token, code) }
                val name = if (lookup.service == "webauth") {
                    lookup.deviceName
                } else {
                    "${lookup.serviceLabel} — ${lookup.deviceName}"
                }
                val origin = ApprovalText.origin(lookup.requestedFrom, lookup.requestedSecondsAgo)
                AlertDialog.Builder(this@DevicesActivity)
                    .setTitle(R.string.link_confirm_title)
                    .setMessage(
                        getString(R.string.link_confirm_message, name, code) +
                            (if (origin.isNotEmpty()) "\n$origin" else "") +
                            "\n\n" + ApprovalText.ONLY_IF_YOURS,
                    )
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.link_approve) { _, _ ->
                        // Linking a device gives it the vault, so it needs the same check.
                        ApprovalGate.confirm(
                            this@DevicesActivity,
                            title = "Confirm it's you",
                            subtitle = name,
                            onApproved = { approveLinkCode(code) },
                            onDenied = { message ->
                                if (message.isNotEmpty()) binding.devicesStatus.text = message
                            },
                        )
                    }
                    .show()
            } catch (exc: Exception) {
                binding.devicesStatus.text = messageOf(exc)
            }
        }
    }

    private fun approveLinkCode(code: String) {
        val token = prefs.deviceToken ?: return
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) { VaultApi.approveLinkCode(token, code) }
                binding.devicesStatus.text = getString(R.string.link_approved, name)
                refresh()
            } catch (exc: Exception) {
                binding.devicesStatus.text = messageOf(exc)
            }
        }
    }

    private fun createLinkCode() {
        val token = prefs.deviceToken ?: return
        binding.devicesStatus.text = getString(R.string.devices_link_creating)
        lifecycleScope.launch {
            try {
                val (code, expires) = withContext(Dispatchers.IO) { VaultApi.createLinkCode(token) }
                binding.devicesStatus.text = getString(R.string.devices_link_ready)
                showLinkCode(code, expires)
            } catch (exc: Exception) {
                binding.devicesStatus.text = messageOf(exc)
            }
        }
    }

    private fun showLinkCode(code: String, expires: Int) {
        val body = TextView(this).apply {
            text = getString(R.string.devices_link_body, expires / 60)
            setTextColor(getColor(R.color.wr_slate))
            textSize = 14f
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val codeView = TextView(this).apply {
            text = code
            setTextColor(getColor(R.color.wr_parchment))
            textSize = 24f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextIsSelectable(true)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(body)
            addView(codeView)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.devices_link_title)
            .setView(layout)
            .setPositiveButton(R.string.copy_code) { _, _ ->
                copySensitive("WebAuth link code", code, clearAfterMs = 60_000)
                Toast.makeText(this, R.string.recovery_copy_done, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun toggleDevice(device: DeviceInfo) {
        val token = prefs.deviceToken ?: return
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (device.disabled) VaultApi.enableDevice(token, device.id)
                    else VaultApi.disableDevice(token, device.id)
                }
                refresh()
            } catch (exc: Exception) {
                binding.devicesStatus.text = messageOf(exc)
            }
        }
    }

    private fun renameDevice(device: DeviceInfo) {
        val input = android.widget.EditText(this).apply {
            setText(device.name)
            hint = getString(R.string.rename_device_hint)
            setSingleLine(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_device_title)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.rename_device) { _, _ ->
                val token = prefs.deviceToken ?: return@setPositiveButton
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { VaultApi.renameDevice(token, device.id, name) }
                        refresh()
                    } catch (exc: Exception) {
                        binding.devicesStatus.text = messageOf(exc)
                    }
                }
            }
            .show()
    }

    private fun confirmRemove(device: DeviceInfo) {
        AlertDialog.Builder(this)
            .setTitle(R.string.remove_device_title)
            .setMessage(getString(R.string.remove_device_body, device.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove_device) { _, _ ->
                val token = prefs.deviceToken ?: return@setPositiveButton
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { VaultApi.deleteDevice(token, device.id) }
                        refresh()
                    } catch (exc: Exception) {
                        binding.devicesStatus.text = messageOf(exc)
                    }
                }
            }
            .show()
    }

    private fun locate(device: DeviceInfo) {
        val token = prefs.deviceToken ?: return
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { VaultApi.locateDevice(token, device.id) }
                binding.devicesStatus.text = getString(R.string.device_locate_queued, device.name)
                refresh()
            } catch (exc: Exception) {
                binding.devicesStatus.text = messageOf(exc)
            }
        }
    }

    private fun requestLocationPermission() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION),
            REQUEST_LOCATION,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION && DeviceLocationReporter.hasPermission(this)) {
            binding.locationPermissionButton.visibility = View.GONE
            prefs.deviceToken?.let { DeviceLocationReporter.pollAndReport(this, it) }
        }
    }

    private fun messageOf(exc: Exception): String =
        if (exc is VaultApiException) exc.message ?: getString(R.string.vault_error)
        else exc.message ?: getString(R.string.vault_error)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_LOCATION = 2001
    }
}
