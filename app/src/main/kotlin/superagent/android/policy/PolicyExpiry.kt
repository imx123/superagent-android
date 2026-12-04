package superagent.android.policy

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import superagent.android.node.NodeProcess

/**
 * The clock the policy reads the time from.
 *
 * The clock is injected, so the expiry of a grant can be checked at a chosen moment without a
 * device and without waiting. It is the only place the policy learns what "now" is: a decision
 * never reads the clock of the platform on its own, so a check can hold the policy to a moment.
 */
internal fun interface PolicyClock {

    /** The current moment, as a number of milliseconds since the epoch. */
    fun nowMillis(): Long

    companion object {
        /** The clock of the device. */
        fun system(): PolicyClock = PolicyClock { System.currentTimeMillis() }

        /** A clock that always answers the same moment, for the checks. */
        fun fixed(millis: Long): PolicyClock = PolicyClock { millis }
    }
}

/**
 * The text of the expiry of a grant.
 *
 * An expiry is an instant of the log of the policy, written the way the control plane writes
 * its instants: `yyyy-MM-ddTHH:mm:ss.SSSZ` in UTC. **There is no special date.** A grant that
 * has no expiry has no `expiresAt` field at all, so a grant of an earlier build stays the
 * permanent grant it always was and a grant that is made permanent again is not told apart
 * from a grant that never had a term.
 *
 * A text that is not an instant is not an expiry: it never becomes a moment, so a value that
 * was made up can never open or close a grant.
 */
internal object PolicyExpiry {

    /** True when the text is an instant of the log of the policy. */
    fun isInstant(text: String): Boolean = NodeProcess.instantMillis(text) != null

    /** The moment of an instant, or null when the text is not an instant. */
    fun millisOf(text: String): Long? = NodeProcess.instantMillis(text)

    /** The instant of a moment, in the one form the log writes. */
    fun format(millis: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(millis))
    }

    /**
     * The instant of a date and a time the user typed on the screen, in the zone of the device.
     *
     * The result is null when the text is not a date and a time, or when it names a day that
     * does not exist, so a value that was made up never becomes an expiry. The shape is
     * `yyyy-MM-dd HH:mm`; seconds are not asked for, because the screen shows the exact instant
     * of the confirmation and not a guess of it.
     */
    fun fromLocalDateTime(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        format.timeZone = TimeZone.getDefault()
        format.isLenient = false
        val parsed = runCatching { format.parse(trimmed) }.getOrNull() ?: return null
        // A date without seconds must not silently carry seconds of the moment it was parsed
        // at, so the shape is checked again: the parse of a lenient-free format answers the
        // exact text and nothing else.
        if (format.format(parsed) != trimmed) return null
        return format(parsed.time)
    }

    /** The text of an expiry for the screen. */
    fun label(expiresAt: String?): String = when {
        expiresAt == null -> "永久（无到期时间）"
        else -> "至 $expiresAt"
    }
}
