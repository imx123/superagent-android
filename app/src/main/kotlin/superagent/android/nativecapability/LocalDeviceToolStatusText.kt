package superagent.android.nativecapability

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The short texts of the records of the local device tool, as the person of this device reads them.
 *
 * The text says what the record says and nothing more: the state of a call is the state the gate
 * recorded, so a call that was refused is never shown as one that read something, and a call that
 * read something is never shown as one that was refused.
 */
internal object LocalDeviceToolStatusText {

    /** The state of one call, as the person reads it. */
    fun status(status: String): String = when (status) {
        LocalDeviceToolStatus.OK -> "已读取"
        LocalDeviceToolStatus.REFUSED -> "已拒绝（未读取）"
        LocalDeviceToolStatus.FAILED -> "读取失败"
        else -> "未知状态（$status）"
    }

    /** The moment of one call, in the time zone of the device. */
    fun time(atMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(atMillis))
}
