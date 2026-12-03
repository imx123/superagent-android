package superagent.android.debug.acceptance

/**
 * A refusal of the acceptance surface.
 *
 * Every refusal carries a stable code, so the screen and the summary name the same reason
 * every time and a report of a failed run can be compared with the next one. The message is
 * written for the user and never carries a secret: no pairing code, no credential, no
 * fingerprint and no node id end up in a code or in a message.
 *
 * A refusal that may pass later is marked as retryable, so the runner waits and tries again
 * instead of ending the run. A refusal that cannot pass, for example a certificate that does
 * not match the pinned fingerprint, ends the run at once.
 */
internal class AcceptanceError(
    /** The stable reason of the refusal. */
    val code: String,
    /** The text the user reads. */
    override val message: String,
    /** True when the very same request may succeed later. */
    val retryable: Boolean = false,
) : Exception(message)
