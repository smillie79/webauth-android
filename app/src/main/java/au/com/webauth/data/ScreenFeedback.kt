package au.com.webauth.data

/**
 * What a screen shows for a delete, signing or publication outcome. The
 * mapping lives here, free of Android, so every outcome's wording and
 * severity is unit tested (screen refactor; D-42, D-46, D-48).
 */
sealed interface ScreenFeedback {
    /** Reload from the authoritative store; nothing else to say. */
    data object Refresh : ScreenFeedback

    /** A short transient message; optionally reload afterwards. */
    data class Toast(val text: String, val thenRefresh: Boolean = false) : ScreenFeedback

    /**
     * A status line. [warning] = red. [keepOnRefresh] = a following list
     * refresh must not replace it (Q-3). [alsoToast] = also show a toast.
     */
    data class Status(
        val text: String,
        val warning: Boolean,
        val refresh: Boolean = false,
        val keepOnRefresh: Boolean = false,
        val alsoToast: String? = null,
    ) : ScreenFeedback
}

object ScreenFeedbackPolicy {

    fun forDelete(result: VaultRepository.DurableDeleteResult): ScreenFeedback = when (result) {
        is VaultRepository.DurableDeleteResult.Deleted -> ScreenFeedback.Refresh
        // D-46: the server accepted, local finalization retries; never "deleted".
        is VaultRepository.DurableDeleteResult.ServerAcceptedPersistencePending ->
            ScreenFeedback.Status("${result.message} It will retry on the next sync.", warning = true)
        is VaultRepository.DurableDeleteResult.LocalPersistencePending ->
            ScreenFeedback.Status(result.message, warning = true)
        is VaultRepository.DurableDeleteResult.Rejected -> ScreenFeedback.Toast("Not deleted: ${result.message}")
        is VaultRepository.DurableDeleteResult.Pending -> ScreenFeedback.Status(
            "Delete sent but not confirmed (${result.message}). " +
                "The login stays hidden until the next sync confirms the outcome.",
            warning = true,
        )
        is VaultRepository.DurableDeleteResult.NotStarted -> ScreenFeedback.Toast(result.message)
    }

    fun forSigning(outcome: VaultRepository.DurableSignResult): ScreenFeedback = when (outcome) {
        // D-48: delivery wording follows the server evidence only.
        is VaultRepository.DurableSignResult.Signed -> ScreenFeedback.Toast(
            SigningOutcomeMessages.signed(outcome.response.emailed, outcome.response.deliveryState),
            thenRefresh = true,
        )
        // Accepted without result details is NOT "Signed".
        is VaultRepository.DurableSignResult.AcceptedWithoutResult ->
            ScreenFeedback.Toast(SigningOutcomeMessages.ACCEPTED_AWAITING_CONFIRMATION, thenRefresh = true)
        is VaultRepository.DurableSignResult.ServerAcceptedPersistencePending -> ScreenFeedback.Status(
            "${SigningOutcomeMessages.ACCEPTED_AWAITING_CONFIRMATION} " +
                "This device will reconcile it locally when storage is available.",
            warning = false,
            refresh = true,
            keepOnRefresh = true,
            alsoToast = SigningOutcomeMessages.ACCEPTED_AWAITING_CONFIRMATION,
        )
        is VaultRepository.DurableSignResult.LocalPersistencePending ->
            ScreenFeedback.Status(outcome.message, warning = true, refresh = true, keepOnRefresh = true)
        is VaultRepository.DurableSignResult.Refused -> ScreenFeedback.Status(outcome.message, warning = true)
        is VaultRepository.DurableSignResult.Unknown -> ScreenFeedback.Status(
            "The signing outcome is unknown (${outcome.message}). " +
                "It will not be retried automatically. Check your documents before signing again.",
            warning = true,
            refresh = true,
            keepOnRefresh = true,
        )
        is VaultRepository.DurableSignResult.NotStarted ->
            ScreenFeedback.Status("${outcome.message} Nothing was sent.", warning = true)
    }

    /** Publication outcomes that stop the share flow; null = continue to share the file. */
    fun forPublication(result: VaultRepository.PublicationResult): ScreenFeedback? = when (result) {
        VaultRepository.PublicationResult.Published,
        VaultRepository.PublicationResult.Idempotent,
        -> null
        VaultRepository.PublicationResult.Superseded ->
            ScreenFeedback.Toast("A newer version is already stored; kept the newer copy.")
        VaultRepository.PublicationResult.DigestConflict ->
            ScreenFeedback.Toast("This document changed on the server. Refresh and try again.")
        is VaultRepository.PublicationResult.PersistenceFailed -> ScreenFeedback.Status(
            result.error.message ?: "Could not save the document revision.",
            warning = true,
        )
    }
}
