package superagent.android.node

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Connection metadata that is not secret and may be shown back to the user. */
internal data class NodeEnrollmentMeta(
    val endpoint: String,
    val nodeId: String,
    val tlsFingerprint: String?,
)

/** The long term device credential together with the metadata it is bound to. */
internal data class NodeEnrollment(
    val endpoint: String,
    val nodeId: String,
    val credential: String,
    val tlsFingerprint: String? = null,
) {
    val meta: NodeEnrollmentMeta
        get() = NodeEnrollmentMeta(endpoint, nodeId, tlsFingerprint)
}

/** The verified enrollment and an opaque identifier for this exact authenticated seal. */
internal class VerifiedNodeEnrollment(val enrollment: NodeEnrollment, val epoch: String)

/** The three states the local enrollment can be in. */
internal sealed class NodeCredentialState {
    /** Nothing was provisioned yet. */
    object Absent : NodeCredentialState()

    /** The enrollment is present and can be decrypted. */
    object Available : NodeCredentialState()

    /**
     * The enrollment file exists but the key is gone, revoked or the file was
     * tampered with. Only a fresh manual provisioning can recover.
     */
    object Unreadable : NodeCredentialState()
}

/** Raised when the stored enrollment cannot be recovered and has to be re-provisioned. */
internal class NodeCredentialUnreadableException(message: String) : IllegalStateException(message)

/**
 * Stores the long term node credential of this app.
 *
 * The credential is sealed with AES/GCM under a key that lives in the AndroidKeyStore
 * and can never be exported. The connection metadata is sealed together with the
 * credential and is used as the additional authenticated data, so endpoint, node id and
 * certificate fingerprint cannot be swapped without breaking the seal. The blob is
 * written to a staging file first and renamed afterwards, so an interrupted write never
 * leaves a half committed enrollment behind.
 *
 * Only this alias is ever touched, so other keys of the app stay untouched, and the
 * plaintext credential never reaches the disk.
 */
internal class NodeCredentialStore(context: Context) {

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "superagent.node.device.credential.v1"
        const val FILE_NAME = "node_enrollment.v1"
        const val STAGING_FILE_NAME = "node_enrollment.v1.staging"
        const val FORMAT_TAG = "SA-NODE-ENROLLMENT-V1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        const val TAG_LENGTH_BITS = 128
        const val LINE_COUNT = 6
        const val DAMAGED = "The local enrollment file is damaged and has to be provisioned again"
    }

    private val appContext = context.applicationContext
    private val enrollmentFile = File(appContext.noBackupFilesDir, FILE_NAME)
    private val stagingFile = File(appContext.noBackupFilesDir, STAGING_FILE_NAME)

    /** Cheap check that does not touch the key material. */
    fun isEnrolled(): Boolean = enrollmentFile.isFile

    /** Metadata of the stored enrollment, or null when nothing is provisioned. */
    fun readMeta(): NodeEnrollmentMeta? {
        if (!enrollmentFile.isFile) return null
        val lines = readLines() ?: throw NodeCredentialUnreadableException(DAMAGED)
        val header = readHeader(lines) ?: throw NodeCredentialUnreadableException(DAMAGED)
        return NodeEnrollmentMeta(header.endpoint, header.nodeId, header.fingerprint)
    }

    /** The stored enrollment including the decrypted credential. */
    fun read(): NodeEnrollment? = readBound()?.enrollment

    /** Reads the enrollment and binds caches to it without persisting a digest of the bearer. */
    fun readBound(): VerifiedNodeEnrollment? {
        if (!enrollmentFile.isFile) return null
        val lines = readLines() ?: throw NodeCredentialUnreadableException(DAMAGED)
        val header = readHeader(lines) ?: throw NodeCredentialUnreadableException(DAMAGED)
        val iv = decodeBytes(lines[4]) ?: throw NodeCredentialUnreadableException(DAMAGED)
        val ciphertext = decodeBytes(lines[5]) ?: throw NodeCredentialUnreadableException(DAMAGED)
        val plaintext = decrypt(iv, ciphertext, header)
        val enrollment = NodeEnrollment(
            endpoint = header.endpoint,
            nodeId = header.nodeId,
            credential = String(plaintext, StandardCharsets.UTF_8),
            tlsFingerprint = header.fingerprint,
        )
        val epoch = NodeDigest.sha256Hex("superagent.node.seal.v1\n" + lines[4] + "\n" + lines[5])
        return VerifiedNodeEnrollment(enrollment, epoch)
    }

    /** Current state of the local enrollment. */
    fun inspect(): NodeCredentialState {
        if (!enrollmentFile.isFile) return NodeCredentialState.Absent
        return try {
            read()
            NodeCredentialState.Available
        } catch (unreadable: NodeCredentialUnreadableException) {
            NodeCredentialState.Unreadable
        }
    }

    /** Unchanged settings keep the existing authenticated seal and all grants bound to that trust. */
    fun write(enrollment: NodeEnrollment, rePair: Boolean = false): NodeEnrollmentWriteResult =
        NodeEnrollmentMutation.run {
            val previous = try {
                read()
            } catch (_: NodeCredentialUnreadableException) {
                // Recovering a credential we cannot authenticate is a fresh trust decision, not a no-op.
                null
            }
            applyNodeEnrollmentWrite(previous, enrollment, rePair) {
                val body = try {
                    seal(enrollment, obtainKey())
                } catch (_: KeyPermanentlyInvalidatedException) {
                    // The device key was invalidated, only a fresh one can seal the credential.
                    invalidateKey()
                    seal(enrollment, obtainKey())
                }
                writeAtomically(body) {
                    // Stage the replacement before revocation, then durably discard old grants before the new
                    // destination can ever be read. If that revocation fails, keep the old enrollment file.
                    if (!superagent.android.nativecapability.NoticeGrants(appContext).forgetAll()) {
                        throw IOException("The previous notification grants could not be revoked")
                    }
                }
            }
        }

    private fun seal(enrollment: NodeEnrollment, key: SecretKey): ByteArray {
        val header = headerText(enrollment.endpoint, enrollment.nodeId, enrollment.tlsFingerprint)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(header.toByteArray(StandardCharsets.UTF_8))
        val ciphertext = cipher.doFinal(enrollment.credential.toByteArray(StandardCharsets.UTF_8))
        val iv = cipher.iv
        check(iv.size == IV_LENGTH) { "The cipher did not provide a fresh initialization vector" }
        return buildString {
            append(header)
            append(encodeBytes(iv)).append('\n')
            append(encodeBytes(ciphertext)).append('\n')
        }.toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Removes the enrollment. The credential file goes first and the key afterwards, so
     * the sealed bytes are worthless even when the flash keeps a stale copy. Only the
     * alias of this store is deleted, every other key of the app stays in place.
     */
    fun clear() {
        NodeEnrollmentMutation.run {
            superagent.android.nativecapability.NoticeGrants(appContext).forgetAll()
            enrollmentFile.delete()
            stagingFile.delete()
            try {
                val keyStore = loadKeyStore() ?: return@run
                if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: Exception) {
                // The sealed bytes are gone, a leftover alias cannot decrypt anything.
            }
        }
    }

    private data class Header(
        val endpoint: String,
        val nodeId: String,
        val fingerprint: String?,
        val text: String,
    )

    private fun headerText(endpoint: String, nodeId: String, fingerprint: String?): String = buildString {
        append(FORMAT_TAG).append('\n')
        append(encodeText(endpoint)).append('\n')
        append(encodeText(nodeId)).append('\n')
        append(encodeText(fingerprint.orEmpty())).append('\n')
    }

    private fun readHeader(lines: List<String>): Header? {
        if (lines.size != LINE_COUNT || lines[0] != FORMAT_TAG) return null
        val endpoint = decodeText(lines[1]) ?: return null
        val nodeId = decodeText(lines[2]) ?: return null
        val fingerprint = decodeText(lines[3])?.ifEmpty { null }
        val rebuilt = headerText(endpoint, nodeId, fingerprint)
        if (rebuilt != lines[0] + "\n" + lines[1] + "\n" + lines[2] + "\n" + lines[3] + "\n") return null
        return Header(endpoint, nodeId, fingerprint, rebuilt)
    }

    private fun readLines(): List<String>? = try {
        enrollmentFile.readLines(StandardCharsets.UTF_8)
    } catch (failure: IOException) {
        null
    }

    private fun decrypt(iv: ByteArray, ciphertext: ByteArray, header: Header): ByteArray {
        val key = existingKey() ?: throw NodeCredentialUnreadableException(
            "The device key is no longer available and has to be provisioned again",
        )
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            cipher.updateAAD(header.text.toByteArray(StandardCharsets.UTF_8))
            cipher.doFinal(ciphertext)
        } catch (failure: Exception) {
            // Never surface the cause, it may carry material of the sealed blob.
            throw NodeCredentialUnreadableException(
                "The stored credential could not be decrypted and has to be provisioned again",
            )
        }
    }

    private fun obtainKey(): SecretKey {
        loadKeyStore()?.let { keyStore ->
            val existing = try {
                keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            } catch (failure: Exception) {
                null
            }
            if (existing != null) return existing
            // An unusable alias must not block a fresh provisioning.
            invalidateKey()
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    /** Drops the alias of this store only, every other key of the app stays in place. */
    private fun invalidateKey() {
        try {
            val keyStore = loadKeyStore() ?: return
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        } catch (failure: Exception) {
            // A new alias is created below either way.
        }
    }

    private fun existingKey(): SecretKey? {
        val keyStore = loadKeyStore() ?: return null
        return try {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (failure: Exception) {
            null
        }
    }

    private fun loadKeyStore(): KeyStore? = try {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    } catch (failure: Exception) {
        null
    }

    private fun writeAtomically(payload: ByteArray, beforeCommit: () -> Unit) {
        stagingFile.delete()
        try {
            FileOutputStream(stagingFile).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            beforeCommit()
            if (!stagingFile.renameTo(enrollmentFile)) throw IOException("The enrollment file could not be committed")
        } finally {
            stagingFile.delete()
        }
    }

    private fun encodeText(value: String): String =
        Base64.encodeToString(value.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)

    private fun encodeBytes(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)

    private fun decodeText(value: String): String? = try {
        String(Base64.decode(value, Base64.NO_WRAP), StandardCharsets.UTF_8)
    } catch (failure: IllegalArgumentException) {
        null
    }

    private fun decodeBytes(value: String): ByteArray? = try {
        Base64.decode(value, Base64.NO_WRAP)
    } catch (failure: IllegalArgumentException) {
        null
    }
}
