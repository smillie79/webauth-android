package au.com.webauth.data

import au.com.webauth.MetadataReadResult
import au.com.webauth.VaultPrefs

/**
 * D-22: the per-item version bookkeeping sync relies on for rollback and
 * truncation detection (known ids, highest observed version, highest live
 * version, v2-format flags). Sync code talks to this interface, so the same
 * logic runs whether legacy storage or Room is authoritative.
 *
 * Methods are synchronous because sync calls them from tight loops on
 * background dispatchers. The Room implementation works on an in-memory copy
 * loaded up front and is written back atomically by the repository.
 */
interface SyncBookkeeping {
    fun knownItemIds(): Set<String>
    fun itemLiveVersion(itemId: String): Int
    fun itemVersionHighWater(itemId: String): Int
    fun itemDeletedVersion(itemId: String): Int
    fun itemFormatIsV2(itemId: String): Boolean
    fun noteItemVersion(itemId: String, version: Int)
    fun noteItemLiveVersion(itemId: String, version: Int)
    fun noteItemFormatV2(itemId: String)
    fun noteItemAcceptedVersion(itemId: String, version: Int, formatV2: Boolean)
    fun noteItemTombstone(itemId: String, version: Int)
    fun noteKnownItemIds(ids: Collection<String>)
}

/** Legacy authority: writes go straight to the legacy preferences, exactly as before D-22. */
class LegacyBookkeeping(private val prefs: VaultPrefs) : SyncBookkeeping {
    override fun knownItemIds(): Set<String> = prefs.knownItemIds()
    override fun itemLiveVersion(itemId: String): Int = prefs.itemLiveVersion(itemId)
    override fun itemVersionHighWater(itemId: String): Int = prefs.itemVersionHighWater(itemId)
    override fun itemDeletedVersion(itemId: String): Int = prefs.itemDeletedVersion(itemId)
    override fun itemFormatIsV2(itemId: String): Boolean = prefs.itemFormatIsV2(itemId)
    override fun noteItemVersion(itemId: String, version: Int) = prefs.noteItemVersion(itemId, version)
    override fun noteItemLiveVersion(itemId: String, version: Int) = prefs.noteItemLiveVersion(itemId, version)
    override fun noteItemFormatV2(itemId: String) = prefs.noteItemFormatV2(itemId)
    override fun noteItemAcceptedVersion(itemId: String, version: Int, formatV2: Boolean) =
        prefs.noteItemAcceptedVersion(itemId, version, formatV2)
    override fun noteItemTombstone(itemId: String, version: Int) = prefs.noteItemTombstone(itemId, version)
    override fun noteKnownItemIds(ids: Collection<String>) = prefs.noteKnownItemIds(ids)
}

/**
 * Room authority: an in-memory copy of the four bookkeeping rows held in
 * `sync_metadata` (the same rows and JSON encoding the cutover imports from
 * legacy). Versions only ever rise, matching the legacy `note*` behaviour.
 * Thread-safe; persisted by [VaultRepository.commitServerSync] or
 * [VaultRepository.saveBookkeeping].
 */
class RoomBookkeeping internal constructor(
    knownItemIds: Set<String>,
    itemVersions: Map<String, Int>,
    itemLiveVersions: Map<String, Int>,
    itemFormatsV2: Map<String, Boolean>,
    itemDeletedVersions: Map<String, Int> = emptyMap(),
) : SyncBookkeeping {
    private val lock = Any()
    private var known: Set<String> = knownItemIds.toSet()
    private val versions = HashMap(itemVersions)
    private val live = HashMap(itemLiveVersions)
    private val deleted = HashMap(itemDeletedVersions)
    private val formats = HashMap(itemFormatsV2)
    private var dirty = false

    override fun knownItemIds(): Set<String> = synchronized(lock) { known }
    override fun itemLiveVersion(itemId: String): Int = synchronized(lock) { live[itemId] ?: 0 }
    override fun itemVersionHighWater(itemId: String): Int = synchronized(lock) { versions[itemId] ?: 0 }
    override fun itemDeletedVersion(itemId: String): Int = synchronized(lock) { deleted[itemId] ?: 0 }
    override fun itemFormatIsV2(itemId: String): Boolean = synchronized(lock) { formats[itemId] == true }

    override fun noteItemVersion(itemId: String, version: Int) {
        synchronized(lock) {
            if (version > (versions[itemId] ?: 0)) {
                versions[itemId] = version
                dirty = true
            }
        }
    }

    override fun noteItemLiveVersion(itemId: String, version: Int) {
        synchronized(lock) {
            if (version > (live[itemId] ?: 0)) {
                live[itemId] = version
                dirty = true
            }
        }
    }

    override fun noteItemFormatV2(itemId: String) {
        synchronized(lock) {
            if (formats[itemId] != true) {
                formats[itemId] = true
                dirty = true
            }
        }
    }

    override fun noteItemAcceptedVersion(itemId: String, version: Int, formatV2: Boolean) {
        synchronized(lock) {
            var changed = false
            if (version > (versions[itemId] ?: 0)) {
                versions[itemId] = version
                changed = true
            }
            if (version > (live[itemId] ?: 0)) {
                live[itemId] = version
                changed = true
            }
            if (formatV2 && formats[itemId] != true) {
                formats[itemId] = true
                changed = true
            }
            if (changed) dirty = true
        }
    }

    override fun noteItemTombstone(itemId: String, version: Int) {
        synchronized(lock) {
            var changed = false
            if (version > (versions[itemId] ?: 0)) {
                versions[itemId] = version
                changed = true
            }
            if (version > (deleted[itemId] ?: 0)) {
                deleted[itemId] = version
                changed = true
            }
            if (changed) dirty = true
        }
    }

    override fun noteKnownItemIds(ids: Collection<String>) {
        synchronized(lock) {
            val next = ids.toSet()
            if (next != known) {
                known = next
                dirty = true
            }
        }
    }

    fun isDirty(): Boolean = synchronized(lock) { dirty }

    internal fun markClean() {
        synchronized(lock) { dirty = false }
    }

    /** Encoded rows, keyed like [LegacyMetadataCodec.encodeMetadata]. */
    fun encodedRows(): Map<String, String> = synchronized(lock) {
        mapOf(
            LegacyMigrationMetadata.KNOWN_ITEM_IDS to LegacyMetadataCodec.encodeStringSet(known),
            LegacyMigrationMetadata.ITEM_VERSIONS to LegacyMetadataCodec.encodeIntMap(versions),
            LegacyMigrationMetadata.ITEM_LIVE_VERSIONS to LegacyMetadataCodec.encodeIntMap(live),
            LegacyMigrationMetadata.ITEM_DELETED_VERSIONS to LegacyMetadataCodec.encodeIntMap(deleted),
            LegacyMigrationMetadata.ITEM_FORMATS_V2 to LegacyMetadataCodec.encodeBooleanMap(formats),
        )
    }

    companion object {
        /**
         * Decode the stored rows. A missing row is empty (fresh Room-native
         * scope); a corrupt row throws, so sync fails closed instead of
         * silently losing rollback protection (same policy as D-34).
         */
        fun decode(raw: (String) -> String?): RoomBookkeeping {
            fun <T> valid(key: String, result: MetadataReadResult<T>, empty: T): T = when (result) {
                is MetadataReadResult.Valid -> result.value
                MetadataReadResult.Absent -> empty
                is MetadataReadResult.Corrupt -> throw IllegalStateException(
                    "Sync bookkeeping row $key is corrupt: ${result.reason}",
                )
            }
            val k = LegacyMigrationMetadata.KNOWN_ITEM_IDS
            val v = LegacyMigrationMetadata.ITEM_VERSIONS
            val l = LegacyMigrationMetadata.ITEM_LIVE_VERSIONS
            val d = LegacyMigrationMetadata.ITEM_DELETED_VERSIONS
            val f = LegacyMigrationMetadata.ITEM_FORMATS_V2
            return RoomBookkeeping(
                knownItemIds = valid(k, LegacyMetadataCodec.decodeStringSet(raw(k)), emptySet()),
                itemVersions = valid(v, LegacyMetadataCodec.decodeIntMap(raw(v)), emptyMap()),
                itemLiveVersions = valid(l, LegacyMetadataCodec.decodeIntMap(raw(l)), emptyMap()),
                itemFormatsV2 = valid(f, LegacyMetadataCodec.decodeBooleanMap(raw(f)), emptyMap()),
                itemDeletedVersions = valid(d, LegacyMetadataCodec.decodeIntMap(raw(d)), emptyMap()),
            )
        }
    }
}
