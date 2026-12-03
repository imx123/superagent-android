package superagent.android.memory.candidate

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import superagent.android.node.NodeDigest

/**
 * The key of this device that signs the statements of its person.
 *
 * The key is an EC key on the curve `secp256r1` (P-256) that lives in the Android KeyStore of
 * this app. **The private key never leaves the key store**: it is generated there, it signs
 * there and it cannot be exported, so it never reaches a file, a log line, an intent, the
 * runtime of the worker, a tool or a shell.
 *
 * The key is its own thing and shares nothing with the credential of the node: the credential
 * of the node proves that this device is this device, and the key of the statements proves
 * that this installation confirmed this statement. They are kept apart, they are rotated
 * apart and one of them never stands in for the other.
 *
 * The signature is the DER form of a SHA256withECDSA signature and the public key is the
 * SPKI DER form of the same key, exactly as the control plane reads them.
 */
internal class MemoryStatementSigner(private val alias: String = DEFAULT_ALIAS) : MemoryStatementKey {

    /**
     * The public key of this device, in the SPKI DER form, or null when there is no key yet.
     *
     * The public key is public material: the operator registers it at the control plane and
     * it never signs anything by itself.
     */
    override fun publicKeyDer(): ByteArray? {
        val keyStore = loadKeyStore() ?: return null
        return try {
            if (!keyStore.containsAlias(alias)) return null
            val certificate = keyStore.getCertificate(alias) ?: return null
            certificate.publicKey.encoded
        } catch (failure: Exception) {
            null
        }
    }

    /**
     * The name of the key of this device, or null when there is no key yet.
     *
     * The name is derived from the public key, so a key that was replaced gets a name of its
     * own and the name of the key that was replaced never names another key.
     */
    override fun keyId(): String? {
        val der = publicKeyDer() ?: return null
        return "key-" + NodeDigest.sha256Hex(der).substring(0, KEY_ID_LENGTH)
    }

    /**
     * Signs the bytes of one statement.
     *
     * The signature is the DER form of a SHA256withECDSA signature over exactly the bytes that
     * were given. The control plane builds the same bytes again and checks the signature over
     * them, so a signature that was made over anything else is worthless there.
     */
    override fun sign(input: String): ByteArray {
        val privateKey = privateKey() ?: throw MemoryStatementKeyException(
            "The key of this installation is not there",
        )
        return try {
            val signature = Signature.getInstance(SIGNATURE_ALGORITHM)
            signature.initSign(privateKey)
            signature.update(input.toByteArray(Charsets.UTF_8))
            signature.sign()
        } catch (failure: Exception) {
            throw MemoryStatementKeyException("Android 无法使用当前安装密钥签名", failure)
        }
    }

    /**
     * The key of this device, generated when there is none yet.
     *
     * The key of an installation is made once and kept, so the registration material of this
     * installation stays the same when the screen is opened again.
     */
    override fun ensureKey(): ByteArray = publicKeyDer() ?: generateKey()

    /**
     * Replaces the key of this device with a new one.
     *
     * The old key is taken away first, so there is never a moment in which two keys of this
     * installation are in force here. The statements that were signed with the old key keep
     * their own signature and are never signed again: the control plane refuses them, and the
     * person has to confirm the statement again under a new intent.
     */
    override fun replaceKey(): ByteArray = generateKey()

    /** True when this device already holds a key. */
    override fun hasKey(): Boolean = publicKeyDer() != null

    /** Generates the key of this device and returns its public key. */
    private fun generateKey(): ByteArray {
        deleteKey()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        val keyPair: KeyPair = generator.generateKeyPair()
        return keyPair.public.encoded
    }

    /** The private key of this device, or null when there is none. */
    private fun privateKey(): java.security.PrivateKey? {
        val keyStore = loadKeyStore() ?: return null
        return try {
            if (!keyStore.containsAlias(alias)) return null
            keyStore.getKey(alias, null) as? java.security.PrivateKey
        } catch (failure: Exception) {
            null
        }
    }

    /** Takes the key of this device away. Only this alias is touched. */
    private fun deleteKey() {
        try {
            val keyStore = loadKeyStore() ?: return
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        } catch (failure: Exception) {
            // A new key is generated below either way.
        }
    }

    private fun loadKeyStore(): KeyStore? = try {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    } catch (failure: Exception) {
        null
    }

    companion object {
        /** The name of the key of this device in the key store of the platform. */
        const val DEFAULT_ALIAS = "superagent.memory.statement.v1"

        /** The number of hexadecimal characters of the digest the name of the key is derived from. */
        const val KEY_ID_LENGTH = 32

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val CURVE = "secp256r1"
        private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    }
}

/** Raised when the key of this installation cannot be used. */
internal class MemoryStatementKeyException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
