package au.com.webauth.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import au.com.webauth.ApproveSignInActivity
import au.com.webauth.DeviceInfo
import au.com.webauth.DeviceLocationActivity
import au.com.webauth.MainActivity
import au.com.webauth.PairDeviceActivity
import au.com.webauth.R
import au.com.webauth.VaultApi
import au.com.webauth.VaultPrefs
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DevicesFragment : Fragment() {

    private lateinit var prefs: VaultPrefs
    private lateinit var thisDeviceContainer: LinearLayout
    private lateinit var listHeading: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var pairButton: View
    private lateinit var approveButton: View
    private lateinit var deactivateButton: View

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val context = requireContext()
        prefs = VaultPrefs(context)
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val column = context.contentColumn()
        scroll.addView(column)

        column.addView(context.screenHeader("Devices") {
            (activity as? MainActivity)?.selectTab(R.id.nav_home)
        })

        thisDeviceContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(thisDeviceContainer)

        listHeading = context.text("Your Devices", 20f, Palette.PARCHMENT, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(18); bottomMargin = context.dp(8) }
        }
        column.addView(listHeading)

        listContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(listContainer)

        pairButton = context.primaryButton("Link Another Device", R.drawable.ic_qr_code) {
            onPairButton()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(14) }
        }
        column.addView(pairButton)

        approveButton = context.outlineButton("Approve Browser Sign-In", R.drawable.ic_check) {
            startActivity(Intent(context, ApproveSignInActivity::class.java))
        }
        column.addView(approveButton)

        deactivateButton = context.outlineButton("Deactivate Other Devices", R.drawable.ic_devices) {
            confirmDeactivateOthers()
        }.apply { visibility = View.GONE }
        column.addView(deactivateButton)

        return scroll
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val context = requireContext()
        val token = prefs.deviceToken
        if (token == null) {
            renderThisDevice(paired = false, active = false)
            listHeading.text = "Your Devices"
            listContainer.removeAllViews()
            listContainer.addView(context.text(
                "This phone is not paired yet. Pair it with the link code from another WebAuth device.",
                14f,
                Palette.SLATE,
            ))
            (pairButton as com.google.android.material.button.MaterialButton).text = "Pair This Device"
            approveButton.visibility = View.GONE
            deactivateButton.visibility = View.GONE
            return
        }

        (pairButton as com.google.android.material.button.MaterialButton).text = "Link Another Device"
        approveButton.visibility = View.VISIBLE
        deactivateButton.visibility = View.GONE
        listContainer.removeAllViews()
        listContainer.addView(context.text("Loading devices…", 14f, Palette.SLATE))

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val devices = withContext(Dispatchers.IO) { VaultApi.listDevices(token) }
                if (!isAdded) return@launch
                val current = devices.firstOrNull { it.isCurrent }
                renderThisDevice(paired = true, active = current?.disabled != true, current = current)
                renderDevices(devices)
            } catch (exc: Exception) {
                if (!isAdded) return@launch
                listContainer.removeAllViews()
                listContainer.addView(requireContext().text(
                    exc.message ?: "Could not load devices.",
                    14f,
                    Palette.RED,
                ))
            }
        }
    }

    private fun renderThisDevice(paired: Boolean, active: Boolean, current: DeviceInfo? = null) {
        val context = requireContext()
        thisDeviceContainer.removeAllViews()
        val card = MaterialCardView(context).apply {
            setCardBackgroundColor(ColorStateList.valueOf(Palette.CARD))
            setStrokeColor(Palette.STROKE)
            setStrokeWidth(context.dp(1))
            setRadius(context.dpF(16f))
            setCardElevation(0f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        }
        val iconBg = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_icon_circle)
            layoutParams = LinearLayout.LayoutParams(context.dp(48), context.dp(48))
        }
        iconBg.addView(context.icon(R.drawable.ic_phone_android, 26, Palette.PARCHMENT))
        row.addView(iconBg)

        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(14)
            }
        }
        copy.addView(context.text("This Device", 16f, Palette.PARCHMENT, bold = true))
        copy.addView(context.text(deviceLabel(), 14f, Palette.SLATE).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(2) }
        })
        val status = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(5) }
        }
        status.addView(context.icon(
            if (paired && active) R.drawable.ic_check_circle else R.drawable.ic_close,
            15,
            if (paired && active) Palette.GREEN else Palette.MUTED,
        ))
        status.addView(context.text(
            if (!paired) "Not paired" else if (active) "Paired · Active" else "Paired · Disabled",
            12f,
            if (paired && active) Palette.GREEN else Palette.MUTED,
        ).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(5) } })
        copy.addView(status)
        row.addView(copy)
        card.addView(row)
        thisDeviceContainer.addView(card)
        if (paired && current != null) {
            thisDeviceContainer.addView(context.textLink("Locate this device", Palette.GOLD) {
                startActivity(DeviceLocationActivity.intent(context, current.id, current.name))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(8) }
            })
        }
    }

    private fun renderDevices(devices: List<DeviceInfo>) {
        val context = requireContext()
        listContainer.removeAllViews()
        val others = devices.filterNot { it.isCurrent }
        deactivateButton.visibility = if (others.any { !it.disabled }) View.VISIBLE else View.GONE
        listHeading.text = "Your Devices (${others.size})"
        if (others.isEmpty()) {
            listContainer.addView(context.text(
                "No other devices are linked to this account.",
                14f,
                Palette.SLATE,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(6); bottomMargin = context.dp(8) }
            })
            return
        }
        others.forEachIndexed { index, device ->
            listContainer.addView(deviceRow(device))
            if (index != others.lastIndex) {
                listContainer.addView(View(context).apply {
                    setBackgroundColor(Palette.STROKE)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1))
                })
            }
        }
    }

    private fun deviceRow(device: DeviceInfo): View {
        val context = requireContext()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(4), context.dp(14), context.dp(2), context.dp(14))
        }
        val iconBg = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_icon_circle)
            layoutParams = LinearLayout.LayoutParams(context.dp(42), context.dp(42))
        }
        val icon = if (device.name.contains("phone", true) || device.name.contains("pixel", true) || device.name.contains("samsung", true)) {
            R.drawable.ic_phone_android
        } else {
            R.drawable.ic_devices
        }
        iconBg.addView(context.icon(icon, 23, Palette.PARCHMENT))
        row.addView(iconBg)

        val copy = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            }
        }
        copy.addView(context.text(device.name, 16f, Palette.PARCHMENT, bold = true))
        copy.addView(context.text(relativeLastSeen(device.lastSeen), 12f, Palette.SLATE).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(2) }
        })
        row.addView(copy)

        val menu = ImageButton(context).apply {
            setImageResource(R.drawable.ic_more_vert)
            imageTintList = ColorStateList.valueOf(Palette.SLATE)
            background = null
            contentDescription = "Device actions"
            setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
            layoutParams = LinearLayout.LayoutParams(context.dp(40), context.dp(40))
        }
        menu.setOnClickListener { showDeviceMenu(menu, device) }
        row.addView(menu)
        return row
    }

    private fun showDeviceMenu(anchor: View, device: DeviceInfo) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, 1, 0, "Locate")
        popup.menu.add(0, 2, 1, "Rename")
        popup.menu.add(0, 3, 2, if (device.disabled) "Enable" else "Disable")
        popup.menu.add(0, 4, 3, "Remove")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    startActivity(DeviceLocationActivity.intent(requireContext(), device.id, device.name))
                    true
                }
                2 -> {
                    renameDevice(device)
                    true
                }
                3 -> {
                    toggleDevice(device)
                    true
                }
                4 -> {
                    removeDevice(device)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun renameDevice(device: DeviceInfo) {
        val context = requireContext()
        val input = EditText(context).apply {
            setText(device.name)
            setTextColor(Palette.PARCHMENT)
            setHintTextColor(Palette.MUTED)
            setPadding(context.dp(18), context.dp(8), context.dp(18), context.dp(8))
        }
        AlertDialog.Builder(context)
            .setTitle("Rename device")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) return@setPositiveButton
                val token = prefs.deviceToken ?: return@setPositiveButton
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { VaultApi.renameDevice(token, device.id, name) }
                        refresh()
                    } catch (exc: Exception) {
                        android.widget.Toast.makeText(context, exc.message ?: "Rename failed", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun toggleDevice(device: DeviceInfo) {
        val token = prefs.deviceToken ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (device.disabled) VaultApi.enableDevice(token, device.id) else VaultApi.disableDevice(token, device.id)
                }
                refresh()
            } catch (exc: Exception) {
                android.widget.Toast.makeText(requireContext(), exc.message ?: "Could not update device", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun removeDevice(device: DeviceInfo) {
        val token = prefs.deviceToken ?: return
        AlertDialog.Builder(requireContext())
            .setTitle("Remove this device?")
            .setMessage("${device.name} will be removed from the account list.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { VaultApi.deleteDevice(token, device.id) }
                        refresh()
                    } catch (exc: Exception) {
                        android.widget.Toast.makeText(requireContext(), exc.message ?: "Remove failed", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    private fun onPairButton() {
        if (prefs.deviceToken == null) {
            startActivity(Intent(requireContext(), PairDeviceActivity::class.java))
        } else {
            showLinkCode()
        }
    }

    private fun showLinkCode() {
        val token = prefs.deviceToken ?: return
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (code, expiresIn) = withContext(Dispatchers.IO) { VaultApi.createLinkCode(token) }
                if (!isAdded) return@launch
                val minutes = (expiresIn / 60).coerceAtLeast(1)
                AlertDialog.Builder(context)
                    .setTitle("Link another device")
                    .setMessage(
                        "On the other device, open WebAuth → Vault → Pair New Device, then enter:\n\n" +
                            "$code\n\nThe code expires in $minutes minutes and can be used once."
                    )
                    .setNegativeButton("Close", null)
                    .setPositiveButton("Copy code") { _, _ ->
                        context.copySensitive("WebAuth device link code", code)
                        android.widget.Toast.makeText(context, "Link code copied.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    .show()
            } catch (exc: Exception) {
                if (isAdded) {
                    android.widget.Toast.makeText(context, exc.message ?: "Could not create a link code", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmDeactivateOthers() {
        val token = prefs.deviceToken ?: return
        val context = requireContext()
        AlertDialog.Builder(context)
            .setTitle("Deactivate other devices?")
            .setMessage("Every other phone and computer will be signed out. This device stays active. You can re-enable another device from this screen.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Deactivate") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val count = withContext(Dispatchers.IO) { VaultApi.deactivateOtherDevices(token) }
                        if (!isAdded) return@launch
                        android.widget.Toast.makeText(
                            context,
                            if (count == 1) "1 other device deactivated." else "$count other devices deactivated.",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                        refresh()
                    } catch (exc: Exception) {
                        if (isAdded) {
                            android.widget.Toast.makeText(context, exc.message ?: "Could not deactivate devices", android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun deviceLabel(): String {
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android device"
        return "$model (Android)"
    }
}
