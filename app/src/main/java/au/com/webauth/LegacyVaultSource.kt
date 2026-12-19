package au.com.webauth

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

/**
 * Process-wide gate and revision for the legacy encrypted cache and its
 * preference metadata (D-35). Every legacy write goes through [mutate]; a
 * migration capture takes [read] so the cache and metadata are read while no
 * write can interleave, and the captured revision lets the coordinator detect
 * an update that landed while the Room transaction was running and retry.
 */
object LegacyVaultSource {
    private val lock = Any()
    @Volatile
    private var revision: Long = 0L

    fun currentRevision(): Long = revision

    fun <T> read(block: () -> T): Pair<Long, T> = synchronized(lock) {
        revision to block()
    }

    fun <T> mutate(block: () -> T): T = synchronized(lock) {
        val result = block()
        revision += 1
        result
    }

    /** Test/simulation hook: bump the revision as if a legacy write occurred. */
    fun noteExternalWriteForTest() {
        synchronized(lock) { revision += 1 }
    }
}
