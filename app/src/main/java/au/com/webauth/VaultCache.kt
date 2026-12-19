package au.com.webauth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Device-bound encrypted cache of the last synced vault items.
 *
 * v2 adds a vault-key-derived inner layer, so compromising the Keystore key alone is not
 * enough to read the cache. Legacy v1 (Keystore-only) entries remain readable once, then
 * are replaced by the next save.
 */
class VaultCacheException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

class VaultCache(context: Context) {
    private val prefs = context.getSharedPreferences("webauth_vault_cache", Context.MODE_PRIVATE)

    fun save(items: List<VaultItem>, vaultKey: ByteArray) {
        LegacyVaultSource.mutate { saveLocked(items, vaultKey) }
    }

    private fun saveLocked(items: List<VaultItem>, vaultKey: ByteArray) {
        require(vaultKey.size == 32) { "Vault key must be 32 bytes." }
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("type", item.type)
                    .put("title", item.title)
                    .put("username", item.username)
                    .put("password", item.password)
                    .put("url", item.url)
                    .put("notes", item.notes)
                    .put("version", item.version)
                    .put("folder", item.folder)
            )
        }
        val cacheKey = VaultCrypto.deriveCacheKey(vaultKey)
        val payload = try {
            "v2:" + encryptInner(array.toString(), cacheKey)
        } finally {
            cacheKey.fill(0)
        }
        prefs.edit().putString(KEY_CACHE, encryptOuter(payload)).apply()
    }

    fun load(vaultKey: ByteArray? = null): List<VaultItem> = readItems(vaultKey, rewriteLegacy = true)

    /**
     * Genuinely read-only reader for migration (D-37): never rewrites a legacy
     * v1 cache entry back to v2 and never writes preferences.
     */
    fun loadReadOnly(vaultKey: ByteArray? = null): List<VaultItem> =
        readItems(vaultKey, rewriteLegacy = false)

    private fun readItems(vaultKey: ByteArray?, rewriteLegacy: Boolean): List<VaultItem> {
        // A locked vault has no key and gets no cache. The old Keystore-only
        // fallback is deliberately removed so a null session cannot read or
        // write weaker cache entries.
        if (vaultKey == null) return emptyList()
        val raw = prefs.getString(KEY_CACHE, null) ?: return emptyList()
        val (legacy, items) = try {
            val outer = decryptOuter(raw)
            val isLegacy = !outer.startsWith("v2:")
            val json = if (isLegacy) {
                outer
            } else {
                val cacheKey = VaultCrypto.deriveCacheKey(vaultKey)
                try {
                    decryptInner(outer.removePrefix("v2:"), cacheKey)
                } finally {
                    cacheKey.fill(0)
                }
            }
            val array = JSONArray(json)
            isLegacy to (0 until array.length()).map { index ->
                val obj = array.getJSONObject(index)
                VaultItem(
                    id = obj.getString("id"),
                    type = obj.optString("type", "login"),
                    title = obj.optString("title"),
                    username = obj.optString("username"),
                    password = obj.optString("password"),
                    url = obj.optString("url"),
                    notes = obj.optString("notes"),
                    version = obj.optInt("version"),
                    folder = obj.optString("folder", "Firm"),
                )
            }
        } catch (exc: Exception) {
            throw VaultCacheException(
                "The saved local vault cache could not be read. Your items are safe on the server; sync will rebuild it.",
                exc,
            )
        }
        // Migrate legacy entries after a successful read. A migration write
        // failure must not discard the items that decrypted successfully.
        // The migration reader disables this rewrite (D-37).
        if (legacy && rewriteLegacy) runCatching { save(items, vaultKey) }
        return items
    }

    /** True when a legacy cache value exists, even if it is corrupt or empty. */
    fun hasStoredCache(): Boolean = prefs.contains(KEY_CACHE)

    fun clear() {
        LegacyVaultSource.mutate { prefs.edit().clear().apply() }
    }

    /**
     * Durable cleanup with a verified result (D-36): returns true only when the
     * committed preferences no longer contain the legacy cache value.
     */
    fun clearDurably(): Boolean = LegacyVaultSource.mutate {
        val committed = prefs.edit().clear().commit()
        committed && !prefs.contains(KEY_CACHE)
    }

    private fun encryptOuter(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return pack(cipher, value.toByteArray(Charsets.UTF_8))
    }

    private fun decryptOuter(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val (nonce, ciphertext) = unpack(value)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, nonce))
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }

    private fun encryptInner(value: String, keyBytes: ByteArray): String {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
        return pack(cipher, value.toByteArray(Charsets.UTF_8))
    }

    private fun decryptInner(value: String, keyBytes: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val (nonce, ciphertext) = unpack(value)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }

    private fun pack(cipher: Cipher, plaintext: ByteArray): String {
        val nonce = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val packed = ByteArray(nonce.size + ciphertext.size)
        System.arraycopy(nonce, 0, packed, 0, nonce.size)
        System.arraycopy(ciphertext, 0, packed, nonce.size, ciphertext.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun unpack(value: String): Pair<ByteArray, ByteArray> {
        val packed = Base64.decode(value, Base64.NO_WRAP)
        require(packed.size > 13)
        return packed.copyOfRange(0, 12) to packed.copyOfRange(12, packed.size)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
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
        private const val ALIAS = "webauth_vault_cache_key"
        private const val KEY_CACHE = "items"
    }
}
