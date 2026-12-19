package au.com.webauth.data

import au.com.webauth.VaultCache
import au.com.webauth.VaultCacheException
import au.com.webauth.VaultCrypto
import au.com.webauth.VaultItem
import au.com.webauth.VaultPrefs
import au.com.webauth.consistency.OperationScope
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Legacy SharedPreferences metadata captured before migrating the encrypted
 * cache into the Room transactional store. Values mirror the keys previously
 * stored in `webauth_vault`.
 */
data class LegacyVaultMetadata(
    val knownItemIds: Set<String> = emptySet(),
    val itemVersions: Map<String, Int> = emptyMap(),
    val itemLiveVersions: Map<String, Int> = emptyMap(),
    val itemFormatsV2: Map<String, Boolean> = emptyMap(),
    val vaultEpoch: Int = 0,
)

/**
 * Immutable input to a migration attempt: decrypted legacy cache items and the
 * metadata that accompanied them. The legacy cache itself is never modified by
 * migration.
 */
data class LegacyVaultSnapshot(
    val items: List<VaultItem>,
    val metadata: LegacyVaultMetadata = LegacyVaultMetadata(),
)

/**
 * Deterministic account/vault identity for the consistency store.
 *
 * The vault id is bound to the vault key: rotating the vault key changes the id,
 * so records written under the old key can never be read under the new one and
 * pending operations from a rotated vault cannot be reused.
 */
object VaultScopeIdentity {
    private const val DOMAIN = "webauth-vault-scope-v1"

    fun forVault(email: String?, vaultKey: ByteArray): OperationScope? {
        val account = email?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        if (vaultKey.size != 32) return null
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(DOMAIN.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(account.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(vaultKey)
        val vaultId = "vk1:" + digest.digest().joinToString("") { "%02x".format(it) }
        return OperationScope(account, vaultId)
    }
}

object LegacyMigrationMetadata {
    const val MIGRATION_VERIFIED = "migration_verified"
    const val MIGRATION_VERSION = "migration_version"
    const val MIGRATION_ITEM_COUNT = "migration_item_count"
    const val KNOWN_ITEM_IDS = "known_item_ids"
    const val ITEM_VERSIONS = "item_versions"
    const val ITEM_LIVE_VERSIONS = "item_live_versions"
    const val ITEM_FORMATS_V2 = "item_formats_v2"
    const val VAULT_EPOCH = "vault_epoch"
    const val CURRENT_VERSION = "1"
}

/** Deterministic JSON codec for the metadata rows imported with a migration. */
object LegacyMetadataCodec {
    fun encodeMetadata(metadata: LegacyVaultMetadata): Map<String, String> = mapOf(
        LegacyMigrationMetadata.KNOWN_ITEM_IDS to encodeStringSet(metadata.knownItemIds),
        LegacyMigrationMetadata.ITEM_VERSIONS to encodeIntMap(metadata.itemVersions),
        LegacyMigrationMetadata.ITEM_LIVE_VERSIONS to encodeIntMap(metadata.itemLiveVersions),
        LegacyMigrationMetadata.ITEM_FORMATS_V2 to encodeBooleanMap(metadata.itemFormatsV2),
        LegacyMigrationMetadata.VAULT_EPOCH to metadata.vaultEpoch.toString(),
    )

    fun encodeStringSet(values: Set<String>): String =
        JSONArray(values.toList().sorted()).toString()

    fun encodeIntMap(values: Map<String, Int>): String {
        val obj = JSONObject()
        values.toSortedMap().forEach { (key, value) -> obj.put(key, value) }
        return obj.toString()
    }

    fun encodeBooleanMap(values: Map<String, Boolean>): String {
        val obj = JSONObject()
        values.toSortedMap().forEach { (key, value) -> obj.put(key, value) }
        return obj.toString()
    }

    fun decodeStringSet(raw: String?): Set<String> = try {
        val array = JSONArray(raw ?: "[]")
        (0 until array.length())
            .mapNotNull { index -> array.optString(index, "").takeIf(String::isNotBlank) }
            .toSet()
    } catch (_: Exception) {
        emptySet()
    }

    fun decodeIntMap(raw: String?): Map<String, Int> = try {
        val obj = JSONObject(raw ?: "{}")
        val out = LinkedHashMap<String, Int>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = obj.optInt(key, 0)
        }
        out.toSortedMap()
    } catch (_: Exception) {
        emptyMap()
    }

    fun decodeBooleanMap(raw: String?): Map<String, Boolean> = try {
        val obj = JSONObject(raw ?: "{}")
        val out = LinkedHashMap<String, Boolean>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = obj.optBoolean(key, false)
        }
        out.toSortedMap()
    } catch (_: Exception) {
        emptyMap()
    }
}

/**
 * Local at-rest encoding for vault items stored in Room. The entity holds only
 * ciphertext and nonce; plaintext fields never appear in a column.
 *
 * `format` is the local item encoding version (2 = VaultCrypto v2 item
 * encryption), independent of the server item format imported into metadata.
 */
object VaultItemCodec {
    const val LOCAL_FORMAT = 2

    fun encrypt(item: VaultItem, vaultKey: ByteArray): Pair<String, String> {
        val encrypted = VaultCrypto.encryptItem(vaultKey, item.id, item.type, item.version, item.toJson())
        return VaultCrypto.b64(encrypted.ciphertext) to VaultCrypto.b64(encrypted.nonce)
    }

    fun decode(entity: VaultItemEntity, vaultKey: ByteArray): VaultItem {
        require(entity.format == LOCAL_FORMAT) {
            "Unsupported local vault item format ${entity.format}"
        }
        val decrypted = VaultCrypto.decryptItemWithFormat(
            vaultKey,
            entity.itemId,
            entity.type,
            entity.version,
            VaultCrypto.unb64(entity.ciphertext),
            VaultCrypto.unb64(entity.nonce),
            allowLegacyV1 = false,
        )
        require(decrypted.format == LOCAL_FORMAT) {
            "Stored vault item was authenticated as format ${decrypted.format}"
        }
        return VaultItem.fromJson(entity.itemId, entity.version, decrypted.plaintext)
    }
}

/** Snapshot of the legacy preference metadata tracked alongside the cache. */
fun VaultPrefs.legacyMetadata(): LegacyVaultMetadata = LegacyVaultMetadata(
    knownItemIds = knownItemIds(),
    itemVersions = itemVersions(),
    itemLiveVersions = itemLiveVersions(),
    itemFormatsV2 = itemFormatsV2(),
    vaultEpoch = vaultEpoch,
)

sealed interface MigrationCheck {
    /** No account identity yet; the caller continues on the legacy path. */
    data object Skipped : MigrationCheck
    data object AlreadyVerified : MigrationCheck
    data class Verified(val itemCount: Int) : MigrationCheck
    data class Failed(val detail: String) : MigrationCheck
}

/**
 * Startup coordinator for the one-way cache migration. It never modifies the
 * legacy store: migration writes only to Room, and the old cache is retained
 * as a rollback copy until a separate, retryable cleanup is invoked after the
 * verified marker exists.
 */
class LegacyVaultMigrationCoordinator(
    private val repository: VaultRepository,
    private val cache: VaultCache,
    private val prefs: VaultPrefs,
) {
    suspend fun ensureMigrated(vaultKey: ByteArray): MigrationCheck {
        val scope = VaultScopeIdentity.forVault(prefs.email, vaultKey) ?: return MigrationCheck.Skipped
        try {
            if (repository.migrationVerified(scope)) return MigrationCheck.AlreadyVerified
            val items = if (cache.hasStoredCache()) cache.load(vaultKey) else emptyList()
            val snapshot = LegacyVaultSnapshot(items, prefs.legacyMetadata())
            return when (val result = repository.migrateLegacySnapshot(scope, vaultKey, snapshot)) {
                is VaultRepository.MigrationResult.Completed ->
                    MigrationCheck.Verified(result.itemCount)
                VaultRepository.MigrationResult.AlreadyMigrated ->
                    MigrationCheck.AlreadyVerified
                is VaultRepository.MigrationResult.InvalidSnapshot ->
                    MigrationCheck.Failed(result.detail)
                is VaultRepository.MigrationResult.VerificationFailed ->
                    MigrationCheck.Failed(result.detail)
                is VaultRepository.MigrationResult.PersistenceFailed ->
                    MigrationCheck.Failed(result.error.message ?: "Local consistency store could not be written.")
            }
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: VaultCacheException) {
            // Corrupt legacy cache: leave it untouched for the existing cache
            // error path and do not mark migration verified.
            return MigrationCheck.Failed(exc.message ?: "The saved local vault cache could not be read.")
        } catch (exc: Exception) {
            return MigrationCheck.Failed(exc.message ?: "Local consistency store migration failed.")
        }
    }
}
