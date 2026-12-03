package superagent.android.worker

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import cc.noharry.agent.spi.model.ModelClient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * The route of the worker model that was provisioned on this device.
 *
 * The api key is the only secret of the route. It is sealed together with the route
 * metadata, so the provider, the model and the base url can never be swapped without
 * breaking the seal, and it never leaves this process in clear text.
 */
internal data class AndroidWorkerModelRoute(
    /** The logical provider name, for example `openai-compatible`. */
    val provider: String,
    /** The logical model name that the worker asks for. */
    val model: String,
    /** The https origin of the OpenAI compatible endpoint, without a trailing slash. */
    val baseUrl: String,
    /** The bearer of the endpoint. It is never logged, never answered and never persisted. */
    val apiKey: String,
    /** The optional SHA-256 fingerprint of the leaf certificate of the endpoint. */
    val tlsFingerprint: String? = null,
)

/**
 * The state of the provisioned worker model.
 */
internal sealed class AndroidWorkerModelState {
    /** Nothing is provisioned yet. */
    object Absent : AndroidWorkerModelState()

    /** The provisioned worker model is present and could be opened. */
    object Available : AndroidWorkerModelState()

    /**
     * The provisioned worker model exists but the device key is gone or the file was
     * tampered with. Only a fresh manual provisioning can recover.
     */
    object Unreadable : AndroidWorkerModelState()
}

/**
 * Stores the worker model of this app.
 *
 * The api key is sealed with AES/GCM under a key that lives in the AndroidKeyStore and
 * can never be exported. The route metadata is sealed together with the key, so it is
 * authenticated by the same tag and can never be swapped silently. The blob is written
 * to a staging file first and renamed afterwards, so an interrupted write never leaves a
 * half committed route behind.
 *
 * The alias of this store is its own, so the credential of the node connection and the
 * bearer of the model are two different secrets with two different keys. A key that is
 * meant for the control plane can therefore never be used for the model endpoint.
 */
internal class AndroidWorkerModelStore(context: Context) {

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "superagent.android.worker.model.v1"
        const val FILE_NAME = "worker_model.v1"
        const val STAGING_FILE_NAME = "worker_model.v1.staging"
        const val FORMAT_TAG = "SA-WORKER-MODEL-V1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        const val TAG_LENGTH_BITS = 128
        const val LINE_COUNT = 3
    }

    private val appContext = context.applicationContext
    private val routeFile = File(appContext.noBackupFilesDir, FILE_NAME)
    private val stagingFile = File(appContext.noBackupFilesDir, STAGING_FILE_NAME)

    /** Serializes the reads and the writes of the store against each other. */
    private val lock = Any()

    /**
     * Builds the model client of the provisioned route.
     *
     * The result is null whenever the route cannot be used, so the caller never talks to
     * an endpoint that was not provisioned on this device. A requested provider or model
     * has to match the provisioned one exactly. Only a value that was not requested at
     * all falls back to the provisioned route, there is no implicit public default.
     */
    fun createClient(provider: String?, model: String?): ModelClient? {
        val route = try {
            read() ?: return null
        } catch (unreadable: AndroidWorkerModelUnreadableException) {
            // A route that cannot be opened is a route that is not used.
            return null
        }
        val wantedProvider = provider?.trim().orEmpty()
        val wantedModel = model?.trim().orEmpty()
        if (wantedProvider.isNotEmpty()) {
            if (AndroidWorkerModelRouteValidator.normalizeProvider(wantedProvider) == null) return null
            if (wantedProvider != route.provider) return null
        }
        if (wantedModel.isNotEmpty()) {
            if (AndroidWorkerModelRouteValidator.normalizeModel(wantedModel) == null) return null
            if (wantedModel != route.model) return null
        }
        return AndroidWorkerOpenAiClient(route)
    }

    /** The state of the provisioned route, without the secret. */
    fun inspect(): AndroidWorkerModelState {
        if (!routeFile.isFile) return AndroidWorkerModelState.Absent
        return try {
            read()
            AndroidWorkerModelState.Available
        } catch (unreadable: AndroidWorkerModelUnreadableException) {
            AndroidWorkerModelState.Unreadable
        }
    }

    /** The metadata of the provisioned route, without the secret. */
    fun readMeta(): AndroidWorkerModelRouteMeta? {
        if (!routeFile.isFile) return null
        val lines = readLines() ?: throw AndroidWorkerModelUnreadableException(DAMAGED)
        val route = open(lines)
        return AndroidWorkerModelRouteMeta(route.provider, route.model, route.baseUrl, route.tlsFingerprint)
    }

    /**
     * Seals the route and commits it with a single atomic rename.
     *
     * The route is written by the debug surface only, the api key arrives through the
     * pipe of the provider and never through an argument, an extra or a file on the
     * phone.
     */
    fun write(route: AndroidWorkerModelRoute) = synchronized(lock) {
        val body = try {
            seal(route, obtainKey())
        } catch (invalidated: KeyPermanentlyInvalidatedException) {
            // The device key was invalidated, only a fresh one can seal the route.
            invalidateKey()
            seal(route, obtainKey())
        }
        writeAtomically(body)
    }

    /**
     * Removes the provisioned route.
     *
     * The sealed file goes first and the key afterwards, so the sealed bytes are
     * worthless even when the flash keeps a stale copy. Only the alias of this store is
     * deleted, every other key of the app stays in place.
     */
    fun clear() = synchronized(lock) {
        routeFile.delete()
        stagingFile.delete()
        try {
            val keyStore = loadKeyStore() ?: return@synchronized
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        } catch (failure: Exception) {
            // The sealed bytes are gone, a leftover alias cannot decrypt anything.
        }
    }

    /** Opens the provisioned route, or null when nothing was provisioned. */
    fun read(): AndroidWorkerModelRoute? = synchronized(lock) {
        if (!routeFile.isFile) return@synchronized null
        val lines = readLines() ?: throw AndroidWorkerModelUnreadableException(DAMAGED)
        open(lines)
    }

    private fun open(lines: List<String>): AndroidWorkerModelRoute {
        if (lines.size != LINE_COUNT || lines[0] != FORMAT_TAG) {
            throw AndroidWorkerModelUnreadableException(DAMAGED)
        }
        val iv = decodeBytes(lines[1]) ?: throw AndroidWorkerModelUnreadableException(DAMAGED)
        val ciphertext = decodeBytes(lines[2]) ?: throw AndroidWorkerModelUnreadableException(DAMAGED)
        val plaintext = decrypt(iv, ciphertext)
        val route = parse(plaintext) ?: throw AndroidWorkerModelUnreadableException(DAMAGED)
        return route
    }

    private fun seal(route: AndroidWorkerModelRoute, key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        // The route metadata is inside the ciphertext, so the tag covers it as well.
        cipher.updateAAD(FORMAT_TAG.toByteArray(StandardCharsets.UTF_8))
        val ciphertext = cipher.doFinal(render(route).toByteArray(StandardCharsets.UTF_8))
        val iv = cipher.iv
        check(iv.size == IV_LENGTH) { "The cipher did not provide a fresh initialization vector" }
        return buildString {
            append(FORMAT_TAG).append('\n')
            append(encodeBytes(iv)).append('\n')
            append(encodeBytes(ciphertext)).append('\n')
        }.toByteArray(StandardCharsets.UTF_8)
    }

    private fun render(route: AndroidWorkerModelRoute): String {
        val document = JSONObject()
        document.put("provider", route.provider)
        document.put("model", route.model)
        document.put("baseUrl", route.baseUrl)
        document.put("apiKey", route.apiKey)
        route.tlsFingerprint?.let { document.put("tlsFingerprint", it) }
        return document.toString()
    }

    private fun parse(plaintext: ByteArray): AndroidWorkerModelRoute? {
        val document = try {
            JSONObject(String(plaintext, StandardCharsets.UTF_8))
        } catch (failure: Exception) {
            return null
        }
        val provider = document.opt("provider") as? String ?: return null
        val model = document.opt("model") as? String ?: return null
        val baseUrl = document.opt("baseUrl") as? String ?: return null
        val apiKey = document.opt("apiKey") as? String ?: return null
        val fingerprint = when (val raw = document.opt("tlsFingerprint")) {
            null, JSONObject.NULL -> null
            is String -> raw.ifEmpty { null }
            else -> return null
        }
        return AndroidWorkerModelRoute(provider, model, baseUrl, apiKey, fingerprint)
    }

    private fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val key = existingKey() ?: throw AndroidWorkerModelUnreadableException(
            "The device key is no longer available and has to be provisioned again",
        )
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            cipher.updateAAD(FORMAT_TAG.toByteArray(StandardCharsets.UTF_8))
            cipher.doFinal(ciphertext)
        } catch (failure: Exception) {
            // Never surface the cause, it may carry material of the sealed blob.
            throw AndroidWorkerModelUnreadableException(
                "The provisioned model could not be decrypted and has to be provisioned again",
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

    private fun readLines(): List<String>? = try {
        routeFile.readLines(StandardCharsets.UTF_8)
    } catch (failure: IOException) {
        null
    }

    private fun writeAtomically(payload: ByteArray) {
        stagingFile.delete()
        try {
            FileOutputStream(stagingFile).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            stagingFile.delete()
            throw failure
        }
        if (!stagingFile.renameTo(routeFile)) {
            stagingFile.delete()
            throw IOException("The worker model file could not be committed")
        }
    }

    private fun encodeBytes(value: ByteArray): String =
        Base64.encodeToString(value, Base64.NO_WRAP)

    private fun decodeBytes(value: String): ByteArray? = try {
        Base64.decode(value, Base64.NO_WRAP)
    } catch (failure: IllegalArgumentException) {
        null
    }
}

/** The metadata of the provisioned route, without the secret. */
internal data class AndroidWorkerModelRouteMeta(
    val provider: String,
    val model: String,
    val baseUrl: String,
    val tlsFingerprint: String?,
)

/** Raised when the provisioned route cannot be recovered and has to be provisioned again. */
internal class AndroidWorkerModelUnreadableException(message: String) : IllegalStateException(message)

private const val DAMAGED = "The provisioned worker model is damaged and has to be provisioned again"
