package superagent.android.node

/**
 * A tiny JSON writer for the observation bodies.
 *
 * The bodies the node sends have a fixed shape, so they are written directly. That keeps the exact
 * bytes of the wire visible and lets the tests check them without a serializer.
 */
internal class NodeJsonWriter {
    private val parts = ArrayList<String>()

    /** Adds a string value. */
    fun put(name: String, value: String) {
        parts += quote(name) + ":" + quote(value)
    }

    /** Adds a whole number. */
    fun put(name: String, value: Long) {
        parts += quote(name) + ":" + value.toString()
    }

    /** Adds a boolean. */
    fun put(name: String, value: Boolean) {
        parts += quote(name) + ":" + value.toString()
    }

    /** Adds a nested object. */
    fun put(name: String, value: NodeJsonWriter) {
        parts += quote(name) + ":" + value.build()
    }

    /** Adds a raw JSON value, for example an empty array. */
    fun putRaw(name: String, value: String) {
        parts += quote(name) + ":" + value
    }

    /** Builds the JSON object. */
    fun build(): String = "{" + parts.joinToString(separator = ",") + "}"

    companion object {
        /** Writes a JSON string literal, escaping everything the format requires. */
        fun quote(value: String): String {
            val text = StringBuilder(value.length + 2)
            text.append('"')
            for (character in value) {
                when (character) {
                    '"' -> text.append("\\\"")
                    '\\' -> text.append("\\\\")
                    '\n' -> text.append("\\n")
                    '\r' -> text.append("\\r")
                    '\t' -> text.append("\\t")
                    '\b' -> text.append("\\b")
                    else -> {
                        if (character < ' ') {
                            text.append("\\u")
                            text.append(character.code.toString(16).padStart(4, '0'))
                        } else {
                            text.append(character)
                        }
                    }
                }
            }
            text.append('"')
            return text.toString()
        }
    }
}
