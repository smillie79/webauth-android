package au.com.webauth.data

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** SHA-256 of a file, streamed (documents and photos are never held whole in memory). */
object FileDigest {
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** What the signing endpoint told us, read defensively (the response shape is not yet contract-frozen). */
data class SignResponse(
    val documentId: String,
    val resultHash: String,
    val verifyUrl: String,
    /** True/false if the server said whether it emailed; null if it did not say. */
    val emailed: Boolean?,
) {
    /** completeSigning() needs all three; without them SIGNED cannot be recorded (D-17). */
    val hasResult: Boolean get() = documentId.isNotBlank() && resultHash.isNotBlank() && verifyUrl.isNotBlank()

    companion object {
        private val ID_KEYS = listOf("document_id", "id")
        private val HASH_KEYS = listOf("signed_sha256", "document_sha256", "sha256", "result_hash", "hash")
        private val URL_KEYS = listOf("verify_url", "verification_url")

        fun parse(json: JSONObject): SignResponse {
            val nested = json.optJSONObject("document")
            fun pick(keys: List<String>): String {
                for (source in listOfNotNull(json, nested)) {
                    for (key in keys) {
                        if (source.has(key) && !source.isNull(key)) {
                            val value = source.optString(key, "").trim()
                            if (value.isNotEmpty()) return value
                        }
                    }
                }
                return ""
            }
            val emailed = if (json.has("emailed") && !json.isNull("emailed")) json.optBoolean("emailed", false) else null
            return SignResponse(pick(ID_KEYS), pick(HASH_KEYS), pick(URL_KEYS), emailed)
        }
    }
}

/** Earlier signing of the same document bytes, shown to the user before signing again. */
data class PriorSigning(
    val operationId: String,
    val state: String,
    val documentId: String?,
    val createdAt: Long,
) {
    /**
     * D-48: only a completed SIGNED record is evidence of a signature.
     * PROCESSING (including "result metadata missing") has no verified result
     * and must be presented as uncertain, not as already signed.
     */
    val definitelySigned: Boolean get() = state == "SIGNED"
}

/** Same policy as deletion: only a definite refusal is a definite failure. */
object SigningFailurePolicy {
    fun isDefinitiveRefusal(status: Int): Boolean = DeletionFailurePolicy.isDefinitiveRefusal(status)
}

/** D-48: UI wording chosen strictly from the evidence the server returned. */
object SigningOutcomeMessages {
    const val ACCEPTED_AWAITING_CONFIRMATION = "Signing request accepted. Awaiting confirmation."

    fun signed(emailed: Boolean?): String = when (emailed) {
        true -> "Signed. A copy was emailed to you."
        false -> "Signed. Email delivery failed; use Download."
        null -> "Signed. Delivery status unavailable; use Download."
    }

    fun acceptedWithoutResult(): String = "$ACCEPTED_AWAITING_CONFIRMATION Refreshing your documents…"
}
