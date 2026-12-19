package au.com.webauth

import au.com.webauth.consistency.StorageAuthorityState
import au.com.webauth.consistency.StorageAuthorityStateMachine
import au.com.webauth.data.LegacyMetadataCodec
import au.com.webauth.data.LegacySnapshotDigest
import au.com.webauth.data.LegacyVaultMetadata
import au.com.webauth.data.LegacyVaultMetadataRead
import au.com.webauth.data.LegacyVaultSnapshot
import au.com.webauth.data.VaultItemCodec
import au.com.webauth.data.VaultItemEntity
import au.com.webauth.data.VaultScopeIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyVaultMigrationTest {
    private val key = ByteArray(32) { (it + 1).toByte() }

    @Test
    fun vaultScopeIdentityIsDeterministicAndNormalisesEmail() {
        val first = VaultScopeIdentity.forVault("Ian@Example.COM ", key)
        val second = VaultScopeIdentity.forVault(" ian@example.com", key)
        assertNotNull(first)
        assertEquals(first, second)
        assertEquals("ian@example.com", first!!.accountId)
        assertTrue(first.vaultId.startsWith("vk1:"))
    }

    @Test
    fun vaultScopeIdentityChangesWithVaultKeyOrAccount() {
        val otherKey = ByteArray(32) { (it + 99).toByte() }
        val base = VaultScopeIdentity.forVault("ian@example.com", key)!!
        val rotated = VaultScopeIdentity.forVault("ian@example.com", otherKey)!!
        val otherAccount = VaultScopeIdentity.forVault("other@example.com", key)!!
        assertNotEquals(base.vaultId, rotated.vaultId)
        assertNotEquals(base, otherAccount)
        assertNotEquals(base.vaultId, otherAccount.vaultId)
    }

    @Test
    fun vaultScopeIdentityRejectsMissingIdentityOrWrongKeyLength() {
        assertNull(VaultScopeIdentity.forVault(null, key))
        assertNull(VaultScopeIdentity.forVault("   ", key))
        assertNull(VaultScopeIdentity.forVault("ian@example.com", ByteArray(16)))
    }

    @Test
    fun metadataCodecRoundTripsAndSortsDeterministically() {
        val metadata = LegacyVaultMetadata(
            knownItemIds = setOf("b", "a"),
            itemVersions = mapOf("z" to 3, "a" to 7),
            itemLiveVersions = mapOf("a" to 6, "z" to 2),
            itemDeletedVersions = mapOf("d" to 9, "a" to 8),
            itemFormatsV2 = mapOf("z" to false, "a" to true),
            vaultEpoch = 12,
            absentMetadataKeys = setOf("vault_epoch"),
        )
        val encoded = LegacyMetadataCodec.encodeMetadata(metadata)
        assertEquals("[\"a\",\"b\"]", encoded["known_item_ids"])
        assertEquals("{\"a\":7,\"z\":3}", encoded["item_versions"])
        assertEquals("{\"a\":6,\"z\":2}", encoded["item_live_versions"])
        assertEquals("{\"a\":8,\"d\":9}", encoded["item_deleted_versions"])
        assertEquals("{\"a\":true,\"z\":false}", encoded["item_formats_v2"])
        assertEquals("12", encoded["vault_epoch"])
        assertEquals("[\"vault_epoch\"]", encoded["absent_metadata_keys"])

        val other = LegacyVaultMetadata(
            knownItemIds = setOf("b", "a"),
            itemVersions = mapOf("a" to 7, "z" to 3),
            itemLiveVersions = mapOf("z" to 2, "a" to 6),
            itemDeletedVersions = mapOf("a" to 8, "d" to 9),
            itemFormatsV2 = mapOf("a" to true, "z" to false),
            vaultEpoch = 12,
            absentMetadataKeys = setOf("vault_epoch"),
        )
        assertEquals(encoded, LegacyMetadataCodec.encodeMetadata(other))

        assertEquals(
            MetadataReadResult.Valid(metadata.knownItemIds),
            LegacyMetadataCodec.decodeStringSet(encoded["known_item_ids"]),
        )
        assertEquals(
            MetadataReadResult.Valid(metadata.itemVersions),
            LegacyMetadataCodec.decodeIntMap(encoded["item_versions"]),
        )
        assertEquals(
            MetadataReadResult.Valid(metadata.itemLiveVersions),
            LegacyMetadataCodec.decodeIntMap(encoded["item_live_versions"]),
        )
        assertEquals(
            MetadataReadResult.Valid(metadata.itemDeletedVersions),
            LegacyMetadataCodec.decodeIntMap(encoded["item_deleted_versions"]),
        )
        assertEquals(
            MetadataReadResult.Valid(metadata.itemFormatsV2),
            LegacyMetadataCodec.decodeBooleanMap(encoded["item_formats_v2"]),
        )
    }

    @Test
    fun metadataCodecDistinguishesAbsentValidAndCorrupt() {
        assertEquals(MetadataReadResult.Absent, LegacyMetadataCodec.decodeStringSet(null))
        assertEquals(MetadataReadResult.Absent, LegacyMetadataCodec.decodeIntMap(null))
        assertEquals(MetadataReadResult.Absent, LegacyMetadataCodec.decodeBooleanMap(null))

        assertTrue(LegacyMetadataCodec.decodeStringSet("not-json") is MetadataReadResult.Corrupt)
        assertTrue(LegacyMetadataCodec.decodeIntMap("not-json") is MetadataReadResult.Corrupt)
        assertTrue(LegacyMetadataCodec.decodeBooleanMap("not-json") is MetadataReadResult.Corrupt)
        assertTrue(LegacyMetadataCodec.decodeIntMap("{\"a\":\"four\"}") is MetadataReadResult.Corrupt)
        assertTrue(LegacyMetadataCodec.decodeBooleanMap("{\"a\":\"yes\"}") is MetadataReadResult.Corrupt)

        assertEquals(
            MetadataReadResult.Valid(emptyMap<String, Int>()),
            LegacyMetadataCodec.decodeIntMap("{}"),
        )
        assertEquals(
            MetadataReadResult.Valid(emptyMap<String, Boolean>()),
            LegacyMetadataCodec.decodeBooleanMap("{}"),
        )
        assertEquals(
            MetadataReadResult.Valid(emptySet<String>()),
            LegacyMetadataCodec.decodeStringSet("[]"),
        )
    }

    @Test
    fun metadataReadResultRecordsAbsentPolicyAndBlocksCorrupt() {
        val validEmpty = LegacyVaultMetadataRead(
            knownItemIds = MetadataReadResult.Valid(emptySet()),
            itemVersions = MetadataReadResult.Valid(emptyMap()),
            itemLiveVersions = MetadataReadResult.Valid(emptyMap()),
            itemDeletedVersions = MetadataReadResult.Valid(emptyMap()),
            itemFormatsV2 = MetadataReadResult.Valid(emptyMap()),
            vaultEpoch = MetadataReadResult.Valid(0),
        )
        val valid = validEmpty.toMetadataOrNull()
        assertNotNull(valid)
        assertTrue(valid!!.absentMetadataKeys.isEmpty())

        val absent = LegacyVaultMetadataRead(
            knownItemIds = MetadataReadResult.Absent,
            itemVersions = MetadataReadResult.Absent,
            itemLiveVersions = MetadataReadResult.Absent,
            itemDeletedVersions = MetadataReadResult.Absent,
            itemFormatsV2 = MetadataReadResult.Absent,
            vaultEpoch = MetadataReadResult.Absent,
        )
        val resolved = absent.toMetadataOrNull()
        assertNotNull(resolved)
        assertEquals(
            setOf(
                "known_item_ids", "item_versions", "item_live_versions",
                "item_deleted_versions", "item_formats_v2", "vault_epoch",
            ),
            resolved!!.absentMetadataKeys,
        )

        val corrupt = validEmpty.copy(knownItemIds = MetadataReadResult.Corrupt("bad json"))
        assertNull(corrupt.toMetadataOrNull())
        assertEquals(listOf("bad json"), corrupt.corruptReasons())
    }

    @Test
    fun snapshotDigestIsStableAcrossOrderAndChangesWithContentOrMetadata() {
        val items = listOf(
            VaultItem("a", "login", "Title A", "u", "p", "", "", 1, "Firm"),
            VaultItem("b", "login", "Title B", "u2", "p2", "", "", 2, "Firm"),
        )
        val base = LegacyVaultSnapshot(items)
        assertEquals(LegacySnapshotDigest.compute(base), LegacySnapshotDigest.compute(LegacyVaultSnapshot(items.reversed())))

        val changedContent = LegacyVaultSnapshot(listOf(items[0].copy(password = "changed"), items[1]))
        assertNotEquals(LegacySnapshotDigest.compute(base), LegacySnapshotDigest.compute(changedContent))

        val changedMetadata = base.copy(metadata = LegacyVaultMetadata(vaultEpoch = 9))
        assertNotEquals(LegacySnapshotDigest.compute(base), LegacySnapshotDigest.compute(changedMetadata))

        val changedAbsent = base.copy(metadata = LegacyVaultMetadata(absentMetadataKeys = setOf("vault_epoch")))
        assertNotEquals(LegacySnapshotDigest.compute(base), LegacySnapshotDigest.compute(changedAbsent))
    }

    @Test
    fun storageAuthorityTransitionsAreMonotonicAndRetirementNeedsRoomAuthority() {
        assertTrue(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.NOT_STARTED,
                StorageAuthorityState.SNAPSHOT_VERIFIED,
            ),
        )
        assertTrue(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.SNAPSHOT_VERIFIED,
                StorageAuthorityState.CUTOVER_PENDING,
            ),
        )
        assertTrue(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.CUTOVER_PENDING,
                StorageAuthorityState.ROOM_AUTHORITATIVE,
            ),
        )
        assertTrue(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.ROOM_AUTHORITATIVE,
                StorageAuthorityState.LEGACY_RETIRED,
            ),
        )
        assertFalse(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.SNAPSHOT_VERIFIED,
                StorageAuthorityState.LEGACY_RETIRED,
            ),
        )
        assertFalse(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.SNAPSHOT_VERIFIED,
                StorageAuthorityState.NOT_STARTED,
            ),
        )
        assertFalse(
            StorageAuthorityStateMachine.canTransition(
                StorageAuthorityState.LEGACY_RETIRED,
                StorageAuthorityState.ROOM_AUTHORITATIVE,
            ),
        )
        assertFalse(StorageAuthorityState.SNAPSHOT_VERIFIED.roomAuthoritative)
        assertTrue(StorageAuthorityState.SNAPSHOT_VERIFIED.legacyAuthoritative)
        assertTrue(StorageAuthorityState.ROOM_AUTHORITATIVE.roomAuthoritative)
    }

    @Test
    fun localItemCodecRoundTripsAndHidesPlaintext() {
        val item = VaultItem(
            id = "item-1",
            type = "login",
            title = "Bank login",
            username = "ian",
            password = "super-secret-password",
            url = "https://bank.example",
            notes = "private notes",
            version = 4,
            folder = "Firm",
        )
        val (ciphertext, nonce) = VaultItemCodec.encrypt(item, key)
        assertFalse(ciphertext.contains("super-secret-password"))
        assertFalse(ciphertext.contains("Bank login"))
        assertTrue(ciphertext.isNotBlank())
        assertTrue(nonce.isNotBlank())

        val entity = VaultItemEntity(
            accountId = "ian@example.com",
            vaultId = "vk1:test",
            itemId = item.id,
            type = item.type,
            ciphertext = ciphertext,
            nonce = nonce,
            format = VaultItemCodec.LOCAL_FORMAT,
            version = item.version,
            folder = item.folder,
            updatedAt = 1_000L,
        )
        assertEquals(item, VaultItemCodec.decode(entity, key))
    }

    @Test
    fun localItemCodecRejectsWrongKeyWrongFormatAndTampering() {
        val item = VaultItem(
            id = "item-2",
            title = "Second",
            username = "u",
            password = "p",
            url = "",
            notes = "",
            version = 1,
        )
        val (ciphertext, nonce) = VaultItemCodec.encrypt(item, key)
        val entity = VaultItemEntity(
            accountId = "a",
            vaultId = "v",
            itemId = item.id,
            type = item.type,
            ciphertext = ciphertext,
            nonce = nonce,
            format = VaultItemCodec.LOCAL_FORMAT,
            version = item.version,
            folder = item.folder,
            updatedAt = 1L,
        )

        val wrongKey = ByteArray(32) { 5 }
        assertTrue(runCatching { VaultItemCodec.decode(entity, wrongKey) }.isFailure)
        assertTrue(runCatching { VaultItemCodec.decode(entity.copy(format = 1), key) }.isFailure)
        assertTrue(
            runCatching {
                VaultItemCodec.decode(entity.copy(ciphertext = ciphertext.dropLast(4) + "AAAA"), key)
            }.isFailure,
        )
    }
}
