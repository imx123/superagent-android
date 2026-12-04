package superagent.android.nativecapability

internal data class NotificationApp(val packageName: String, val label: String, val eligible: Boolean = true)

/** Search the full visible catalog of eligible apps. Hidden old grants stay visible and removable. */
internal fun notificationAppRows(
    catalog: List<NotificationApp>,
    selected: Set<String>,
    search: String,
): List<NotificationApp> {
    val apps = catalog.filter { it.eligible }.distinctBy { it.packageName }
    val names = apps.mapTo(mutableSetOf()) { it.packageName }
    val query = search.trim()
    return (apps + (selected - names).map { NotificationApp(it, it, eligible = false) })
        .filter { query.isEmpty() || it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
        .sortedWith(compareBy<NotificationApp> { it.packageName !in selected }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
            .thenBy { it.packageName })
}

/** A tap changes precisely one current grant; filtering results cannot change the allowlist. */
internal fun updateNotificationSelection(
    current: Set<String>,
    app: NotificationApp,
    checked: Boolean,
): Set<String> = when {
    !checked -> current - app.packageName
    app.eligible -> current + app.packageName
    else -> current
}
