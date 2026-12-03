package superagent.android.memory.candidate

/**
 * The bytes one statement of a person is signed over.
 *
 * The form is fixed by the control plane: a JSON tuple of the version, the domain and the
 * facts the statement is about, in one order. The separator of a JSON tuple is unambiguous,
 * because every part is a JSON string and a string that holds a separator holds it escaped, so
 * no two different statements share one signature and a signature of one statement may never
 * be carried by another.
 *
 * **The bytes are written exactly as `JSON.stringify` writes them.** The control plane builds
 * the same tuple again and checks the signature over exactly those bytes, so a single
 * difference in the escaping - a form feed written with its short form instead of the long
 * one, a lone surrogate written raw instead of escaped - would make every signature of this
 * device fail for a reason nobody could see. The escaping below is therefore written out by
 * hand and checked by a test that holds the expected text of the control plane.
 */
internal object MemoryStatementCanonical {

    /** The version of the ingress this device speaks. */
    const val VERSION = 1

    /**
     * The domain a signed statement belongs to.
     *
     * The signature covers this string, so a signature that was made for something else is not
     * a signature of a statement, whatever else it may be a signature of.
     */
    const val DOMAIN = "superagent.memory.user-statement.v1"

    /**
     * The bytes of one statement.
     *
     * The order is the order of the control plane: the version, the domain, the node, the
     * installation, the key, the intent, the kind of the scope, the id of the scope and the
     * text of the person.
     */
    fun input(
        nodeId: String,
        installationId: String,
        keyId: String,
        intentId: String,
        scopeType: String,
        scopeId: String,
        content: String,
    ): String {
        val parts = ArrayList<String>(9)
        parts += VERSION.toString()
        parts += jsonString(DOMAIN)
        parts += jsonString(nodeId)
        parts += jsonString(installationId)
        parts += jsonString(keyId)
        parts += jsonString(intentId)
        parts += jsonString(scopeType)
        parts += jsonString(scopeId)
        parts += jsonString(content)
        return "[" + parts.joinToString(separator = ",") + "]"
    }

    /**
     * Writes a JSON string literal the way `JSON.stringify` writes it.
     *
     * The two quotation marks and the backslash are escaped, the six characters the format
     * names get their short form, every other character below the space gets the long form
     * with four hexadecimal digits, and a surrogate that stands for nothing on its own is
     * escaped as well. Every other character - including every character outside the ascii
     * range and a pair of surrogates that stands for one character - is written as it is.
     */
    fun jsonString(value: String): String {
        val text = StringBuilder(value.length + 2)
        text.append('"')
        var index = 0
        while (index < value.length) {
            val code = value[index].code
            when {
                code == QUOTE -> text.append("\\\"")
                code == BACKSLASH -> text.append("\\\\")
                code == 0x08 -> text.append("\\b")
                code == 0x09 -> text.append("\\t")
                code == 0x0a -> text.append("\\n")
                code == 0x0c -> text.append("\\f")
                code == 0x0d -> text.append("\\r")
                code < 0x20 -> text.append("\\u").append(hex(code))
                code in 0xd800..0xdbff -> {
                    val next = if (index + 1 < value.length) value[index + 1].code else -1
                    if (next in 0xdc00..0xdfff) {
                        // A pair of surrogates that stands for one character is written as it is.
                        text.append(value[index]).append(value[index + 1])
                        index += 1
                    } else {
                        // A surrogate that stands for nothing on its own is escaped.
                        text.append("\\u").append(hex(code))
                    }
                }
                code in 0xdc00..0xdfff -> text.append("\\u").append(hex(code))
                else -> text.append(value[index])
            }
            index += 1
        }
        text.append('"')
        return text.toString()
    }

    /** The four hexadecimal digits of a code point, in lower case. */
    private fun hex(code: Int): String = code.toString(16).padStart(4, '0')

    private const val QUOTE = 0x22
    private const val BACKSLASH = 0x5c
}
