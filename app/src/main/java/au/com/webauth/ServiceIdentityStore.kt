package au.com.webauth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local cache of the identity WebAuth is willing to share, plus the last Signal
 * state a companion reported. It contains no vault material and no secret.
 *
 * P-13 (2026-12-03): the personal fields (identity JSON, email, Signal state) are
 * encrypted at rest with a non-exportable AndroidKeyStore AES-GCM key, the same
 * pattern VaultPrefs uses for the device token. Plaintext values written by
 * earlier builds are re-encrypted the first time they are read. If the Keystore
 * cannot encrypt, the personal fields are not persisted at all.
 */
class ServiceIdentityStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): ServiceIdentity =
        ServiceIdentity.fromStorage(readSecret(KEY_IDENTITY)) ?: ServiceIdentity()

    fun save(identity: ServiceIdentity) {
        writeSecret(KEY_IDENTITY, identity.toStorageJson())
    }

    fun mergeComsendFields(fields: JSONObject?): ServiceIdentity {
        if (fields == null) return load()
        val merged = load().mergeMissing(fields)
        save(merged)
        return merged
    }

    fun toComsendJson(): String {
        val identity = load()
        val effective = if (identity.updatedAt > 0L) {
            identity
        } else {
            identity.copy(updatedAt = lastProfileRefreshAt().takeIf { it > 0L } ?: System.currentTimeMillis())
        }
        return effective.toComsendJson()
    }

    /**
     * The document service's identity block is derived from the IJS practitioner
     * mirror. It is a stronger source than a self-typed Comsend name, so verified
     * document fields replace local values; blank document fields do not erase.
     */
    fun saveDocumentIdentity(identity: DocumentIdentity?) {
        if (identity == null) return
        val current = load()
        val verified = identity.verified
        // Same limits as every other write, so the record always reads back.
        val docName = ServiceIdentityRules.storedField("name", identity.name)
        val docFirm = ServiceIdentityRules.storedField("firm", identity.firm)
        val docJuris = ServiceIdentityRules.storedField("jurisdiction", identity.juris)
        // A field the document service supplies is no longer self-asserted.
        // Role and admission number never come from documents, so if Comsend
        // filled them they stay marked self-asserted inside a verified record.
        val fromDocuments = buildSet {
            if (docName.isNotBlank()) add("name")
            if (docFirm.isNotBlank()) add("firm")
            if (docJuris.isNotBlank()) add("jurisdiction")
        }
        val next = current.copy(
            email = if (current.email.isBlank()) readSecret(KEY_EMAIL).orEmpty() else current.email,
            name = docName.ifBlank { current.name },
            firm = docFirm.ifBlank { current.firm },
            jurisdiction = docJuris.ifBlank { current.jurisdiction },
            verified = verified,
            verificationLevel = if (verified) "practitioner_verified" else "unverified",
            source = ServiceIdentityRules.withSource(
                if (current.source == "webauth") "" else current.source,
                "documents",
            ),
            updatedAt = System.currentTimeMillis(),
            selfAsserted = current.selfAsserted - fromDocuments,
        )
        save(next)
        noteProfileRefresh(System.currentTimeMillis())
    }

    fun noteEmail(email: String?) {
        if (email.isNullOrBlank()) return
        writeSecret(KEY_EMAIL, email.trim().lowercase(Locale.US))
    }

    fun lastProfileRefreshAt(): Long = prefs.getLong(KEY_PROFILE_REFRESH, 0L)

    fun noteProfileRefresh(at: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_PROFILE_REFRESH, at).apply()
    }

    fun isProfileStale(now: Long = System.currentTimeMillis()): Boolean {
        val last = lastProfileRefreshAt()
        return last <= 0L || now - last > PROFILE_REFRESH_MS
    }

    fun saveSignalState(raw: String?): Boolean {
        if (raw.isNullOrBlank() || raw.length > 4_096) return false
        return try {
            val o = JSONObject(raw)
            if (o.optInt("v", 0) != 1) return false
            if (o.optString("service") != "comsend") return false
            if (o.optString("kind") != "signal") return false
            // Keep only the fields WebAuth displays; never store unknown payload.
            val safe = JSONObject()
                .put("v", 1)
                .put("service", "comsend")
                .put("kind", "signal")
                .put("linked", o.optBoolean("linked", false))
                .put(
                    "linked_via",
                    o.optString("linked_via", "").trim().lowercase(Locale.US)
                        .takeIf { it in ServiceIdentityRules.ALLOWED_VIA }.orEmpty(),
                )
                // Re-mask here too: WebAuth must never store a raw number, even if
                // a caller sends one.
                .put("number_masked", ServiceIdentityRules.maskNumber(o.optString("number_masked", "")))
                .put("linked_at", o.optLong("linked_at", 0L))
                .put("last_sync", o.optLong("last_sync", 0L))
            if (!writeSecret(KEY_SIGNAL, safe.toString())) return false
            prefs.edit().putLong(KEY_SIGNAL_AT, System.currentTimeMillis()).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun signalState(): JSONObject? = try {
        readSecret(KEY_SIGNAL)?.let { JSONObject(it) }
    } catch (_: Exception) {
        null
    }

    fun signalUpdatedAt(): Long = prefs.getLong(KEY_SIGNAL_AT, 0L)

    fun signalSummary(): String {
        val o = signalState() ?: return "Not linked yet"
        if (!o.optBoolean("linked", false)) return "Not linked yet"
        val via = o.optString("linked_via", "")
        val number = o.optString("number_masked", "")
        return buildString {
            append("Linked")
            if (via == "webauth") append(" · via WebAuth")
            if (via == "comsend") append(" · via Comsend")
            if (number.isNotBlank()) append(" · ").append(number)
        }
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /** Encrypts [value] under the Keystore key. Returns false (and stores nothing) if it cannot. */
    private fun writeSecret(key: String, value: String): Boolean {
        val sealed = encrypt(value)
        if (sealed == null) {
            prefs.edit().remove(key).apply()
            return false
        }
        prefs.edit().putString(key, sealed).apply()
        return true
    }

    /** Reads an encrypted value; migrates a legacy plaintext value on first read. */
    private fun readSecret(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        if (raw.startsWith(ENC_PREFIX)) return decrypt(raw.removePrefix(ENC_PREFIX))
        // Written by an earlier build in plaintext: re-encrypt (or drop) it now.
        writeSecret(key, raw)
        return raw
    }

    private fun encrypt(value: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val nonce = cipher.iv
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        ENC_PREFIX + Base64.encodeToString(nonce + ct, Base64.NO_WRAP)
    } catch (_: Exception) {
        null
    }

    private fun decrypt(value: String): String? = try {
        val packed = Base64.decode(value, Base64.NO_WRAP)
        if (packed.size < 13) null else {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
            cipher.doFinal(packed.copyOfRange(12, packed.size)).toString(Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS = "webauth_service_identity"
        private const val KEY_IDENTITY = "identity_json"
        private const val KEY_EMAIL = "email"
        private const val KEY_PROFILE_REFRESH = "profile_refresh_at"
        private const val KEY_SIGNAL = "signal_json"
        private const val KEY_SIGNAL_AT = "signal_at"
        private const val PROFILE_REFRESH_MS = 6L * 60 * 60 * 1000
        private const val KEY_ALIAS = "webauth_service_identity_key"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val ENC_PREFIX = "v2:"

        fun fromDocuments(email: String?, identity: DocumentIdentity?): ServiceIdentity {
            val documents = identity
            return ServiceIdentity(
                email = email.orEmpty().lowercase(Locale.US),
                name = documents?.name.orEmpty(),
                firm = documents?.firm.orEmpty(),
                jurisdiction = documents?.juris.orEmpty().uppercase(Locale.US),
                verified = documents?.verified == true,
                verificationLevel = if (documents?.verified == true) "practitioner_verified" else "unverified",
                source = "documents",
                updatedAt = System.currentTimeMillis(),
            )
        }
    }
}
