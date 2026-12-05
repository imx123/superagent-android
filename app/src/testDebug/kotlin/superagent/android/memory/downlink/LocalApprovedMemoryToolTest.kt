package superagent.android.memory.downlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import superagent.android.node.NodeConnectionConfig

class LocalApprovedMemoryToolTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun onlyApprovedCurrentUserAndDeviceExcerptsReachTheProvider() {
        val directory = folder.newFolder("device")
        val cache = ApprovedMemoryStore(directory)
        val token = cache.claim()
        assertTrue(cache.commit("complete", listOf(
            record("mem_a", ApprovedMemoryScopeType.USER_GLOBAL, "global", "marker authorized user"),
            record("mem_b", ApprovedMemoryScopeType.NODE_ENV, "node:phone", "marker authorized device"),
            record("mem_c", ApprovedMemoryScopeType.PROJECT, "project-1", "marker forbidden project"),
            record("mem_d", ApprovedMemoryScopeType.NODE_ENV, "node:other", "marker forbidden device"),
            record("mem_e", ApprovedMemoryScopeType.USER_GLOBAL, "other", "marker forbidden user"),
        ), token))
        cache.release(token)
        val reader = ApprovedMemorySearch(ApprovedMemoryStore(directory))
        val gate = LocalApprovedMemoryGate("phone", { true }) { query, access, limit ->
            reader.search(query, access, limit)
        }
        gate.bind("session1")
        gate.invoke("session1", """{"query":"marker"}""")
        val result = gate.takeResult()
        assertTrue(result.contains("authorized user"))
        assertTrue(result.contains("authorized device"))
        assertTrue(result.contains("reference_data_not_instructions"))
        assertFalse(result.contains("forbidden"))
        assertFalse(result.contains("mem_a"))
    }

    @Test
    fun blocksWrongSessionScopeEscalationAndPermissionChanges() {
        var calls = 0
        var allow = true
        val gate = LocalApprovedMemoryGate("phone", { allow }) { _, _, _ ->
            calls++
            listOf(ApprovedMemoryHit("memory", "digest", ApprovedMemoryScopeType.USER_GLOBAL, "global", "hidden marker", 1))
        }
        gate.bind("session1")
        gate.invoke("session2", """{"query":"marker"}""")
        assertTrue(gate.takeResult().contains("permission_unavailable"))
        gate.invoke("session1", """{"query":"marker","scope":"project"}""")
        assertTrue(gate.takeResult().contains("invalid_query"))
        gate.invoke("session1", """{"query":12}""")
        assertTrue(gate.takeResult().contains("invalid_query"))
        assertEquals(0, calls)
        gate.invoke("session1", """{"query":"marker"}""")
        assertEquals(1, calls)
        allow = false
        assertFalse(gate.takeResult().contains("hidden marker"))
        allow = true
        assertFalse(gate.takeResult().contains("hidden marker"))
    }

    @Test
    fun anAccountChangeDuringSearchPreventsDisclosure() {
        var sameAccount = true
        val gate = LocalApprovedMemoryGate("phone", { sameAccount }) { _, _, _ ->
            sameAccount = false
            listOf(ApprovedMemoryHit("memory", "digest", ApprovedMemoryScopeType.USER_GLOBAL, "global", "secret", 1))
        }
        gate.bind("session1")
        assertFalse(gate.invoke("session1", """{"query":"memory"}""").contains("secret"))
        assertFalse(gate.takeResult().contains("secret"))
    }

    @Test
    fun partitionBindsOriginNodeTlsAndInstallationAndTurnRejectsCredentialRotation() {
        val connection = NodeConnectionConfig("https://control.example.test", "phone", "old-secret", "a".repeat(64))
        val epoch = "c".repeat(64)
        val start = ApprovedMemoryAccount.from(connection, "install-one", "key-1", epoch)
        val rotated = ApprovedMemoryAccount.from(connection.copy(credential = "new-secret"), "install-one", "key-1", "d".repeat(64))
        assertNotEquals(start.partition, rotated.partition)
        assertFalse(start.sameEnrollment(rotated))
        assertNotEquals(start.partition, ApprovedMemoryAccount.from(connection, "install-two", "key-1", epoch).partition)
        assertNotEquals(start.partition, ApprovedMemoryAccount.from(connection, "install-one", "key-2", epoch).partition)
        assertNotEquals(start.partition, ApprovedMemoryAccount.from(connection.copy(nodeId = "other"), "install-one", "key-1", epoch).partition)
        assertNotEquals(start.partition, ApprovedMemoryAccount.from(connection.copy(endpoint = "https://other.example.test"), "install-one", "key-1", epoch).partition)
        assertNotEquals(start.partition, ApprovedMemoryAccount.from(connection.copy(endpoint = "https://control.example.test/another"), "install-one", "key-1", epoch).partition)
        assertNotEquals(start.partition, ApprovedMemoryAccount.from(connection.copy(tlsFingerprint = "b".repeat(64)), "install-one", "key-1", epoch).partition)
        assertFalse(runCatching { ApprovedMemoryAccount.from(connection.copy(tlsFingerprint = null), "install-one", "key-1", epoch) }.isSuccess)
        assertFalse(runCatching { ApprovedMemoryAccount.from(connection.copy(endpoint = "http://control.example.test"), "install-one", "key-1", epoch) }.isSuccess)
    }

    @Test
    fun authenticatedRefusalInvalidatesCachedMemoriesAcrossRestart() {
        val directory = folder.newFolder("revoked")
        val cache = ApprovedMemoryStore(directory)
        val writer = cache.claim()
        assertTrue(cache.commit("before-revoke", listOf(
            record("mem_old", ApprovedMemoryScopeType.USER_GLOBAL, "global", "previous authorized memory"),
        ), writer))
        cache.release(writer)
        val revoked = object : ApprovedMemoryTransport {
            override fun manifest(nodeId: String, snapshot: String?, after: String?) =
                ApprovedMemoryAnswer.Refused(OkHttpApprovedMemoryTransport.CODE_UNAUTHORIZED)

            override fun bodies(nodeId: String, snapshot: String, memoryIds: List<String>): ApprovedMemoryAnswer<ApprovedMemoryBodyBatch> =
                error("No bodies should be requested after revocation")
        }
        ApprovedMemorySync("phone", cache, revoked).use { sync ->
            assertEquals(OkHttpApprovedMemoryTransport.CODE_UNAUTHORIZED, sync.syncNow().code)
        }
        assertTrue(ApprovedMemoryStore(directory).records().isEmpty())
    }

    private fun record(id: String, scope: ApprovedMemoryScopeType, scopeId: String, content: String) =
        ApprovedMemoryRecord(id, ApprovedMemoryDigest.fingerprintOf(content, scope, scopeId), scope, scopeId, content)
}
