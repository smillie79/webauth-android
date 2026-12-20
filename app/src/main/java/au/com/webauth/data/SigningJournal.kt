package au.com.webauth.data

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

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
    /** Server outbox delivery state (QUEUED/SENDING/ACCEPTED/DELIVERY_UNKNOWN/FAILED). */
    val deliveryState: String? = null,
    val deliveryId: String? = null,
    val deliveryStatus: String = "",
    val providerMessageId: String? = null,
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
            val deliveryState = pick(listOf("delivery_state"))
                .uppercase(Locale.ROOT)
                .ifBlank { null }
            val deliveryId = pick(listOf("delivery_id")).ifBlank { null }
            val providerMessageId = pick(listOf("provider_message_id")).ifBlank { null }
            return SignResponse(
                documentId = pick(ID_KEYS),
                resultHash = pick(HASH_KEYS),
                verifyUrl = pick(URL_KEYS),
                emailed = emailed,
                deliveryState = deliveryState,
                deliveryId = deliveryId,
                deliveryStatus = pick(listOf("delivery_status")),
                providerMessageId = providerMessageId,
            )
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

    fun signed(emailed: Boolean?, deliveryState: String? = null): String {
        val state = deliveryState?.uppercase(Locale.ROOT)
        return when (state) {
            "QUEUED", "SENDING" ->
                "Signed. Your copy is queued for email; use Download if it doesn't arrive."
            "ACCEPTED" -> "Signed. A copy was emailed to you."
            "DELIVERY_UNKNOWN" -> "Signed. Email delivery is uncertain; use Download."
            "FAILED" -> "Signed. Email delivery failed; use Download."
            else -> when (emailed) {
                true -> "Signed. A copy was emailed to you."
                false -> "Signed. Email delivery failed; use Download."
                null -> "Signed. Delivery status unavailable; use Download."
            }
        }
    }

    fun acceptedWithoutResult(): String = "$ACCEPTED_AWAITING_CONFIRMATION Refreshing your documents…"
}
