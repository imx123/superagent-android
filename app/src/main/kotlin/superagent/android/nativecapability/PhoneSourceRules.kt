package superagent.android.nativecapability

/** Conservative disclosure rules; callers still have to show the exact fields for a second confirmation. */
internal object PhoneSourceRules {
    private val sensitive = Regex("""(?i)(?:[\p{N}]{3,}|验证码|校验码|密码|账号|付款|支付|转账|银行|密钥|otp|passcode|password|verification|security code|token|login|bank|https?://|@|[\p{C}])""")
    private val calendarSensitive = Regex("""(?i)(?:\b[\p{N}]{4,}\b|验证码|校验码|密码|账号|付款|支付|转账|银行|密钥|otp|passcode|password|verification|security code|token|login|bank|https?://|@|[\p{C}])""")
    fun calendarTitle(text:String):String = text.takeIf { it.isNotBlank() && !calendarSensitive.containsMatchIn(it) }?.take(96) ?: "（标题已隐藏）"
    fun allDayUtcRange(start:Long,endExclusive:Long):String {
        val f=java.text.SimpleDateFormat("yyyy-MM-dd",java.util.Locale.ROOT).apply{ timeZone=java.util.TimeZone.getTimeZone("UTC") }
        val a=f.format(java.util.Date(start));val b=f.format(java.util.Date(maxOf(start,endExclusive-1)))
        return (if(a==b)a else "$a – $b")+"（全天）"
    }
    fun publicTitle(text: String?): String? = text?.takeIf { it.isNotBlank() && it.length <= 96 && !sensitive.containsMatchIn(it) }
}
