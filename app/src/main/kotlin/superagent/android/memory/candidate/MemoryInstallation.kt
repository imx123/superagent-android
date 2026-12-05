package superagent.android.memory.candidate

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeJsonWriter

/**
 * The identity of the installation of this app.
 *
 * The installation is what the control plane fences a key by: a key of one installation may
 * never sign for another, and an installation that was replaced is retired as soon as a key
 * of the new installation is registered. The installation is therefore written once and kept,
 * and it only changes when the person of this device asks for a new one.
 *
 * The material of an installation is public. It is the name of the installation, the name of
 * its key and the public key of that key, and it is what the operator registers at the control
 * plane. **It holds no secret**: the private key stays in the key store of the platform and
 * the credential of the node is never part of it.
 */
internal data class MemoryInstallation(
    /** The name of this installation. */
    val installationId: String,
    /** The name of the key of this installation. */
    val keyId: String,
    /** The public key of this installation, in the base64url form of its SPKI DER. */
    val publicKey: String,
) {
    /**
     * The body the operator posts to the control plane.
     *
     * The body holds exactly the three fields the route of the console reads and nothing
     * else: the name of the installation, the name of its key and the public key of that key.
     * The node is not part of the body, because the route names it in the path, and the
     * credential of the node is never part of it either.
     */
    fun registrationBody(): String {
        val body = NodeJsonWriter()
        body.put("installationId", installationId)
        body.put("keyId", keyId)
        body.put("publicKey", publicKey)
        return body.build()
    }
}

/**
 * The identity of the installation of this app, as it is kept on the device.
 *
 * The file lives in the private directory of the app and outside of the backup, so the
 * identity of this installation never travels to another device. It holds the three public
 * values of the installation and nothing else.
 */
internal class MemoryInstallationStore(private val file: File) {
    fun hasRecord(): Boolean = file.exists()

    /** The installation of this device, or null when there is none yet. */
    fun read(): MemoryInstallation? {
        if (!file.isFile) return null
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val installationId = root.text("installationId") ?: return null
        val keyId = root.text("keyId") ?: return null
        val publicKey = root.text("publicKey") ?: return null
        if (!isMemoryToken(installationId) || !isMemoryToken(keyId)) return null
        if (MemoryBase64Url.decode(publicKey) == null) return null
        return MemoryInstallation(installationId, keyId, publicKey)
    }

    /** Writes the installation of this device. */
    fun write(installation: MemoryInstallation) {
        val body = NodeJsonWriter()
        body.put("installationId", installation.installationId)
        body.put("keyId", installation.keyId)
        body.put("publicKey", installation.publicKey)
        val bytes = body.build().toByteArray(StandardCharsets.UTF_8)
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw MemoryInstallationException("The directory of the installation could not be created")
        }
        val staging = File(file.path + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw MemoryInstallationException("The installation could not be written", failure)
        }
        if (!staging.renameTo(file)) {
            staging.delete()
            throw MemoryInstallationException("The installation could not be published")
        }
    }

    companion object {
        /** The name of the directory of the memory candidates of this app. */
        const val DIRECTORY_NAME = "memory-candidate"

        /** The name of the file that holds the installation of this app. */
        const val FILE_NAME = "installation.json"

        private const val STAGING_SUFFIX = ".staging"

        /** Opens the store of the installation of this app. */
        fun open(context: Context): MemoryInstallationStore {
            val directory = File(context.noBackupFilesDir, DIRECTORY_NAME)
            return MemoryInstallationStore(File(directory, FILE_NAME))
        }
    }
}

/**
 * The installation of this app and the key that signs its statements.
 *
 * The manager owns the one time flow of the registration material: the installation is made
 * once, it is kept, and it is read again whenever the screen is opened. A new key or a new
 * installation only happens when the person of this device asks for it, so nothing changes
 * behind the back of the user and no statement is ever signed with another key than the one
 * that was shown.
 */
internal class MemoryInstallationManager(
    private val store: MemoryInstallationStore,
    private val signer: MemoryStatementSigner,
) {

    /**
     * The installation of this device, made when it is not there yet.
     *
     * The key of the platform is generated the first time the installation is needed, and the
     * public material of it is written to the disk right away, so the registration material
     * of this device is the same after a restart of the app.
     */
    fun forPairing(): MemoryInstallation = synchronized(pairingLock) {
        store.read()?.let { return@synchronized it }
        // Corrupt or missing metadata must never silently rotate a previous installation key.
        if (store.hasRecord() || signer.hasKey()) throw MemoryInstallationException("installation_changed")
        create(newInstallationId(), replaceKey = false)
    }

    fun current(): MemoryInstallation {
        val stored = store.read()
        if (stored != null) return stored
        return create(newInstallationId(), replaceKey = true)
    }

    /**
     * Replaces the key of this installation and keeps the installation itself.
     *
     * The control plane takes the old key away when the new one is registered, so the two
     * keys are never in force at the same time. The statements that were signed with the old
     * key keep their signature and are refused by the control plane; they are never signed
     * again under the new key.
     */
    fun rotateKey(): MemoryInstallation {
        val stored = store.read()
        val installationId = stored?.installationId ?: newInstallationId()
        return create(installationId, replaceKey = true)
    }

    /**
     * Starts a new installation of this app.
     *
     * The installation gets a name of its own and a key of its own, the way a reinstalled app
     * would. The control plane retires the installation that was there before, so the old
     * installation can no longer buy a statement.
     */
    fun newInstallation(): MemoryInstallation = create(newInstallationId(), replaceKey = true)

    /** Builds an installation, writes it and returns it. */
    private fun create(installationId: String, replaceKey: Boolean): MemoryInstallation {
        val der = if (replaceKey) signer.replaceKey() else signer.ensureKey()
        val keyId = signer.keyId() ?: throw MemoryInstallationException(
            "The key of this installation could not be named",
        )
        val installation = MemoryInstallation(
            installationId = installationId,
            keyId = keyId,
            publicKey = MemoryBase64Url.encode(der),
        )
        store.write(installation)
        return installation
    }

    /** A name of an installation. */
    private fun newInstallationId(): String = "install-" + UUID.randomUUID().toString()

    companion object {
        private val pairingLock = Any()

        /** Opens the manager of the installation of this app. */
        fun open(context: Context): MemoryInstallationManager = MemoryInstallationManager(
            store = MemoryInstallationStore.open(context),
            signer = MemoryStatementSigner(),
        )
    }
}

/** Raised when the installation of this app cannot be read or cannot be written. */
internal class MemoryInstallationException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}
