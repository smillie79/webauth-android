package au.com.webauth.data

import au.com.webauth.LegacyVaultSource
import au.com.webauth.MetadataReadResult
import au.com.webauth.VaultCache
import au.com.webauth.VaultCacheException
import au.com.webauth.VaultCrypto
import au.com.webauth.VaultItem
import au.com.webauth.VaultPrefs
import au.com.webauth.consistency.OperationScope
import au.com.webauth.consistency.StorageAuthorityState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Legacy SharedPreferences metadata captured before migrating the encrypted
 * cache into the Room transactional store. Values mirror the keys previously
 * stored in `webauth_vault`. [absentMetadataKeys] records which records were
 * genuinely absent and therefore resolved under the explicit legacy
 * compatibility policy (empty defaults) rather than read as empty.
 */
data class LegacyVaultMetadata(
    val knownItemIds: Set<String> = emptySet(),
    val itemVersions: Map<String, Int> = emptyMap(),
    val itemLiveVersions: Map<String, Int> = emptyMap(),
    /** D-49: explicit authenticated tombstone versions; never inferred from the high-water map. */
    val itemDeletedVersions: Map<String, Int> = emptyMap(),
    val itemFormatsV2: Map<String, Boolean> = emptyMap(),
    val vaultEpoch: Int = 0,
    val absentMetadataKeys: Set<String> = emptySet(),
)

/**
 * Strict view of the legacy metadata records (D-34). Corrupt records are never
 * silently converted to empty maps.
 */
data class LegacyVaultMetadataRead(
    val knownItemIds: MetadataReadResult<Set<String>>,
    val itemVersions: MetadataReadResult<Map<String, Int>>,
    val itemLiveVersions: MetadataReadResult<Map<String, Int>>,
    val itemDeletedVersions: MetadataReadResult<Map<String, Int>>,
    val itemFormatsV2: MetadataReadResult<Map<String, Boolean>>,
    val vaultEpoch: MetadataReadResult<Int>,
) {
    fun corruptReasons(): List<String> = buildList {
        (knownItemIds as? MetadataReadResult.Corrupt)?.let { add(it.reason) }
        (itemVersions as? MetadataReadResult.Corrupt)?.let { add(it.reason) }
        (itemLiveVersions as? MetadataReadResult.Corrupt)?.let { add(it.reason) }
        (itemDeletedVersions as? MetadataReadResult.Corrupt)?.let { add(it.reason) }
        (itemFormatsV2 as? MetadataReadResult.Corrupt)?.let { add(it.reason) }
        (vaultEpoch as? MetadataReadResult.Corrupt)?.let { add(it.reason) }
    }

    /**
     * Returns the metadata using the explicit legacy compatibility policy:
     * Absent records resolve to empty/default values and are recorded in
     * [LegacyVaultMetadata.absentMetadataKeys]; Valid records are preserved;
     * any Corrupt record returns null so migration verification is refused.
     */
    fun toMetadataOrNull(): LegacyVaultMetadata? {
        if (corruptReasons().isNotEmpty()) return null
        val absent = LinkedHashSet<String>()
        fun <T> resolve(
            name: String,
            result: MetadataReadResult<T>,
            default: T,
        ): T = when (result) {
            is MetadataReadResult.Valid -> result.value
            MetadataReadResult.Absent -> {
                absent.add(name)
                default
            }
            is MetadataReadResult.Corrupt -> default
        }
        val known = resolve(LegacyMigrationMetadata.KNOWN_ITEM_IDS, knownItemIds, emptySet())
        val versions = resolve(LegacyMigrationMetadata.ITEM_VERSIONS, itemVersions, emptyMap())
        val live = resolve(LegacyMigrationMetadata.ITEM_LIVE_VERSIONS, itemLiveVersions, emptyMap())
        val deleted = resolve(LegacyMigrationMetadata.ITEM_DELETED_VERSIONS, itemDeletedVersions, emptyMap())
        val formats = resolve(LegacyMigrationMetadata.ITEM_FORMATS_V2, itemFormatsV2, emptyMap())
        val epoch = resolve(LegacyMigrationMetadata.VAULT_EPOCH, vaultEpoch, 0)
        return LegacyVaultMetadata(
            knownItemIds = known,
            itemVersions = versions,
            itemLiveVersions = live,
            itemDeletedVersions = deleted,
            itemFormatsV2 = formats,
            vaultEpoch = epoch,
            absentMetadataKeys = absent,
        )
    }
}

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

    /** Fixed vault id for account-level records (cannot collide with "vk1:" ids). */
    const val SIGNING_VAULT_ID = "signing:v1"

    /**
     * Q-7: scope for the signing journal. Signing belongs to the account (signed
     * documents live on the server under the account), not to a vault key, so
     * signing records survive key rotation and keep protecting against
     * duplicate signatures. Removed only with the account (forgetAccount).
     */
    fun forSigning(email: String?): OperationScope? {
        val account = email?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return OperationScope(account, SIGNING_VAULT_ID)
    }
}

object LegacyMigrationMetadata {
    const val MIGRATION_VERIFIED = "migration_verified"
    const val MIGRATION_VERSION = "migration_version"
    const val MIGRATION_ITEM_COUNT = "migration_item_count"
    const val KNOWN_ITEM_IDS = "known_item_ids"
    const val ITEM_VERSIONS = "item_versions"
    const val ITEM_LIVE_VERSIONS = "item_live_versions"
    /** D-49: only authenticated tombstones (never an inferred high-water difference). */
    const val ITEM_DELETED_VERSIONS = "item_deleted_versions"
    const val ITEM_FORMATS_V2 = "item_formats_v2"
    const val VAULT_EPOCH = "vault_epoch"
    const val ABSENT_METADATA_KEYS = "absent_metadata_keys"
    const val STORAGE_AUTHORITY_STATE = "storage_authority_state"
    const val MIGRATION_SNAPSHOT_DIGEST = "migration_snapshot_digest"
    const val MIGRATION_SOURCE_REVISION = "migration_source_revision"
    const val MIGRATION_PENDING_DIGEST = "migration_pending_digest"
    const val MIGRATION_CUTOVER_DETECTED_AT = "migration_cutover_detected_at"
    /** D-38: JSON array of item ids missing locally without deletion evidence. */
    const val RECONCILIATION_REQUIRED_ITEM_IDS = "reconciliation_required_item_ids"
    const val CURRENT_VERSION = "1"
}

/** Deterministic JSON codec for the metadata rows imported with a migration. */
object LegacyMetadataCodec {
    fun encodeMetadata(metadata: LegacyVaultMetadata): Map<String, String> = mapOf(
        LegacyMigrationMetadata.KNOWN_ITEM_IDS to encodeStringSet(metadata.knownItemIds),
        LegacyMigrationMetadata.ITEM_VERSIONS to encodeIntMap(metadata.itemVersions),
        LegacyMigrationMetadata.ITEM_LIVE_VERSIONS to encodeIntMap(metadata.itemLiveVersions),
        LegacyMigrationMetadata.ITEM_DELETED_VERSIONS to encodeIntMap(metadata.itemDeletedVersions),
        LegacyMigrationMetadata.ITEM_FORMATS_V2 to encodeBooleanMap(metadata.itemFormatsV2),
        LegacyMigrationMetadata.VAULT_EPOCH to metadata.vaultEpoch.toString(),
        LegacyMigrationMetadata.ABSENT_METADATA_KEYS to encodeStringSet(metadata.absentMetadataKeys),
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

    fun decodeStringSet(raw: String?): MetadataReadResult<Set<String>> {
        if (raw == null) return MetadataReadResult.Absent
        return try {
            val array = JSONArray(raw)
            val out = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val value = array.optString(index, "")
                if (value.isNotBlank()) out.add(value)
            }
            MetadataReadResult.Valid(out)
        } catch (exc: Exception) {
            MetadataReadResult.Corrupt("string set: ${exc.message ?: "invalid JSON"}")
        }
    }

    fun decodeIntMap(raw: String?): MetadataReadResult<Map<String, Int>> {
        if (raw == null) return MetadataReadResult.Absent
        return try {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.get(key)
                if (value !is Number) {
                    return MetadataReadResult.Corrupt("int map $key is not a number")
                }
                out[key] = value.toInt()
            }
            MetadataReadResult.Valid(out.toSortedMap())
        } catch (exc: Exception) {
            MetadataReadResult.Corrupt("int map: ${exc.message ?: "invalid JSON"}")
        }
    }

    fun decodeBooleanMap(raw: String?): MetadataReadResult<Map<String, Boolean>> {
        if (raw == null) return MetadataReadResult.Absent
        return try {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, Boolean>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.get(key)
                if (value !is Boolean) {
                    return MetadataReadResult.Corrupt("boolean map $key is not a boolean")
                }
                out[key] = value
            }
            MetadataReadResult.Valid(out.toSortedMap())
        } catch (exc: Exception) {
            MetadataReadResult.Corrupt("boolean map: ${exc.message ?: "invalid JSON"}")
        }
    }
}

/** Deterministic digest of a legacy snapshot; changes when any item or metadata changes (D-32). */
object LegacySnapshotDigest {
    private const val HEADER = "webauth-legacy-snapshot-v1\n"

    fun compute(snapshot: LegacyVaultSnapshot): String {
        val out = StringBuilder(HEADER)
        fun field(name: String, value: String?) {
            val text = value ?: "<null>"
            out.append(name).append('=').append(text.length).append(':').append(text).append('\n')
        }
        snapshot.items.sortedBy { it.id }.forEach { item ->
            field("item.id", item.id)
            field("item.type", item.type)
            field("item.version", item.version.toString())
            field("item.title", item.title)
            field("item.username", item.username)
            field("item.password", item.password)
            field("item.url", item.url)
            field("item.notes", item.notes)
            field("item.folder", item.folder)
        }
        val meta = snapshot.metadata
        field("meta.known", meta.knownItemIds.sorted().joinToString("\u0000"))
        field("meta.versions", meta.itemVersions.toSortedMap().entries.joinToString("\u0000") { "${it.key}=${it.value}" })
        field("meta.live", meta.itemLiveVersions.toSortedMap().entries.joinToString("\u0000") { "${it.key}=${it.value}" })
        field("meta.deleted", meta.itemDeletedVersions.toSortedMap().entries.joinToString("\u0000") { "${it.key}=${it.value}" })
        field("meta.formats", meta.itemFormatsV2.toSortedMap().entries.joinToString("\u0000") { "${it.key}=${it.value}" })
        field("meta.epoch", meta.vaultEpoch.toString())
        field("meta.absent", meta.absentMetadataKeys.sorted().joinToString("\u0000"))
        val digest = MessageDigest.getInstance("SHA-256").digest(out.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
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

sealed interface AuthorityStateResult {
    data class Known(val state: StorageAuthorityState) : AuthorityStateResult
    data object NotStarted : AuthorityStateResult
    data class Corrupt(val raw: String) : AuthorityStateResult
}

sealed interface MigrationCheck {
    /** No account identity yet; the caller continues on the legacy path. */
    data object Skipped : MigrationCheck
    /** No legacy cache exists yet; fresh install waits for first sync (D-33). */
    data object AwaitingInitialSync : MigrationCheck
    /** First snapshot imported and verified; legacy storage is still authoritative. */
    data class SnapshotVerified(val itemCount: Int) : MigrationCheck
    /** Snapshot already verified and the legacy source has not changed since. */
    data object AlreadyVerified : MigrationCheck
    /** Legacy source changed after snapshot verification; final cutover reconciliation is required. */
    data object CutoverPending : MigrationCheck
    /** Room is authoritative; only retirement/cleanup may remain. */
    data class AlreadyAuthoritative(val state: StorageAuthorityState) : MigrationCheck
    data class Failed(val detail: String) : MigrationCheck
}

/**
 * Startup coordinator for the one-way cache migration.
 *
 * Legacy storage remains authoritative throughout snapshot verification and
 * cutover (D-32). The coordinator:
 * - refuses migration on corrupt metadata (D-34);
 * - returns AwaitingInitialSync when no legacy cache exists yet (D-33);
 * - captures cache + metadata under the application-wide legacy source gate and
 *   captures the source revision, retrying if the source changed during commit
 *   (D-35);
 * - uses the read-only cache reader, which never rewrites legacy entries (D-37).
 */
class LegacyVaultMigrationCoordinator(
    private val repository: VaultRepository,
    private val cache: VaultCache,
    private val prefs: VaultPrefs,
    private val maxAttempts: Int = 3,
) {
    private data class CapturedSource(
        val hasStoredCache: Boolean,
        val items: List<VaultItem>,
        val metadataRead: LegacyVaultMetadataRead,
    )

    suspend fun ensureMigrated(vaultKey: ByteArray): MigrationCheck {
        val scope = VaultScopeIdentity.forVault(prefs.email, vaultKey) ?: return MigrationCheck.Skipped
        try {
            repeat(maxAttempts) {
                val authority = repository.authorityState(scope)
                if (authority is AuthorityStateResult.Corrupt) {
                    return MigrationCheck.Failed(
                        "Unrecognised storage authority state '${authority.raw}'.",
                    )
                }
                val state = (authority as? AuthorityStateResult.Known)?.state
                    ?: StorageAuthorityState.NOT_STARTED
                if (state.roomAuthoritative) return MigrationCheck.AlreadyAuthoritative(state)
                if (state == StorageAuthorityState.CUTOVER_PENDING) return MigrationCheck.CutoverPending

                var cacheFailure: VaultCacheException? = null
                val (revision, captured) = LegacyVaultSource.read {
                    val present = cache.hasStoredCache()
                    val items = if (present) {
                        try {
                            cache.loadReadOnly(vaultKey)
                        } catch (exc: VaultCacheException) {
                            cacheFailure = exc
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    CapturedSource(
                        hasStoredCache = present,
                        items = items,
                        metadataRead = prefs.legacyMetadataRead(),
                    )
                }
                cacheFailure?.let {
                    return MigrationCheck.Failed(
                        it.message ?: "The saved local vault cache could not be read.",
                    )
                }
                if (!captured.hasStoredCache) {
                    return if (state == StorageAuthorityState.NOT_STARTED ||
                        state == StorageAuthorityState.IMPORTING
                    ) {
                        MigrationCheck.AwaitingInitialSync
                    } else {
                        MigrationCheck.Failed("Legacy cache is missing while storage state is $state.")
                    }
                }
                val metadata = captured.metadataRead.toMetadataOrNull()
                    ?: return MigrationCheck.Failed(
                        "Legacy metadata is corrupt: " +
                            captured.metadataRead.corruptReasons().joinToString("; "),
                    )
                val snapshot = LegacyVaultSnapshot(captured.items, metadata)
                val result = repository.migrateLegacySnapshot(scope, vaultKey, snapshot, revision)
                if (LegacyVaultSource.currentRevision() != revision) {
                    // The legacy source changed while the Room transaction ran;
                    // retry from a fresh, consistent capture (D-35).
                    return@repeat
                }
                return when (result) {
                    is VaultRepository.MigrationResult.Completed ->
                        MigrationCheck.SnapshotVerified(result.itemCount)
                    VaultRepository.MigrationResult.AlreadyVerified ->
                        MigrationCheck.AlreadyVerified
                    is VaultRepository.MigrationResult.CutoverPending ->
                        MigrationCheck.CutoverPending
                    VaultRepository.MigrationResult.AlreadyAuthoritative ->
                        MigrationCheck.AlreadyAuthoritative(state)
                    VaultRepository.MigrationResult.SourceChanged ->
                        return@repeat
                    is VaultRepository.MigrationResult.InvalidSnapshot ->
                        MigrationCheck.Failed(result.detail)
                    is VaultRepository.MigrationResult.VerificationFailed ->
                        MigrationCheck.Failed(result.detail)
                    is VaultRepository.MigrationResult.PersistenceFailed ->
                        MigrationCheck.Failed(
                            result.error.message ?: "Local consistency store could not be written.",
                        )
                }
            }
            return MigrationCheck.Failed("Legacy cache changed repeatedly during migration capture.")
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            return MigrationCheck.Failed(exc.message ?: "Local consistency store migration failed.")
        }
    }

    /**
     * D-40: the ONLY production entry point for the final cutover.
     *
     * Sequence (all inside the process-wide [cutoverMutex]):
     * 1. Freeze legacy writes ([LegacyVaultSource.beginCutover]).
     * 2. Capture cache + metadata. No writer can run now, so this is final.
     * 3. Merge, verify and commit ROOM_AUTHORITATIVE in one Room transaction.
     * 4. Release: if Room is now authoritative, legacy is retired *before*
     *    waiting writers wake, so they are redirected (they get
     *    [au.com.webauth.LegacyStoreRetiredException]) rather than lost.
     *
     * A process kill anywhere before step 3 commits leaves legacy authoritative.
     * A kill after it is handled at next start by [restoreWriteRouting].
     */
    suspend fun performFinalCutover(vaultKey: ByteArray): VaultRepository.CutoverResult {
        val scope = VaultScopeIdentity.forVault(prefs.email, vaultKey)
            ?: return VaultRepository.CutoverResult.NotReady(StorageAuthorityState.NOT_STARTED)
        return cutoverMutex.withLock {
            val ticket = try {
                LegacyVaultSource.beginCutover()
            } catch (exc: IllegalStateException) {
                return@withLock VaultRepository.CutoverResult.VerificationFailed(
                    exc.message ?: "Cutover could not start.",
                )
            }
            var roomAuthoritative = false
            try {
                var cacheFailure: VaultCacheException? = null
                val (revision, captured) = LegacyVaultSource.read {
                    val present = cache.hasStoredCache()
                    val items = if (present) {
                        try {
                            cache.loadReadOnly(vaultKey)
                        } catch (exc: VaultCacheException) {
                            cacheFailure = exc
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    CapturedSource(present, items, prefs.legacyMetadataRead())
                }
                if (revision != ticket.revision) {
                    return@withLock VaultRepository.CutoverResult.SourceChanged
                }
                cacheFailure?.let {
                    return@withLock VaultRepository.CutoverResult.VerificationFailed(
                        it.message ?: "The saved local vault cache could not be read.",
                    )
                }
                if (!captured.hasStoredCache) {
                    return@withLock VaultRepository.CutoverResult.VerificationFailed(
                        "Legacy cache is missing at cutover.",
                    )
                }
                val metadata = captured.metadataRead.toMetadataOrNull()
                    ?: return@withLock VaultRepository.CutoverResult.VerificationFailed(
                        "Legacy metadata is corrupt: " +
                            captured.metadataRead.corruptReasons().joinToString("; "),
                    )
                val result = repository.cutoverLegacySnapshot(
                    scope,
                    vaultKey,
                    LegacyVaultSnapshot(captured.items, metadata),
                    ticket,
                )
                roomAuthoritative = result is VaultRepository.CutoverResult.Completed ||
                    result == VaultRepository.CutoverResult.AlreadyAuthoritative
                result
            } finally {
                LegacyVaultSource.endCutover(ticket, roomNowAuthoritative = roomAuthoritative)
            }
        }
    }

    /**
     * P1-38: call on unlock, before anything writes to legacy storage. Reads the
     * durable authority state from Room; if Room is authoritative (e.g. the
     * process died right after the cutover committed), legacy writes are
     * switched off so there is only ever one authoritative store.
     *
     * Returns true when Room is authoritative.
     */
    suspend fun restoreWriteRouting(vaultKey: ByteArray): Boolean {
        val scope = VaultScopeIdentity.forVault(prefs.email, vaultKey) ?: return false
        val authority = repository.authorityState(scope)
        val roomAuthoritative = authority is AuthorityStateResult.Known && authority.state.roomAuthoritative
        if (roomAuthoritative) LegacyVaultSource.markRetired()
        return roomAuthoritative
    }

    companion object {
        /** One cutover per process, across all coordinator instances. */
        private val cutoverMutex = Mutex()
    }
}
