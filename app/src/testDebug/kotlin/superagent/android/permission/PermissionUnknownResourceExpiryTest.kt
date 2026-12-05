package superagent.android.permission

import org.junit.Assert.*
import org.junit.Test
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyLocalGrant
import superagent.android.policy.PolicyManagementModel
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicySyncGrantLine
import superagent.android.policy.PolicyTermLimit

class PermissionUnknownResourceExpiryTest {
    @Test
    fun malformedResourcesSurviveAsUnknownWithoutLosingTheirActiveSibling() {
        val deadline = "2099-12-11T12:00:00.000Z"
        val view = decode(
            ""","resourceExpiries":{"correct":"$deadline","bad":"raw-invalid","jsonNull":null,""" +
                """"numeric":123,"impossible":"2099-02-30T00:00:00.000Z","legacy":"1970-01-01T00:00:00.000Z"}""",
        )
        val grant = view.effective.single()
        assertEquals(PolicyTermLimit.Until(deadline), grant.resourceExpiries["correct"])
        for (subject in listOf("bad", "jsonNull", "numeric", "impossible", "legacy")) {
            assertEquals(subject, PolicyTermLimit.Unknown, grant.resourceExpiries[subject])
        }
        assertNull(grant.resourceExpiries["none"])

        val saved = PermissionSyncWire.encodeScopeView(view)
        assertTrue(saved.contains(""""bad":null"""))
        assertFalse(saved.contains("raw-invalid"))
        assertFalse(saved.contains("1970"))
        assertEquals(view, PermissionSyncWire.decodeScopeViews("""{"scopes":[$saved]}""")?.single())
    }

    @Test
    fun olderSnapshotWithoutPerResourceTermsDoesNotInventUnknownLimits() {
        val grant = decode().effective.single()
        assertTrue(grant.resourceExpiries.isEmpty())
        assertFalse(PermissionSyncWire.encodeGrant(grant).contains("resourceExpiries"))
    }

    @Test
    fun unknownProjectionDoesNotRenderAnEpochAValidityClaimOrARawString() {
        val deadline = "2099-12-11T12:00:00.000Z"
        val rendered = PolicyManagementModel.grantLine(
            PolicySyncGrantLine(
                capability = "tool", resources = listOf("bad", "correct"),
                app = null, appGroup = null, expiry = null,
                resourceExpiries = mapOf(
                    "bad" to PolicyTermLimit.Unknown,
                    "correct" to PolicyTermLimit.Until(deadline),
                ),
            ),
        )
        assertTrue(rendered.contains("bad：有效期未知（不可用）"))
        assertTrue(rendered.contains("correct：至 $deadline"))
        assertFalse(rendered.contains("1970"))

        val local = PolicyLocalGrant(
            session = PolicySessionKey.canonical("session-1"), capability = PolicyCapability.TOOL,
            subject = "bad", revision = 1, changeId = "change-1", termUnknown = true,
        )
        assertEquals("有效期：未知（不可用）", PolicyManagementModel.expiryState(local))
        assertEquals("有效期：未知（不可用）", PolicyManagementModel.expiryState(
            local.copy(termUnknown = false, expiresAt = "raw-invalid"),
        ))
    }

    private fun decode(resourceTermsField: String = ""): PermissionScopeView =
        requireNotNull(PermissionSyncWire.decodeScopeViews(
            """{"scopes":[{"scopeKey":"canonical:session-1",
                "scope":{"kind":"canonical","controlSessionId":"session-1"},
                "revision":3, "effective":[{
                    "capability":"tool",
                    "resourceScope":["correct","bad","jsonNull","numeric","impossible","legacy","none"]
                    $resourceTermsField
                }]}]}""",
        )).single()
}
