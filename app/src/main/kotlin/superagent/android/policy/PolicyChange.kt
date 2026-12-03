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

        /** The origin a change of the control plane carries. The control plane writes none yet. */
        const val ORIGIN_CONTROL_PLANE = "control-plane"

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
            if (root.keys != FIELDS && root.keys != FIELDS + "syncBaseRevision") return null
            val syncBaseRevision = if ("syncBaseRevision" in root) {
                root.number("syncBaseRevision")?.takeIf { it >= 0L } ?: return null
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
            )
            // The identity of the body has to be the identity that is derived from the values
            // of the body, so a body that was changed on the disk cannot keep an identity it
            // does not own.
            val derived = deriveId(
                scopeDigest = scopeDigest,
                revision = revision,
                session = PolicySessionKey(namespace, sessionId),
                capability = capability,
                subject = subject,
                effect = effect,
                authority = authority,
                syncBaseRevision = syncBaseRevision,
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
                if (syncBaseRevision == null) fields else fields + syncBaseRevision.toString()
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
