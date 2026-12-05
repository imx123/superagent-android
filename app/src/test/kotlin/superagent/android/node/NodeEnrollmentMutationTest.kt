package superagent.android.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NodeEnrollmentMutationTest {
    private val before = NodeEnrollment("https://fixture.invalid", "test-node", "synthetic-bearer", "ab".repeat(32))

    @Test fun savingIdenticalCredentialsDoesNotRewriteSealOrClearNotificationGrants() {
        val sameDestination = before.copy(endpoint = "https://FIXTURE.invalid:443/",
            tlsFingerprint = "AB:".repeat(31) + "AB")
        for (desired in listOf(before.copy(), sameDestination)) {
            assertEquals(NodeEnrollmentWriteResult.Unchanged, applyNodeEnrollmentWrite(before, desired, rePair = false) {
                error("A no-op save must leave the seal and notification grants alone")
            })
        }
    }

    @Test fun changesOfRecipientIdentityCredentialOrTrustRequireReplacement() {
        val changed = listOf(
            before.copy(endpoint = "https://different.invalid"),
            before.copy(endpoint = "https://fixture.invalid:444"),
            before.copy(endpoint = "https://fixture.invalid/api"),
            before.copy(nodeId = "different-node"),
            before.copy(credential = "rotated-synthetic-bearer"),
            before.copy(tlsFingerprint = "cd".repeat(32)),
            before.copy(tlsFingerprint = null),
        )
        changed.forEach { desired ->
            var replacements = 0
            assertEquals(NodeEnrollmentWriteResult.Changed,
                applyNodeEnrollmentWrite(before, desired, rePair = false) { replacements++ })
            assertEquals(1, replacements)
        }
    }

    @Test fun explicitRePairAndUnverifiedPriorNeverKeepOldGrants() {
        var replacements = 0
        assertEquals(NodeEnrollmentWriteResult.Changed,
            applyNodeEnrollmentWrite(before, before, rePair = true) { replacements++ })
        assertEquals(NodeEnrollmentWriteResult.Changed,
            applyNodeEnrollmentWrite(null, before, rePair = false) { replacements++ })
        assertEquals(2, replacements)
    }

    @Test fun failedReplacementDoesNotReportSuccess() {
        assertThrows(IllegalStateException::class.java) {
            applyNodeEnrollmentWrite(before, before.copy(nodeId = "new"), rePair = false) {
                error("revocation or seal commit refused")
            }
        }
    }
}