package au.com.webauth.data

/**
 * D-22: after a delete request fails, did the server definitely NOT delete?
 *
 * A definitive refusal restores the item immediately. Anything else (no
 * response, timeouts, server errors, rate limits, and 404, which can mean
 * "already deleted") is treated as unknown: the item stays hidden and the next
 * sync decides from the server's own listing. Wrongly calling an unknown
 * outcome "refused" could show a password that was actually deleted, so
 * unknown is the default.
 */
object DeletionFailurePolicy {
    fun isDefinitiveRefusal(status: Int): Boolean = when (status) {
        404, 408, 425, 429 -> false
        in 400..499 -> true
        else -> false
    }
}
