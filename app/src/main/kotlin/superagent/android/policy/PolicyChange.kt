package superagent.android.policy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeDigest
import superagent.android.node.NodeJsonWriter

/**
 * One change of the policy of this device.
 *
 * A change is the smallest fact the store knows: it says that at one revision, for one
 * session of one namespace, one capability was allowed or denied. A change carries no secret,
 * no free form content of the model and no value of the control plane: it names a session, a
 * capability, an optional subject and an effect.
 *
 * The change has a stable identity and a revision. The identity is derived from the values of
 * the change, so the same change always has the same identity and a change can never change
 * its identity after it was written. The revision counts the changes of one store, so the
 * order of the changes of a store is the order of their revisions and the last word of a
 * session is the change with the highest revision.
 */
internal data class PolicyChange(
    /** The stable identity of the change. */
    val changeId: String,
    /** The position of the change in the order of the store. */
    val revision: Long,
    /** The namespace of the session the change is about. */
    val namespace: PolicySessionNamespace,
    /** The id of the session the change is about. */
    val sessionId: String,
    /** The capability the change is about. */
    val capability: PolicyCapability,
    /** The subject of the capability, or null when the change is about all of them. */
    val subject: String?,
    /** The effect of the change. */
    val effect: PolicyEffect,
    /** The authority the change was made under. */
    val authority: PolicyAuthority,
    /** The digest of the scope the change belongs to. */
    val scopeDigest: String,
    /** The instant of the change, as an ISO instant in UTC. */
    val createdAt: String,
    /** The origin of the change. */
    val origin: String,
    /** A short note of the user, never a secret. */
    val note: String,
    val syncBaseRevision: Long? = null,
    /**
     * When the allow of this change runs out, or null when it never runs out.
     *
     * The field is optional and it is written **after** every field the log has always carried,
     * so a line of an earlier build is read exactly as it was read before and keeps the
     * identity it always had. An expiry is only ever an instant; there is no special date for
     * "never", so a grant without the field is a permanent grant.
     *
     * An expiry belongs to an allow. A deny never runs out: a revoke that expired would open
     * again on its own, so the writer refuses to write one and the rules never read one.
     */
    val expiresAt: String? = null,
) {
    /** The session the change is about. */
    val session: PolicySessionKey get() = PolicySessionKey(namespace, sessionId)

    /** The line of the change in the log of the store. */
    fun toJsonLine(): String {
        val body = NodeJsonWriter()
        body.put("changeId", changeId)
        body.put("revision", revision)
        body.put("namespace", namespace.wire)
        body.put("sessionId", sessionId)
        body.put("capability", capability.wire)
        body.putRaw("subject", subject?.let { NodeJsonWriter.quote(it) } ?: "null")
        body.put("effect", effect.wire)
        body.put("authority", authority.wire)
        body.put("scopeDigest", scopeDigest)
        body.put("createdAt", createdAt)
        body.put("origin", origin)
        body.put("note", note)
        syncBaseRevision?.let { body.put("syncBaseRevision", it) }
        // The expiry is the last field of the line, so the order of the fields an earlier build
        // wrote never changes.
        expiresAt?.let { body.put("expiresAt", it) }
        return body.build()
    }

    companion object {
        /** The origin of a change that the user of this device made. */
        const val ORIGIN_LOCAL_OPERATOR = "local-operator"

        /**
         * The origin of a change that the user of this device made with their own hand.
         *
         * Only the private screen of the policy of this device writes this origin, so a change
         * of this origin is a decision of the user and not a decision of a program. The sync of
         * the permissions reads this origin and nothing else, so the log of the past, the
         * runtime of a session and the command of the control plane are never read as a new
         * intention of the user.
         */
        const val ORIGIN_TRUSTED_UI = "trusted-ui"

        /**
         * The origin of the change of the user who took **one exact resource** of one capability
         * of one canonical session back on the private screen.
         *
         * It is a second trusted origin and not a new one: the field is the same signed and
         * persisted `origin` the log has always carried, and the identity of a change is still
         * derived without it, so a change of an earlier build keeps the identity it always had
         * and a capture that runs again after a crash never derives a new identity for an
         * action that already happened.
         *
         * The sync reads this origin as exactly one thing: the user named one resource of one
         * exposed capability of a canonical session, and that resource goes away. A change of
         * `trusted-ui` keeps the meaning it always had — a grant, a revoke of a whole session or
         * a revoke of a whole capability — and is never read as a subtraction of one resource.
         */
        const val ORIGIN_TRUSTED_EXACT_REVOKE = "trusted-ui-exact-revoke"

        /**
         * The origin of the change of the user who set, shortened, extended or took away the
         * **term** of one allow of one canonical session on the private screen.
         *
         * It is a third trusted origin and not a new field: it is the same signed and persisted
         * `origin` the log has always carried, and the identity of a change is still derived
         * without it, so a change of an earlier build keeps the identity it always had.
         *
         * The sync reads this origin as exactly one thing: the user changed the term of an
         * allow. It is never read as a grant, as a revoke, as a retain-list or as a subtraction
         * of one resource. A term of one single resource is not a term of the whole capability,
         * so it is kept on this device and is never sent.
         */
        const val ORIGIN_TRUSTED_EXPIRY = "trusted-ui-expiry"

        /** The origin a change of the control plane carries. The control plane writes none yet. */
        const val ORIGIN_CONTROL_PLANE = "control-plane"

        /**
         * The origin of the allow that lifts the temporary narrowing one conflict caused.
         *
         * A conflict is a fork: while it waits for the person, the stricter of the two sides is in force and this device
         * takes away what the stricter state does not hold. That taking away is a **temporary** one, and it is written
         * with the origin of the control plane. When the person decided and the control plane publishes the state of the
         * chosen side, the entries that were taken away *only because of that conflict* and that the chosen side holds
         * again are written back with this origin.
         *
         * It is not a decision of the user and it is never captured as one: the sync reads only the trusted origins of
         * the screen, so a restore is never sent to the control plane as a new intention. It carries the authority the
         * entry had before the conflict took it away, so it restores what was there and never more.
         */
        const val ORIGIN_CONFLICT_RESOLUTION = "conflict-resolution"

        /** The largest accepted length of the subject of a change. */
        const val MAX_SUBJECT_LENGTH = 1024

        /** The largest accepted length of the note of a change. */
        const val MAX_NOTE_LENGTH = 200

        /** The number of hex characters of the identity of a change. */
        const val IDENTITY_LENGTH = 32

        /** The fields a line of the log carries. A line with another field is not a change. */
        private val FIELDS = setOf(
            "changeId",
            "revision",
            "namespace",
            "sessionId",
            "capability",
            "subject",
            "effect",
            "authority",
            "scopeDigest",
            "createdAt",
            "origin",
            "note",
        )

        /** The fields a line of the log may carry on top of the ones every line carries. */
        private val OPTIONAL_FIELDS = setOf("syncBaseRevision", "expiresAt")

        /**
         * Builds a change with a stable identity.
         *
         * The identity is derived from the values of the change, so the same change always has
         * the same identity and two different changes never share one.
         */
        fun create(
            scope: PolicyAppScope,
            request: PolicyChangeRequest,
            revision: Long,
            createdAt: String,
            origin: String = ORIGIN_LOCAL_OPERATOR,
        ): PolicyChange {
            val session = request.session
            val changeId = deriveId(
                scopeDigest = scope.digest,
                revision = revision,
                session = session,
                capability = request.capability,
                subject = request.subject,
                effect = request.effect,
                authority = request.authority,
                syncBaseRevision = request.syncBaseRevision,
                expiresAt = request.expiresAt,
            )
            return PolicyChange(
                changeId = changeId,
                revision = revision,
                namespace = session.namespace,
                sessionId = session.sessionId,
                capability = request.capability,
                subject = request.subject,
                effect = request.effect,
                authority = request.authority,
                scopeDigest = scope.digest,
                createdAt = createdAt,
                origin = origin,
                note = request.note,
                syncBaseRevision = request.syncBaseRevision,
                expiresAt = request.expiresAt,
            )
        }

        /**
         * Reads a change from a line of the log.
         *
         * The result is null when the line is not a change. Every value has to be there and
         * has to have the right shape, and the identity of the line has to be the identity
         * that is derived from its values, so a line that was changed on the disk can never
         * keep an identity it does not own.
         */
        fun parse(line: String): PolicyChange? {
            val root = try {
                Json.parseToJsonElement(line) as? JsonObject
            } catch (failure: Exception) {
                null
            } ?: return null
            // Every field every line carries has to be there, and no other field than the
            // optional ones may be. A line of an earlier build carries neither optional field
            // and is read exactly as it was read before.
            if (!root.keys.containsAll(FIELDS)) return null
            if (root.keys.any { it !in FIELDS && it !in OPTIONAL_FIELDS }) return null
            val syncBaseRevision = if ("syncBaseRevision" in root) {
                root.number("syncBaseRevision")?.takeIf { it >= 0L } ?: return null
            } else null
            // An expiry that is not an instant is not an expiry: the line is not a change, so a
            // value that was made up on the disk can never close or open a grant.
            val expiresAt = if ("expiresAt" in root) {
                val text = root.text("expiresAt") ?: return null
                if (!PolicyExpiry.isInstant(text)) return null
                text
            } else null

            val changeId = root.text("changeId") ?: return null
            val revision = root.number("revision") ?: return null
            val namespace = PolicySessionNamespace.of(root.text("namespace") ?: return null) ?: return null
            val sessionId = root.text("sessionId") ?: return null
            val capability = PolicyCapability.of(root.text("capability") ?: return null) ?: return null
            val subjectElement = root["subject"]
            val subject = if (subjectElement is JsonNull) {
                null
            } else {
                (subjectElement as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            }
            val effect = PolicyEffect.of(root.text("effect") ?: return null) ?: return null
            val authority = PolicyAuthority.of(root.text("authority") ?: return null) ?: return null
            val scopeDigest = root.text("scopeDigest") ?: return null
            val createdAt = root.text("createdAt") ?: return null
            val origin = root.text("origin") ?: return null
            val note = root.text("note") ?: return null

            if (revision <= 0L) return null
            if (sessionId.isBlank() || sessionId.length > PolicySessionKey.MAX_SESSION_ID_LENGTH) return null
            if (sessionId.any { it.isISOControl() }) return null
            if (subject != null && subject.length > MAX_SUBJECT_LENGTH) return null
            if (note.length > MAX_NOTE_LENGTH) return null
            if (!isIdentity(changeId)) return null

            val change = PolicyChange(
                changeId = changeId,
                revision = revision,
                namespace = namespace,
                sessionId = sessionId,
                capability = capability,
                subject = subject,
                effect = effect,
                authority = authority,
                scopeDigest = scopeDigest,
                createdAt = createdAt,
                origin = origin,
                note = note,
                syncBaseRevision = syncBaseRevision,
                expiresAt = expiresAt,
            )
            // The identity of the body has to be the identity that is derived from the values
            // of the body, so a body that was changed on the disk cannot keep an identity it
            // does not own. The expiry is part of the values a change with an expiry is
            // identified by, so an expiry that was changed on the disk is not a change either.
            val derived = deriveId(
                scopeDigest = scopeDigest,
                revision = revision,
                session = PolicySessionKey(namespace, sessionId),
                capability = capability,
                subject = subject,
                effect = effect,
                authority = authority,
                syncBaseRevision = syncBaseRevision,
                expiresAt = expiresAt,
            )
            if (derived != changeId) return null
            return change
        }

        /**
         * Derives the identity of a change from the values of the change.
         *
         * The identity is the first half of the hex digest of the values, so it is short enough
         * to be carried in the log and long enough that two changes of two sessions never
         * share one.
         */
        fun deriveId(
            scopeDigest: String,
            revision: Long,
            session: PolicySessionKey,
            capability: PolicyCapability,
            subject: String?,
            effect: PolicyEffect,
            authority: PolicyAuthority,
            syncBaseRevision: Long? = null,
            expiresAt: String? = null,
        ): String = "chg-" + NodeDigest.sha256Hex(
            listOf(
                scopeDigest,
                revision.toString(),
                session.storageKey,
                capability.wire,
                subject.orEmpty(),
                effect.wire,
                authority.wire,
            ).let { fields ->
                // The optional values are appended in one fixed order, so a change of an
                // earlier build — which carries neither of them — keeps the identity it always
                // had, and a change that carries one of them can never be read as a change
                // that carries another.
                val extra = ArrayList<String>(2)
                if (syncBaseRevision != null) extra += syncBaseRevision.toString()
                if (expiresAt != null) extra += expiresAt
                if (extra.isEmpty()) fields else fields + extra
            }.joinToString(separator = "|"),
        ).substring(0, IDENTITY_LENGTH)

        /** True when the text is the identity of a change. */
        fun isIdentity(value: String): Boolean =
            value.length == "chg-".length + IDENTITY_LENGTH &&
                value.startsWith("chg-") &&
                value.drop("chg-".length).all { it in '0'..'9' || it in 'a'..'f' }
    }
}

/**
 * The request of one change of the policy.
 *
 * The request names what changes and how it changes. The identity, the revision and the
 * instant of the change are not part of the request: the store gives them, so two requests
 * of the same change never become two changes.
 */
internal data class PolicyChangeRequest(
    /** The session the change is about. */
    val session: PolicySessionKey,
    /** The capability the change is about. */
    val capability: PolicyCapability,
    /** The subject of the capability, or null when the change is about all of them. */
    val subject: String? = null,
    /** The effect of the change. */
    val effect: PolicyEffect,
    /** The authority the change is made under. */
    val authority: PolicyAuthority = PolicyAuthority.LOCAL,
    /** A short note of the user, never a secret. */
    val note: String = "",
    /**
     * The origin of the change.
     *
     * The origin says who made the change. It is not part of the identity of the change, so a
     * change of an earlier build keeps its identity, and a change that is written again with
     * another origin is still the change it was.
     */
    val origin: String = PolicyChange.ORIGIN_LOCAL_OPERATOR,
    val syncBaseRevision: Long? = null,
    /**
     * When the allow of this change runs out, or null when it never runs out.
     *
     * The store checks the value before it writes anything: an expiry that is not an instant is
     * refused, and an expiry on a deny is refused as well, because a revoke that ran out would
     * open again on its own.
     */
    val expiresAt: String? = null,
) {
    init {
        require(subject == null || subject.length <= PolicyChange.MAX_SUBJECT_LENGTH) {
            "The subject of a change of the policy is too long"
        }
        require(note.length <= PolicyChange.MAX_NOTE_LENGTH) { "The note of a change of the policy is too long" }
    }
}

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/**
 * The number of a field, or null when the field is not a plain integer.
 *
 * A number that is written as a text or that carries a fraction is refused, so the revision of
 * a change always has one canonical form.
 */
private fun JsonObject.number(name: String): Long? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    val text = element.content
    if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
    return text.toLongOrNull()
}
