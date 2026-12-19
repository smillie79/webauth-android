package au.com.webauth

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Non-exportable Android Keystore key used to sign every vault API request. */
object DeviceSigner {
    private const val ALIAS = "webauth_device_signing_key_v1"

    fun ensureKey(): PrivateKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? PrivateKey)?.let { return it }
        val generator = java.security.KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            "AndroidKeyStore",
        )
        generator.initialize(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKeyPair().private
    }

    fun publicKeyBase64(): String {
        ensureKey()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val certificate = store.getCertificate(ALIAS)
        return Base64.getEncoder().encodeToString(certificate.publicKey.encoded)
    }

    fun sign(data: ByteArray): ByteArray {
        val signer = Signature.getInstance(SHA256)
        signer.initSign(ensureKey())
        signer.update(data)
        return signer.sign()
    }

    private const val SHA256 = "SHA256withECDSA"
}
