package superagent.android.policy

import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.local.LocalTaskController
import superagent.android.local.LocalTool

/**
 * The local tasks of this device and the policy of this device.
 *
 * The local task controller keeps its grant and revoke: the same names, the same behaviour and
 * the same refusal for a session that does not exist. The grant lives in the policy store now,
 * so it is decided by the store and it never reaches a session of the control plane.
 */
class LocalTaskPolicyTest {

    private val qualifiedTool = "mcp__policy__marker"

    @Test
    fun theGrantOfALocalTaskIsWrittenToTheStore() {
        val store = PolicyStore.inMemory(PolicyAppScope.local())
        val bridge = PolicyLocalBridge(store, store.operatorWriter())
        val controller = LocalTaskController(tool(), bridge)
        try {
            val task = controller.createTask(IdleModel())

            assertFalse(bridge.isToolGranted(task.sessionId.value, qualifiedTool))

            controller.grant(task.sessionId)

            assertTrue(bridge.isToolGranted(task.sessionId.value, qualifiedTool))
            assertTrue(store.decide(PolicySessionKey.local(task.sessionId.value), PolicyCapability.LOCAL_TOOL, qualifiedTool).allowed)
        } finally {
            controller.close()
        }
    }

    @Test
    fun theRevokeOfALocalTaskStopsItRightAway() {
        val store = PolicyStore.inMemory(PolicyAppScope.local())
        val bridge = PolicyLocalBridge(store, store.operatorWriter())
        val controller = LocalTaskController(tool(), bridge)
        try {
            val task = controller.createTask(IdleModel())
            controller.grant(task.sessionId)
            assertTrue(bridge.isToolGranted(task.sessionId.value, qualifiedTool))

            controller.revoke(task.sessionId)

            assertFalse(bridge.isToolGranted(task.sessionId.value, qualifiedTool))
            assertFalse(store.decide(PolicySessionKey.local(task.sessionId.value), PolicyCapability.LOCAL_TOOL, qualifiedTool).allowed)
        } finally {
            controller.close()
        }
    }

    @Test
    fun theGrantOfALocalTaskNeverReachesASessionOfTheControlPlane() {
        val store = PolicyStore.inMemory(PolicyAppScope.local())
        val bridge = PolicyLocalBridge(store, store.operatorWriter())
        val controller = LocalTaskController(tool(), bridge)
        try {
            val task = controller.createTask(IdleModel())
            controller.grant(task.sessionId)

            val canonical = PolicySessionKey.canonical(task.sessionId.value)

            assertFalse(store.decide(canonical, PolicyCapability.LOCAL_TOOL, qualifiedTool).allowed)
        } finally {
            controller.close()
        }
    }

    @Test
    fun theGrantOfOneLocalTaskNeverReachesAnotherOne() {
        val store = PolicyStore.inMemory(PolicyAppScope.local())
        val bridge = PolicyLocalBridge(store, store.operatorWriter())
        val controller = LocalTaskController(tool(), bridge)
        try {
            val first = controller.createTask(IdleModel())
            val second = controller.createTask(IdleModel())

            controller.grant(first.sessionId)

            assertTrue(bridge.isToolGranted(first.sessionId.value, qualifiedTool))
            assertFalse(bridge.isToolGranted(second.sessionId.value, qualifiedTool))
        } finally {
            controller.close()
        }
    }

    /** The tool of the local task. It never runs in these checks. */
    private fun tool(): LocalTool = LocalTool(
        qualifiedName = qualifiedTool,
        provider = functionTools("policy") {
            tool("marker", "Returns a synthetic marker.", readOnly = true) { """{"marker":"policy-marker"}""" }
        },
    )

    /** A model that never answers. The checks never run a turn. */
    private class IdleModel : ModelClient {
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
    }
}
