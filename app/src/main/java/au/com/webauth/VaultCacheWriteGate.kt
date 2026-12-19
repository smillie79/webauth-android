package au.com.webauth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * Serialises encrypted vault-cache reads and writes and rejects writes from a
 * sync that was invalidated by a confirmed deletion or a newer sync.
 *
 * Cancelling a coroutine does not stop a blocking cache write already running
 * on Dispatchers.IO. Every writer captures the revision before it starts and
 * must re-check it under the lock before saving; a delete calls [invalidate]
 * before cancelling sync and then writes its own cache under [saveNow].
 */
class VaultCacheWriteGate {
    private val mutex = Mutex()
    private val revision = AtomicLong(0)

    fun currentRevision(): Long = revision.get()

    /** Invalidate all writers that captured an earlier revision. */
    fun invalidate(): Long = revision.incrementAndGet()

    suspend fun <T> withRead(block: () -> T): T = mutex.withLock { block() }

    /**
     * Save only if [expectedRevision] is still current and [stillValid] is true
     * while the lock is held. Returns true when [save] ran.
     */
    suspend fun saveIfCurrent(
        expectedRevision: Long,
        stillValid: () -> Boolean,
        save: () -> Unit,
    ): Boolean = mutex.withLock {
        if (revision.get() != expectedRevision || !stillValid()) return@withLock false
        save()
        true
    }

    /**
     * Invalidate older writers, then save once the lock is available. Used for
     * a confirmed deletion. Returns false if [stillValid] is false.
     */
    suspend fun saveNow(
        stillValid: () -> Boolean,
        save: () -> Unit,
    ): Boolean {
        invalidate()
        return mutex.withLock {
            if (!stillValid()) return@withLock false
            save()
            true
        }
    }
}
