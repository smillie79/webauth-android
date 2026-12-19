package au.com.webauth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Result of reading one legacy metadata record (D-34). `Absent` is distinct
 * from `Corrupt`: a missing key follows the explicit legacy compatibility
 * policy, while malformed data must block migration verification.
 */
sealed interface MetadataReadResult<out T> {
    data class Valid<T>(val value: T) : MetadataReadResult<T>
    data object Absent : MetadataReadResult<Nothing>
    data class Corrupt(val reason: String) : MetadataReadResult<Nothing>
}

/** Thrown by a legacy write once Room is authoritative: the caller must write to Room instead. */
class LegacyStoreRetiredException :
    IllegalStateException("Legacy vault storage is retired; write through VaultRepository.")

/** Thrown when a legacy write waited too long for a cutover to finish. */
class LegacyWriteTimeoutException :
    IllegalStateException("Timed out waiting for the storage cutover to finish.")

/**
 * Process-wide gate and revision for the legacy encrypted cache and its
 * preference metadata (D-35, D-40).
 *
 * - Every legacy write goes through [mutate] (or [clear] for wipes).
 * - A migration capture uses [read], so cache and metadata are read together.
 * - The final cutover calls [beginCutover]. While a ticket is held, writers
 *   wait (they do not run), so nothing can land between the last capture and
 *   the Room commit. [endCutover] then either reopens legacy writes or, if
 *   Room became authoritative, retires the legacy store *before* waking the
 *   waiting writers, so they are redirected instead of silently lost.
 *
 * The lock is held only for short, non-suspending sections. The cutover
 * coroutine holds a *ticket*, not the lock, across its suspending Room work.
 *
 * Lock order (never reverse it): cutover Mutex -> this gate -> repository
 * Mutex -> Room transaction.
 */
object LegacyVaultSource {
    /** Proof that the caller owns the cutover. Only [beginCutover] can create one. */
    class CutoverTicket internal constructor(val revision: Long)

    private val lock = ReentrantLock()
    private val cutoverFinished = lock.newCondition()

    @Volatile
    private var revision: Long = 0L

    @Volatile
    private var activeCutover: CutoverTicket? = null

    @Volatile
    private var retired: Boolean = false

    /** How long a writer waits for a cutover before giving up. */
    @Volatile
    var writeWaitMillis: Long = 30_000L

    fun currentRevision(): Long = revision

    fun isRetired(): Boolean = retired

    /** Reads are allowed during a cutover; the cutover itself reads this way. */
    fun <T> read(block: () -> T): Pair<Long, T> = lock.withLock {
        revision to block()
    }

    // D-53: suspending interface for UI/screen callers. The blocking gate wait
    // happens on Dispatchers.IO, so a held cutover can never freeze the main
    // thread for up to writeWaitMillis.
    suspend fun <T> readSuspending(block: () -> T): Pair<Long, T> =
        withContext(Dispatchers.IO) { read(block) }

    suspend fun <T> mutateSuspending(block: () -> T): T =
        withContext(Dispatchers.IO) { mutate(block) }

    suspend fun <T> clearSuspending(block: () -> T): T =
        withContext(Dispatchers.IO) { clear(block) }

    suspend fun <T> mutateAccountStateSuspending(block: () -> T): T =
        withContext(Dispatchers.IO) { mutateAccountState(block) }

    fun isCutoverActive(): Boolean = activeCutover != null

    fun <T> mutate(block: () -> T): T = lock.withLock {
        awaitNoCutoverLocked()
        if (retired) throw LegacyStoreRetiredException()
        val result = block()
        revision += 1
        result
    }

    /**
     * Wiping legacy storage is how it gets retired, so a clear is still
     * allowed after retirement. It is not allowed in the middle of a cutover.
     */
    fun <T> clear(block: () -> T): T = lock.withLock {
        awaitNoCutoverLocked()
        val result = block()
        revision += 1
        result
    }

    /**
     * Account security state that lives in legacy preferences but is not vault
     * cache content (the vault epoch rollback floor). It waits out a cutover
     * like any write, but keeps working after retirement, because losing a
     * raised epoch floor would weaken rollback protection.
     */
    fun <T> mutateAccountState(block: () -> T): T = lock.withLock {
        awaitNoCutoverLocked()
        val result = block()
        if (!retired) revision += 1
        result
    }

    /** Freeze legacy writes for the final cutover. Fails if one is already running. */
    fun beginCutover(): CutoverTicket = lock.withLock {
        check(activeCutover == null) { "A storage cutover is already in progress." }
        check(!retired) { "Legacy storage is already retired." }
        CutoverTicket(revision).also { activeCutover = it }
    }

    /**
     * True only if [ticket] is the active cutover and nothing has been written
     * since it was issued. Lock-free on purpose: it is called from inside the
     * Room transaction, and taking the gate there would reverse the lock order.
     */
    fun isHeldBy(ticket: CutoverTicket): Boolean =
        activeCutover === ticket && revision == ticket.revision

    /**
     * Release the cutover. When [roomNowAuthoritative] is true the legacy store
     * is retired first, so any writer that was waiting is redirected.
     */
    fun endCutover(ticket: CutoverTicket, roomNowAuthoritative: Boolean) = lock.withLock {
        if (activeCutover !== ticket) return@withLock
        if (roomNowAuthoritative) retired = true
        activeCutover = null
        cutoverFinished.signalAll()
    }

    /**
     * P1-38: after a restart, call this before any legacy writer runs if the
     * durable authority state in Room says Room is authoritative.
     */
    fun markRetired() = lock.withLock {
        retired = true
        cutoverFinished.signalAll()
    }

    private fun awaitNoCutoverLocked() {
        var remaining = TimeUnit.MILLISECONDS.toNanos(writeWaitMillis)
        while (activeCutover != null) {
            if (remaining <= 0L) throw LegacyWriteTimeoutException()
            remaining = cutoverFinished.awaitNanos(remaining)
        }
    }

    /** Test/simulation hook: bump the revision as if a legacy write occurred. */
    fun noteExternalWriteForTest() {
        lock.withLock { revision += 1 }
    }

    /** Test hook: return to a fresh, unfrozen, unretired state. */
    fun resetForTest() = lock.withLock {
        activeCutover = null
        retired = false
        writeWaitMillis = 30_000L
        cutoverFinished.signalAll()
    }
}
