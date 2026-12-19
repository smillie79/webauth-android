package au.com.webauth

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class KdfConfig(
    val salt: ByteArray,
    val memoryKib: Int = 65_536,
    val iterations: Int = 3,
    val parallelism: Int = 1,
    val hashLen: Int = 32,
) {
    fun toJson(): String = """{"algorithm":"argon2id","memory_kib":$memoryKib,"iterations":$iterations,"parallelism":$parallelism,"hash_len":$hashLen}"""

    /** Reject server-supplied KDF parameters that are weaker than the reviewed baseline. */
    fun validate() {
        require(salt.size in 16..64) { "KDF salt must be 16-64 bytes." }
        require(memoryKib in 65_536..262_144) { "KDF memory must be between 64 MiB and 256 MiB." }
        require(iterations in 3..10) { "KDF iterations must be between 3 and 10." }
        require(parallelism in 1..4) { "KDF parallelism must be between 1 and 4." }
        require(hashLen == 32) { "KDF output must be 32 bytes." }
    }
}

data class CipherResult(val ciphertext: ByteArray, val nonce: ByteArray)

/** Item plaintext plus the format that actually authenticated it. */
data class DecryptedItem(val plaintext: String, val format: Int)

object VaultCrypto {
    private const val AUTH_CONTEXT = "webauth-vault-auth-v1"
    private const val VK_AAD = "webauth-vault-vk-v1"
    private const val ITEM_AAD_PREFIX = "webauth-vault-item-v1:"
    private const val ITEM_AAD_V2_PREFIX = "webauth-vault-item-v2:"
    private val random = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    fun deriveMasterKey(passphrase: String, config: KdfConfig, normalize: Boolean = true): ByteArray {
        config.validate()
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(config.salt)
            .withMemoryAsKB(config.memoryKib)
            .withIterations(config.iterations)
            .withParallelism(config.parallelism)
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(params)
        val input = if (normalize) Normalizer.normalize(passphrase, Normalizer.Form.NFC) else passphrase
        val passBytes = input.toByteArray(Charsets.UTF_8)
        try {
            return ByteArray(config.hashLen).also {
                generator.generateBytes(passBytes, it)
            }
        } finally {
            passBytes.fill(0)
        }
    }

    fun authToken(masterKey: ByteArray): ByteArray = hmac(masterKey, AUTH_CONTEXT.toByteArray())

    /** Additional vault-key-derived layer for the device-bound offline cache. */
    fun deriveCacheKey(vaultKey: ByteArray): ByteArray =
        hkdf(vaultKey, "webauth-vault-cache-v1".toByteArray(), "webauth-vault-cache-key-v1".toByteArray())

    fun newRecoveryKey(): ByteArray = randomBytes(32)

    fun recoveryProof(recoveryKey: ByteArray): ByteArray =
        hmac(recoveryKey, "webauth-vault-recovery-proof-v1".toByteArray())

    private fun recoveryChecksum(recoveryKey: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(recoveryKey))
            .take(2)

    fun recoveryCode(recoveryKey: ByteArray): String {
        require(recoveryKey.size == 32) { "Recovery key must be 32 bytes." }
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(recoveryKey)
        // Base64URL can contain '-' and '_'; spaces are the only visual separator.
        // The WRK1 prefix versions the format and avoids the old hyphen ambiguity.
        // The two trailing characters are a typo check over the decoded key.
        return "WRK1 " + raw.chunked(4).joinToString(" ") + " " + recoveryChecksum(recoveryKey)
    }

    fun decodeRecoveryCode(code: String): ByteArray? {
        val compact = code.trim().replace(Regex("\\s+"), "")
        if (compact.isEmpty()) return null
        val candidates = mutableListOf<Pair<String, String?>>()
        // Current format: WRK1 + 43 data characters + 2 checksum characters = 49.
        if (compact.length == 49 && compact.startsWith("WRK1", ignoreCase = true)) {
            candidates += compact.substring(4, 47) to compact.substring(47)
        }
        // Pre-checksum WRK1 format: 4 prefix + 43 data = 47.
        if (compact.length == 47 && compact.startsWith("WRK1", ignoreCase = true)) {
            candidates += compact.substring(4) to null
        }
        // Unformatted data-only code: spaces already removed, data hyphens preserved.
        if (compact.length == 43) candidates += compact to null
        // Legacy formatter: 43 data characters with 10 hyphens inserted every 5th position.
        if (compact.length == 53 &&
            (4 until compact.length step 5).all { compact[it] == '-' }
        ) {
            candidates += compact.filterIndexed { index, _ -> index % 5 != 4 } to null
        }
        // Last resort for a legacy code whose raw key had no hyphen characters. This is
        // only reached after the structure-preserving candidates above.
        if (compact.length == 53 && compact.contains("-")) {
            candidates += compact.replace("-", "") to null
        }
        for ((candidate, expected) in candidates.distinctBy { it.first }) {
            try {
                val decoded = Base64.getUrlDecoder().decode(candidate)
                if (decoded.size != 32) continue
                if (expected != null &&
                    !expected.equals(recoveryChecksum(decoded), ignoreCase = true)
                ) {
                    continue
                }
                return decoded
            } catch (_: Exception) {
                // try the next candidate
            }
        }
        return null
    }

    fun wrapVaultKeyWithRecovery(recoveryKey: ByteArray, vaultKey: ByteArray): CipherResult =
        encryptAesGcm(recoveryKey, vaultKey, "webauth-vault-recovery-v1".toByteArray())

    fun unwrapVaultKeyWithRecovery(
        recoveryKey: ByteArray,
        ciphertext: ByteArray,
        nonce: ByteArray,
    ): ByteArray = decryptAesGcm(
        recoveryKey,
        ciphertext,
        nonce,
        "webauth-vault-recovery-v1".toByteArray(),
    )

    fun wrapVaultKey(masterKey: ByteArray, vaultKey: ByteArray): CipherResult =
        encryptAesGcm(masterKey, vaultKey, VK_AAD.toByteArray())

    fun unwrapVaultKey(masterKey: ByteArray, ciphertext: ByteArray, nonce: ByteArray): ByteArray =
        decryptAesGcm(masterKey, ciphertext, nonce, VK_AAD.toByteArray())

    fun encryptItem(
        vaultKey: ByteArray,
        itemId: String,
        itemType: String,
        version: Int,
        plaintext: String,
    ): CipherResult {
        val safeType = itemType.ifBlank { "login" }
        val key = hkdf(
            vaultKey,
            "$itemId:$safeType:$version".toByteArray(),
            "webauth-vault-item-key-v2".toByteArray(),
        )
        val aad = "$ITEM_AAD_V2_PREFIX$itemId:$safeType:$version"
        return encryptAesGcm(key, plaintext.toByteArray(Charsets.UTF_8), aad.toByteArray())
    }

    fun decryptItemWithFormat(
        vaultKey: ByteArray,
        itemId: String,
        itemType: String,
        version: Int,
        ciphertext: ByteArray,
        nonce: ByteArray,
        allowLegacyV1: Boolean = true,
    ): DecryptedItem {
        val safeType = itemType.ifBlank { "login" }
        return try {
            val key = hkdf(
                vaultKey,
                "$itemId:$safeType:$version".toByteArray(),
                "webauth-vault-item-key-v2".toByteArray(),
            )
            val aad = "$ITEM_AAD_V2_PREFIX$itemId:$safeType:$version"
            DecryptedItem(
                decryptAesGcm(key, ciphertext, nonce, aad.toByteArray()).toString(Charsets.UTF_8),
                2,
            )
        } catch (v2Failure: Exception) {
            if (!allowLegacyV1) throw v2Failure
            // Legacy v1 item. The caller must migrate this only if it actually
            // decoded as v1, and must mark a successful v2 read as v2 so a
            // later v1 substitution cannot use the fallback.
            val legacyKey = hkdf(vaultKey, itemId.toByteArray(), "webauth-vault-item-key-v1".toByteArray())
            DecryptedItem(
                decryptAesGcm(legacyKey, ciphertext, nonce, (ITEM_AAD_PREFIX + itemId).toByteArray())
                    .toString(Charsets.UTF_8),
                1,
            )
        }
    }

    fun decryptItem(
        vaultKey: ByteArray,
        itemId: String,
        itemType: String,
        version: Int,
        ciphertext: ByteArray,
        nonce: ByteArray,
        allowLegacyV1: Boolean = true,
    ): String = decryptItemWithFormat(
        vaultKey, itemId, itemType, version, ciphertext, nonce, allowLegacyV1
    ).plaintext

    private fun encryptAesGcm(key: ByteArray, plaintext: ByteArray, aad: ByteArray): CipherResult {
        val nonce = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return CipherResult(cipher.doFinal(plaintext), nonce)
    }

    private fun decryptAesGcm(key: ByteArray, ciphertext: ByteArray, nonce: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(salt, ikm)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val output = ByteArray(32)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < output.size) {
            mac.reset()
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, output.size - offset)
            System.arraycopy(previous, 0, output, offset, take)
            offset += take
            counter++
        }
        return output
    }

    fun b64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)
    fun unb64(value: String): ByteArray = Base64.getDecoder().decode(value)
    fun sha256(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
}
