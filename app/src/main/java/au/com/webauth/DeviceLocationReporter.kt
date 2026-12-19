package au.com.webauth

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

object DeviceLocationReporter {
    // Coarse only: the device-locate screen shows an area, not a street address, so the
    // app must not ask for precise location. This keeps it outside Google Play's
    // precise-location declaration and the Android 17 location-button requirement.
    private val providers: List<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                LocationManager.FUSED_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER,
            )
        } else {
            listOf(
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER,
            )
        }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun pollAndReport(activity: AppCompatActivity, token: String) {
        if (!hasPermission(activity)) return
        activity.lifecycleScope.launch {
            try {
                val commands = withContext(Dispatchers.IO) { VaultApi.deviceCommands(token) }
                if ("locate" !in commands) return@launch
                val location = withTimeoutOrNull(12_000) {
                    withContext(Dispatchers.Main) { currentLocation(activity) }
                } ?: return@launch
                withContext(Dispatchers.IO) {
                    VaultApi.reportLocation(
                        token,
                        location.latitude,
                        location.longitude,
                        if (location.hasAccuracy()) location.accuracy else null,
                    )
                }
            } catch (_: Exception) {
                // Commands are retried the next time the app is opened.
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(context: Context): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val last = providers.mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (_: Exception) {
                null
            }
        }.maxByOrNull { it.time }
        if (last != null && System.currentTimeMillis() - last.time < 5 * 60_000) return last

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val currentProvider =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER
                else LocationManager.NETWORK_PROVIDER
            return suspendCancellableCoroutine { continuation ->
                val cancellation = CancellationSignal()
                manager.getCurrentLocation(
                    currentProvider,
                    cancellation,
                    ContextCompat.getMainExecutor(context),
                ) { location ->
                    if (continuation.isActive) continuation.resume(location)
                }
                continuation.invokeOnCancellation { cancellation.cancel() }
            }
        }

        return suspendCancellableCoroutine { continuation ->
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (continuation.isActive) continuation.resume(location)
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
                }

                override fun onProviderEnabled(provider: String) {
                }

                override fun onProviderDisabled(provider: String) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
            try {
                manager.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, Looper.getMainLooper())
                continuation.invokeOnCancellation {
                    manager.removeUpdates(listener)
                }
            } catch (_: Exception) {
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }
}
