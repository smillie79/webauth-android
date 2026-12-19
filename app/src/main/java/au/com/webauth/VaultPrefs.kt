package au.com.webauth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import au.com.webauth.data.LegacyVaultMetadataRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class VaultPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("webauth_vault", Context.MODE_PRIVATE)

    var deviceToken: String?
        get() = prefs.getString(KEY_TOKEN, null)?.let { decrypt(it) }
            ?: if (deviceId > 0) "signed-device" else null
        set(value) {
            if (value == null) prefs.edit().remove(KEY_TOKEN).apply()
            else prefs.edit().putString(KEY_TOKEN, encrypt(value)).apply()
        }

    var deviceId: Int
        get() = prefs.getInt(KEY_DEVICE_ID, 0)
        set(value) = prefs.edit().putInt(KEY_DEVICE_ID, value).apply()

    var deviceKeyRegistered: Boolean
        get() = prefs.getBoolean(KEY_DEVICE_REGISTERED, false)
        set(value) = prefs.edit().putBoolean(KEY_DEVICE_REGISTERED, value).apply()

    var email: String?
        get() = prefs.getString(KEY_EMAIL, null)
        set(value) = prefs.edit().putString(KEY_EMAIL, value).apply()

    var kdfSalt: String?
        get() = prefs.getString(KEY_SALT, null)
        set(value) = prefs.edit().putString(KEY_SALT, value).apply()

    var biometricEnabled: Boolean
        get() = prefs.getBoolean(KEY_BIOMETRIC_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, value).apply()

    var biometricCiphertext: String?
        get() = prefs.getString(KEY_BIOMETRIC_CIPHERTEXT, null)
        set(value) = prefs.edit().putString(KEY_BIOMETRIC_CIPHERTEXT, value).apply()

    var biometricNonce: String?
        get() = prefs.getString(KEY_BIOMETRIC_NONCE, null)
        set(value) = prefs.edit().putString(KEY_BIOMETRIC_NONCE, value).apply()

    var hasRecovery: Boolean
        get() = prefs.getBoolean(KEY_HAS_RECOVERY, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_RECOVERY, value).apply()

    var recoveryCreatedAt: String?
        get() = prefs.getString(KEY_RECOVERY_CREATED_AT, null)
        set(value) = prefs.edit().putString(KEY_RECOVERY_CREATED_AT, value).apply()

    var recoveryNudgeShown: Boolean
        get() = prefs.getBoolean(KEY_RECOVERY_NUDGE_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_RECOVERY_NUDGE_SHOWN, value).apply()

    var lockTimeoutMinutes: Int
        get() = prefs.getInt(KEY_LOCK_TIMEOUT, 5)
        set(value) = prefs.edit().putInt(KEY_LOCK_TIMEOUT, value).apply()

    var kdfMemory: Int
        get() = prefs.getInt(KEY_MEMORY, 65_536)
        set(value) = prefs.edit().putInt(KEY_MEMORY, value).apply()

    var kdfIterations: Int
        get() = prefs.getInt(KEY_ITERATIONS, 3)
        set(value) = prefs.edit().putInt(KEY_ITERATIONS, value).apply()

    var kdfParallelism: Int
        get() = prefs.getInt(KEY_PARALLELISM, 1)
        set(value) = prefs.edit().putInt(KEY_PARALLELISM, value).apply()

    fun kdfConfig(): KdfConfig? {
        val salt = kdfSalt ?: return null
        return KdfConfig(
            salt = Base64.decode(salt, Base64.NO_WRAP),
            memoryKib = kdfMemory,
            iterations = kdfIterations,
            parallelism = kdfParallelism,
        )
    }



    fun knownItemIds(): Set<String> =
        (knownItemIdsResult() as? MetadataReadResult.Valid)?.value ?: emptySet()

    /** Strict reader: Absent vs Valid vs Corrupt (D-34). */
    fun knownItemIdsResult(): MetadataReadResult<Set<String>> {
        val raw = prefs.getString(KEY_KNOWN_ITEM_IDS, null)
            ?: return MetadataReadResult.Absent
        return try {
            val array = org.json.JSONArray(raw)
            val out = HashSet<String>()
            for (index in 0 until array.length()) {
                val value = array.optString(index, "")
                if (value.isNotBlank()) out.add(value)
            }
            MetadataReadResult.Valid(out)
        } catch (exc: Exception) {
            MetadataReadResult.Corrupt("$KEY_KNOWN_ITEM_IDS: ${exc.message ?: "invalid JSON"}")
        }
    }

    fun noteKnownItemIds(ids: Collection<String>) {
        LegacyVaultSource.mutate {
            prefs.edit().putString(KEY_KNOWN_ITEM_IDS, org.json.JSONArray(ids.toList()).toString()).apply()
        }
    }

    /** D-53: non-blocking variant for screen callers. */
    suspend fun noteKnownItemIdsSuspending(ids: Collection<String>) =
        withContext(Dispatchers.IO) { noteKnownItemIds(ids) }

    private fun readJsonObject(key: String): org.json.JSONObject = try {
        org.json.JSONObject(prefs.getString(key, "{}") ?: "{}")
    } catch (_: Exception) {
        org.json.JSONObject()
    }

    fun itemVersionHighWater(itemId: String): Int = readJsonObject(KEY_ITEM_VERSIONS).optInt(itemId, 0)

    fun noteItemVersion(itemId: String, version: Int) {
        if (version <= itemVersionHighWater(itemId)) return
        LegacyVaultSource.mutate {
            val obj = readJsonObject(KEY_ITEM_VERSIONS)
            if (version > obj.optInt(itemId, 0)) {
                obj.put(itemId, version)
                prefs.edit().putString(KEY_ITEM_VERSIONS, obj.toString()).apply()
            }
        }
    }

    /** Highest version this device has successfully decrypted as a live item. */
    fun itemLiveVersion(itemId: String): Int = readJsonObject(KEY_ITEM_LIVE_VERSIONS).optInt(itemId, 0)

    fun noteItemLiveVersion(itemId: String, version: Int) {
        if (version <= itemLiveVersion(itemId)) return
        LegacyVaultSource.mutate {
            val obj = readJsonObject(KEY_ITEM_LIVE_VERSIONS)
            if (version > obj.optInt(itemId, 0)) {
                obj.put(itemId, version)
                prefs.edit().putString(KEY_ITEM_LIVE_VERSIONS, obj.toString()).apply()
            }
        }
    }

    /**
     * D-49: record an accepted live item version in ONE legacy gate acquisition
     * and one SharedPreferences editor commit. The high-water version, live
     * version and format flag can never be left half-updated by a process kill
     * or interruption between separate reads/writes.
     */
    fun noteItemAcceptedVersion(itemId: String, version: Int, formatV2: Boolean) {
        LegacyVaultSource.mutate {
            val versions = readJsonObject(KEY_ITEM_VERSIONS)
            val live = readJsonObject(KEY_ITEM_LIVE_VERSIONS)
            val formats = readJsonObject(KEY_ITEM_FORMATS)
            var changed = false
            if (version > versions.optInt(itemId, 0)) {
                versions.put(itemId, version)
                changed = true
            }
            if (version > live.optInt(itemId, 0)) {
                live.put(itemId, version)
                changed = true
            }
            if (formatV2 && !formats.optBoolean(itemId, false)) {
                formats.put(itemId, true)
                changed = true
            }
            if (!changed) return@mutate
            prefs.edit()
                .putString(KEY_ITEM_VERSIONS, versions.toString())
                .putString(KEY_ITEM_LIVE_VERSIONS, live.toString())
                .putString(KEY_ITEM_FORMATS, formats.toString())
                .apply()
        }
    }

    /** D-49: explicit authenticated deletion evidence, never inferred from version differences. */
    fun itemDeletedVersion(itemId: String): Int =
        readJsonObject(KEY_ITEM_DELETED_VERSIONS).optInt(itemId, 0)

    /**
     * Record an authenticated tombstone (or server-confirmed deletion) version
     * and its high-water mark together under one gate and one editor commit.
     */
    fun noteItemTombstone(itemId: String, version: Int) {
        LegacyVaultSource.mutate {
            val versions = readJsonObject(KEY_ITEM_VERSIONS)
            val deleted = readJsonObject(KEY_ITEM_DELETED_VERSIONS)
            var changed = false
            if (version > versions.optInt(itemId, 0)) {
                versions.put(itemId, version)
                changed = true
            }
            if (version > deleted.optInt(itemId, 0)) {
                deleted.put(itemId, version)
                changed = true
            }
            if (!changed) return@mutate
            prefs.edit()
                .putString(KEY_ITEM_VERSIONS, versions.toString())
                .putString(KEY_ITEM_DELETED_VERSIONS, deleted.toString())
                .apply()
        }
    }

    fun itemFormatIsV2(itemId: String): Boolean = readJsonObject(KEY_ITEM_FORMATS).optBoolean(itemId, false)

    fun noteItemFormatV2(itemId: String) {
        if (itemFormatIsV2(itemId)) return
        LegacyVaultSource.mutate {
            val obj = readJsonObject(KEY_ITEM_FORMATS)
            if (!obj.optBoolean(itemId, false)) {
                obj.put(itemId, true)
                prefs.edit().putString(KEY_ITEM_FORMATS, obj.toString()).apply()
            }
        }
    }

    /** Convenience snapshots for non-migration callers; migration uses the strict Result readers. */
    fun itemVersions(): Map<String, Int> =
        (itemVersionsResult() as? MetadataReadResult.Valid)?.value ?: emptyMap()

    fun itemLiveVersions(): Map<String, Int> =
        (itemLiveVersionsResult() as? MetadataReadResult.Valid)?.value ?: emptyMap()

    fun itemDeletedVersions(): Map<String, Int> =
        (itemDeletedVersionsResult() as? MetadataReadResult.Valid)?.value ?: emptyMap()

    fun itemFormatsV2(): Map<String, Boolean> =
        (itemFormatsV2Result() as? MetadataReadResult.Valid)?.value ?: emptyMap()

    fun itemVersionsResult(): MetadataReadResult<Map<String, Int>> = readIntMapResult(KEY_ITEM_VERSIONS)

    fun itemLiveVersionsResult(): MetadataReadResult<Map<String, Int>> = readIntMapResult(KEY_ITEM_LIVE_VERSIONS)

    fun itemDeletedVersionsResult(): MetadataReadResult<Map<String, Int>> =
        readIntMapResult(KEY_ITEM_DELETED_VERSIONS)

    fun itemFormatsV2Result(): MetadataReadResult<Map<String, Boolean>> {
        val raw = prefs.getString(KEY_ITEM_FORMATS, null)
            ?: return MetadataReadResult.Absent
        return try {
            val obj = org.json.JSONObject(raw)
            val out = LinkedHashMap<String, Boolean>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val value = obj.get(name)
                if (value !is Boolean) {
                    return MetadataReadResult.Corrupt("$KEY_ITEM_FORMATS.$name is not a boolean")
                }
                out[name] = value
            }
            MetadataReadResult.Valid(out.toSortedMap())
        } catch (exc: Exception) {
            MetadataReadResult.Corrupt("$KEY_ITEM_FORMATS: ${exc.message ?: "invalid JSON"}")
        }
    }

    private fun readIntMapResult(key: String): MetadataReadResult<Map<String, Int>> {
        val raw = prefs.getString(key, null)
            ?: return MetadataReadResult.Absent
        return try {
            val obj = org.json.JSONObject(raw)
            val out = LinkedHashMap<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val value = obj.get(name)
                if (value !is Number) {
                    return MetadataReadResult.Corrupt("$key.$name is not a number")
                }
                out[name] = value.toInt()
            }
            MetadataReadResult.Valid(out.toSortedMap())
        } catch (exc: Exception) {
            MetadataReadResult.Corrupt("$key: ${exc.message ?: "invalid JSON"}")
        }
    }

    fun vaultEpochResult(): MetadataReadResult<Int> =
        if (!prefs.contains(KEY_VAULT_EPOCH)) {
            MetadataReadResult.Absent
        } else {
            MetadataReadResult.Valid(prefs.getInt(KEY_VAULT_EPOCH, 0))
        }

    /** Strict snapshot used by migration (D-34). */
    fun legacyMetadataRead(): LegacyVaultMetadataRead = LegacyVaultMetadataRead(
        knownItemIds = knownItemIdsResult(),
        itemVersions = itemVersionsResult(),
        itemLiveVersions = itemLiveVersionsResult(),
        itemDeletedVersions = itemDeletedVersionsResult(),
        itemFormatsV2 = itemFormatsV2Result(),
        vaultEpoch = vaultEpochResult(),
    )

    var vaultEpoch: Int
        get() = prefs.getInt(KEY_VAULT_EPOCH, 0)
        set(value) = LegacyVaultSource.mutateAccountState {
            prefs.edit().putInt(KEY_VAULT_EPOCH, value).apply()
        }

    /** D-53: non-blocking variant for screen callers. */
    suspend fun setVaultEpochSuspending(value: Int) =
        withContext(Dispatchers.IO) { vaultEpoch = value }

    /**
     * Raise the stored epoch floor. Returns false when the server reports an
     * epoch older than this device has already seen; callers must lock and
     * surface an integrity error instead of accepting the rollback.
     */
    fun adoptVaultEpoch(epoch: Int): Boolean {
        val floor = vaultEpoch
        if (epoch < floor) return false
        if (epoch > floor) vaultEpoch = epoch
        return true
    }

    fun clearBiometricMaterial() {
        prefs.edit()
            .putBoolean(KEY_BIOMETRIC_ENABLED, false)
            .remove(KEY_BIOMETRIC_CIPHERTEXT)
            .remove(KEY_BIOMETRIC_NONCE)
            .apply()
    }

    fun saveKdf(config: KdfConfig) {
        kdfSalt = Base64.encodeToString(config.salt, Base64.NO_WRAP)
        kdfMemory = config.memoryKib
        kdfIterations = config.iterations
        kdfParallelism = config.parallelism
    }

    fun clearPairing() {
        LegacyVaultSource.clear { prefs.edit().clear().apply() }
    }

    /** D-53: non-blocking variant for screen callers. */
    suspend fun clearPairingSuspending() =
        withContext(Dispatchers.IO) { clearPairing() }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val nonce = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(nonce.size + ciphertext.size)
        System.arraycopy(nonce, 0, packed, 0, nonce.size)
        System.arraycopy(ciphertext, 0, packed, nonce.size, ciphertext.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String? {
        return try {
            val packed = Base64.decode(value, Base64.NO_WRAP)
            if (packed.size < 13) {
                null
            } else {
                val nonce = packed.copyOfRange(0, 12)
                val ciphertext = packed.copyOfRange(12, packed.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, nonce))
                cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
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
        private const val ALIAS = "webauth_vault_device_key"
        private const val KEY_TOKEN = "device_token"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_REGISTERED = "device_key_registered"
        private const val KEY_VAULT_EPOCH = "vault_epoch"
        private const val KEY_ITEM_VERSIONS = "item_versions"
        private const val KEY_ITEM_LIVE_VERSIONS = "item_live_versions"
        private const val KEY_ITEM_DELETED_VERSIONS = "item_deleted_versions"
        private const val KEY_ITEM_FORMATS = "item_formats"
        private const val KEY_KNOWN_ITEM_IDS = "known_item_ids"
        private const val KEY_EMAIL = "email"
        private const val KEY_SALT = "kdf_salt"
        private const val KEY_MEMORY = "kdf_memory"
        private const val KEY_ITERATIONS = "kdf_iterations"
        private const val KEY_PARALLELISM = "kdf_parallelism"
        private const val KEY_HAS_RECOVERY = "has_recovery"
        private const val KEY_RECOVERY_CREATED_AT = "recovery_created_at"
        private const val KEY_RECOVERY_NUDGE_SHOWN = "recovery_nudge_shown"
        private const val KEY_LOCK_TIMEOUT = "lock_timeout_minutes"
        private const val KEY_BIOMETRIC_ENABLED = "biometric_enabled"
        private const val KEY_BIOMETRIC_CIPHERTEXT = "biometric_ciphertext"
        private const val KEY_BIOMETRIC_NONCE = "biometric_nonce"
    }
}
