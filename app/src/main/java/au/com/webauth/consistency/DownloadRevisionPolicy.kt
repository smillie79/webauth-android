package au.com.webauth.consistency

/**
 * D-26: checks on a completed download before it may be published. The
 * revision comes from the download's own header; the list revision is what
 * the user saw. Kept pure for unit tests (screen refactor).
 */
object DownloadRevisionPolicy {
    sealed interface Verdict {
        data class Publish(val revision: Int) : Verdict
        /** No revision header: refuse, the server is not authoritative here. */
        data object Missing : Verdict
        /** Zero or negative revision: refuse. */
        data object Invalid : Verdict
        /** The download is older than the list the user acted on: refresh first. */
        data object OlderThanList : Verdict
    }

    fun check(listRevision: Int, downloadedRevision: Int?): Verdict = when {
        downloadedRevision == null -> Verdict.Missing
        downloadedRevision <= 0 -> Verdict.Invalid
        listRevision > 0 && downloadedRevision < listRevision -> Verdict.OlderThanList
        else -> Verdict.Publish(downloadedRevision)
    }

    fun message(verdict: Verdict): String? = when (verdict) {
        is Verdict.Publish -> null
        Verdict.Missing -> "The server did not provide a document revision; download refused."
        Verdict.Invalid -> "The server provided an invalid document revision; download refused."
        Verdict.OlderThanList -> "A newer version is available. Refresh the list and try again."
    }
}
