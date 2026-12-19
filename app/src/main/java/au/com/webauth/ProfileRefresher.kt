package au.com.webauth

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pulls the IJS-derived identity block from the document service into the local
 * service-identity cache. Runs at most every six hours and never blocks a UI path.
 */
object ProfileRefresher {
    private val running = AtomicBoolean(false)

    fun refreshIfStale(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        val prefs = VaultPrefs(app)
        if (prefs.deviceId <= 0) return
        val store = ServiceIdentityStore(app)
        if (!force && !store.isProfileStale()) return
        if (!running.compareAndSet(false, true)) return
        Thread {
            try {
                VaultApi.setDeviceId(prefs.deviceId)
                store.noteEmail(prefs.email)
                val list = VaultApi.listDocuments(prefs.deviceToken ?: "")
                store.saveDocumentIdentity(list.identity)
                store.noteProfileRefresh(System.currentTimeMillis())
            } catch (exc: VaultApiException) {
                // P-06: 401/403 means the server no longer accepts this device (disabled or
                // deleted from another device). Stop sharing the cached identity with Comsend.
                // A later successful refresh repopulates it if the rejection was transient.
                if (exc.status == 401 || exc.status == 403) store.clear()
            } catch (_: Exception) {
                // Offline or not yet unlocked: keep the cached identity and retry later.
            } finally {
                running.set(false)
            }
        }.start()
    }
}
