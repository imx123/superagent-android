package superagent.android.permission

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.policy.PolicyExpiry
import superagent.android.policy.PolicyTermLimit

/**
 * The wire of the permission sync.
 *
 * The control plane speaks one closed schema for the changes of a permission, and this file is
 * the client side of it. Every value of the wire is read against the same rules the control
 * plane reads them with, so a record this device builds is a record the control plane can
 * decode, and a record the control plane sends is a record this device can read.
 *
 * **The bytes that are signed are fixed.** The canonical form of a change is the fields of the
 * change in one order, each of them written as JSON, joined by a newline. The identity of the
 * device is part of it, so a signature of one device may not be carried by another one.
 *
 * **The escaping is the escaping of the other side.** The control plane writes the canonical
 * form with `JSON.stringify`, so a string is escaped the way JavaScript escapes it: a quote, a
 * backslash and the control characters are escaped, a character outside the basic plane is
 * written as it is, and a surrogate that stands alone is written as `\\udxxx`. A lone
 * surrogate is the one case where the two sides could disagree, because the bytes of a lone
 * surrogate are not bytes of any character: it is written as an escape on both sides.
 */
internal object PermissionSyncWire {

    /** The version of the record schema this client speaks. */
    const val SCHEMA_VERSION = 1

    /** The label the key of a device is derived under; it keeps the two uses of a credential apart. */
    const val KEY_LABEL = "superagent/permission-sync/v1"

    /** The longest id, key or name one record may carry. */
    const val MAX_ID = 128

    /** The longest free identifier one record may carry. */
    const val MAX_NAME = 256

    /** How many resources one grant may name. */
    const val MAX_RESOURCES = 64

    /** How many changes one batch may carry. */
    const val MAX_CHANGES = 256

    /** The largest revision the control plane may hand out. */
    const val MAX_REVISION = 9_007_199_254_740_991L

    /**
     * The key a device signs its changes with.
     *
     * The key is derived from the credential of the device under a label of its own, so the
     * secret that opens the channel and the key that signs a change are two things and not one.
     * The key never leaves the process and is never written down.
     */
    fun deriveDeviceAuthKey(credential: String): ByteArray =
        hmacSha256(credential.toByteArray(Charsets.UTF_8), KEY_LABEL.toByteArray(Charsets.UTF_8))

    /** The signature of one change, under the key of its device. */
    fun signPermissionChange(key: ByteArray, record: PermissionChangeRecord): String =
        base64(hmacSha256(key, canonicalPermissionChange(record).toByteArray(Charsets.UTF_8)))

    /**
     * The bytes a device signs.
     *
     * The form is fixed: the fields of the record in one order, each of them written as JSON
     * and joined by a newline.
     */
    fun canonicalPermissionChange(record: PermissionChangeRecord): String {
        val scope = record.scope
        val parts = ArrayList<String>(24)
        parts += record.schemaVersion.toString()
        parts += jsonString(record.changeId)
        parts += jsonString(record.originDeviceId)
        parts += jsonString(record.installationEpoch)
        parts += record.deviceSeq.toString()
        parts += record.baseRevision.toString()
        parts += record.previousChangeId?.let { jsonString(it) } ?: NULL
        parts += jsonString(record.operation.wire)
        parts += jsonString(scope.kind)
        parts += when (scope) {
            is PermissionScope.Local -> jsonString(scope.deviceId)
            is PermissionScope.Device -> jsonString(scope.deviceId)
            else -> NULL
        }
        parts += (scope as? PermissionScope.Local)?.let { jsonString(it.installationEpoch) } ?: NULL
        parts += (scope as? PermissionScope.Local)?.let { jsonString(it.localTaskId) } ?: NULL
        parts += (scope as? PermissionScope.Local)?.let { jsonString(it.localSessionId) } ?: NULL
        parts += (scope as? PermissionScope.Canonical)?.let { jsonString(it.controlSessionId) } ?: NULL
        parts += jsonString(record.capability)
        parts += record.app?.let { jsonString(it) } ?: NULL
        parts += record.appGroup?.let { jsonString(it) } ?: NULL
        parts += jsonStringArray(record.resourceScope)
        parts += record.expiry?.let { jsonString(it) } ?: NULL
        parts += jsonString(record.userActionEvidence.wire)
        parts += jsonString(record.createdAt)
        parts += record.syncStatus?.let { jsonString(it.wire) } ?: NULL
        parts += record.resolves?.let { jsonString(it.conflictId) } ?: NULL
        parts += record.resolves?.let { jsonStringArray(it.branchChangeIds) } ?: NULL
        return parts.joinToString(separator = "\n")
    }

    /**
     * The body of one change, as it is sent.
     *
     * The body carries exactly the fields the closed schema names, so the control plane reads
     * it as a change of the contract. It carries no signature and no secret: the signature is
     * added around it when the batch is sent.
     */
    fun encodeRecord(record: PermissionChangeRecord): String {
        val parts = ArrayList<String>(20)
        parts += "\"schemaVersion\":" + record.schemaVersion
        parts += "\"changeId\":" + jsonString(record.changeId)
        parts += "\"originDeviceId\":" + jsonString(record.originDeviceId)
        parts += "\"installationEpoch\":" + jsonString(record.installationEpoch)
        parts += "\"deviceSeq\":" + record.deviceSeq
        parts += "\"baseRevision\":" + record.baseRevision
        record.previousChangeId?.let { parts += "\"previousChangeId\":" + jsonString(it) }
        parts += "\"operation\":" + jsonString(record.operation.wire)
        parts += "\"scope\":" + encodeScope(record.scope)
        parts += "\"capability\":" + jsonString(record.capability)
        record.app?.let { parts += "\"app\":" + jsonString(it) }
        record.appGroup?.let { parts += "\"appGroup\":" + jsonString(it) }
        parts += "\"resourceScope\":" + jsonStringArray(record.resourceScope)
        record.expiry?.let { parts += "\"expiry\":" + jsonString(it) }
        parts += "\"userActionEvidence\":{\"type\":" + jsonString(record.userActionEvidence.wire) + "}"
        parts += "\"createdAt\":" + jsonString(record.createdAt)
        record.syncStatus?.let { parts += "\"syncStatus\":" + jsonString(it.wire) }
        record.resolves?.let {
            parts += "\"resolves\":{\"conflictId\":" + jsonString(it.conflictId) +
                ",\"branchChangeIds\":" + jsonStringArray(it.branchChangeIds) + "}"
        }
        return "{" + parts.joinToString(separator = ",") + "}"
    }

    /** The body of one batch of changes, as it is sent. */
    fun encodeBatch(submissions: List<PermissionSyncSubmission>): String {
        val parts = submissions.map { submission ->
            "{\"record\":" + encodeRecord(submission.record) +
                ",\"signature\":" + jsonString(submission.signature) + "}"
        }
        return "{\"changes\":[" + parts.joinToString(separator = ",") + "]}"
    }

    /** The body of one permission object, as it is sent. */
    fun encodeScope(scope: PermissionScope): String = when (scope) {
        is PermissionScope.Local -> "{\"kind\":\"local\",\"deviceId\":" + jsonString(scope.deviceId) +
            ",\"installationEpoch\":" + jsonString(scope.installationEpoch) +
            ",\"localTaskId\":" + jsonString(scope.localTaskId) +
            ",\"localSessionId\":" + jsonString(scope.localSessionId) + "}"
        is PermissionScope.Canonical -> "{\"kind\":\"canonical\",\"controlSessionId\":" +
            jsonString(scope.controlSessionId) + "}"
        is PermissionScope.Global -> "{\"kind\":\"global\"}"
        is PermissionScope.Device -> "{\"kind\":\"device\",\"deviceId\":" + jsonString(scope.deviceId) + "}"
    }

    /** The body of one grant of the state of a permission object. */
    fun encodeGrant(grant: PermissionGrant): String {
        val parts = ArrayList<String>(5)
        parts += "\"capability\":" + jsonString(grant.capability)
        grant.app?.let { parts += "\"app\":" + jsonString(it) }
        grant.appGroup?.let { parts += "\"appGroup\":" + jsonString(it) }
        parts += "\"resourceScope\":" + jsonStringArray(grant.resourceScope)
        grant.expiry?.let { parts += "\"expiry\":" + jsonString(it) }
        val resourceLimits = grant.resourceExpiries.mapNotNull { (resource, term) ->
            val value = when (term) {
                PolicyTermLimit.Absent -> return@mapNotNull null
                PolicyTermLimit.Unknown -> NULL
                is PolicyTermLimit.Until -> jsonString(term.expiresAt)
            }
            jsonString(resource) + ":" + value
        }
        if (resourceLimits.isNotEmpty()) parts += "\"resourceExpiries\":" +
            resourceLimits.joinToString(",", "{", "}")
        return "{" + parts.joinToString(separator = ",") + "}"
    }

    /** The body of one permission object, as it is remembered on the disk. */
    fun encodeScopeView(view: PermissionScopeView): String {
        val parts = ArrayList<String>(5)
        parts += "\"scopeKey\":" + jsonString(view.scopeKey)
        parts += "\"scope\":" + encodeScope(view.scope)
        parts += "\"revision\":" + view.revision
        parts += "\"effective\":[" + view.effective.joinToString(separator = ",") { encodeGrant(it) } + "]"
        view.conflictId?.let { parts += "\"conflictId\":" + jsonString(it) }
        return "{" + parts.joinToString(separator = ",") + "}"
    }

    /** The body of one open conflict, as it is remembered on the disk. */
    fun encodeConflictView(conflict: PermissionConflictView): String {
        val parts = ArrayList<String>(6)
        parts += "\"conflictId\":" + jsonString(conflict.conflictId)
        parts += "\"scopeKey\":" + jsonString(conflict.scopeKey)
        parts += "\"revision\":" + conflict.revision
        parts += "\"effective\":[" + conflict.effective.joinToString(separator = ",") { encodeGrant(it) } + "]"
        conflict.capability?.let { parts += "\"capability\":" + jsonString(it) }
        if (conflict.branches.isNotEmpty()) {
            parts += "\"branches\":[" + conflict.branches.joinToString(separator = ",") { encodeBranch(it) } + "]"
        }
        return "{" + parts.joinToString(separator = ",") + "}"
    }

    /** The body of one side of a conflict, as it is remembered on the disk. */
    private fun encodeBranch(branch: PermissionConflictBranchView): String {
        val parts = ArrayList<String>(12)
        parts += "\"changeId\":" + jsonString(branch.changeId)
        parts += "\"deviceId\":" + jsonString(branch.deviceId)
        parts += "\"operation\":" + jsonString(branch.operation.wire)
        parts += "\"capability\":" + jsonString(branch.capability)
        branch.app?.let { parts += "\"app\":" + jsonString(it) }
        branch.appGroup?.let { parts += "\"appGroup\":" + jsonString(it) }
        parts += "\"resourceScope\":" + jsonStringArray(branch.resourceScope)
        branch.expiry?.let { parts += "\"expiry\":" + jsonString(it) }
        parts += "\"createdAt\":" + jsonString(branch.createdAt)
        branch.effectiveAfter?.let {
            parts += "\"effectiveAfter\":[" + it.joinToString(separator = ",") { grant -> encodeGrant(grant) } + "]"
        }
        parts += "\"selectable\":" + branch.selectable
        branch.unselectableReason?.let { parts += "\"unselectableReason\":" + jsonString(it) }
        return "{" + parts.joinToString(separator = ",") + "}"
    }

    /**
     * Reads the sides of one conflict.
     *
     * A side that cannot be read is not a side that is left out: the answer is refused as a whole, because an answer
     * with one side less would look like a conflict with one side. A side that carries no state — which is what a
     * control plane of an earlier build answers — is read as a side whose state is not known, and such a side may not
     * be chosen.
     */
    fun decodeBranches(element: kotlinx.serialization.json.JsonElement?): List<PermissionConflictBranchView>? {
        val array = element as? JsonArray ?: return null
        val branches = ArrayList<PermissionConflictBranchView>(array.size)
        for (item in array) {
            val root = item as? JsonObject ?: return null
            val changeId = root.text("changeId") ?: return null
            val deviceId = root.text("deviceId") ?: return null
            val operation = root.text("operation")?.let { PermissionOperation.of(it) } ?: return null
            val capability = root.text("capability") ?: return null
            val resourceScope = root.strings("resourceScope") ?: return null
            val createdAt = root.text("createdAt") ?: return null
            val effectiveAfter = if ("effectiveAfter" in root) root.grants("effectiveAfter") else null
            val selectable = if ("selectable" in root) root.boolean("selectable") ?: return null else false
            branches += PermissionConflictBranchView(
                changeId = changeId,
                deviceId = deviceId,
                operation = operation,
                capability = capability,
                app = root.text("app"),
                appGroup = root.text("appGroup"),
                resourceScope = resourceScope,
                expiry = root.text("expiry"),
                createdAt = createdAt,
                effectiveAfter = effectiveAfter,
                // A side is selectable only when its real state is there and the control plane said so.
                selectable = selectable && effectiveAfter != null,
                unselectableReason = root.text("unselectableReason"),
            )
        }
        return branches
    }

    /** Reads the permission objects that are remembered on the disk. */
    fun decodeScopeViews(body: String): List<PermissionScopeView>? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val scopes = root.array("scopes") ?: return null
        val views = ArrayList<PermissionScopeView>(scopes.size)
        for (element in scopes) {
            val view = element as? JsonObject ?: return null
            val scopeKey = view.text("scopeKey") ?: return null
            val scope = decodeScope(view["scope"]) ?: return null
            val revision = view.number("revision") ?: return null
            val effective = view.grants("effective") ?: return null
            views += PermissionScopeView(
                scopeKey = scopeKey,
                scope = scope,
                revision = revision,
                effective = effective,
                conflictId = view.text("conflictId"),
            )
        }
        return views
    }

    /** Reads the open conflicts that are remembered on the disk. */
    fun decodeConflictViews(body: String): List<PermissionConflictView>? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val conflicts = root.array("conflicts") ?: return null
        val views = ArrayList<PermissionConflictView>(conflicts.size)
        for (element in conflicts) {
            val entry = element as? JsonObject ?: return null
            val conflictId = entry.text("conflictId") ?: return null
            val scopeKey = entry.text("scopeKey") ?: return null
            val revision = entry.number("revision") ?: return null
            val effective = entry.grants("effective") ?: return null
            // A file of an earlier build carries no side at all. It is read as a conflict whose sides are not known,
            // and the screen then says that only the stricter state can be kept.
            val branches = if ("branches" in entry) decodeBranches(entry["branches"]) ?: return null else emptyList()
            views += PermissionConflictView(
                conflictId = conflictId,
                scopeKey = scopeKey,
                revision = revision,
                effective = effective,
                capability = entry.text("capability"),
                branches = branches,
            )
        }
        return views
    }

    /**
     * Reads the answer of a pull.
     *
     * The result is null when the answer is not an answer of the contract, so a control plane
     * that answers something else is never read as a state.
     */
    fun decodePull(body: String): PermissionPullResponse? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val epoch = root.text("installationEpoch") ?: return null
        val lastDeviceSeq = root.number("lastDeviceSeq") ?: return null
        val revision = root.number("revision") ?: return null
        val after = root.number("after") ?: return null
        val scopes = root.array("scopes")?.map { element ->
            val view = element as? JsonObject ?: return null
            val scopeKey = view.text("scopeKey") ?: return null
            val scope = decodeScope(view["scope"]) ?: return null
            val scopeRevision = view.number("revision") ?: return null
            val effective = view.grants("effective") ?: return null
            PermissionScopeView(
                scopeKey = scopeKey,
                scope = scope,
                revision = scopeRevision,
                effective = effective,
                conflictId = view.text("conflictId"),
            )
        } ?: return null
        val changes = root.array("changes")?.map { element ->
            val entry = element as? JsonObject ?: return null
            val entryRevision = entry.number("revision") ?: return null
            val record = decodeRecord(entry["change"]) ?: return null
            PermissionPullChange(revision = entryRevision, change = record)
        } ?: return null
        val conflicts = root.array("conflicts")?.map { element ->
            val entry = element as? JsonObject ?: return null
            val conflictId = entry.text("conflictId") ?: return null
            val scopeKey = entry.text("scopeKey") ?: return null
            val conflictRevision = entry.number("revision") ?: return null
            val effective = entry.grants("effective") ?: return null
            // Every side of the conflict travels with it: the control plane always names the branches, and an answer
            // whose sides cannot be read is not an answer of the contract.
            val branches = decodeBranches(entry["branches"]) ?: return null
            val capability = branches.takeIf { it.isNotEmpty() && it.all { branch ->
                branch.app == null && branch.appGroup == null
            } }?.map { it.capability }?.distinct()?.singleOrNull()
            PermissionConflictView(
                conflictId = conflictId,
                scopeKey = scopeKey,
                revision = conflictRevision,
                effective = effective,
                capability = capability,
                branches = branches,
            )
        } ?: return null
        val confirmed = root.strings("confirmedChangeIds") ?: return null
        // The receipts of the decisions the person made. A control plane of an earlier build does not name them, and
        // their absence is read as "none": nothing of the old contract is taken away.
        val resolutions = if ("resolutions" in root) {
            root.array("resolutions")?.map { element ->
                val entry = element as? JsonObject ?: return null
                PermissionResolutionView(
                    resolutionId = entry.text("resolutionId") ?: return null,
                    conflictId = entry.text("conflictId") ?: return null,
                    scopeKey = entry.text("scopeKey") ?: return null,
                    choice = PermissionConflictChoice.of(entry.text("choice") ?: return null) ?: return null,
                    revision = entry.number("revision") ?: return null,
                )
            } ?: return null
        } else {
            emptyList()
        }
        val gap = if ("gap" in root) root.boolean("gap") ?: return null else false
        // A control plane of an earlier build does not name this field at all. Its absence is
        // read as "this control plane does not speak the restrict-only operation", so a change
        // of that operation is never sent to it and never lost.
        val exactResourceRevoke = if ("exactResourceRevoke" in root) {
            root.boolean("exactResourceRevoke") ?: return null
        } else {
            false
        }
        return PermissionPullResponse(
            installationEpoch = epoch,
            lastDeviceSeq = lastDeviceSeq,
            revision = revision,
            after = after,
            scopes = scopes,
            changes = changes,
            conflicts = conflicts,
            confirmedChangeIds = confirmed,
            gap = gap == true,
            exactResourceRevoke = exactResourceRevoke,
            exactResourceExpiry = root.boolean("exactResourceExpiry") == true,
            resolutions = resolutions,
        )
    }

    /** Reads the answer of a batch of changes. */
    fun decodeBatch(body: String): List<PermissionChangeOutcome>? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val results = root.array("results") ?: return null
        val outcomes = ArrayList<PermissionChangeOutcome>(results.size)
        for (element in results) {
            val entry = element as? JsonObject ?: return null
            val changeId = entry.text("changeId") ?: return null
            val status = entry.text("status")?.let { PermissionSyncStatus.of(it) } ?: return null
            val code = entry.text("code")?.let { PermissionOutcomeCode.of(it) } ?: return null
            val retryable = entry.boolean("retryable") ?: return null
            outcomes += PermissionChangeOutcome(
                changeId = changeId,
                status = status,
                code = code,
                retryable = retryable,
                revision = entry.number("revision"),
                conflictId = entry.text("conflictId"),
            )
        }
        return outcomes
    }

    /** Reads one change of the control plane. */
    fun decodeRecord(element: kotlinx.serialization.json.JsonElement?): PermissionChangeRecord? {
        val root = element as? JsonObject ?: return null
        val schemaVersion = root.number("schemaVersion")?.toInt() ?: return null
        val changeId = root.text("changeId") ?: return null
        val originDeviceId = root.text("originDeviceId") ?: return null
        val installationEpoch = root.text("installationEpoch") ?: return null
        val deviceSeq = root.number("deviceSeq") ?: return null
        val baseRevision = root.number("baseRevision") ?: return null
        val operation = root.text("operation")?.let { PermissionOperation.of(it) } ?: return null
        val scope = decodeScope(root["scope"]) ?: return null
        val capability = root.text("capability") ?: return null
        val resourceScope = root.strings("resourceScope") ?: return null
        if (operation == PermissionOperation.REVOKE_RESOURCE &&
            (resourceScope.size != 1 || !isName(resourceScope.single()) || "expiry" in root ||
                "resolves" in root || scope == PermissionScope.Global)
        ) return null
        if (operation == PermissionOperation.CHANGE_RESOURCE_EXPIRY &&
            (scope !is PermissionScope.Canonical || resourceScope.size != 1 || !isName(resourceScope.single()) ||
            capability !in setOf("tool", "phone-use") || ("expiry" in root && root.text("expiry")?.let(::isMoment) != true) || "resolves" in root)) return null
        val evidence = root["userActionEvidence"] as? JsonObject ?: return null
        val evidenceType = evidence.text("type")?.let { PermissionEvidenceType.of(it) } ?: return null
        val createdAt = root.text("createdAt") ?: return null
        return PermissionChangeRecord(
            schemaVersion = schemaVersion,
            changeId = changeId,
            originDeviceId = originDeviceId,
            installationEpoch = installationEpoch,
            deviceSeq = deviceSeq,
            baseRevision = baseRevision,
            previousChangeId = root.text("previousChangeId"),
            operation = operation,
            scope = scope,
            capability = capability,
            app = root.text("app"),
            appGroup = root.text("appGroup"),
            resourceScope = resourceScope,
            expiry = root.text("expiry"),
            userActionEvidence = evidenceType,
            createdAt = createdAt,
            syncStatus = root.text("syncStatus")?.let { PermissionClaimedStatus.of(it) },
            resolves = root["resolves"]?.let { decodeResolution(it) },
        )
    }

    /** Reads the permission object of a change. */
    fun decodeScope(element: kotlinx.serialization.json.JsonElement?): PermissionScope? {
        val root = element as? JsonObject ?: return null
        return when (root.text("kind")) {
            "local" -> PermissionScope.Local(
                deviceId = root.text("deviceId") ?: return null,
                installationEpoch = root.text("installationEpoch") ?: return null,
                localTaskId = root.text("localTaskId") ?: return null,
                localSessionId = root.text("localSessionId") ?: return null,
            )
            "canonical" -> PermissionScope.Canonical(
                controlSessionId = root.text("controlSessionId") ?: return null,
            )
            "global" -> PermissionScope.Global
            "device" -> PermissionScope.Device(deviceId = root.text("deviceId") ?: return null)
            else -> null
        }
    }

    /** Reads the resolution of a conflict. */
    private fun decodeResolution(element: kotlinx.serialization.json.JsonElement): PermissionConflictResolution? {
        val root = element as? JsonObject ?: return null
        val conflictId = root.text("conflictId") ?: return null
        val branches = root.array("branchChangeIds")?.mapNotNull {
            (it as? JsonPrimitive)?.takeIf { primitive -> primitive.isString }?.content
        } ?: return null
        if (branches.isEmpty()) return null
        return PermissionConflictResolution(conflictId = conflictId, branchChangeIds = branches)
    }

    /** True when the text is an identifier the control plane accepts. */
    fun isIdentifier(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_ID && value.all { character ->
            character.isLetterOrDigit() || character == '_' || character == '.' ||
                character == ':' || character == '@' || character == '-'
        }

    /** True when the text is a name the control plane accepts. */
    fun isName(value: String): Boolean = value.isNotEmpty() && value.length <= MAX_NAME

    /** True when the text is an instant the control plane accepts. */
    fun isMoment(value: String): Boolean {
        val shape = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:\\d{2})$")
        return shape.matches(value)
    }

    /**
     * Writes a JSON string, the way the control plane writes it.
     *
     * The control plane writes the canonical form with `JSON.stringify`, so the escaping is the
     * escaping of JavaScript: the quote, the backslash and the control characters are escaped,
     * a character outside the basic plane is written as it is, and a surrogate that stands
     * alone is written as an escape. A lone surrogate has no bytes of its own, so it is the
     * one place where the two sides could write different bytes.
     */
    fun jsonString(value: String): String {
        val text = StringBuilder(value.length + 2)
        text.append('"')
        var index = 0
        while (index < value.length) {
            val character = value[index]
            when {
                character == '"' -> text.append("\\\"")
                character == '\\' -> text.append("\\\\")
                character == '\b' -> text.append("\\b")
                character == '\t' -> text.append("\\t")
                character == '\n' -> text.append("\\n")
                character == '\u000c' -> text.append("\\f")
                character == '\r' -> text.append("\\r")
                character < ' ' -> text.append(unicodeEscape(character.code))
                character.isHighSurrogate() -> {
                    val next = value.getOrNull(index + 1)
                    if (next != null && next.isLowSurrogate()) {
                        text.append(character).append(next)
                        index += 1
                    } else {
                        text.append(unicodeEscape(character.code))
                    }
                }
                character.isLowSurrogate() -> text.append(unicodeEscape(character.code))
                else -> text.append(character)
            }
            index += 1
        }
        text.append('"')
        return text.toString()
    }

    /** Writes a JSON array of strings. */
    fun jsonStringArray(values: List<String>): String =
        "[" + values.joinToString(separator = ",") { jsonString(it) } + "]"

    /** The escape of a code point that has no bytes of its own. */
    private fun unicodeEscape(code: Int): String = "\\u" + code.toString(16).padStart(4, '0')

    /** The base64 of some bytes, the way the control plane writes it. */
    fun base64(bytes: ByteArray): String {
        val text = StringBuilder((bytes.size + 2) / 3 * 4)
        var index = 0
        while (index + 2 < bytes.size) {
            val chunk = ((bytes[index].toInt() and 0xff) shl 16) or
                ((bytes[index + 1].toInt() and 0xff) shl 8) or
                (bytes[index + 2].toInt() and 0xff)
            text.append(BASE64[(chunk shr 18) and 0x3f])
            text.append(BASE64[(chunk shr 12) and 0x3f])
            text.append(BASE64[(chunk shr 6) and 0x3f])
            text.append(BASE64[chunk and 0x3f])
            index += 3
        }
        val rest = bytes.size - index
        if (rest == 1) {
            val chunk = (bytes[index].toInt() and 0xff) shl 16
            text.append(BASE64[(chunk shr 18) and 0x3f])
            text.append(BASE64[(chunk shr 12) and 0x3f])
            text.append("==")
        } else if (rest == 2) {
            val chunk = ((bytes[index].toInt() and 0xff) shl 16) or ((bytes[index + 1].toInt() and 0xff) shl 8)
            text.append(BASE64[(chunk shr 18) and 0x3f])
            text.append(BASE64[(chunk shr 12) and 0x3f])
            text.append(BASE64[(chunk shr 6) and 0x3f])
            text.append('=')
        }
        return text.toString()
    }

    /** The HMAC of a message under a key. */
    private fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private const val NULL = "null"
    private const val BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
}

/** What a change does. */
internal enum class PermissionOperation(val wire: String) {
    GRANT("grant"),
    EXPAND("expand"),
    NARROW("narrow"),
    REVOKE("revoke"),
    CHANGE_SCOPE("change_scope"),
    CHANGE_EXPIRY("change_expiry"),
    CHANGE_RESOURCE_EXPIRY("change_resource_expiry"),

    /**
     * The restrict-only subtraction of one exact resource of one existing grant.
     *
     * It is not a narrow: it names the resource that goes away and never the resources that
     * stay, so it may be sent to a control plane that never saw the whole reach of the grant.
     */
    REVOKE_RESOURCE("revoke_resource"),
    ;

    companion object {
        /** The operation of a wire value, or null when the value is not an operation. */
        fun of(wire: String): PermissionOperation? = values().firstOrNull { it.wire == wire }
    }
}

/** The kinds of evidence that a change was made by the user's own hand. */
internal enum class PermissionEvidenceType(val wire: String) {
    UI_INTERACTION_SESSION("ui_interaction_session"),
    SYSTEM_AUTHENTICATION("system_authentication"),
    ;

    companion object {
        /** The evidence of a wire value, or null when the value is not an evidence. */
        fun of(wire: String): PermissionEvidenceType? = values().firstOrNull { it.wire == wire }
    }
}

/** The sync state a device may claim for a change of its own. */
internal enum class PermissionClaimedStatus(val wire: String) {
    APPLIED_LOCAL_PENDING_SYNC("applied_local_pending_sync"),
    SYNCED("synced"),
    CONFLICT_PENDING_USER("conflict_pending_user"),
    SYNC_BLOCKED("sync_blocked"),
    ;

    companion object {
        /** The claimed state of a wire value, or null when the value is not a state. */
        fun of(wire: String): PermissionClaimedStatus? = values().firstOrNull { it.wire == wire }
    }
}

/** Where a change stands. */
internal enum class PermissionSyncStatus(val wire: String) {
    SYNCED("synced"),
    CONFLICT_PENDING_USER("conflict_pending_user"),
    SYNC_BLOCKED("sync_blocked"),
    PENDING_RETRY("pending_retry"),
    REJECTED("rejected"),
    ;

    companion object {
        /** The state of a wire value, or null when the value is not a state. */
        fun of(wire: String): PermissionSyncStatus? = values().firstOrNull { it.wire == wire }
    }
}

/** The stable code that says what happened to one change. */
internal enum class PermissionOutcomeCode(val wire: String) {
    APPLIED("applied"),
    CHANGE_ID_CONFLICT("change_id_conflict"),
    SIGNATURE_INVALID("signature_invalid"),
    DEVICE_IDENTITY_MISMATCH("device_identity_mismatch"),
    DEVICE_NOT_AUTHENTICATED("device_not_authenticated"),
    SCHEMA_INCOMPATIBLE("schema_incompatible"),
    INVALID_RECORD("invalid_record"),
    INVALID_OPERATION("invalid_operation"),
    TARGET_UNKNOWN("target_unknown"),
    TARGET_NOT_OWNED("target_not_owned"),
    TARGET_REVOKED("target_revoked"),
    STALE_INSTALLATION_EPOCH("stale_installation_epoch"),
    STALE_BASE_AFTER_RECONCILE("stale_base_after_reconcile"),
    DEVICE_SEQUENCE_REGRESSION("device_sequence_regression"),
    RECONCILIATION_REQUIRED("reconciliation_required"),
    CAUSAL_DEPENDENCY_PENDING("causal_dependency_pending"),
    CONFLICT_PENDING_USER("conflict_pending_user"),
    SCOPE_CONFLICT_OPEN("scope_conflict_open"),
    OPERATOR_CONFIRMATION_REQUIRED("operator_confirmation_required"),
    ;

    companion object {
        /** The code of a wire value, or null when the value is not a code. */
        fun of(wire: String): PermissionOutcomeCode? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The permission object a change is about.
 *
 * The shape of the object says what the change is about: a local object belongs to one device,
 * one installation, one local task and one local session, a canonical object belongs to one
 * Session of the control plane, a global object belongs to the user as a whole and a device
 * object belongs to one device.
 */
internal sealed class PermissionScope(val kind: String) {

    /** The object of a local task of this device. */
    data class Local(
        val deviceId: String,
        val installationEpoch: String,
        val localTaskId: String,
        val localSessionId: String,
    ) : PermissionScope("local")

    /** The object of a Session of the control plane. */
    data class Canonical(val controlSessionId: String) : PermissionScope("canonical")

    /** The object of the user as a whole. */
    object Global : PermissionScope("global")

    /** The object of one device. */
    data class Device(val deviceId: String) : PermissionScope("device")
}

/** The resolution of one conflict: it names the conflict and every branch of it. */
internal data class PermissionConflictResolution(
    val conflictId: String,
    val branchChangeIds: List<String>,
)

/**
 * One change of a permission.
 *
 * The fields are the ones the closed schema names and there are no others. The identity of a
 * change never changes: the same change always carries the same one, and the content of a
 * change never changes either, because the control plane compares the content of a change id
 * with the content it already knows.
 */
internal data class PermissionChangeRecord(
    val schemaVersion: Int,
    val changeId: String,
    val originDeviceId: String,
    val installationEpoch: String,
    val deviceSeq: Long,
    val baseRevision: Long,
    val previousChangeId: String? = null,
    val operation: PermissionOperation,
    val scope: PermissionScope,
    val capability: String,
    val app: String? = null,
    val appGroup: String? = null,
    val resourceScope: List<String>,
    val expiry: String? = null,
    val userActionEvidence: PermissionEvidenceType,
    val createdAt: String,
    val syncStatus: PermissionClaimedStatus? = null,
    val resolves: PermissionConflictResolution? = null,
) {
    init {
        require(schemaVersion == PermissionSyncWire.SCHEMA_VERSION) { "The schema of a change is not the one of this client" }
        require(deviceSeq >= 1L) { "A change carries a number of its own above zero" }
        require(baseRevision >= 0L) { "A change names the version it was made on" }
        require(changeId.isNotBlank()) { "A change names its identity" }
        require(previousChangeId == null || previousChangeId != changeId) {
            "A previous change has a distinct id"
        }
    }

    /**
     * True when the record may be sent to the control plane.
     *
     * The control plane reads a record against a closed schema, so a record that does not fit
     * is refused there. The check happens here as well, so a record that does not fit is never
     * put on the wire.
     */
    fun isSendable(): Boolean =
        PermissionSyncWire.isIdentifier(changeId) &&
            PermissionSyncWire.isIdentifier(originDeviceId) &&
            PermissionSyncWire.isIdentifier(installationEpoch) &&
            (previousChangeId == null || PermissionSyncWire.isIdentifier(previousChangeId)) &&
            PermissionSyncWire.isName(capability) &&
            resourceScope.size <= PermissionSyncWire.MAX_RESOURCES &&
            resourceScope.all { PermissionSyncWire.isName(it) } &&
            (app == null || PermissionSyncWire.isName(app)) &&
            (appGroup == null || PermissionSyncWire.isName(appGroup)) &&
            (expiry == null || PermissionSyncWire.isMoment(expiry)) &&
            PermissionSyncWire.isMoment(createdAt) &&
            scopeIsSendable() &&
            (operation != PermissionOperation.REVOKE_RESOURCE || isRestrictOnly()) &&
            (operation != PermissionOperation.CHANGE_RESOURCE_EXPIRY ||
             (scope is PermissionScope.Canonical && resourceScope.size == 1 && capability in setOf("tool","phone-use") && resolves == null))

    /**
     * True when a revoke of one resource says nothing but the one resource that goes away.
     *
     * The control plane reads the record against a closed schema and refuses a restrict-only
     * record that names more than one resource, that carries an expiry, that resolves a
     * conflict or that is about the user as a whole, so such a record is never put on the wire.
     */
    private fun isRestrictOnly(): Boolean =
        resourceScope.size == 1 && expiry == null && resolves == null && scope !is PermissionScope.Global

    /** True when the permission object of the record may be sent. */
    private fun scopeIsSendable(): Boolean = when (val scope = scope) {
        is PermissionScope.Local ->
            PermissionSyncWire.isIdentifier(scope.deviceId) &&
                PermissionSyncWire.isIdentifier(scope.installationEpoch) &&
                PermissionSyncWire.isIdentifier(scope.localTaskId) &&
                PermissionSyncWire.isIdentifier(scope.localSessionId)
        is PermissionScope.Canonical -> PermissionSyncWire.isIdentifier(scope.controlSessionId)
        is PermissionScope.Global -> true
        is PermissionScope.Device -> PermissionSyncWire.isIdentifier(scope.deviceId)
    }
}

/** One capability that is in force for a permission object. */
internal data class PermissionGrant(
    val capability: String,
    val app: String? = null,
    val appGroup: String? = null,
    val resourceScope: List<String>,
    val expiry: String? = null,
    /** Missing means no ceiling. An unreadable ceiling is retained for the exact subject. */
    val resourceExpiries: Map<String, PolicyTermLimit> = emptyMap(),
)

/** One change of a device, with the signature of it. */
internal data class PermissionSyncSubmission(
    val record: PermissionChangeRecord,
    val signature: String,
)

/** What became of one change. */
internal data class PermissionChangeOutcome(
    val changeId: String,
    val status: PermissionSyncStatus,
    val code: PermissionOutcomeCode,
    val retryable: Boolean,
    val revision: Long? = null,
    val conflictId: String? = null,
)

/** One permission object, as a device reads it. */
internal data class PermissionScopeView(
    val scopeKey: String,
    val scope: PermissionScope,
    val revision: Long,
    val effective: List<PermissionGrant>,
    val conflictId: String? = null,
)

/** One applied change, as a device reads it. */
internal data class PermissionPullChange(
    val revision: Long,
    val change: PermissionChangeRecord,
)

/** One side of an open conflict, as a device reads it. */
internal data class PermissionConflictBranchView(
    /** The identity of the change of this side. */
    val changeId: String,
    /** The device the change was made on. */
    val deviceId: String,
    /** What the change does. */
    val operation: PermissionOperation,
    val capability: String,
    val app: String? = null,
    val appGroup: String? = null,
    /**
     * The operand of the change, and never the state of this side.
     *
     * An `expand` names the resources it added and a `narrow` names the retain-list it was given. Neither of them is
     * what the object would be in if that side won, so the screen never shows this list as the state of a side.
     */
    val resourceScope: List<String>,
    val expiry: String? = null,
    val createdAt: String,
    /** The state the whole object would be in if this side won, or null when it is not known. */
    val effectiveAfter: List<PermissionGrant>? = null,
    /** Whether the person may choose this side. */
    val selectable: Boolean = false,
    /** The code that says why a side may not be chosen. */
    val unselectableReason: String? = null,
)

/** One open conflict, as a device reads it. */
internal data class PermissionConflictView(
    val conflictId: String,
    val scopeKey: String,
    val revision: Long,
    val effective: List<PermissionGrant>,
    val capability: String? = null,
    /**
     * The two sides of the fork, exactly as the control plane wrote them.
     *
     * An empty list means the sides are not known: a file of an earlier build holds none, and the screen then offers
     * only to keep the stricter state that is in force.
     */
    val branches: List<PermissionConflictBranchView> = emptyList(),
) {
    /** The identities of the branches, sorted, as a decision is bound to them. */
    fun sortedBranchIds(): List<String> = branches.map { it.changeId }.sorted()
}

/** What the person may decide about one conflict. */
internal enum class PermissionConflictChoice(val wire: String) {
    /** The first of the two sides, in the order of their identities. */
    BRANCH_A("branch_a"),

    /** The second of the two sides, in the order of their identities. */
    BRANCH_B("branch_b"),

    /** The stricter state that is in force while the conflict waits. */
    KEEP_STRICTER("keep_stricter"),
    ;

    companion object {
        /** The choice of a wire value, or null when the value is not a choice. */
        fun of(wire: String): PermissionConflictChoice? = values().firstOrNull { it.wire == wire }
    }
}

/** The receipt of one decision of the person, as a device reads it. */
internal data class PermissionResolutionView(
    val resolutionId: String,
    val conflictId: String,
    val scopeKey: String,
    val choice: PermissionConflictChoice,
    val revision: Long,
)

/** The answer to a pull. */
internal data class PermissionPullResponse(
    val installationEpoch: String,
    val lastDeviceSeq: Long,
    val revision: Long,
    val after: Long,
    val scopes: List<PermissionScopeView>,
    val changes: List<PermissionPullChange>,
    val conflicts: List<PermissionConflictView>,
    val confirmedChangeIds: List<String>,
    val gap: Boolean,
    /**
     * Whether the control plane that answered speaks the restrict-only `revoke_resource`.
     *
     * False when the field is absent, which is what a control plane of an earlier build
     * answers: this device then keeps a change of that operation in its own durable queue.
     */
    val exactResourceRevoke: Boolean = false,
    /** The receipts of the decisions the person made, as the control plane published them. */
    val resolutions: List<PermissionResolutionView> = emptyList(),
    val exactResourceExpiry: Boolean = false,
)

/**
 * Reads one grant of the state of a permission object.
 *
 * A grant that cannot be read is null, so a state that carries a grant of another shape is
 * never read as a state with one grant less.
 */
private fun decodeGrant(element: kotlinx.serialization.json.JsonElement): PermissionGrant? {
    val root = element as? JsonObject ?: return null
    val capability = root.text("capability") ?: return null
    val resources = root.strings("resourceScope") ?: return null
    val limits = if ("resourceExpiries" !in root) emptyMap() else {
        val obj = root["resourceExpiries"] as? JsonObject ?: return null
        if (obj.size > PermissionSyncWire.MAX_RESOURCES || obj.keys.any { !PermissionSyncWire.isName(it) }) return null
        obj.keys.associateWith { name ->
            // The old Android cache wrote this exact value for malformed rows. It was never
            // an authoritative deadline; preserve the denial without inventing a date.
            val text = obj.text(name)?.takeIf {
                it != LEGACY_UNKNOWN_RESOURCE_TERM && PermissionSyncWire.isMoment(it) && PolicyExpiry.isInstant(it)
            }
            if (text == null) PolicyTermLimit.Unknown else PolicyTermLimit.Until(text)
        }
    }
    return PermissionGrant(
        resourceExpiries = limits,
        capability = capability,
        app = root.text("app"),
        appGroup = root.text("appGroup"),
        resourceScope = resources,
        expiry = root.text("expiry"),
    )
}

private const val LEGACY_UNKNOWN_RESOURCE_TERM = "1970-01-01T00:00:00.000Z"

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/** The number of a field, or null when the field is not a plain integer. */
private fun JsonObject.number(name: String): Long? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    val text = element.content
    if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
    return text.toLongOrNull()
}

/** The boolean of a field, or null when the field is not a boolean. */
private fun JsonObject.boolean(name: String): Boolean? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    return element.content.toBooleanStrictOrNull()
}

/** The array of a field, or null when the field is not an array. */
private fun JsonObject.array(name: String): JsonArray? = this[name] as? JsonArray

/**
 * The strings of a field, or null when the field is not an array of texts.
 *
 * A field that carries something else is not read as a shorter list: the answer that carries
 * it is not an answer of the contract, so the whole answer is refused. A list that is read
 * with a missing entry would name a reach that is not the reach of the control plane.
 */
private fun JsonObject.strings(name: String): List<String>? {
    val array = this[name] as? JsonArray ?: return null
    val values = ArrayList<String>(array.size)
    for (item in array) {
        val primitive = item as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        values += primitive.content
    }
    return values
}

/**
 * The grants of a field, or null when the field is not an array of grants.
 *
 * The reach of a permission object is read as it is: a grant that cannot be read is not
 * dropped, because a dropped grant would look like a permission that was taken away.
 */
private fun JsonObject.grants(name: String): List<PermissionGrant>? {
    val array = this[name] as? JsonArray ?: return null
    val values = ArrayList<PermissionGrant>(array.size)
    for (item in array) {
        values += decodeGrant(item) ?: return null
    }
    return values
}
