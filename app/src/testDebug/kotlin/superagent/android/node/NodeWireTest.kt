package superagent.android.node

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shape of the wire between the node and the control plane.
 *
 * The frame reader, the decoder and the bodies that are sent back are checked here, so the node can
 * be trusted without a control plane.
 */
class NodeWireTest {
    private val json = Json { ignoreUnknownKeys = true }

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    /** Another epoch of the same control plane, used when the run is restarted. */
    private val otherEpoch = "9a72c14d-0e35-4b68-8d2f-15c3a90e6b42"

    @Test
    fun aFrameIsReadUntilTheEmptyLine() {
        val reader = NodeFrameReader()

        assertNull(reader.accept("event: command"))
        assertNull(reader.accept("id: $epoch:3"))
        assertNull(reader.accept("data: {\"commandId\":\"command-1\"}"))

        val frame = requireNotNull(reader.accept(""))
        assertEquals("command", frame.event)
        assertEquals("$epoch:3", frame.id)
        assertEquals("{\"commandId\":\"command-1\"}", frame.data)
    }

    @Test
    fun theLinesOfOneDataFieldAreJoined() {
        val reader = NodeFrameReader()

        reader.accept("event: command")
        reader.accept("data: first")
        reader.accept("data: second")
        val frame = requireNotNull(reader.accept(""))

        assertEquals("first\nsecond", frame.data)
    }

    @Test
    fun aCommentIsIgnored() {
        val reader = NodeFrameReader()

        assertNull(reader.accept(": keep alive"))
        reader.accept("event: command")
        reader.accept("data: {}")
        val frame = requireNotNull(reader.accept(""))

        assertEquals("command", frame.event)
        assertEquals("{}", frame.data)
    }

    @Test
    fun aFrameLargerThanTheLimitIsRefused() {
        val reader = NodeFrameReader(maxFrameBytes = 32)

        var refused = false
        try {
            reader.accept("data: " + "x".repeat(64))
        } catch (failure: NodeProtocolException) {
            refused = true
        }
        assertTrue(refused)
    }

    @Test
    fun aCommandEnvelopeIsDecoded() {
        val envelope = requireNotNull(
            NodeCommandDecoder.decode(
                """
                {"commandId":"command-1","type":"node.register","idempotencyKey":"logical-1",
                 "nodeId":"node-android-1","registrationId":"lease-1",
                 "payload":{"secret":"never kept"}}
                """.trimIndent(),
            ),
        )

        assertEquals("command-1", envelope.commandId)
        assertEquals("node.register", envelope.type)
        assertEquals("logical-1", envelope.idempotencyKey)
        assertEquals("node-android-1", envelope.nodeId)
        assertEquals("lease-1", envelope.registrationId)
    }

    @Test
    fun aCommandEnvelopeIsDecodedFromItsNestedForm() {
        val envelope = requireNotNull(
            NodeCommandDecoder.decode(
                """{"id":"command-2","commandType":"node.heartbeat","data":{"idempotency_key":"logical-2"}}""",
            ),
        )

        assertEquals("command-2", envelope.commandId)
        assertEquals("node.heartbeat", envelope.type)
        assertEquals("logical-2", envelope.idempotencyKey)
    }

    @Test
    fun anEnvelopeTakesItsCommandIdFromTheFrame() {
        val envelope = requireNotNull(
            NodeCommandDecoder.decode(
                """{"protocolVersion":1,"nodeId":"node-android-1","idempotencyKey":"logical-1",""" +
                    """"at":"2026-01-01T00:00:00.000Z","type":"node.register"}""",
                "$epoch:3",
            ),
        )

        assertEquals("$epoch:3", envelope.commandId)
        assertEquals("node.register", envelope.type)
        assertEquals("node-android-1", envelope.nodeId)
        assertEquals("logical-1", envelope.idempotencyKey)
    }

    @Test
    fun anEnvelopeWithoutACommandIdIsRefused() {
        assertNull(NodeCommandDecoder.decode("""{"type":"node.heartbeat"}"""))
        assertNull(NodeCommandDecoder.decode("not json"))
    }

    @Test
    fun theAcknowledgementOfASuccessfulCommandIsWritten() {
        val body = NodeObservations.ack("command-1", NodeCommandOutcome(ok = true))
        val root = json.parseToJsonElement(body).jsonObject

        assertEquals("ack", root["kind"]?.jsonPrimitive?.content)
        assertEquals("command-1", root["commandId"]?.jsonPrimitive?.content)
        assertEquals("true", root["ok"]?.jsonPrimitive?.content)
        assertNull(root["error"])
    }

    @Test
    fun theAcknowledgementOfARefusedCommandCarriesTheReason() {
        val body = NodeObservations.ack(
            commandId = "command-1",
            outcome = NodeCommandOutcome(
                ok = false,
                errorCode = NodeObservations.ERROR_UNSUPPORTED_CAPABILITY,
                errorMessage = NodeStatusText.MESSAGE_UNSUPPORTED,
            ),
        )
        val root = json.parseToJsonElement(body).jsonObject

        assertEquals("ack", root["kind"]?.jsonPrimitive?.content)
        assertEquals("false", root["ok"]?.jsonPrimitive?.content)
        val error = requireNotNull(root["error"]?.jsonObject)
        assertEquals("unsupported-capability", error["code"]?.jsonPrimitive?.content)
        assertTrue(error["message"]?.jsonPrimitive?.content?.isNotEmpty() == true)
    }

    @Test
    fun theStatusOfTheNodeIsWrittenInTheAgreedShape() {
        val body = NodeObservations.status(
            nodeId = "node-android-1",
            seq = 7L,
            at = "2026-01-02T03:04:05.000Z",
            bootId = "boot-1",
        )
        val root = json.parseToJsonElement(body).jsonObject

        assertEquals("event", root["kind"]?.jsonPrimitive?.content)
        val event = requireNotNull(root["event"]?.jsonObject)
        assertEquals("node.status", event["type"]?.jsonPrimitive?.content)
        assertEquals("1", event["protocolVersion"]?.jsonPrimitive?.content)
        assertEquals("node-android-1", event["nodeId"]?.jsonPrimitive?.content)
        assertEquals("", event["sessionId"]?.jsonPrimitive?.content)
        assertEquals("", event["projectId"]?.jsonPrimitive?.content)
        assertEquals("pm", event["role"]?.jsonPrimitive?.content)
        assertEquals("7", event["seq"]?.jsonPrimitive?.content)
        assertEquals("2026-01-02T03:04:05.000Z", event["at"]?.jsonPrimitive?.content)

        val status = requireNotNull(event["status"]?.jsonObject)
        assertEquals("node-android-1", status["nodeId"]?.jsonPrimitive?.content)
        assertEquals("android", status["backend"]?.jsonPrimitive?.content)
        assertEquals("android-native", status["backendId"]?.jsonPrimitive?.content)
        assertEquals("0.1.0", status["version"]?.jsonPrimitive?.content)
        assertEquals("true", status["online"]?.jsonPrimitive?.content)
        assertEquals("2026-01-02T03:04:05.000Z", status["at"]?.jsonPrimitive?.content)
        assertEquals("boot-1", status["bootId"]?.jsonPrimitive?.content)
        // The node advertises the work commands it really answers, and nothing else.
        assertEquals(
            listOf("worker.create", "session.message", "session.cancel"),
            requireNotNull(status["capabilities"]).jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun theArchiveAndThePermissionKeepTheirBody() {
        val archive = requireNotNull(
            NodeCommandDecoder.decode(
                """{"protocolVersion":1,"nodeId":"node-android-1","idempotencyKey":"logical-archive",""" +
                    """"at":"2026-01-01T00:00:00.000Z","type":"session.archive","sessionId":"worker-a"}""",
                "$epoch:7",
            ),
        )

        assertEquals(NodeCommandDecoder.TYPE_SESSION_ARCHIVE, archive.type)
        assertTrue(NodeCommandDecoder.isSessionArchive(archive.type))
        // The archive names the session it ends, so the body has to reach the runtime whole.
        assertTrue(NodeCommandDecoder.carriesWork(archive.type))
        assertEquals("worker-a", NodeWorkerWire.sessionIdOf(requireNotNull(archive.payload)))

        val permission = requireNotNull(
            NodeCommandDecoder.decode(
                """{"protocolVersion":1,"nodeId":"node-android-1","idempotencyKey":"logical-permission",""" +
                    """"at":"2026-01-01T00:00:00.000Z","type":"permission.set","sessionId":"worker-a",""" +
                    """"permission":"read-only"}""",
                "$epoch:8",
            ),
        )

        assertEquals(NodeCommandDecoder.TYPE_PERMISSION_SET, permission.type)
        assertTrue(NodeCommandDecoder.isPermissionSet(permission.type))
        assertTrue(NodeCommandDecoder.carriesWork(permission.type))
        val payload = requireNotNull(permission.payload)
        assertEquals("worker-a", NodeWorkerWire.sessionIdOf(payload))
        assertEquals("read-only", NodeWorkerWire.permissionOf(payload))
    }

    @Test
    fun theCommandsTheNodeDoesNotImplementAreNoWorkOfTheNode() {
        // The node reviews no diff of a desktop workspace, it resumes no session of a past run
        // and it reports no evidence of a delivery, so none of those commands reaches the
        // worker of this node.
        for (type in listOf("session.resume", "git.review", "session.delivery", "session.merge")) {
            assertFalse(NodeCommandDecoder.carriesWork(type))
            assertFalse(NodeCommandDecoder.isSessionArchive(type))
            assertFalse(NodeCommandDecoder.isPermissionSet(type))
        }
    }

    @Test
    fun theStatusNamesTheArchiveOnlyWhenTheNodeCanDeliverItsReceipt() {
        val plain = NodeObservations.capabilities(workerAvailable = false, receiptStoreAvailable = false)
        val withWorker = NodeObservations.capabilities(workerAvailable = true, receiptStoreAvailable = false)
        val withBoth = NodeObservations.capabilities(workerAvailable = true, receiptStoreAvailable = true)

        assertFalse(plain.contains("session.archive"))
        assertFalse(withWorker.contains("session.archive"))
        assertTrue(withBoth.contains("session.archive"))
        assertTrue(withBoth.contains("permission.set"))
        // The stop of a session stays named, so the node never hides a command it answers.
        assertTrue(plain.contains("session.cancel"))
        assertTrue(withBoth.contains("session.cancel"))
    }

    @Test
    fun aValueWithSpecialCharactersSurvivesTheRoundTrip() {
        val body = NodeObservations.status(
            nodeId = "node \"one\"\n\\two",
            seq = 1L,
            at = "2026-01-02T03:04:05.000Z",
            bootId = "boot-1",
        )
        val root = json.parseToJsonElement(body).jsonObject
        val event = requireNotNull(root["event"]?.jsonObject)

        assertEquals("node \"one\"\n\\two", event["nodeId"]?.jsonPrimitive?.content)
    }

    @Test
    fun aCursorGapIsRecognised() {
        assertTrue(NodeCursorError.isCursorGap("""{"code":"CURSOR_GAP","resumeFrom":"$epoch:3"}"""))
        assertTrue(NodeCursorError.isCursorGap("""{"error":{"code":"CURSOR_GAP"}}"""))
        assertFalse(NodeCursorError.isCursorGap("""{"code":"SOMETHING_ELSE"}"""))
        assertFalse(NodeCursorError.isCursorGap(null))
    }

    @Test
    fun theRequestedCursorIsRead() {
        assertEquals(
            "$epoch:3",
            NodeCursorError.resumeFrom("""{"code":"CURSOR_GAP","resumeFrom":"$epoch:3"}"""),
        )
        assertEquals(
            "$epoch:3",
            NodeCursorError.resumeFrom("""{"error":{"cursor":"$epoch:3"}}"""),
        )
        assertNull(NodeCursorError.resumeFrom("""{"code":"CURSOR_GAP"}"""))
        // A bare sequence number is not a cursor of a production control plane.
        assertNull(NodeCursorError.resumeFrom("""{"code":"CURSOR_GAP","resumeFrom":"3"}"""))
    }

    @Test
    fun anEventIdIsRead() {
        val eventId = requireNotNull(NodeEventId.parse("$epoch:3"))
        assertEquals(epoch, eventId.epoch)
        assertEquals(3L, eventId.sequence)
        assertEquals("$epoch:3", eventId.toString())

        // A frame of another epoch is a different frame, even when the numbers are the same.
        val other = requireNotNull(NodeEventId.parse("$otherEpoch:3"))
        assertEquals(otherEpoch, other.epoch)
        assertEquals(3L, other.sequence)

        assertNull(NodeEventId.parse("12"))
        assertNull(NodeEventId.parse("a:b"))
        assertNull(NodeEventId.parse(""))
    }

    @Test
    fun aSequenceTheControlPlaneNeverWritesIsRefused() {
        // A sign, a decimal point, an exponent, an empty text and a leading zero are not
        // sequences of the control plane.
        assertNull(NodeEventId.parse("$epoch:-1"))
        assertNull(NodeEventId.parse("$epoch:+1"))
        assertNull(NodeEventId.parse("$epoch:1.5"))
        assertNull(NodeEventId.parse("$epoch:1e3"))
        assertNull(NodeEventId.parse("$epoch:"))
        assertNull(NodeEventId.parse("$epoch:007"))

        // A number beyond the safe integer range of the control plane would be read as another
        // number by the control plane, so it is refused as well.
        assertNull(NodeEventId.parse("$epoch:9007199254740992"))
        assertEquals(
            9007199254740991L,
            requireNotNull(NodeEventId.parse("$epoch:9007199254740991")).sequence,
        )
    }

    @Test
    fun aCursorAlwaysNamesItsEpoch() {
        // A resume cursor of a production control plane is always `<epoch>:<sequence>`.
        assertNull(NodeEventId.parseResume("3"))
        assertNull(NodeEventId.parseResume(""))
        assertEquals(
            "$epoch:3",
            requireNotNull(NodeEventId.parseResume("$epoch:3")).toString(),
        )
    }
}
