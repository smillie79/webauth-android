package au.com.webauth

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory vault session. Keys exist only while the vault is unlocked and are
 * wiped when it locks. Nothing here is persisted.
 *
 * [generation] changes on every lock. Async work captures it and must call
 * [isCurrent] before restoring, saving or decrypting anything.
 */
object VaultSession {
    private val counter = AtomicLong(0L)
    private val lockListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var generation: Long = 0L
        private set

    var vaultKey: ByteArray? = null
    var masterKey: ByteArray? = null
    var vaultEpoch: Int = 0
    var email: String? = null
    var lastRecoveryCode: String? = null
    var lastRecoveryCreatedAt: String? = null

    fun isCurrent(expectedGeneration: Long): Boolean =
        generation == expectedGeneration && vaultKey != null

    data class OperationContext(
        val vaultKey: ByteArray,
        val epoch: Int,
        val generation: Long,
    )

    fun currentContext(): OperationContext? {
        val key = vaultKey ?: return null
        return OperationContext(key, vaultEpoch, generation)
    }

    fun addLockListener(listener: () -> Unit) {
        lockListeners.addIfAbsent(listener)
    }

    fun removeLockListener(listener: () -> Unit) {
        lockListeners.remove(listener)
    }

    /** Invalidate pending unlock/create/recovery work without touching a live vault. */
    fun invalidatePending() {
        generation = counter.incrementAndGet()
    }

    fun lock() {
        val hadKeys = vaultKey != null || masterKey != null
        vaultKey?.fill(0)
        masterKey?.fill(0)
        vaultKey = null
        masterKey = null
        vaultEpoch = 0
        lastRecoveryCode = null
        lastRecoveryCreatedAt = null
        generation = counter.incrementAndGet()
        if (hadKeys) {
            lockListeners.forEach { listener ->
                runCatching { listener() }
            }
        }
    }

    fun clear() = lock()
}
