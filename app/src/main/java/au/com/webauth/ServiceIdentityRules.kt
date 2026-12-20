package au.com.webauth

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Non-secret identity WebAuth may share with an approved companion app.
 *
 * It is deliberately display/prefill data: the companion's own session remains
 * authoritative for its roles and entitlements. WebAuth never shares tokens,
 * vault keys, passwords, TOTP seeds or raw phone numbers through this record.
 */
data class ServiceIdentity(
    val email: String = "",
    val name: String = "",
    val firm: String = "",
    val role: String = "",
    val jurisdiction: String = "",
    val admissionNumber: String = "",
    val verified: Boolean = false,
    val verificationLevel: String = "unverified",
    val source: String = "webauth",
    val updatedAt: Long = 0L,
    /**
     * Fields filled from Comsend (self-entered). They are never verified, even
     * when [verified] is true for the record, and are reported to Comsend as
     * `self_asserted` so it can label them.
     */
    val selfAsserted: Set<String> = emptySet(),
) {
    fun missingFields(): List<String> = buildList {
        if (name.isBlank()) add("name")
        if (firm.isBlank()) add("firm")
        if (role.isBlank()) add("role")
        if (jurisdiction.isBlank()) add("jurisdiction")
        if (admissionNumber.isBlank()) add("admission_number")
    }

    fun toComsendJson(): String = JSONObject()
        .put("v", 1)
        .put("service", "comsend")
        .put("email", email)
        .put("name", name)
        .put("firm", firm)
        .put("role", role)
        .put("jurisdiction", jurisdiction)
        .put("admission_number", admissionNumber)
        .put("verified", verified)
        .put("verification_level", verificationLevel)
        .put("source", source)
        .put("updated_at", if (updatedAt > 0L) updatedAt else System.currentTimeMillis())
        .put("missing", JSONArray(missingFields()))
        .put("self_asserted", JSONArray(selfAsserted.toList()))
        .toString()

    /** Apply only fields this record still considers blank. Never overwrite known values. */
    fun mergeMissing(fields: JSONObject, now: Long = System.currentTimeMillis()): ServiceIdentity {
        val filled = mutableSetOf<String>()
        fun currentOrIncoming(current: String, key: String): String {
            if (current.isNotBlank()) return current
            // Same limits the storage reader uses (FIELD_LIMITS). A longer value
            // throws and the whole write is refused, instead of being stored and
            // later making the record unreadable.
            val incoming = ServiceIdentityRules.cleanField(key, fields.optString(key, ""))
            if (incoming.isNotBlank()) filled.add(key)
            return incoming
        }
        val next = copy(
            name = currentOrIncoming(name, "name"),
            firm = currentOrIncoming(firm, "firm"),
            role = currentOrIncoming(role, "role"),
            jurisdiction = currentOrIncoming(jurisdiction, "jurisdiction"),
            admissionNumber = currentOrIncoming(admissionNumber, "admission_number"),
        )
        // Nothing filled: leave the record exactly as it was (no source or time churn).
        if (filled.isEmpty()) return this
        return next.copy(
            source = ServiceIdentityRules.withSource(source, "comsend"),
            updatedAt = now,
            selfAsserted = selfAsserted + filled,
        )
    }

    fun toStorageJson(): String = JSONObject()
        .put("email", email)
        .put("name", name)
        .put("firm", firm)
        .put("role", role)
        .put("jurisdiction", jurisdiction)
        .put("admission_number", admissionNumber)
        .put("verified", verified)
        .put("verification_level", verificationLevel)
        .put("source", source)
        .put("updated_at", updatedAt)
        .put("self_asserted", JSONArray(selfAsserted.toList()))
        .toString()

    companion object {
        fun fromStorage(raw: String?): ServiceIdentity? {
            if (raw.isNullOrBlank() || raw.length > 8_192) return null
            return try {
                val o = JSONObject(raw)
                // Lenient per field: one bad stored value is dropped on its own
                // instead of making the whole record read back as empty (which then
                // let the next Comsend push refill every field, including the name).
                fun field(key: String) = ServiceIdentityRules.storedField(key, o.optString(key, ""))
                val selfAsserted = buildSet {
                    val array = o.optJSONArray("self_asserted")
                    if (array != null) {
                        for (i in 0 until array.length()) {
                            val key = array.optString(i, "")
                            if (key in ServiceIdentityRules.FIELD_LIMITS) add(key)
                        }
                    }
                }
                ServiceIdentity(
                    email = try { ServiceIdentityRules.cleanEmail(o.optString("email", "")) } catch (_: Exception) { "" },
                    name = field("name"),
                    firm = field("firm"),
                    role = field("role"),
                    jurisdiction = field("jurisdiction"),
                    admissionNumber = field("admission_number"),
                    verified = o.optBoolean("verified", false),
                    verificationLevel = o.optString("verification_level", "unverified"),
                    source = ServiceIdentityRules.normaliseSource(o.optString("source", "webauth")) ?: "webauth",
                    updatedAt = o.optLong("updated_at", 0L),
                    selfAsserted = selfAsserted,
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

object ServiceIdentityRules {
    const val COMSEND_PACKAGE = "au.com.comsend.mobile"
    const val CPD_PACKAGE = "au.com.whiterabbit.learn"

    // Signing-certificate SHA-256 fingerprints, hex without separators.
    //
    // These are the certificates on the reviewed sideload/release builds plus the
    // Google Play app-signing certificate installed on the test S24 (verified
    // 2026-12-20). If an app ships through Google Play with Play App Signing,
    // installed copies are signed with the Play "App signing key", NOT the upload
    // key: add that fingerprint (Play Console > Setup > App integrity) here, or
    // the Play-installed app will be refused.
    private const val COMSEND_CERT = "84288A0ADBFC6CB3BB3ED3D5B3364BA9ABE3521B12AF6C3E61A8C6625D4849A2"
    private const val COMSEND_PLAY_CERT = "AF9FB764D432EEB2335A7498DAEE93DE8EBEB127AFF51CAB202BA0E5BE78C027"
    private const val CPD_CERT = "B46D37BE7376D7D9D4CFBFAF70839BE5CB353AB248D612F0BFCA60050D4A6F94"

    val ALLOWED_PACKAGES = mapOf(
        COMSEND_PACKAGE to setOf(COMSEND_CERT, COMSEND_PLAY_CERT),
        CPD_PACKAGE to setOf(CPD_CERT),
    )

    /**
     * Which package may use which bridge method. Each companion gets only what it
     * needs: CPD Points cannot read the Comsend identity or write Comsend state,
     * and Comsend cannot ask for a CPD claim.
     */
    const val METHOD_CLAIM = "claim"
    const val METHOD_IDENTITY = "identity"
    const val METHOD_SYNC = "sync"
    val METHOD_PACKAGES = mapOf(
        METHOD_CLAIM to setOf(CPD_PACKAGE),
        METHOD_IDENTITY to setOf(COMSEND_PACKAGE),
        METHOD_SYNC to setOf(COMSEND_PACKAGE),
    )

    fun isPackageAllowedForMethod(packageName: String?, method: String): Boolean {
        val pkg = packageName?.trim() ?: return false
        return pkg in METHOD_PACKAGES[method].orEmpty()
    }

    /** One set of limits for writing AND reading, so a stored value is always readable. */
    val FIELD_LIMITS = mapOf(
        "name" to 120,
        "firm" to 120,
        "role" to 60,
        "jurisdiction" to 8,
        "admission_number" to 40,
    )

    /** Strict: throws on a too-long value or a control character (used for writes). */
    fun cleanField(key: String, value: String): String {
        val max = FIELD_LIMITS[key] ?: throw IllegalArgumentException("unknown field")
        val clean = cleanText(value, max)
        return if (key == "jurisdiction") clean.uppercase(Locale.US) else clean
    }

    /** Lenient: returns "" for a value that would fail [cleanField] (used for reads). */
    fun storedField(key: String, value: String): String = try {
        cleanField(key, value)
    } catch (_: Exception) {
        ""
    }

    private val SOURCE_TOKENS = listOf("webauth", "documents", "comsend")

    /** '+'-joined source tokens, de-duplicated in canonical order; null if unknown. */
    fun normaliseSource(raw: String?): String? {
        val value = raw?.trim()?.lowercase(Locale.US).orEmpty().ifBlank { "webauth" }
        if (value.length > 64) return null
        val parts = value.split('+').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any { it !in SOURCE_TOKENS }) return null
        return SOURCE_TOKENS.filter { it in parts }.joinToString("+")
    }

    fun withSource(current: String, token: String): String =
        normaliseSource(if (current.isBlank()) token else "$current+$token") ?: token

    private const val MASK_PREFIX = "•••• ••• "

    /** Keep only the last three digits of a phone number, whatever the caller sent. */
    fun maskNumber(value: String?): String {
        val raw = value?.trim().orEmpty()
        if (raw.isBlank() || raw.length > 40 || raw.any { it.code < 0x20 || it.code == 0x7f }) return ""
        val digits = raw.filter { it.isDigit() }
        if (digits.length < 3) return ""
        return MASK_PREFIX + digits.takeLast(3)
    }

    val ALLOWED_VIA = setOf("webauth", "comsend", "server")

    fun isPackageAllowed(packageName: String?, certSha256: String?, debugBuild: Boolean): Boolean {
        val pkg = packageName?.trim().orEmpty()
        val allowed = ALLOWED_PACKAGES[pkg] ?: return false
        if (debugBuild) return true
        val cert = normaliseCert(certSha256) ?: return false
        return cert in allowed
    }

    fun normaliseCert(value: String?): String? {
        val hex = value?.replace(":", "")?.replace(" ", "")?.uppercase(Locale.US).orEmpty()
        return hex.takeIf { it.length == 64 && it.all { c -> c in "0123456789ABCDEF" } }
    }

    fun isServiceAllowed(service: String?): Boolean =
        service == "comsend" || service == "university"

    fun cleanText(value: String, max: Int): String {
        val trimmed = value.trim()
        if (trimmed.length > max) throw IllegalArgumentException("field too long")
        if (trimmed.any { it.code < 0x20 || it.code == 0x7f }) {
            throw IllegalArgumentException("control character")
        }
        return trimmed
    }

    fun cleanEmail(value: String): String {
        val trimmed = value.trim().lowercase(Locale.US)
        if (trimmed.isBlank()) return ""
        if (trimmed.length > 254 || trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            throw IllegalArgumentException("invalid email")
        }
        val at = trimmed.indexOf('@')
        if (at <= 0 || at != trimmed.lastIndexOf('@') || at == trimmed.lastIndex) {
            throw IllegalArgumentException("invalid email")
        }
        return trimmed
    }
}
