package au.com.webauth

import au.com.webauth.data.LegacyMetadataCodec
import au.com.webauth.data.LegacyVaultMetadata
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
            itemFormatsV2 = mapOf("z" to false, "a" to true),
            vaultEpoch = 12,
        )
        val encoded = LegacyMetadataCodec.encodeMetadata(metadata)
        assertEquals("[\"a\",\"b\"]", encoded["known_item_ids"])
        assertEquals("{\"a\":7,\"z\":3}", encoded["item_versions"])
        assertEquals("{\"a\":6,\"z\":2}", encoded["item_live_versions"])
        assertEquals("{\"a\":true,\"z\":false}", encoded["item_formats_v2"])
        assertEquals("12", encoded["vault_epoch"])

        val other = LegacyVaultMetadata(
            knownItemIds = setOf("b", "a"),
            itemVersions = mapOf("a" to 7, "z" to 3),
            itemLiveVersions = mapOf("z" to 2, "a" to 6),
            itemFormatsV2 = mapOf("a" to true, "z" to false),
            vaultEpoch = 12,
        )
        assertEquals(encoded, LegacyMetadataCodec.encodeMetadata(other))

        assertEquals(metadata.knownItemIds, LegacyMetadataCodec.decodeStringSet(encoded["known_item_ids"]))
        assertEquals(metadata.itemVersions, LegacyMetadataCodec.decodeIntMap(encoded["item_versions"]))
        assertEquals(metadata.itemLiveVersions, LegacyMetadataCodec.decodeIntMap(encoded["item_live_versions"]))
        assertEquals(metadata.itemFormatsV2, LegacyMetadataCodec.decodeBooleanMap(encoded["item_formats_v2"]))
    }

    @Test
    fun metadataCodecFailsSafeOnCorruptValues() {
        assertTrue(LegacyMetadataCodec.decodeStringSet("not-json").isEmpty())
        assertTrue(LegacyMetadataCodec.decodeIntMap("not-json").isEmpty())
        assertTrue(LegacyMetadataCodec.decodeBooleanMap("not-json").isEmpty())
        assertTrue(LegacyMetadataCodec.decodeStringSet(null).isEmpty())
        assertTrue(LegacyMetadataCodec.decodeIntMap(null).isEmpty())
        assertTrue(LegacyMetadataCodec.decodeBooleanMap(null).isEmpty())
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
