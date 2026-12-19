package au.com.webauth

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import au.com.webauth.databinding.ActivityMainBinding
import au.com.webauth.ui.DevicesFragment
import au.com.webauth.ui.HomeFragment
import au.com.webauth.ui.MoreFragment
import au.com.webauth.ui.ServicesFragment
import au.com.webauth.ui.VaultFragment
import au.com.webauth.ui.clearSecureScreen
import au.com.webauth.ui.secureScreen

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val lockHandler = Handler(Looper.getMainLooper())
    private var lockAtElapsed = 0L
    private val lockRunnable = Runnable { lockNow() }
    private var pendingVaultNavigation = false
    private val vaultLockListener: () -> Unit = {
        pendingVaultNavigation = true
        runOnUiThread { navigateToVaultIfSafe() }
    }

    private val processObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            if (VaultSession.vaultKey == null) {
                VaultSession.invalidatePending()
                return
            }
            val timeout = VaultPrefs(this@MainActivity).lockTimeoutMinutes
            val delay = VaultLockPolicy.delayMillis(timeout)
            lockAtElapsed = SystemClock.elapsedRealtime() + delay
            lockHandler.removeCallbacks(lockRunnable)
            // Clear the keys while the app is still in the background, not only
            // when it next returns to the foreground.
            lockHandler.postDelayed(lockRunnable, delay)
        }

        override fun onStart(owner: LifecycleOwner) {
            lockHandler.removeCallbacks(lockRunnable)
            if (VaultSession.vaultKey != null &&
                VaultLockPolicy.expired(lockAtElapsed, SystemClock.elapsedRealtime())
            ) {
                lockNow()
            }
            lockAtElapsed = 0
        }
    }

    private fun lockNow() {
        lockHandler.removeCallbacks(lockRunnable)
        lockAtElapsed = 0
        VaultSession.lock()
    }

    private fun navigateToVaultIfSafe() {
        if (!pendingVaultNavigation) return
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        pendingVaultNavigation = false
        if (binding.bottomNav.selectedItemId != R.id.nav_vault) {
            binding.bottomNav.selectedItemId = R.id.nav_vault
        }
        showTab(R.id.nav_vault)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        VaultApi.setDeviceId(VaultPrefs(this).deviceId)
        FcmService.fetchAndRegister(this)
        requestNotificationPermissionOnce()
        ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)
        VaultSession.addLockListener(vaultLockListener)

        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }

        if (savedInstanceState == null) {
            val initial = if (intent.getBooleanExtra(EXTRA_OPEN_SERVICES, false)) {
                R.id.nav_services
            } else {
                intent.getIntExtra(EXTRA_TAB, R.id.nav_home)
            }
            binding.bottomNav.selectedItemId = initial
            if (supportFragmentManager.findFragmentById(R.id.fragment_container) == null) {
                showTab(initial)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SERVICES, false)) {
            selectTab(R.id.nav_services)
            return
        }
        val tab = intent.getIntExtra(EXTRA_TAB, 0)
        if (tab != 0) selectTab(tab)
    }

    override fun onResume() {
        super.onResume()
        navigateToVaultIfSafe()
        FcmService.fetchAndRegister(this)
        VaultPrefs(this).deviceToken?.let { DeviceLocationReporter.pollAndReport(this, it) }
        ProfileRefresher.refreshIfStale(this)
    }

    /** Ask once for the Android 13 notification permission; the user can change it later. */
    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences("webauth_ui", MODE_PRIVATE)
        if (prefs.getBoolean("notification_prompted", false)) return
        prefs.edit().putBoolean("notification_prompted", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4101)
    }

    override fun onDestroy() {
        lockHandler.removeCallbacks(lockRunnable)
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
        VaultSession.removeLockListener(vaultLockListener)
        if (isFinishing) VaultSession.lock()
        super.onDestroy()
    }

    fun selectTab(id: Int) {
        if (binding.bottomNav.selectedItemId == id) {
            showTab(id)
        } else {
            binding.bottomNav.selectedItemId = id
        }
    }

    private fun showTab(id: Int) {
        if (id == R.id.nav_vault || id == R.id.nav_devices) secureScreen() else clearSecureScreen()
        val fragment = when (id) {
            R.id.nav_vault -> VaultFragment()
            R.id.nav_devices -> DevicesFragment()
            R.id.nav_services -> ServicesFragment()
            R.id.nav_more -> MoreFragment()
            else -> HomeFragment()
        }
        supportFragmentManager.beginTransaction()
            .setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
            .replace(R.id.fragment_container, fragment)
            .commit()
    }

    companion object {
        const val EXTRA_TAB = "tab"
        const val EXTRA_OPEN_SERVICES = "open_services"
    }
}
