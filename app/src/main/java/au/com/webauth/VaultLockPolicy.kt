package au.com.webauth

/** Monotonic-clock policy for automatic vault locking. */
object VaultLockPolicy {
    fun delayMillis(timeoutMinutes: Int): Long =
        if (timeoutMinutes <= 0) 0L else timeoutMinutes * 60_000L

    fun expired(deadlineElapsed: Long, nowElapsed: Long): Boolean =
        deadlineElapsed > 0L && nowElapsed >= deadlineElapsed
}
