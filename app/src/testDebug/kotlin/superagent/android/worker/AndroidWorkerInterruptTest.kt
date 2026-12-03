package superagent.android.worker

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The interruption of a turn of a worker session.
 *
 * An interruption is not the stop of a session. The session keeps its queue, its binding and its
 * later turns, and only the turn that runs right now is ended. These checks drive the worker
 * with the commands as the control plane sends them, so the turns really run and the
 * interruptions really end them.
 */
class AndroidWorkerInterruptTest {

    private val events = Collections.synchronizedList(mutableListOf<AndroidWorkerEvent>())

    private fun worker(model: ModelClient) = AndroidWorkerRuntime { _, _ -> model }

    @Test
    fun anInterruptedTurnEndsAndTheNextTurnOfTheSessionStillRuns() {
        val hanging = HangingModel()
        val worker = worker(hanging)
        try {
            assertTrue(worker.handle("worker.create", createPayload(), "create-1") { events += it }!!.ok)
            assertTrue(
                worker.handle(
                    "session.message",
                    messagePayload(inputIds = listOf("in-1")),
                    "message-1",
                ) { events += it }!!.ok,
            )
            // The turn really reached the model and really waits there.
            assertTrue(hanging.awaitRequest(10_000))

            val outcome = worker.interruptSession("worker-a", null, "interrupt-1")

            assertTrue(outcome.ok)
            // The end of the turn names the interruption and the ids the turn consumed.
            val end = waitForTurnEnd(1L)
            assertEquals("interrupted", end.text("status"))
            assertEquals(1L, end.number("turn"))
            assertEquals(listOf("in-1"), end.strings("inputIds"))

            // The session is still alive: it takes another message and runs another turn.
            assertTrue(
                worker.handle(
                    "session.message",
                    messagePayload(text = "second", inputIds = listOf("in-2")),
                    "message-2",
                ) { events += it }!!.ok,
            )
            assertTrue(waitUntil { hanging.requestCount() == 2 })
            // The turn that comes after the interrupted one is a turn of its own.
            val second = waitForTurnStart(2L)
            assertEquals(listOf("in-2"), second.strings("inputIds"))
        } finally {
            worker.close()
        }
    }

    @Test
    fun anInterruptionThatNamesAnotherTurnIsRefusedAndTheTurnKeepsRunning() {
        val hanging = HangingModel()
        val worker = worker(hanging)
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            worker.handle("session.message", messagePayload(), "message-1") { events += it }
            assertTrue(hanging.awaitRequest(10_000))

            // The turn that runs is the first one, so a command that names another turn is
            // refused and the turn that runs is not touched.
            val outcome = worker.interruptSession("worker-a", 99L, "interrupt-1")

            assertFalse(outcome.ok)
            assertEquals(AndroidWorkerRuntime.ERROR_TURN_MISMATCH, outcome.errorCode)
            assertEquals(1, hanging.requestCount())
            assertTrue(events.none { it.kind == AndroidWorkerRuntime.KIND_TURN_END })
        } finally {
            worker.close()
        }
    }

    @Test
    fun anInterruptionOfASessionThatRunsNoTurnIsRefused() {
        val worker = worker(HangingModel())
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }

            // No turn runs, so there is nothing to interrupt. A turn that waits in the queue is
            // never taken instead of the turn that runs.
            val outcome = worker.interruptSession("worker-a", null, "interrupt-1")

            assertFalse(outcome.ok)
            assertEquals(AndroidWorkerRuntime.ERROR_NO_ACTIVE_TURN, outcome.errorCode)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aRepeatedInterruptionKeyNeverInterruptsALaterTurn() {
        val hanging = HangingModel()
        val worker = worker(hanging)
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            worker.handle("session.message", messagePayload(), "message-1") { events += it }
            assertTrue(hanging.awaitRequest(10_000))

            val first = worker.interruptSession("worker-a", null, "interrupt-1")
            assertTrue(first.ok)
            assertEquals("interrupted", waitForTurnEnd(1L).text("status"))

            // The session runs another turn.
            worker.handle("session.message", messagePayload(text = "second"), "message-2") { events += it }
            assertTrue(waitUntil { hanging.requestCount() == 2 })

            // The same key arrives again. It answers with the recorded outcome and never
            // interrupts the turn that runs now.
            val repeated = worker.interruptSession("worker-a", null, "interrupt-1")
            assertTrue(repeated.ok)
            Thread.sleep(300)
            assertTrue(events.none { it.kind == AndroidWorkerRuntime.KIND_TURN_END && it.number("turn") == 2L })
            assertEquals(2, hanging.requestCount())
        } finally {
            worker.close()
        }
    }

    @Test
    fun anInterruptionOfOneSessionLeavesTheOtherSessionAlone() {
        val hanging = HangingModel()
        val worker = worker(hanging)
        try {
            worker.handle("worker.create", createPayload(sessionId = "worker-a"), "create-a") { events += it }
            worker.handle("worker.create", createPayload(sessionId = "worker-b"), "create-b") { events += it }
            worker.handle(
                "session.message",
                messagePayload(sessionId = "worker-a"),
                "message-a",
            ) { events += it }
            worker.handle(
                "session.message",
                messagePayload(sessionId = "worker-b"),
                "message-b",
            ) { events += it }
            assertTrue(waitUntil { hanging.requestCount() == 2 })

            val outcome = worker.interruptSession("worker-a", null, "interrupt-a")

            assertTrue(outcome.ok)
            // The session of the interruption ended its turn, the other session still runs.
            assertTrue(waitUntil { events.any { it.kind == AndroidWorkerRuntime.KIND_TURN_END } })
            val ended = events.first { it.kind == AndroidWorkerRuntime.KIND_TURN_END }
            assertEquals("worker-a", ended.sessionId)
            assertEquals("interrupted", ended.text("status"))
        } finally {
            worker.close()
        }
    }

    @Test
    fun anInterruptionOfAnUnknownSessionIsRefused() {
        val worker = worker(HangingModel())
        try {
            val outcome = worker.interruptSession("worker-that-does-not-exist", null, "interrupt-1")

            assertFalse(outcome.ok)
            assertEquals(AndroidWorkerRuntime.ERROR_UNKNOWN_SESSION, outcome.errorCode)
        } finally {
            worker.close()
        }
    }

    // The payload of a creation of a session, as the control plane sends it.
    private fun createPayload(sessionId: String = "worker-a"): JsonObject {
        val profile = linkedMapOf<String, JsonElement>(
            "name" to JsonPrimitive("worker.v1"),
            "prompt" to JsonPrimitive("role instructions"),
            "tools" to JsonArray(emptyList()),
            "deny" to JsonArray(emptyList()),
            "permission" to JsonPrimitive("workspace-write"),
            "model" to JsonPrimitive("local-model"),
        )
        return JsonObject(
            linkedMapOf(
                "protocolVersion" to JsonPrimitive(1),
                "nodeId" to JsonPrimitive("node-1"),
                "at" to JsonPrimitive("2026-01-01T00:00:00.000Z"),
                "type" to JsonPrimitive("worker.create"),
                "backendId" to JsonPrimitive("android-native"),
                "sessionId" to JsonPrimitive(sessionId),
                "projectId" to JsonPrimitive("project"),
                "assignmentId" to JsonPrimitive("a"),
                "ticketId" to JsonPrimitive("t"),
                "workspace" to JsonPrimitive("opaque-control-plane-path"),
                "generations" to JsonObject(
                    linkedMapOf(
                        "assignmentEpoch" to JsonPrimitive(0),
                        "sessionLifecycleEpoch" to JsonPrimitive(0),
                        "toolTokenVersion" to JsonPrimitive(0),
                    ),
                ),
                "profile" to JsonObject(profile),
                "sessionToken" to JsonPrimitive("opaque memory only"),
                "prompt" to JsonPrimitive("work brief"),
            ),
        )
    }

    // The payload of a message of a session, as the control plane sends it.
    private fun messagePayload(
        sessionId: String = "worker-a",
        text: String = "user input",
        inputIds: List<String>? = null,
    ): JsonObject {
        val fields = linkedMapOf<String, JsonElement>(
            "protocolVersion" to JsonPrimitive(1),
            "nodeId" to JsonPrimitive("node-1"),
            "at" to JsonPrimitive("2026-01-01T00:00:00.000Z"),
            "type" to JsonPrimitive("session.message"),
            "sessionId" to JsonPrimitive(sessionId),
            "text" to JsonPrimitive(text),
        )
        if (inputIds != null) fields["inputIds"] = JsonArray(inputIds.map { JsonPrimitive(it) })
        return JsonObject(fields)
    }

    /** The end of a turn, once it was published. */
    private fun waitForTurnEnd(turn: Long): AndroidWorkerEvent {
        assertTrue(waitUntil { events.any { it.kind == AndroidWorkerRuntime.KIND_TURN_END && it.number("turn") == turn } })
        return events.first { it.kind == AndroidWorkerRuntime.KIND_TURN_END && it.number("turn") == turn }
    }

    /** The start of a turn, once it was published. */
    private fun waitForTurnStart(turn: Long): AndroidWorkerEvent {
        assertTrue(waitUntil { events.any { it.kind == AndroidWorkerRuntime.KIND_TURN_START && it.number("turn") == turn } })
        return events.first { it.kind == AndroidWorkerRuntime.KIND_TURN_START && it.number("turn") == turn }
    }

    /** The number of a body of an observation. */
    private fun AndroidWorkerEvent.number(name: String): Long {
        val value = requireNotNull(data)[name] as? JsonPrimitive
        return requireNotNull(value).content.toLong()
    }

    /** The texts of a body of an observation. */
    private fun AndroidWorkerEvent.strings(name: String): List<String> {
        val value = requireNotNull(data)[name] as? JsonArray
        return requireNotNull(value).map { item ->
            val primitive = item as? JsonPrimitive
            requireNotNull(primitive).content
        }
    }

    /** The text of a body of an observation. */
    private fun AndroidWorkerEvent.text(name: String): String {
        val value = requireNotNull(data)[name] as? JsonPrimitive
        return requireNotNull(value).content
    }

    private fun waitUntil(timeoutMillis: Long = 10_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    /**
     * A model that waits for ever, so a turn of a session really stays in flight.
     *
     * The model counts the requests it received, so a check can see that the session really ran
     * another turn after an interruption.
     */
    private class HangingModel : ModelClient {
        private val asked = CountDownLatch(1)
        private val requests = AtomicInteger(0)

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            requests.incrementAndGet()
            asked.countDown()
            awaitCancellation()
        }

        /** True when the model was asked within the bound. */
        fun awaitRequest(timeoutMs: Long): Boolean = asked.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** The number of requests the model received. */
        fun requestCount(): Int = requests.get()
    }
}
