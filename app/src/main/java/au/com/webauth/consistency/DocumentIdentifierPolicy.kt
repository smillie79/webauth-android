package au.com.webauth.consistency

/**
 * D-57: document identifiers are opaque server values, but they still have a
 * bounded, path-safe contract. Filenames never use these values directly; the
 * policy rejects traversal/control characters and enforces the server contract
 * before a path or publication record is created.
 */
object DocumentIdentifierPolicy {
    private const val MAX_LENGTH = 128
    private val VALID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")

    fun isValid(documentId: String): Boolean =
        documentId.length <= MAX_LENGTH && VALID.matches(documentId)

    fun requireValid(documentId: String) {
        require(isValid(documentId)) { "Invalid document identifier." }
    }
}
