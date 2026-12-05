package superagent.android.nativecapability

import java.text.Normalizer

internal enum class NoticeMode(val wire: String, val caption: String) {
    Off("off","关闭"), Metadata("metadata","仅应用和时间"),
    Title("title","公开标题"), Full("full","公开标题及正文");

    fun intersect(other: NoticeMode) = if (ordinal <= other.ordinal) this else other
    companion object { fun ofWire(raw: String?) = entries.firstOrNull { it.wire == raw } }
}

internal data class NoticeGrant(val since: Long, val generation: String, val mode: NoticeMode) {
    init { require(mode != NoticeMode.Off) }
    fun encode() = "$since:$generation:${mode.wire}"
    companion object {
        fun parse(value: String?): NoticeGrant? {
            val parts = value?.split(':') ?: return null
            if (parts.size !in 2..3 || parts[1].isBlank()) return null
            val time = parts[0].toLongOrNull()?.takeIf { it > 0 } ?: return null
            // Never upgrade a persisted legacy checkbox into consent to upload text.
            val mode = if (parts.size == 2) NoticeMode.Metadata else NoticeMode.ofWire(parts[2])
            return if (mode == null || mode == NoticeMode.Off) null else NoticeGrant(time, parts[1], mode)
        }
    }
}

/** No instance is retained across attempts. A replay gets a freshly authorized live projection or no text. */
internal data class NoticeContent(val mode: NoticeMode, val title: String, val body: String) {
    override fun toString() = "NoticeContent(mode=${mode.wire})"
    companion object {
        private val sensitive = Regex(
            """(?i)(\botp\b|\b(?:pin|pass)\s*code\b|\bpassword\b|\b(?:one[- ]time|verification|security|auth(?:entication)?|login|sign[- ]?in)\s+(?:code|pass(?:word|code))\b|\b(?:access|refresh|api|bearer)\s+(?:token|key)\b|\bseed\s+phrase\b|otpauth:|验证码|校验码|認證碼|驗證碼|动态码|动.?口令|提取码|登录码|登入碼|一次性密码|交易密码|密钥|助记词)"""
        )
        // A short standalone number alone is a common code even without explanatory words.
        private val labeledCode = Regex("""(?i)\b(?:code|pin)\b[^\p{Nd}]{0,36}(?:\p{Nd}[\s-]?){4,10}""")
        private val bareCode = Regex("""^\s*[#：:]?\s*(?:\p{Nd}[\s-]?){4,10}\s*$""")
        fun clean(mode: NoticeMode, rawTitle: CharSequence?, rawBody: CharSequence?): NoticeContent? {
            if (mode < NoticeMode.Title) return null
            val title = cleanField(rawTitle)
            val body = if (mode == NoticeMode.Full) cleanField(rawBody) else ""
            if (title.isBlank() && body.isBlank()) return null
            if (sensitive.containsMatchIn("$title $body") || labeledCode.containsMatchIn("$title $body") ||
                listOf(title,body).any { bareCode.matches(it) }) return null
            return NoticeContent(mode, bound(title,160), bound(body,800))
        }

        // Cap what is copied out of a CharSequence; oversized lines are refused instead of checking a partial code.
        private fun cleanField(input: CharSequence?): String {
            if (input == null || input.length > 8192) return ""
            val normalized = Normalizer.normalize(input.toString(), Normalizer.Form.NFKC)
            return buildString {
                var index=0
                while (index<normalized.length) {
                    val code=normalized.codePointAt(index)
                    index+=Character.charCount(code)
                    when {
                        Character.isWhitespace(code) || Character.isSpaceChar(code) -> if (isNotEmpty() && last()!=' ') append(' ')
                        Character.getType(code)==Character.FORMAT.toInt() || Character.isISOControl(code) ||
                            (code in 0xd800..0xdfff) -> Unit
                        else -> appendCodePoint(code)
                    }
                }
            }.trim()
        }
        private fun bound(s: String, cap: Int): String =
            if (s.codePointCount(0,s.length) <= cap) s else s.substring(0,s.offsetByCodePoints(0,cap)).trimEnd()
    }
}

/** Once the policy has tightened, discard the pending event instead of sending under an earlier snapshot of consent. */
internal class LatestNoticePolicy {
    private var initial: NoticeMode? = null
    private var previous: NoticeMode? = null
    private var ended = false

    fun limit(mode: NoticeMode): NoticeMode? {
        if (ended) return null
        val prior = previous
        if (mode == NoticeMode.Off || (prior != null && mode < prior)) {
            ended = true
            return null
        }
        previous = mode
        if (initial == null) initial = mode
        // A later policy expansion must never turn a metadata retry into a text send.
        return initial
    }
}
