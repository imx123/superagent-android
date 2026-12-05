package superagent.android.nativecapability

/** Shared check for confirmations with immutable actions: a UI approval is never a reusable grant. */
internal fun <T> confirmScopedWrite(allowed: () -> Boolean, ask: (() -> Boolean) -> Boolean, write: () -> T): T? {
    if(!allowed() || !ask(allowed) || !allowed()) return null
    return write()
}

/** Model receives only returned opaque identifiers; uri-like strings and unpicked references never resolve. */
internal fun resolveScopedDocument(
    id: String, selected: Map<String,String>, readIds: Set<String>, writeIds: Set<String>, write: Boolean,
    stillGranted: (String, Boolean) -> Boolean,
): String? {
    if(id !in readIds || write && id !in writeIds) return null
    return selected[id]?.takeIf { stillGranted(it,write) }
}
