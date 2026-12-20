package au.com.webauth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

class VaultCryptoTest {

    private fun bytes(start: Int, count: Int): ByteArray =
        ByteArray(count) { (start + it).toByte() }

    private fun hex(value: ByteArray): String =
        value.joinToString("") { "%02x".format(it) }

    @Test
    fun kdfRejectsWeakParameters() {
        assertThrows(IllegalArgumentException::class.java) {
            KdfConfig(salt = ByteArray(16), memoryKib = 1_024).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            KdfConfig(salt = ByteArray(16), iterations = 1).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            KdfConfig(salt = ByteArray(8)).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            KdfConfig(salt = ByteArray(16), hashLen = 16).validate()
        }
    }

    @Test
    fun kdfAcceptsReviewedBaseline() {
        KdfConfig(salt = ByteArray(16) { it.toByte() }).validate()
    }

    @Test
    fun recoveryCodeRequiresThirtyTwoBytes() {
        assertNull(VaultCrypto.decodeRecoveryCode("AAAA"))
        val key = ByteArray(32) { (0x20 + it).toByte() }
        val code = VaultCrypto.recoveryCode(key)
        assertNotNull(VaultCrypto.decodeRecoveryCode(code))
        assertArrayEquals(key, VaultCrypto.decodeRecoveryCode(code))
    }

    @Test
    fun authTokenMatchesReviewVector() {
        val mk = bytes(0x40, 32)
        assertEquals(
            "76f568b53c65872fa77780a1504754c717b394bfbaf7ddbbff10bbbe522b2d32",
            hex(VaultCrypto.authToken(mk)),
        )
    }

    @Test
    fun recoveryProofMatchesReviewVector() {
        val rk = bytes(0x20, 32)
        assertEquals(
            "bfa3e33ea0baccca4bf2dcee65886e7bcf05ca5669f80041c500fb8003d1fbe0",
            hex(VaultCrypto.recoveryProof(rk)),
        )
    }

    @Test
    fun vaultKeyWrapRoundTripAndTamper() {
        val mk = bytes(0x40, 32)
        val vk = bytes(0x00, 32)
        val wrapped = VaultCrypto.wrapVaultKey(mk, vk)
        assertArrayEquals(vk, VaultCrypto.unwrapVaultKey(mk, wrapped.ciphertext, wrapped.nonce))

        val tampered = wrapped.ciphertext.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) {
            VaultCrypto.unwrapVaultKey(mk, tampered, wrapped.nonce)
        }
    }

    @Test
    fun recoveryWrapRoundTripAndTamper() {
        val rk = bytes(0x20, 32)
        val vk = bytes(0x00, 32)
        val wrapped = VaultCrypto.wrapVaultKeyWithRecovery(rk, vk)
        assertArrayEquals(vk, VaultCrypto.unwrapVaultKeyWithRecovery(rk, wrapped.ciphertext, wrapped.nonce))

        val tampered = wrapped.ciphertext.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) {
            VaultCrypto.unwrapVaultKeyWithRecovery(rk, tampered, wrapped.nonce)
        }
    }

    @Test
    fun itemEncryptDecryptRoundTripAndTamper() {
        val vk = bytes(0x00, 32)
        val plaintext = """{"title":"Example Bank","username":"demo","password":"correct horse battery staple"}"""
        val item = VaultCrypto.encryptItem(vk, "item-1", "login", 1, plaintext)
        assertEquals(plaintext, VaultCrypto.decryptItem(vk, "item-1", "login", 1, item.ciphertext, item.nonce))

        val tampered = item.ciphertext.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) {
            VaultCrypto.decryptItem(vk, "item-1", "login", 1, tampered, item.nonce)
        }
        // A ciphertext bound to item-1/version 1 must not decrypt as another id, type or version.
        assertThrows(Exception::class.java) {
            VaultCrypto.decryptItem(vk, "item-2", "login", 1, item.ciphertext, item.nonce)
        }
        assertThrows(Exception::class.java) {
            VaultCrypto.decryptItem(vk, "item-1", "note", 1, item.ciphertext, item.nonce)
        }
        assertThrows(Exception::class.java) {
            VaultCrypto.decryptItem(vk, "item-1", "login", 2, item.ciphertext, item.nonce)
        }
        // Once migrated, v1 fallback is disabled: a v2 authentication failure is fatal.
        assertEquals(
            plaintext,
            VaultCrypto.decryptItem(vk, "item-1", "login", 1, item.ciphertext, item.nonce, allowLegacyV1 = false),
        )
        assertThrows(Exception::class.java) {
            VaultCrypto.decryptItem(vk, "item-1", "login", 1, tampered, item.nonce, allowLegacyV1 = false)
        }
    }
    @Test
    fun recoveryCodesRoundTripAcrossRandomKeys() {
        val random = SecureRandom()
        repeat(10_000) {
            val key = ByteArray(32).also(random::nextBytes)
            val code = VaultCrypto.recoveryCode(key)
            assertArrayEquals(key, VaultCrypto.decodeRecoveryCode(code))
        }
    }

    @Test
    fun legacyHyphenSeparatedCodesStillDecode() {
        val random = SecureRandom()
        var key: ByteArray
        var raw: String
        do {
            key = ByteArray(32).also(random::nextBytes)
            raw = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        } while (!raw.contains("-"))
        val legacy = raw.chunked(4).joinToString("-")
        assertArrayEquals(key, VaultCrypto.decodeRecoveryCode(legacy))
    }

    @Test
    fun legacyHyphenCodesRoundTripAcrossRandomKeys() {
        val random = SecureRandom()
        repeat(10_000) {
            val key = ByteArray(32).also(random::nextBytes)
            val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            val legacy = raw.chunked(4).joinToString("-")
            assertArrayEquals("legacy code failed for key ${key.joinToString("") { "%02x".format(it) }}", key, VaultCrypto.decodeRecoveryCode(legacy))
        }
    }

    @Test
    fun legacyCodeThatStartsWithWrk1StillDecodes() {
        // Base64URL for 0x59 0x12 0xB5 ... begins with "WRK1"; a legacy code
        // therefore starts with the same four characters as the new version prefix.
        val key = ByteArray(32) { 0x5a.toByte() }
        key[0] = 0x59
        key[1] = 0x12
        key[2] = 0xb5.toByte()
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        assertTrue(raw.startsWith("WRK1"))
        assertArrayEquals(key, VaultCrypto.decodeRecoveryCode(VaultCrypto.recoveryCode(key)))
        assertArrayEquals(key, VaultCrypto.decodeRecoveryCode(raw))
        assertArrayEquals(key, VaultCrypto.decodeRecoveryCode(raw.chunked(4).joinToString("-")))
    }

    @Test
    fun recoveryChecksumRejectsATypo() {
        val key = ByteArray(32) { 7 }
        val compact = VaultCrypto.recoveryCode(key).replace(" ", "")
        val chars = compact.toCharArray()
        chars[5] = if (chars[5] == 'A') 'B' else 'A'
        assertNull(VaultCrypto.decodeRecoveryCode(String(chars)))
    }

    @Test
    fun passphraseNormalisesToNfc() {
        val config = KdfConfig(salt = ByteArray(16) { 1 })
        val composed = "caf\u00e9"
        val decomposed = "cafe\u0301"
        assertArrayEquals(
            VaultCrypto.deriveMasterKey(composed, config),
            VaultCrypto.deriveMasterKey(decomposed, config),
        )
    }

    /**
     * Known answers from the reference Argon2 implementation (libargon2 via
     * argon2-cffi 25.1.0, Argon2id v1.3). Every existing vault key is derived
     * this way, so a BouncyCastle upgrade that changed one output byte would
     * lock users out of their vaults. This test must keep passing unchanged.
     */
    @Test
    fun argon2idMatchesReferenceKnownAnswers() {
        val salt = ByteArray(16) { it.toByte() }
        assertEquals(
            "0d1a3c6523c8f06e4e0af9c515aa5b5448cfebd6838f2d52c3d8b6ef8ddc3c2e",
            hex(VaultCrypto.deriveMasterKey("correct horse battery staple", KdfConfig(salt = salt))),
        )
        assertEquals(
            "119371a2a5f0aba1cf0a2c57d18722657cbcd9d119d1fdbdd6999222fa42d3ea",
            hex(VaultCrypto.deriveMasterKey("cafe\u0301 vault 2026", KdfConfig(salt = salt, parallelism = 4))),
        )
    }
}
