package au.com.webauth

/**
 * Wording for the sign-in approval prompts. Kept free of Android classes so it can be unit tested.
 */
object ApprovalText {
    /** "20 seconds ago", "3 minutes ago"; blank when the server did not say. */
    fun age(seconds: Int): String = when {
        seconds < 0 -> ""
        seconds < 5 -> "just now"
        seconds < 60 -> "$seconds seconds ago"
        seconds < 120 -> "1 minute ago"
        else -> "${seconds / 60} minutes ago"
    }

    /** "Requested from 203.0.113.7, 20 seconds ago" with whatever parts are known. */
    fun origin(requestedFrom: String, secondsAgo: Int): String {
        val where = requestedFrom.trim()
        val ago = age(secondsAgo)
        return when {
            where.isNotEmpty() && ago.isNotEmpty() -> "Requested from $where, $ago"
            where.isNotEmpty() -> "Requested from $where"
            ago.isNotEmpty() -> "Requested $ago"
            else -> ""
        }
    }

    /**
     * The sentence people need most: a code read out by a stranger is a request
     * the stranger started, and approving it signs the stranger in as you.
     */
    const val ONLY_IF_YOURS =
        "Only approve if you just started this yourself, on a computer you are using right now. " +
            "If someone asked you to read out or enter this code, tap Deny."

    /** Push approvals carry no code: the request came from the account's own phone. */
    fun pushMessage(target: String, requestedFrom: String, secondsAgo: Int): String =
        buildString {
            append(target)
            val origin = origin(requestedFrom, secondsAgo)
            if (origin.isNotEmpty()) append('\n').append(origin)
            append("\n\n").append(ONLY_IF_YOURS)
        }

    fun confirmMessage(target: String, code: String, requestedFrom: String, secondsAgo: Int): String =
        buildString {
            append(target).append("\nCode ").append(code)
            val origin = origin(requestedFrom, secondsAgo)
            if (origin.isNotEmpty()) append('\n').append(origin)
            append("\n\n").append(ONLY_IF_YOURS)
        }
}
