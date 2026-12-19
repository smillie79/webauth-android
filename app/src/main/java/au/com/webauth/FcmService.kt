package au.com.webauth

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM is the wake-up channel only, never a message transport. The data message
 * carries a request id and nothing else; the app fetches the request metadata
 * over its own authenticated API and posts the notification locally.
 *
 * The Firebase config is optional at build time: without google-services.json
 * Firebase initialization throws, and every entry point here fails closed.
 */
class FcmService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["type"] != "webauth_link") return
        val requestId = message.data["request_id"]?.toIntOrNull() ?: return
        if (requestId <= 0) return
        notifyApproval(this, requestId)
    }

    override fun onNewToken(token: String) {
        registerToken(this, token)
    }

    companion object {
        const val CHANNEL_ID = "webauth_signin"
        private const val CHANNEL_NAME = "Sign-in approvals"
        private const val NOTIFICATION_BASE_ID = 4000
        private const val PUSH_PREFS = "webauth_push"
        private const val REGISTERED_TOKEN_PREFIX = "registered_token_"
        private val registrationLock = Any()
        private var inFlightToken: String? = null

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "A browser is asking to sign in with your WebAuth account"
                    setShowBadge(true)
                }
                manager.createNotificationChannel(channel)
            }
        }

        /**
         * Called from MainActivity.onResume(); heals a rotated FCM token.
         * Duplicate calls are filtered by [registerToken] using the last
         * successfully registered token and the in-flight token.
         */
        fun fetchAndRegister(context: Context) {
            try {
                FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                    registerToken(context.applicationContext, token)
                }
            } catch (_: Throwable) {
                // Firebase is not configured in this build.
            }
        }

        private fun registerToken(context: Context, token: String) {
            if (token.isBlank()) return
            val prefs = VaultPrefs(context)
            val deviceId = prefs.deviceId
            if (deviceId <= 0) return
            val deviceToken = prefs.deviceToken ?: return
            val pushPrefs = context.getSharedPreferences(PUSH_PREFS, Context.MODE_PRIVATE)
            val key = REGISTERED_TOKEN_PREFIX + deviceId
            synchronized(registrationLock) {
                val lastRegistered = pushPrefs.getString(key, null)
                if (!PushTokenPolicy.shouldRegister(token, lastRegistered, inFlightToken)) return
                inFlightToken = token
            }
            VaultApi.setDeviceId(deviceId)
            Thread {
                var registered = false
                try {
                    VaultApi.registerPushToken(deviceToken, token)
                    registered = true
                } catch (_: Throwable) {
                    // Retried on the next resume or token refresh.
                } finally {
                    synchronized(registrationLock) {
                        if (inFlightToken == token) {
                            if (registered) pushPrefs.edit().putString(key, token).apply()
                            inFlightToken = null
                        }
                    }
                }
            }.start()
        }

        fun notifyApproval(context: Context, requestId: Int) {
            ensureChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val intent = Intent(context, ApproveSignInActivity::class.java).apply {
                putExtra(ApproveSignInActivity.EXTRA_REQUEST_ID, requestId)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context,
                requestId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_devices)
                .setContentTitle("Approve WebAuth sign-in")
                .setContentText("A browser is asking to sign in. Tap to review.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            try {
                NotificationManagerCompat.from(context)
                    .notify(NOTIFICATION_BASE_ID + requestId, notification)
            } catch (_: SecurityException) {
                // Permission was revoked between the check and notify.
            }
        }
    }
}
