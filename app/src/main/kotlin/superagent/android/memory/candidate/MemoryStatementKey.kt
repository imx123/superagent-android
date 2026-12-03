package superagent.android.memory.candidate

/**
 * The key of this device that signs the statements of its person.
 *
 * The interface is the seam between the key store of the platform and the code that prepares a
 * statement, so the whole path of a statement - the text, the scope, the bytes that are signed
 * and the candidate that waits in the queue - can be walked without a device and without a key
 * store.
 *
 * **The private key never crosses this interface.** The interface hands out the public key, the
 * name of the key and the signatures of statements; there is no way to ask it for the private
 * key, so a caller can never carry it away.
 */
internal interface MemoryStatementKey {

    /** The public key of this device in the SPKI DER form, or null when there is no key yet. */
    fun publicKeyDer(): ByteArray?

    /** The name of the key of this device, or null when there is no key yet. */
    fun keyId(): String?

    /** Signs the bytes of one statement and returns the DER form of the signature. */
    fun sign(input: String): ByteArray

    /** The key of this device, generated when there is none yet. */
    fun ensureKey(): ByteArray

    /** A new key of this device; the key that was there is taken away. */
    fun replaceKey(): ByteArray

    /** True when this device already holds a key. */
    fun hasKey(): Boolean
}
