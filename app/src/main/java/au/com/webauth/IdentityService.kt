package au.com.webauth

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import au.com.webauth.identity.IWebAuthIdentity
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Exported bound service for approved companion apps.
 *
 * Exporting a service is necessary for a cross-app native hand-off, so the
 * security boundary is per call: the caller's UID, package and signing
 * certificate are checked before any data is read or written. Release builds
 * accept only the published Comsend and CPD Points certificates; debug builds
 * accept the same package names with a debug certificate so a reviewer can
 * rebuild either app.
 */
class IdentityService : Service() {
    private val calls = ConcurrentHashMap<Int, MutableList<Long>>()

    private val binder = object : IWebAuthIdentity.Stub() {
        override fun getServiceClaim(service: String?, nonce: String?): String? {
            if (!callerAllowed(ServiceIdentityRules.METHOD_CLAIM)) return null
            // There is no server endpoint that redeems an app-issued claim yet.
            // Returning a code the caller cannot exchange would be worse than
            // returning null: the caller then falls back to its own sign-in.
            // The University/CPD claim exchange remains a separate server task.
            return null
        }

        override fun getServiceIdentity(service: String?, nonce: String?): String? {
            if (!callerAllowed(ServiceIdentityRules.METHOD_IDENTITY)) return null
            if (!ServiceIdentityRules.isServiceAllowed(service) || service != "comsend") return null
            if (!rateAllowed(Binder.getCallingUid())) return null
            val app = applicationContext
            val prefs = VaultPrefs(app)
            // Not paired (never paired, unpaired or account deleted): share nothing,
            // even if an older cache is still on disk.
            if (prefs.deviceId <= 0) return null
            val store = ServiceIdentityStore(app)
            if (prefs.email != null) store.noteEmail(prefs.email)
            ProfileRefresher.refreshIfStale(app)
            return store.toComsendJson()
        }

        override fun syncServiceState(service: String?, stateJson: String?, nonce: String?): String? {
            if (!callerAllowed(ServiceIdentityRules.METHOD_SYNC)) return ack(false)
            if (VaultPrefs(applicationContext).deviceId <= 0) return ack(false)
            if (service != "comsend" || stateJson.isNullOrBlank() || stateJson.length > 8_192) {
                return ack(false)
            }
            if (!rateAllowed(Binder.getCallingUid())) return ack(false)
            return try {
                val o = JSONObject(stateJson)
                if (o.optInt("v", 0) != 1 || o.optString("service") != "comsend") {
                    return ack(false)
                }
                val store = ServiceIdentityStore(applicationContext)
                val ok = when (o.optString("kind")) {
                    "profile" -> {
                        val fields = o.optJSONObject("fields")
                        if (fields == null) false else {
                            store.mergeComsendFields(fields)
                            true
                        }
                    }
                    "signal" -> store.saveSignalState(stateJson)
                    else -> false
                }
                ack(ok)
            } catch (_: Exception) {
                ack(false)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != null && intent.action != ACTION_IDENTITY) return null
        return binder
    }

    private fun ack(ok: Boolean): String = JSONObject()
        .put("ok", ok)
        .put("service", "comsend")
        .put("stored_at", System.currentTimeMillis())
        .toString()

    private fun rateAllowed(uid: Int): Boolean {
        val now = System.currentTimeMillis()
        val windowStart = now - 60_000L
        val hits = calls.getOrPut(uid) { mutableListOf() }
        synchronized(hits) {
            hits.removeAll { it < windowStart }
            if (hits.size >= 60) return false
            hits.add(now)
            return true
        }
    }

    /**
     * The caller must be one of the packages allowed for [method] AND signed by
     * that package's pinned certificate (any certificate in a debug build).
     */
    private fun callerAllowed(method: String): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val packageManager = packageManager
        val packages = packageManager.getPackagesForUid(uid) ?: return false
        for (pkg in packages) {
            if (!ServiceIdentityRules.isPackageAllowedForMethod(pkg, method)) continue
            if (signedByPinnedCertificate(packageManager, pkg)) return true
        }
        return false
    }

    private fun signedByPinnedCertificate(packageManager: PackageManager, pkg: String): Boolean {
        val pins = ServiceIdentityRules.ALLOWED_PACKAGES[pkg] ?: return false
        if (BuildConfig.DEBUG) return true
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Honours APK v3 key-rotation lineage and checks every signer,
                // unlike hashing only the first entry of apkContentsSigners.
                pins.any { pin ->
                    packageManager.hasSigningCertificate(pkg, hexToBytes(pin), PackageManager.CERT_INPUT_SHA256)
                }
            } else {
                @Suppress("DEPRECATION")
                val sigs = packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
                val hashes = sigs?.map { sha256Hex(it.toByteArray()) }.orEmpty()
                // Every signer must be pinned, so a second signer cannot ride along.
                hashes.isNotEmpty() && hashes.all { hash ->
                    ServiceIdentityRules.isPackageAllowed(pkg, hash, debugBuild = false)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xff) }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    companion object {
        const val ACTION_IDENTITY = "au.com.webauth.IDENTITY"
    }
}
