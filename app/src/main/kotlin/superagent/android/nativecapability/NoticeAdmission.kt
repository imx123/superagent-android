package superagent.android.nativecapability

/** Small Android callback header. No notification object or text is ever queued. */
@ConsistentCopyVisibility
internal data class PostedNoticeFacts private constructor(val packageName: String, val key: String, val at: Long) {
    override fun toString() = "PostedNoticeFacts(<local metadata>)"

    companion object {
        fun capture(pkg: String?, key: String?, at: Long): PostedNoticeFacts? =
            if (pkg.isNullOrBlank() || pkg.length > 223 || key.isNullOrEmpty() || key.length > 4096 || at <= 0) null
            else PostedNoticeFacts(pkg,key,at)
    }
}

/** Called only under the lane's short metadata lock. Never holds disk-loaded records or any credentials. */
internal class NoticeAdmission {
    private var revision = 0L
    private var packages: Set<String> = emptySet()
    fun invalidate(): Long {
        packages = emptySet()
        return ++revision
    }
    fun publish(asOf: Long, selected: Set<String>) {
        if (asOf == revision) packages = selected.toSet()
    }
    fun forPackage(pkg: String): Long? = revision.takeIf { pkg in packages }
}

/** Android 30 and older cannot prove ranked/channel privacy with the reviewed projection. */
internal fun noticeModeForSdk(api: Int, selected: NoticeMode) =
    if (api < 31) selected.intersect(NoticeMode.Metadata) else selected
