package superagent.android.phone

import java.io.IOException
import superagent.android.node.NodeTls

/** Only drives the visible detail screen's signed read of its existing task. No write callback or payload. */
internal class TrialReadRecovery {
    private var delay = 1_000L
    fun reset() { delay = 1_000L }
    fun afterFailure(error: Throwable): Long? {
        if (error !is IOException || NodeTls.trustFailure(error) || error is PhoneProtocolFailure) return null
        if (error is PhoneRefused && error.status != 408 && error.status != 429 && error.status !in 500..599) return null
        return delay.also { delay = (it * 2).coerceAtMost(30_000L) }
    }
}

/** Reopening or navigating always invalidates queued reads, even for the same id. */
internal data class TrialReadTicket(val id: String, val epoch: Int) {
    fun isCurrent(currentId: String, currentEpoch: Int, visibleDetail: Boolean): Boolean =
        visibleDetail && id == currentId && epoch == currentEpoch
}

internal class PhoneProtocolFailure : IOException()
