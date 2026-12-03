package superagent.android.memory.downlink

import java.text.Normalizer
import java.util.Locale

/**
 * One hit of the local search of the approved memories.
 *
 * The hit carries the least a reader needs: the identity of the memory, its scope, its
 * fingerprint and a short excerpt of its text. The whole text of a memory never leaves the
 * cache through a search result, so a result of the screen cannot carry the whole account
 * into a log or into a context of a model.
 */
internal data class ApprovedMemoryHit(
    val memoryId: String,
    val fingerprint: String,
    val scopeType: ApprovedMemoryScopeType,
    val scopeId: String,
    /** The excerpt of the content around the first match. */
    val excerpt: String,
    /** The number of the words of the query the record holds. */
    val score: Int,
)

/**
 * The index of the local cache of the approved memories.
 *
 * **The index is built from the committed view and never from a half finished round.** The
 * view is the whole set of the records the control plane confirmed, so a record that the
 * control plane took away is gone from the index in the same step that took it away from the
 * cache. There is no tombstone and no second copy of a record that was taken away.
 *
 * The index is a keyword index. A word of the latin alphabet is a token of its own, and a run
 * of chinese characters is cut into the pairs of its neighbours, so a query of two characters
 * finds the text that holds them.
 */
internal class ApprovedMemoryIndex private constructor(
    private val documents: Map<String, ApprovedMemoryRecord>,
    private val postings: Map<String, Set<String>>,
) {

    /** The number of records in the index. */
    val size: Int get() = documents.size

    /**
     * Searches the index and returns the records a reader may read.
     *
     * The scopes of the reader are applied before the limit, so a record the reader may not
     * read is never even counted: it does not fill the place of a record the reader may read.
     */
    fun search(query: String, access: ApprovedMemoryAccess, limit: Int): List<ApprovedMemoryHit> {
        if (limit <= 0) return emptyList()
        val tokens = ApprovedMemoryTokens.of(query)
        if (tokens.isEmpty()) return emptyList()
        val scores = HashMap<String, Int>()
        for (token in tokens) {
            val ids = postings[token] ?: continue
            for (id in ids) scores[id] = (scores[id] ?: 0) + 1
        }
        val hits = ArrayList<ApprovedMemoryHit>(scores.size)
        for ((id, score) in scores) {
            val record = documents[id] ?: continue
            if (!access.allows(record.scopeType, record.scopeId)) continue
            hits += ApprovedMemoryHit(
                memoryId = record.memoryId,
                fingerprint = record.fingerprint,
                scopeType = record.scopeType,
                scopeId = record.scopeId,
                excerpt = excerpt(record.content, tokens),
                score = score,
            )
        }
        hits.sortWith(compareByDescending<ApprovedMemoryHit> { it.score }.thenBy { it.memoryId })
        return hits.take(limit)
    }

    companion object {
        /** Builds the index of a committed view. */
        fun build(records: List<ApprovedMemoryRecord>): ApprovedMemoryIndex {
            val documents = LinkedHashMap<String, ApprovedMemoryRecord>(records.size)
            val postings = HashMap<String, MutableSet<String>>()
            for (record in records) {
                documents[record.memoryId] = record
                for (token in ApprovedMemoryTokens.of(record.content)) {
                    val ids = postings.getOrPut(token) { LinkedHashSet() }
                    ids += record.memoryId
                }
            }
            return ApprovedMemoryIndex(documents, postings)
        }

        /** The length of the excerpt of a hit. */
        private const val EXCERPT_LENGTH = 140

        /** The room the excerpt leaves before the match. */
        private const val EXCERPT_LEAD = 30

        /**
         * The excerpt of a record around the first word of the query it holds.
         *
         * The excerpt is short and it is cut at a word boundary, so the text of the screen
         * stays readable and never carries the whole memory.
         */
        private fun excerpt(content: String, tokens: List<String>): String {
            val flat = content.replace(Regex("\\s+"), " ").trim()
            if (flat.length <= EXCERPT_LENGTH) return flat
            val lower = flat.lowercase(Locale.ROOT)
            var at = -1
            for (token in tokens) {
                val found = lower.indexOf(token)
                if (found >= 0 && (at < 0 || found < at)) at = found
            }
            if (at < 0) return flat.take(EXCERPT_LENGTH) + "…"
            val start = maxOf(0, at - EXCERPT_LEAD)
            val end = minOf(flat.length, at + EXCERPT_LENGTH - EXCERPT_LEAD)
            val head = if (start > 0) "…" else ""
            val tail = if (end < flat.length) "…" else ""
            return head + flat.substring(start, end) + tail
        }
    }
}

/**
 * The words of a text, the way the local search cuts them.
 *
 * The cutting is the same for the text of the cache and for the text of the query, so a query
 * finds the records that hold its words.
 */
internal object ApprovedMemoryTokens {

    /** The words of a text. */
    fun of(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val tokens = ArrayList<String>()
        var index = 0
        while (index < normalized.length) {
            if (cjkLength(normalized, index) > 0) {
                // The run of chinese characters is cut into the pairs of its neighbours, so a
                // query of two characters finds the text that holds them.
                val run = ArrayList<String>()
                var end = index
                while (end < normalized.length) {
                    val step = cjkLength(normalized, end)
                    if (step == 0) break
                    run += normalized.substring(end, end + step)
                    end += step
                }
                if (run.size == 1) {
                    tokens += run[0]
                } else {
                    for (position in 0 until run.size - 1) tokens += run[position] + run[position + 1]
                }
                index = end
                continue
            }
            val character = normalized[index]
            if (character.isLetterOrDigit()) {
                var end = index
                while (end < normalized.length && normalized[end].isLetterOrDigit() &&
                    cjkLength(normalized, end) == 0
                ) {
                    end++
                }
                tokens += normalized.substring(index, end)
                index = end
                continue
            }
            index++
        }
        return tokens
    }

    /**
     * The length of the chinese character at a place, or zero when there is none.
     *
     * A character outside the basic plane is a pair of surrogates, so the length is two there.
     */
    private fun cjkLength(text: String, index: Int): Int {
        val character = text[index]
        val code = character.code
        if (code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF || code in 0xF900..0xFAFF) return 1
        if (Character.isHighSurrogate(character) &&
            index + 1 < text.length &&
            Character.isLowSurrogate(text[index + 1])
        ) {
            val point = Character.toCodePoint(character, text[index + 1])
            if (point in 0x20000..0x2FA1F) return 2
        }
        return 0
    }
}
