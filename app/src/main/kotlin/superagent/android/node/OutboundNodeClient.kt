package superagent.android.node

import java.io.IOException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject
import superagent.android.worker.AndroidWorkerCredentialBinding
import superagent.android.worker.AndroidWorkerEvent
import superagent.android.worker.AndroidWorkerInspection
import superagent.android.worker.AndroidWorkerReceiptOutbox
import superagent.android.worker.AndroidWorkerReceiptRefusal
import superagent.android.worker.AndroidWorkerRuntime
import superagent.android.worker.AndroidWorkerReportUploader
import superagent.android.worker.AndroidWorkerStopped
import superagent.android.worker.AndroidWorkerTerminalReceipt
import superagent.android.worker.AndroidWorkerTerminalReceiptStatus

/**
 * The foreground client of one node.
 *
 * The client owns the connection to the control plane: it opens the command stream, answers the
 * commands that arrive on it and posts the observations back. It lives only while the user asked
 * for it; a stop pauses every call and the retry, and a later start with the same configuration
 * resumes where the previous run stopped.
 *
 * The client also owns the worker runtime of the node. The runtime holds the sessions of the
 * control plane and the idempotency of the work, so it outlives a single lease of the stream: a
 * reconnect keeps the sessions of the worker and only opens a new stream. The client closes the
 * runtime when it is closed itself.
 *
 * Every observation of the node is staged, encoded and enqueued under one lock, so the order of
 * the observations is the order of their sequence numbers, and the acknowledgement of a command
 * always comes before the facts of that command.
 *
 * The connection uses the default network of the device, so the traffic travels over the tunnel
 * the node is expected to use. No socket is bound to a physical network, which would take the
 * traffic around the tunnel.
 *
 * All methods are safe to call from any thread.
 */
internal class OutboundNodeClient(
    /** The worker runtime of the node. Null when the node does not run work. */
    private val worker: AndroidWorkerRuntime? = null,
    /**
     * The outbox of the terminal receipts of the sessions of this node.
     *
     * The outbox is the durable place of the receipts. A receipt is written to it before the
     * command that stopped the session is acknowledged, and it is sent to the control plane by
     * the uploader of this client, also after a reconnect. Null when the node has no outbox, and
     * then a stop is refused instead of being claimed.
     */
    private val receiptOutbox: AndroidWorkerReceiptOutbox? = null,
    /**
     * The bridge to the worker runtime for the sessions whose stop is already durable.
     *
     * Null means the bridge of the worker itself, when the worker offers one. The bridge is
     * needed for the archive of a session that was stopped before, because the runtime writes
     * the record of a stop only once.
     */
    archiveBridge: NodeWorkerArchiveBridge? = null,
    /**
     * The bridge to the worker runtime for the permission of a session.
     *
     * Null means the bridge of the worker itself, when the worker offers one. The bridge is
     * needed when the runtime applies the narrowing of a permission inside the session itself.
     */
    permissionBridge: NodeWorkerPermissionBridge? = null,
    private val runtimeBootId: String = NodeProcess.bootId,
    private val onStatus: (String) -> Unit,
) : AutoCloseable {
    /** The transport of a session. The seam lets a test drive the client without a network. */
    internal var transportFactory: NodeTransportFactory = NodeTransportFactory { config ->
        OkHttpNodeTransport(config)
    }

    /**
     * The bridge to the worker runtime for the sessions whose stop is already durable.
     *
     * The bridge is found by its shape, so the runtime may grow it without a change of the
     * wiring of the node. A worker that offers no bridge leaves the archive of a session whose
     * stop is already durable to the memory of the run.
     */
    private val archiveBridge: NodeWorkerArchiveBridge? = archiveBridge ?: archiveBridgeOf(worker)

    /**
     * The bridge to the worker runtime for the permission of a session.
     *
     * The bridge is found by its shape, so the runtime may grow it without a change of the
     * wiring of the node. A worker that offers no bridge leaves the permission of a session to
     * the memory of the run.
     */
    private val permissionBridge: NodeWorkerPermissionBridge? = permissionBridge ?: permissionBridgeOf(worker)

    private val lock = Any()
    private val generation = AtomicLong(0)

    /**
     * The lock of the observations.
     *
     * The staging of the facts, the encoding of an observation and the enqueue of it happen under
     * this one lock, so the order of the published observations is the order of their sequence
     * numbers and the acknowledgement of a command comes before the facts of that command.
     */
    private val observationLock = Any()

    /** The observations that wait for the lease they are posted under. */
    private val queue = LinkedBlockingDeque<PendingObservation>(QUEUE_CAPACITY)

    /** The lease the observations are posted under, with the transport that owns it. */
    private val lease = AtomicReference<Lease?>(null)

    /** The state of the run of this node. It is shared by every lease of the run. */
    private var runState: NodeRunState = NodeRunState()
    private var runIdentity: String? = null
    private var reportUploader: AndroidWorkerReportUploader? = null

    /** The node this client answers for. The uploader reads it from its own thread. */
    @Volatile
    private var nodeId: String = ""

    private val poster = AtomicBoolean(false)
    private var posterThread: Thread? = null

    private var session: Session? = null
    private var closed = false

    /**
     * The receipts that were built for a session of this run.
     *
     * The identity of a receipt follows from its values, so a receipt that is built again for the
     * same session would be another receipt. A candidate is therefore remembered per session, so
     * a retry of the same stop of the same session always carries the same identity, even when
     * the write of the receipt to the disk failed the first time.
     *
     * The map is ordered by use, so the session that was stopped last is the one that is kept
     * when the map is full.
     */
    private val receiptCandidates = LinkedHashMap<String, AndroidWorkerTerminalReceipt>(16, 0.75f, true)

    /**
     * The lock of the state of the sessions of this run.
     *
     * The state of the sessions is read by the reader thread of the stream and written by it as
     * well, so the lock only guards against a reader that comes from somewhere else.
     */
    private val sessionLock = Any()

    /**
     * The bindings of the sessions this run really stopped.
     *
     * The binding of a stop is read from the session of the worker, so it is the binding of the
     * session that was really stopped and never a binding of a request. It is kept here, so the
     * archive of a session whose stop is already durable can write its own receipt without
     * asking the runtime for the binding a second time.
     *
     * The map is ordered by use, so the session that was stopped last is the one that is kept
     * when the map is full.
     */
    private val stoppedSessions = LinkedHashMap<String, AndroidWorkerStopped>(16, 0.75f, true)

    /**
     * The bindings of the sessions this run really archived.
     *
     * A session of this map is archived for good: it takes no message and no permission any
     * more, and a read of it never claims that it was stopped. The map is ordered by use, so
     * the session that was archived last is the one that is kept when the map is full.
     */
    private val archivedSessions = LinkedHashMap<String, AndroidWorkerStopped>(16, 0.75f, true)

    /**
     * The permission of the sessions this node knows, by the canonical session id.
     *
     * The permission of a session is the authority the control plane gave it when the session
     * was created. Every later narrowing is measured against it, so a narrowing stays a
     * narrowing even when the runtime does not apply it inside the session itself.
     *
     * The map lives in the memory of the run only. A permission is not a durable fact of the
     * device: it is the authority of a session of the control plane, and the authority of a
     * session is rebuilt by the creation of that session.
     */
    private val sessionPermissions = LinkedHashMap<String, String>(16, 0.75f, true)

    /** The uploader of the receipts. It lives as long as the client. */
    private val uploader = ReceiptUploader()

    /**
     * The transport of the receipts.
     *
     * The receipts are posted to the deployment and not under the lease of the command stream,
     * so a receipt of a session that ended while the device was offline is still sent when the
     * device comes back. The transport of the running session is used, so the receipt carries
     * the credential of this node and the cancellation of the transport stops the uploads as well.
     */
    private val receiptTransport = AtomicReference<NodeTransport?>(null)

    /** The lock of the candidates of the receipts. */
    private val receiptLock = Any()

    /**
     * The transport of the exchanges of the credentials of the workers.
     *
     * The exchange uses the long lived credential of the node, so it needs no lease of the
     * command stream and no short lived credential of a session. The transport of the running
     * session is used, so the exchange carries the identity of this node and the cancellation
     * of the transport stops the exchanges as well.
     */
    private val exchangeTransport = AtomicReference<NodeTransport?>(null)

    /** The exchange of the credentials of the workers. It lives as long as the client. */
    private val exchanger = TokenExchange()

    /**
     * Starts the connection.
     *
     * A configuration that names another node resets the run state, so a different node never
     * inherits the cursor, the status sequence or the command outcomes of another one.
     */
    fun start(config: NodeConnectionConfig) {
        synchronized(lock) { check(!closed) { "The outbound node client is closed" } }
        if (NodeConfigCheck.reason(config) != null) {
            report(NodeStatusText.INVALID_CONFIGURATION)
            return
        }
        val swapped = try {
            swapSession(config)
        } catch (failure: RuntimeException) {
            // The transport could not be built. The user is told without any detail of the cause.
            report(NodeStatusText.INVALID_CONFIGURATION)
            return
        }
        swapped.first?.shutdown()
        reportUploader?.close()
        reportUploader = worker?.let { runtime ->
            runtime.reportOutbox()?.takeIf { runtime.reportNodeId() == config.nodeId }?.let { outbox ->
                AndroidWorkerReportUploader(outbox, runtime, config.nodeId, {
                    lease.get()?.transport?.takeIf { runState.registered() }
                })
            }
        }
        startPoster()
        uploader.start()
        exchanger.start()
        swapped.second.start()
        reportUploader?.start()
    }

    /** Pauses every call and the retry. The run state is kept for a later start. */
    fun stop() {
        detachSession()?.shutdown()
        stopPoster()
        uploader.stop()
        exchanger.stop()
        reportUploader?.close()
        reportUploader = null
        worker?.forgetCredentials()
        report(NodeStatusText.PAUSED)
    }

    override fun close() {
        val stopped = synchronized(lock) {
            closed = true
            val current = session
            session = null
            generation.incrementAndGet()
            current
        }
        stopped?.shutdown()
        stopPoster()
        uploader.stop()
        exchanger.stop()
        reportUploader?.close()
        reportUploader = null
        // The worker runtime belongs to the client, so it is released with it.
        try {
            worker?.close()
        } catch (failure: RuntimeException) {
            // The runtime already tore its sessions down.
        }
    }

    /** Replaces the running session. Returns the session that was replaced and the new one. */
    private fun swapSession(config: NodeConnectionConfig): Pair<Session?, Session> = synchronized(lock) {
        val previous = session
        session = null
        val identity = NodeProcess.identityOf(config)
        val state = when {
            runtimeBootId == NodeProcess.bootId -> NodeRunHolder.acquire(config)
            runIdentity == identity -> runState
            else -> NodeRunState()
        }
        runIdentity = identity
        if (state !== runState || config.nodeId != nodeId) {
            // The observations of the old node belong to the old control plane, so they go with it.
            queue.clear()
            worker?.forgetCredentials()
            // The sessions of the old node belong to the old control plane as well, so the state
            // of those sessions goes with them.
            synchronized(sessionLock) {
                stoppedSessions.clear()
                archivedSessions.clear()
                sessionPermissions.clear()
            }
        }
        runState = state
        nodeId = config.nodeId
        val created = Session(config, generation.incrementAndGet())
        session = created
        previous to created
    }

    /** Takes the running session away, so it stops and no callback of it reaches the user. */
    private fun detachSession(): Session? = synchronized(lock) {
        val stopped = session
        session = null
        generation.incrementAndGet()
        stopped
    }

    private fun report(text: String) {
        try {
            onStatus(text)
        } catch (failure: RuntimeException) {
            // A broken listener must not take the connection down.
        }
    }

    /**
     * Starts the poster of the observations.
     *
     * The poster lives as long as the client, so a fact of a turn that ends after a reconnect is
     * still posted under the lease that is current by then.
     */
    private fun startPoster() {
        if (!poster.compareAndSet(false, true)) return
        posterThread = Thread({ postLoop() }, "superagent-node-poster").apply {
            isDaemon = true
            start()
        }
    }

    /** Stops the poster of the observations. */
    private fun stopPoster() {
        if (!poster.compareAndSet(true, false)) return
        posterThread?.interrupt()
        posterThread?.join(SHUTDOWN_JOIN_MILLIS)
        posterThread = null
    }

    /**
     * Adds an observation to the bounded queue.
     *
     * The queue is bounded. A connection that does not drain it is dropped, so the control plane
     * sends the command again instead of the node growing without a limit.
     */
    private fun enqueue(observation: PendingObservation, timeoutMillis: Long = ENQUEUE_TIMEOUT_MILLIS) {
        if (!queue.offer(observation, timeoutMillis, TimeUnit.MILLISECONDS)) {
            throw IOException("The observation queue stayed full")
        }
    }

    /**
     * Posts the queued observations under the lease that is current right now.
     *
     * The observations keep their order, so the acknowledgement of a command is always posted
     * before the facts of that command.
     */
    private fun postLoop() {
        while (poster.get()) {
            val observation = try {
                queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
            } catch (failure: InterruptedException) {
                return
            } ?: continue
            val current = lease.get()
            if (current == null) {
                requeue(observation)
                sleep(POST_WITHOUT_LEASE_MILLIS)
                continue
            }
            when (current.transport.postObservation(current.connectionId, observation.body)) {
                NodePostResult.ACCEPTED -> {
                    // The acknowledgement landed, so the frame is behind the cursor now.
                    val eventId = observation.eventId
                    if (eventId != null) runState.acknowledge(eventId, observation.rawId)
                }
                NodePostResult.STALE_LEASE -> {
                    // The lease is gone. The answer is dropped; the control plane sends the
                    // command again and the recorded answer answers it under the new lease.
                    report(NodeStatusText.SESSION_EXPIRED)
                    current.transport.cancel()
                }
                NodePostResult.RETRYABLE -> {
                    if (observation.attempts >= MAX_POST_ATTEMPTS) {
                        report(NodeStatusText.OBSERVATION_REJECTED)
                    } else {
                        requeue(observation.copy(attempts = observation.attempts + 1))
                    }
                }
                NodePostResult.FATAL -> report(NodeStatusText.OBSERVATION_REJECTED)
            }
        }
    }

    /** Puts an observation back at the front, so the order of the answers is kept. */
    private fun requeue(observation: PendingObservation) {
        if (!queue.offerFirst(observation)) {
            queue.pollLast()
            queue.offerFirst(observation)
        }
    }

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** One running connection. It is replaced by every start and dropped by every stop. */
    private inner class Session(
        private val config: NodeConnectionConfig,
        private val gen: Long,
    ) {
        /**
         * The transport of this session.
         *
         * The transport carries the credential of the node and posts both the observations and
         * the receipts, so the two kinds of traffic always carry the same identity.
         */
        val transport: NodeTransport = transportFactory.create(config)
        private val running = AtomicBoolean(true)

        init {
            // The receipts are posted with the transport of this session, so they carry the
            // credential of this node. The transport of a session outlives the stream it
            // opened, so a receipt survives a reconnect, and the cancellation of the transport
            // stops the uploads as well.
            receiptTransport.set(transport)
            // The exchanges of the credentials use the same transport, because they carry the
            // same long lived credential of this node.
            exchangeTransport.set(transport)
        }

        private var readerThread: Thread? = null

        fun start() {
            readerThread = Thread({ readLoop() }, "superagent-node-reader").apply {
                isDaemon = true
                start()
            }
        }

        fun shutdown() {
            if (!running.compareAndSet(true, false)) return
            // The uploader stops with the session, so no receipt is posted with a transport that
            // is about to be closed.
            receiptTransport.compareAndSet(transport, null)
            exchangeTransport.compareAndSet(transport, null)
            transport.cancel()
            readerThread?.interrupt()
            readerThread?.join(SHUTDOWN_JOIN_MILLIS)
            transport.close()
        }

        /** True while this session is the one the client wants to keep. */
        private fun isCurrent(): Boolean = running.get() && gen == generation.get()

        /** Reports the state of this session, unless a newer session already took over. */
        private fun report(text: String) {
            if (!isCurrent()) return
            this@OutboundNodeClient.report(text)
        }

        /** Opens the stream and reads commands until the connection is lost. */
        private fun readLoop() {
            var backoff = INITIAL_BACKOFF_MILLIS
            while (isCurrent()) {
                try {
                    val stream = transport.open(runState.cursorRaw())
                    val opened = Lease(stream.connectionId, transport)
                    lease.set(opened)
                    runState.beginLease()
                    backoff = INITIAL_BACKOFF_MILLIS
                    report(NodeStatusText.CONNECTED)
                    try {
                        readFrames(stream)
                    } finally {
                        lease.compareAndSet(opened, null)
                        stream.close()
                    }
                    if (!isCurrent()) return
                    // The stream ended without an error; the connection is re-established.
                    report(NodeStatusText.RECONNECTING)
                } catch (failure: NodeTransportException) {
                    if (!isCurrent()) return
                    if (!handleTransportFailure(failure)) return
                } catch (failure: NodeProtocolException) {
                    if (!isCurrent()) return
                    // The control plane sent something the node cannot read.
                    report(NodeStatusText.PROTOCOL_ERROR)
                    return
                } catch (failure: IOException) {
                    if (!isCurrent()) return
                    report(NodeStatusText.RECONNECTING)
                }
                if (!isCurrent()) return
                sleep(backoff)
                backoff = minOf(backoff * 2, MAX_BACKOFF_MILLIS)
            }
        }

        /** Returns false when the loop has to stop instead of reconnecting. */
        private fun handleTransportFailure(failure: NodeTransportException): Boolean = when (failure.reason) {
            NodeFailureReason.TRUST -> {
                report(NodeStatusText.TRUST_REJECTED)
                false
            }
            NodeFailureReason.CREDENTIAL -> {
                report(NodeStatusText.CREDENTIAL_REJECTED)
                false
            }
            NodeFailureReason.CONFIGURATION -> {
                report(NodeStatusText.CONFIGURATION_REJECTED)
                false
            }
            NodeFailureReason.PROTOCOL -> {
                val resume = failure.resumeFrom
                if (resume != null && NodeEventId.parseResume(resume) != null) {
                    // The control plane asks for a different place to resume from. It names the
                    // epoch and the sequence of that place, so the node follows it even when the
                    // sequence is lower than the one of the previous run.
                    runState.forceResume(resume)
                    report(NodeStatusText.RESUMING)
                    true
                } else {
                    report(NodeStatusText.PROTOCOL_ERROR)
                    false
                }
            }
            NodeFailureReason.NETWORK -> {
                report(NodeStatusText.RECONNECTING)
                true
            }
        }

        private fun readFrames(stream: NodeStream) {
            val processor = NodeCommandProcessor(
                config = config,
                state = runState,
                // The node only advertises the interruption of a turn when it owns a worker.
                workerAvailable = this@OutboundNodeClient.worker != null,
                // The archive of a session writes a receipt, so it is only advertised when the
                // node owns a place for the receipts of its sessions.
                receiptStoreAvailable = this@OutboundNodeClient.receiptOutbox != null,
                bootId = runtimeBootId,
            )
            while (isCurrent()) {
                val frame = stream.readFrame() ?: return
                if (frame.event != null && frame.event != COMMAND_EVENT) continue
                // The id of the frame is the name of the command on the current wire, so a frame
                // without a usable id is not a command the node can answer. The id names the epoch
                // of the control plane and the number of the frame inside that epoch.
                val rawId = frame.id?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val eventId = NodeEventId.parse(rawId) ?: continue
                val envelope = NodeCommandDecoder.decode(frame.data, rawId) ?: continue
                if (NodeCommandDecoder.carriesWork(envelope.type)) {
                    // The work commands are answered by the worker runtime, which owns the
                    // sessions of the control plane and the idempotency of the work.
                    runWork(processor, envelope, eventId, rawId)
                    continue
                }
                val actions = synchronized(observationLock) {
                    // The acknowledgement of the frame moves the cursor, the status does not.
                    val answered = processor.handle(envelope, stream.connectionId)
                    enqueue(PendingObservation(answered.ack, eventId, rawId, 0))
                    answered.status?.let { enqueue(PendingObservation(it, null, null, 0)) }
                    answered
                }
                actions.notice?.let { report(it) }
            }
        }

        /**
         * Runs a command that carries work.
         *
         * The command is refused before the runtime sees it when it does not carry the fields of
         * the work, when it names another node or when the node did not register yet. The refusal
         * is the answer of the command and no fact of a session is published.
         *
         * The acknowledgement of the command is published before the facts of that command. The
         * facts of a later turn arrive when the turn ends, and they keep the order of the turns of
         * their session.
         */
        private fun runWork(
            processor: NodeCommandProcessor,
            envelope: NodeCommandEnvelope,
            eventId: NodeEventId,
            rawId: String,
        ) {
            val decision = processor.decideWork(envelope)
            if (decision is NodeWorkDecision.Refuse) {
                synchronized(observationLock) {
                    enqueue(
                        PendingObservation(
                            NodeObservations.ack(envelope.commandId, decision.outcome),
                            eventId,
                            rawId,
                            0,
                        ),
                    )
                }
                return
            }
            val plan = (decision as NodeWorkDecision.Dispatch).plan
            val runtime = this@OutboundNodeClient.worker
            if (NodeCommandDecoder.isSessionInspect(plan.type)) {
                // A read is answered even when this node owns no worker: the session is then
                // really absent here, and that is what the control plane has to know.
                inspectSession(runtime, plan, envelope.commandId, eventId, rawId)
                return
            }
            if (runtime == null) {
                val refused = NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_UNSUPPORTED_CAPABILITY,
                    errorMessage = NodeStatusText.MESSAGE_UNSUPPORTED,
                )
                synchronized(observationLock) {
                    enqueue(PendingObservation(NodeObservations.ack(envelope.commandId, refused), eventId, rawId, 0))
                }
                return
            }
            val facts = FactStaging()
            val answered = if (NodeCommandDecoder.isSessionCancel(plan.type)) {
                stopSession(runtime, plan)
            } else if (NodeCommandDecoder.isSessionArchive(plan.type)) {
                archiveSession(runtime, plan)
            } else if (NodeCommandDecoder.isSessionInterrupt(plan.type)) {
                interruptSession(runtime, plan)
            } else if (NodeCommandDecoder.isPermissionSet(plan.type)) {
                applyPermission(runtime, plan)
            } else {
                val outcome = runtime.handle(plan.type, plan.payload, plan.idempotencyKey) { event ->
                    facts.offer(event)
                }
                if (outcome?.ok == true && NodeCommandDecoder.isWorkerCreate(plan.type)) {
                    // The creation carries the authority of the session, so the permission of the
                    // session is known from now on.
                    rememberCreatedSession(plan.payload)
                }
                outcome ?: NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_UNSUPPORTED_CAPABILITY,
                    errorMessage = NodeStatusText.MESSAGE_UNSUPPORTED,
                )
            }
            synchronized(observationLock) {
                // The acknowledgement of the command comes before the facts of the command.
                enqueue(PendingObservation(NodeObservations.ack(envelope.commandId, answered), eventId, rawId, 0))
                facts.open()
            }
        }

        /**
         * Interrupts the turn that runs right now in a session of this node.
         *
         * The interruption is not the stop of a session: it never ends the session, never writes
         * a receipt and never takes the queue of the session with it. The runtime owns the
         * turns of a session, so the runtime interrupts the turn and waits for the turn to
         * really cease before the command is answered.
         *
         * A command that names no turn interrupts the turn that runs right now. A command that
         * names a turn interrupts exactly that turn, and a turn that is not a number of the
         * control plane is refused before the runtime sees it.
         */
        private fun interruptSession(runtime: AndroidWorkerRuntime, plan: NodeWorkerPlan): NodeCommandOutcome {
            val sessionId = NodeWorkerWire.sessionIdOf(plan.payload)?.trim().orEmpty()
            if (sessionId.isEmpty()) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_INVALID_WORK_COMMAND,
                    errorMessage = NodeObservations.MESSAGE_INVALID_WORK,
                )
            }
            val turn = when (val reference = NodeWorkerWire.interruptTurnOf(plan.payload)) {
                is NodeTurnReference.Absent -> null
                is NodeTurnReference.Turn -> reference.number
                is NodeTurnReference.Invalid -> return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_INVALID_WORK_COMMAND,
                    errorMessage = NodeObservations.MESSAGE_INVALID_WORK,
                )
            }
            return try {
                runtime.interruptSession(sessionId, turn, plan.idempotencyKey)
            } catch (failure: RuntimeException) {
                // The interruption failed inside the runtime. The reason is not published, the
                // node only says that the turn was not interrupted.
                NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_INTERRUPT_NOT_CONFIRMED,
                    errorMessage = NodeObservations.MESSAGE_INTERRUPT_NOT_CONFIRMED,
                )
            }
        }

        /**
         * Reads the state of one session of this node and publishes it.
         *
         * The read never changes anything. It never starts a session, never resumes one and
         * never stops one: it only looks at the sessions the worker of this node really owns.
         *
         * A node that owns no worker really has no session, so the read reports the session as
         * absent. That is the honest answer after a restart of the process, because the sessions
         * of the worker live in the memory of the process and nowhere else.
         *
         * The acknowledgement of the command is published before the observation of the read, so
         * the control plane sees the answer of the command before the state it asked for. The
         * observation carries the sequence number of the run, so the order of the published
         * observations is the order of their sequence numbers.
         */
        private fun inspectSession(
            runtime: AndroidWorkerRuntime?,
            plan: NodeWorkerPlan,
            commandId: String,
            eventId: NodeEventId,
            rawId: String,
        ) {
            val sessionId = NodeWorkerWire.sessionIdOf(plan.payload)?.trim().orEmpty()
            if (sessionId.isEmpty()) {
                // The admission refuses an inspection without a session, so this is only a guard.
                synchronized(observationLock) {
                    enqueue(
                        PendingObservation(
                            NodeObservations.ack(
                                commandId,
                                NodeCommandOutcome(
                                    ok = false,
                                    errorCode = NodeObservations.ERROR_INVALID_WORK_COMMAND,
                                    errorMessage = NodeObservations.MESSAGE_INVALID_WORK,
                                ),
                            ),
                            eventId,
                            rawId,
                            0,
                        ),
                    )
                }
                return
            }
            val inspection = try {
                runtime?.inspectSession(sessionId)
                    ?: AndroidWorkerInspection(sessionId = sessionId, found = false)
            } catch (failure: RuntimeException) {
                // The read failed inside the worker. The node does not claim a state it could not
                // read, so the command is refused instead of answered with a guess.
                synchronized(observationLock) {
                    enqueue(
                        PendingObservation(
                            NodeObservations.ack(
                                commandId,
                                NodeCommandOutcome(
                                    ok = false,
                                    errorCode = NodeObservations.ERROR_INSPECT_NOT_CONFIRMED,
                                    errorMessage = NodeObservations.MESSAGE_INSPECT_NOT_CONFIRMED,
                                ),
                            ),
                            eventId,
                            rawId,
                            0,
                        ),
                    )
                }
                return
            }
            synchronized(observationLock) {
                // The acknowledgement of the command comes before the observation of the read.
                enqueue(
                    PendingObservation(
                        NodeObservations.ack(commandId, NodeCommandOutcome(ok = true)),
                        eventId,
                        rawId,
                        0,
                    ),
                )
                enqueue(
                    PendingObservation(
                        NodeObservations.sessionInspected(
                            nodeId = nodeId,
                            requestId = plan.idempotencyKey,
                            inspection = archivedInspection(inspection),
                            seq = runState.nextStatusSequence(),
                            at = NodeProcess.now(),
                        ),
                        null,
                        null,
                        0,
                    ),
                )
            }
        }

        /**
         * The inspection of a session, as this node really knows it.
         *
         * A session that this run really archived is archived, not stopped. The runtime of the
         * session only knows that the stop of the session is durable, so the node corrects the
         * state here instead of publishing a state that never happened.
         *
         * A session that this node does not own is absent, and an absent session carries no
         * state at all, so a reader never has to guess one.
         */
        private fun archivedInspection(inspection: AndroidWorkerInspection): AndroidWorkerInspection {
            if (!inspection.found) return inspection
            if (archivedBindingOf(inspection.sessionId) == null) return inspection
            return inspection.copy(status = NodeObservations.STATUS_ARCHIVED)
        }

        /**
         * Stops a session of this node and records its receipt.
         *
         * The runtime owns the session and only it may end it, so the stop is run by the runtime.
         * The receipt of the stopped session is written to the outbox before the runtime is told
         * that the stop succeeded, so the node never claims a stop it cannot prove: the runtime
         * only confirms the stop when the store took the receipt.
         *
         * A stop that the runtime refused is answered with the refusal of the runtime, which
         * names neither the session nor the file nor the reason of the failure. A stop that
         * failed inside the runtime is answered with a generic refusal, because the node may not
         * claim a terminal event it cannot deliver.
         */
        private fun stopSession(runtime: AndroidWorkerRuntime, plan: NodeWorkerPlan): NodeCommandOutcome {
            val sessionId = NodeWorkerWire.cancelSessionIdOf(plan.payload)?.trim().orEmpty()
            if (sessionId.isEmpty()) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_INVALID_WORK_COMMAND,
                    errorMessage = NodeObservations.MESSAGE_INVALID_WORK,
                )
            }
            return try {
                runtime.stopSession(sessionId, plan.idempotencyKey) { stopped ->
                    // The binding of the stop is kept, so the archive of this session can write
                    // its own receipt later, even though the runtime writes the record of a stop
                    // only once.
                    rememberStoppedSession(stopped)
                    persistReceipt(stopped)
                }
            } catch (failure: RuntimeException) {
                // The stop failed inside the runtime. The reason is not published, the node only
                // says that the stop did not happen.
                NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_STOP_NOT_CONFIRMED,
                    errorMessage = NodeObservations.MESSAGE_STOP_NOT_CONFIRMED,
                )
            }
        }

        /**
         * Archives a session of this node and records its receipt.
         *
         * The archive ends the session for good. The runtime owns the session and only it may
         * end it, so the archive is run by the runtime: the turn of the session is cancelled,
         * the runtime of the session is released and only then the archive is confirmed.
         *
         * The receipt of the archive is written to the outbox before the archive is confirmed,
         * so the node never claims an archive it cannot deliver. The receipt carries the state
         * `archived`, and the receipt of an earlier stop of the same session stays where it is:
         * both are sent by the uploader of the client, one after the other.
         *
         * A session that was stopped before is archived as well. The runtime writes the record
         * of a stop only once, so the binding of such a session comes from the memory of the run
         * or from the bridge of the runtime. A session whose binding is nowhere to be found is
         * refused, because a receipt of the control plane names the ticket, the assignment and
         * the generations of the session it belongs to.
         *
         * The work of a session that was archived is never resumed: the session takes no message
         * and no permission any more.
         */
        private fun archiveSession(runtime: AndroidWorkerRuntime, plan: NodeWorkerPlan): NodeCommandOutcome {
            val sessionId = NodeWorkerWire.sessionIdOf(plan.payload)?.trim().orEmpty()
            if (sessionId.isEmpty()) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_INVALID_WORK_COMMAND,
                    errorMessage = NodeObservations.MESSAGE_INVALID_WORK,
                )
            }
            // A duplicate of an archive that this run really completed is answered with the
            // result of that archive. The receipt of that archive is already on the disk, so it
            // is never written twice and its identity never changes.
            if (archivedBindingOf(sessionId) != null) {
                return NodeCommandOutcome(ok = true)
            }
            var binding: AndroidWorkerStopped? = null
            val outcome = try {
                runtime.stopSession(sessionId, archiveIdempotencyKey(plan.idempotencyKey)) { stopped ->
                    binding = stopped
                    persistReceipt(stopped, AndroidWorkerTerminalReceiptStatus.ARCHIVED)
                }
            } catch (failure: RuntimeException) {
                // The archive failed inside the runtime. The reason is not published, the node
                // only says that the archive did not happen.
                return archiveNotConfirmed()
            }
            if (!outcome.ok) {
                // The runtime does not know the session, so the session is really not here. Every
                // other refusal of the runtime means that the archive could not be confirmed.
                return if (outcome.errorCode == AndroidWorkerRuntime.ERROR_UNKNOWN_SESSION) {
                    outcome
                } else {
                    archiveNotConfirmed()
                }
            }
            val stopped = binding ?: stoppedBindingOf(sessionId)
            if (stopped == null) {
                // The stop of the session was already durable and the binding of the session is
                // nowhere to be found, so the receipt of the archive cannot be written. The node
                // does not claim an archive it cannot deliver.
                return archiveNotConfirmed()
            }
            if (binding == null) {
                // The runtime did not write a record this time, so the receipt of the archive is
                // written here, with the binding of the session that was really stopped.
                if (!persistReceipt(stopped, AndroidWorkerTerminalReceiptStatus.ARCHIVED)) {
                    return archiveNotConfirmed()
                }
            }
            rememberStoppedSession(stopped)
            rememberArchivedSession(stopped)
            return NodeCommandOutcome(ok = true)
        }

        /**
         * Narrows the permission of a session of this node.
         *
         * The permission of a session is the authority the control plane gave it when the
         * session was created, so the remote policy may narrow it and never widen it. A request
         * that would widen the permission is refused.
         *
         * The node changes nothing else: it does not change a setting of the user, it does not
         * touch a local task, it does not lift a durable local revoke and it does not unlock a
         * tool. The narrowing is kept in the memory of the run, and the runtime applies it
         * inside the session itself when it offers its bridge.
         *
         * The work of a session that ended is never resumed, so a session that was stopped or
         * archived takes no permission any more.
         */
        private fun applyPermission(runtime: AndroidWorkerRuntime, plan: NodeWorkerPlan): NodeCommandOutcome {
            val sessionId = NodeWorkerWire.sessionIdOf(plan.payload)?.trim().orEmpty()
            val permission = NodeWorkerWire.permissionOf(plan.payload)?.trim().orEmpty()
            if (sessionId.isEmpty() || !NodeWorkerPermission.isSupported(permission)) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_PERMISSION_REFUSED,
                    errorMessage = NodeObservations.MESSAGE_PERMISSION_REFUSED,
                )
            }
            // A session that was archived is terminal. It takes no permission any more.
            if (archivedBindingOf(sessionId) != null) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = AndroidWorkerRuntime.ERROR_SESSION_STOPPED,
                    errorMessage = NodeObservations.MESSAGE_SESSION_TERMINAL,
                )
            }
            val inspection = try {
                runtime.inspectSession(sessionId)
            } catch (failure: RuntimeException) {
                // The read failed inside the worker. The node does not change a permission it
                // could not read, so the command is refused instead of answered with a guess.
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_PERMISSION_NOT_CONFIRMED,
                    errorMessage = NodeObservations.MESSAGE_PERMISSION_NOT_CONFIRMED,
                )
            }
            if (!inspection.found) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = AndroidWorkerRuntime.ERROR_UNKNOWN_SESSION,
                    errorMessage = NodeObservations.MESSAGE_SESSION_NOT_OWNED,
                )
            }
            if (inspection.status == AndroidWorkerRuntime.STATUS_STOPPED ||
                inspection.status == AndroidWorkerRuntime.STATUS_STOPPING
            ) {
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = AndroidWorkerRuntime.ERROR_SESSION_STOPPED,
                    errorMessage = NodeObservations.MESSAGE_SESSION_TERMINAL,
                )
            }
            val current = currentPermissionOf(sessionId)
            if (current == null) {
                // The node only narrows a permission it can measure against the authority of the
                // session, so a session whose permission is unknown here keeps its permission.
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_PERMISSION_NOT_CONFIRMED,
                    errorMessage = NodeObservations.MESSAGE_PERMISSION_NOT_CONFIRMED,
                )
            }
            if (!NodeWorkerPermission.narrows(current, permission)) {
                // The remote policy may narrow the permission of a session, never widen it, and a
                // mode this node does not know is never read as another mode.
                return NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_PERMISSION_REFUSED,
                    errorMessage = NodeObservations.MESSAGE_PERMISSION_REFUSED,
                )
            }
            val bridge = permissionBridge
            if (bridge != null) {
                val applied = try {
                    bridge.applyPermission(sessionId, permission)
                } catch (failure: RuntimeException) {
                    false
                }
                if (!applied) {
                    // The runtime did not take the narrowing, so the node does not claim that the
                    // permission of the session changed.
                    return NodeCommandOutcome(
                        ok = false,
                        errorCode = NodeObservations.ERROR_PERMISSION_NOT_CONFIRMED,
                        errorMessage = NodeObservations.MESSAGE_PERMISSION_NOT_CONFIRMED,
                    )
                }
            }
            rememberPermission(sessionId, permission)
            return NodeCommandOutcome(ok = true)
        }

        /**
         * The refusal of an archive the node could not confirm.
         *
         * The message never names the session, the file, the disk or the reason of the failure.
         */
        private fun archiveNotConfirmed(): NodeCommandOutcome = NodeCommandOutcome(
            ok = false,
            errorCode = NodeObservations.ERROR_ARCHIVE_NOT_CONFIRMED,
            errorMessage = NodeObservations.MESSAGE_ARCHIVE_NOT_CONFIRMED,
        )

        /**
         * The key the archive of a session is remembered under by the runtime.
         *
         * The archive and the stop are two different commands, so they never share an
         * idempotency key in the runtime. A control plane that reuses one key for an archive and
         * for a stop of the same session therefore gets the result of the command that really
         * ran, and not the result of the other one.
         */
        private fun archiveIdempotencyKey(key: String): String = "session.archive:$key"
    }

    /**
     * Writes the receipt of a stopped session to the outbox.
     *
     * The receipt is written to the disk before this returns true, so a receipt of a session
     * that ended while the device was offline is still sent when the device comes back.
     *
     * The identity of the receipt is remembered per session and per outcome, so a retry of the
     * same stop of the same session writes the same receipt again instead of another one. A
     * receipt that could not be written is not lost either: the identity stays, so the next
     * attempt writes the very same receipt.
     *
     * The state of the receipt is the outcome of the session: a stop writes a receipt of the
     * state `stopped` and an archive writes a receipt of the state `archived`. The receipt of an
     * earlier stop is never replaced by the receipt of an archive, so both are sent by the
     * uploader of the client.
     */
    private fun persistReceipt(
        stopped: AndroidWorkerStopped,
        status: AndroidWorkerTerminalReceiptStatus = AndroidWorkerTerminalReceiptStatus.STOPPED,
    ): Boolean {
        val outbox = receiptOutbox ?: return false
        val receipt = try {
            receiptCandidate(stopped, status)
        } catch (failure: IllegalArgumentException) {
            // The values of the stop do not fit the contract of a receipt.
            return false
        }
        return try {
            // The write is on the disk when this returns, so the receipt is durable before the
            // stop is confirmed. A store that answers false refused the write.
            outbox.append(receipt)
            uploader.wake()
            true
        } catch (failure: Exception) {
            // The disk refused the receipt. The candidate stays, so the next attempt of the
            // same stop writes the same receipt.
            false
        }
    }

    /**
     * The receipt of a stopped session.
     *
     * The receipt carries the binding of the session that really stopped, the identity of this
     * node, the backend of this node, the boot of the device, the sequence number of the event
     * of this node at the moment of the stop and the instant of the stop.
     *
     * The candidate of a session and of an outcome is built once and kept, so the identity of
     * the receipt of a session never changes and a retry never produces another receipt.
     */
    private fun receiptCandidate(
        stopped: AndroidWorkerStopped,
        status: AndroidWorkerTerminalReceiptStatus,
    ): AndroidWorkerTerminalReceipt {
        synchronized(receiptLock) {
            val key = receiptKey(stopped, status)
            val existing = receiptCandidates[key]
            if (existing != null) return existing
            val receipt = AndroidWorkerTerminalReceipt(
                nodeId = nodeId,
                backendId = NodeObservations.BACKEND_ID,
                ticketId = stopped.ticketId,
                assignmentId = stopped.assignmentId,
                controlSessionId = stopped.sessionId,
                status = status,
                at = NodeProcess.now(),
                bootId = runtimeBootId,
                eventId = runState.nextStatusSequence(),
                assignmentEpoch = stopped.assignmentEpoch,
                sessionLifecycleEpoch = stopped.sessionLifecycleEpoch,
            )
            receiptCandidates[key] = receipt
            while (receiptCandidates.size > MAX_RECEIPT_CANDIDATES) {
                val oldest = receiptCandidates.keys.firstOrNull() ?: break
                receiptCandidates.remove(oldest)
            }
            return receipt
        }
    }

    /**
     * The identity of the session a receipt belongs to.
     *
     * The epochs are part of the identity, so a session that is bound again in a later epoch
     * gets a receipt of its own. The outcome is part of it as well, so the receipt of a stop and
     * the receipt of an archive of the same session are two receipts and never one.
     */
    private fun receiptKey(
        stopped: AndroidWorkerStopped,
        status: AndroidWorkerTerminalReceiptStatus,
    ): String = listOf(
        stopped.sessionId,
        stopped.assignmentEpoch.toString(),
        stopped.sessionLifecycleEpoch.toString(),
        status.wire,
    ).joinToString(separator = "|")

    /**
     * Keeps the binding of a session that this run really stopped.
     *
     * The binding is the one the runtime handed over, so it is the binding of the session that
     * was really stopped and never a binding of a request.
     */
    private fun rememberStoppedSession(stopped: AndroidWorkerStopped) {
        synchronized(sessionLock) {
            stoppedSessions[stopped.sessionId] = stopped
            while (stoppedSessions.size > MAX_TRACKED_SESSIONS) {
                val oldest = stoppedSessions.keys.firstOrNull() ?: break
                stoppedSessions.remove(oldest)
            }
        }
    }

    /**
     * Keeps the binding of a session that this run really archived.
     *
     * The binding is the one of the session that was really archived, so a read of that session
     * never claims that it was stopped and a later permission never reaches it.
     */
    private fun rememberArchivedSession(stopped: AndroidWorkerStopped) {
        synchronized(sessionLock) {
            archivedSessions[stopped.sessionId] = stopped
            while (archivedSessions.size > MAX_TRACKED_SESSIONS) {
                val oldest = archivedSessions.keys.firstOrNull() ?: break
                archivedSessions.remove(oldest)
            }
        }
    }

    /**
     * The binding of a session that this run really archived, or null when there is none.
     */
    private fun archivedBindingOf(sessionId: String): AndroidWorkerStopped? =
        synchronized(sessionLock) { archivedSessions[sessionId] }

    /**
     * The binding of a session whose stop is already durable.
     *
     * The memory of the run is the first source, because the node itself wrote the receipt of
     * that stop. The bridge of the runtime is the second one: the runtime owns the sessions, so
     * only it knows the binding of a session it stopped before.
     *
     * The result is null when neither source knows the session, so the node never builds a
     * receipt of a session it cannot name.
     */
    private fun stoppedBindingOf(sessionId: String): AndroidWorkerStopped? {
        val remembered = synchronized(sessionLock) { stoppedSessions[sessionId] }
        if (remembered != null) return remembered
        return try {
            archiveBridge?.stoppedBindingOf(sessionId)
        } catch (failure: RuntimeException) {
            null
        }
    }

    /**
     * The permission of a session, as this node knows it.
     *
     * The bridge of the runtime is the first source, because the runtime owns the session. The
     * memory of the run is the second one: the node keeps the permission of every session it
     * created, so a narrowing stays a narrowing even when the runtime does not offer its
     * bridge yet.
     */
    private fun currentPermissionOf(sessionId: String): String? {
        val fromRuntime = try {
            permissionBridge?.permissionOf(sessionId)
        } catch (failure: RuntimeException) {
            null
        }
        if (fromRuntime != null) return fromRuntime
        return synchronized(sessionLock) { sessionPermissions[sessionId] }
    }

    /**
     * Keeps the permission of a session.
     *
     * The permission is only ever narrowed, so the value that is kept is never a wider one than
     * the value that was there.
     */
    private fun rememberPermission(sessionId: String, permission: String) {
        synchronized(sessionLock) {
            val current = sessionPermissions[sessionId]
            if (current != null && !NodeWorkerPermission.narrows(current, permission)) return
            sessionPermissions[sessionId] = permission
        }
    }

    /**
     * Keeps the permission of a session that was really created.
     *
     * The permission of the role profile is the authority of the session, so it is the mode
     * every later narrowing of that session is measured against.
     */
    private fun rememberCreatedSession(payload: JsonObject) {
        val sessionId = NodeWorkerWire.sessionIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val permission = NodeWorkerWire.profilePermissionOf(payload)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(sessionLock) { sessionPermissions[sessionId] = permission }
    }

    /**
     * The uploader of the receipts.
     *
     * The uploader is one bounded worker of the client. It sends the receipts that wait in the
     * outbox, one after the other, so the traffic of the receipts never competes with the
     * traffic of the observations. A receipt is only removed from the outbox when the control
     * plane accepted it, a receipt that was refused for good is moved into the dead letters and
     * a receipt that could not be sent stays in the outbox and is tried again later.
     *
     * A failure of the store or of the network never takes the node down and never loses a
     * receipt that waits in the outbox.
     */
    private inner class ReceiptUploader {
        private val running = AtomicBoolean(false)
        private var thread: Thread? = null

        /** The receipts that could not be sent, with their tries and the moment of the next try. */
        private val attempts = LinkedHashMap<String, ReceiptAttempt>()

        /** The signal that wakes the uploader, so a receipt is sent without waiting for the round. */
        private val wake = Object()

        /** True when a receipt was written while the uploader was busy. */
        private var woken = false

        fun start() {
            if (!running.compareAndSet(false, true)) return
            thread = Thread({ loop() }, "superagent-node-receipts").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            synchronized(wake) { wake.notifyAll() }
            thread?.interrupt()
            thread?.join(SHUTDOWN_JOIN_MILLIS)
            thread = null
        }

        /**
         * Wakes the uploader, so a receipt that was just written is sent right away.
         *
         * The wake is remembered, so a receipt that was written while the uploader was busy is
         * sent as soon as the round ends and not at the end of the next poll.
         */
        fun wake() = synchronized(wake) {
            woken = true
            wake.notifyAll()
        }

        private fun loop() {
            while (running.get()) {
                try {
                    drain()
                } catch (failure: Exception) {
                    // The uploader never takes the node down.
                }
                if (!running.get()) return
                await()
            }
        }

        /** Waits for the next round, or until the uploader is woken. */
        private fun await() = synchronized(wake) {
            if (!running.get()) return
            if (woken) {
                // The receipt of the last round was written while the round was running.
                woken = false
                return
            }
            try {
                wake.wait(UPLOAD_POLL_MILLIS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        /**
         * Sends the receipts that wait in the outbox.
         *
         * Only the receipts of the scope of this node are sent, so a receipt of another node or
         * of another deployment never leaves the device. The number of receipts of one round is
         * bounded, so a large outbox is emptied over several rounds. The receipts are sent one
         * after the other, so the work in flight stays small.
         */
        private fun drain() {
            val outbox = receiptOutbox ?: return
            // The receipts are posted with the transport of the receipts, so they carry the
            // credential of this node and survive the stream they were produced under.
            val transport = receiptTransport.get() ?: return
            // The control plane has to know this node before it can accept a receipt of it, so a
            // receipt waits until the node registered again.
            if (!runState.registered()) return
            val waiting = try {
                outbox.pending(nodeId, NodeObservations.BACKEND_ID, UPLOAD_LIMIT)
            } catch (failure: Exception) {
                // The store could not be read. Nothing is lost, the receipts are still there.
                return
            }
            for (receipt in waiting) {
                if (!running.get()) return
                val key = receipt.receiptId
                if (!isDue(key)) continue
                val result = try {
                    transport.postWorkerTerminalReceipt(receipt.toJsonBody())
                } catch (failure: Exception) {
                    // The network failed. The receipt stays in the outbox.
                    NodeReceiptPostResult.RETRYABLE
                }
                when (result) {
                    NodeReceiptPostResult.ACCEPTED -> {
                        // Only an accepted receipt leaves the outbox.
                        try {
                            outbox.acknowledge(receipt)
                        } catch (failure: Exception) {
                            // The receipt stays in the outbox and is sent again later.
                        }
                        forget(key)
                    }
                    NodeReceiptPostResult.PERMANENT_REFUSAL -> {
                        // The control plane will never accept this receipt, so it is kept apart.
                        try {
                            outbox.deadLetter(receipt, AndroidWorkerReceiptRefusal.NOT_ACCEPTED)
                        } catch (failure: Exception) {
                            // The receipt stays in the outbox and is tried again later.
                        }
                        forget(key)
                    }
                    NodeReceiptPostResult.INVALID_RECEIPT -> {
                        // The receipt does not match the contract, so it is kept apart as well.
                        try {
                            outbox.deadLetter(receipt, AndroidWorkerReceiptRefusal.INVALID_RECEIPT)
                        } catch (failure: Exception) {
                            // The receipt stays in the outbox and is tried again later.
                        }
                        forget(key)
                    }
                    NodeReceiptPostResult.RETRYABLE,
                    NodeReceiptPostResult.CREDENTIAL,
                    -> {
                        // The receipt stays in the outbox. The next try waits a little longer.
                        remember(key)
                    }
                }
            }
        }

        /** True when the receipt may be tried again now. */
        private fun isDue(key: String): Boolean = synchronized(attempts) {
            val attempt = attempts[key] ?: return true
            attempt.nextTryAt <= System.currentTimeMillis()
        }

        /**
         * Remembers that the receipt could not be sent, so the next try waits a little longer.
         *
         * The wait grows with the number of tries and is bounded, so a receipt that cannot be
         * sent never blocks the other receipts and never spins the network.
         */
        private fun remember(key: String) = synchronized(attempts) {
            val tries = (attempts[key]?.tries ?: 0) + 1
            val delay = UPLOAD_BACKOFF_MILLIS shl minOf(tries - 1, BACKOFF_SHIFT_LIMIT)
            attempts[key] = ReceiptAttempt(tries, System.currentTimeMillis() + delay)
            while (attempts.size > MAX_TRACKED_ATTEMPTS) {
                val oldest = attempts.keys.firstOrNull() ?: break
                attempts.remove(oldest)
            }
        }

        /** Forgets the receipt, because the control plane answered it. */
        private fun forget(key: String) = synchronized(attempts) {
            attempts.remove(key)
        }
    }

    /** How often a receipt was tried, and when it may be tried again. */
    private data class ReceiptAttempt(val tries: Int, val nextTryAt: Long)

    /**
     * The exchange of the credentials of the workers of this node.
     *
     * The exchange runs on a thread of its own, so it never blocks the acknowledgement of a
     * command and never competes with the observations for the queue of the node. A credential
     * is only exchanged when it really expired and when the control plane knows this node
     * again, so a credential that is still valid is never exchanged.
     *
     * The number of exchanges of one round is bounded, and a failure waits a little longer
     * before the next try, so a control plane that refuses never spins the network.
     *
     * A refusal that will not change blocks the exchange of that binding. The ticket of the
     * session belongs to the control plane and is never touched here.
     */
    private inner class TokenExchange {
        private val running = AtomicBoolean(false)
        private var thread: Thread? = null

        /** The bindings that could not be exchanged, with their tries and the next try. */
        private val attempts = LinkedHashMap<String, ExchangeAttempt>()

        /** The signal that wakes the exchange, so a round starts without waiting for the poll. */
        private val wake = Object()

        /** True when the exchange was woken while a round was running. */
        private var woken = false

        fun start() {
            if (!running.compareAndSet(false, true)) return
            thread = Thread({ loop() }, "superagent-node-tokens").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            synchronized(wake) { wake.notifyAll() }
            thread?.interrupt()
            thread?.join(SHUTDOWN_JOIN_MILLIS)
            thread = null
            synchronized(attempts) { attempts.clear() }
        }

        /** Wakes the exchange, so a round starts right away. */
        fun wake() = synchronized(wake) {
            woken = true
            wake.notifyAll()
        }

        private fun loop() {
            while (running.get()) {
                try {
                    drain()
                } catch (failure: Exception) {
                    // The exchange never takes the node down.
                }
                if (!running.get()) return
                await()
            }
        }

        /** Waits for the next round, or until the exchange is woken. */
        private fun await() = synchronized(wake) {
            if (!running.get()) return
            if (woken) {
                woken = false
                return
            }
            try {
                wake.wait(EXCHANGE_POLL_MILLIS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        /**
         * Exchanges the credentials that really expired.
         *
         * Only the bindings of the resident workers of this node are exchanged, and only when
         * the control plane knows this node again, because the control plane has to accept the
         * exchange of a credential of a node it knows.
         */
        private fun drain() {
            val runtime = this@OutboundNodeClient.worker ?: return
            val transport = exchangeTransport.get() ?: return
            val currentLease = lease.get()?.takeIf { it.transport === transport } ?: return
            val currentNodeId = synchronized(lock) {
                if (!runState.registered() || lease.get() !== currentLease) return
                nodeId
            }
            val expired = runtime.expiredBindings(currentNodeId, System.currentTimeMillis())
            if (expired.isEmpty()) return
            var exchanged = 0
            for (binding in expired) {
                if (!running.get() || lease.get() !== currentLease) return
                if (exchanged >= EXCHANGE_LIMIT) break
                val key = bindingKey(binding)
                if (!isDue(key)) continue
                exchanged += 1
                val body = NodeTokenExchangeWire.request(currentNodeId, NodeObservations.BACKEND_ID, binding)
                val result = try {
                    transport.exchangeWorkerToken(body)
                } catch (failure: Exception) {
                    NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)
                }
                if (!running.get() || lease.get() !== currentLease) return
                handle(runtime, currentNodeId, binding, key, result)
            }
        }

        /**
         * Answers the control plane.
         *
         * A credential is only installed when it belongs to the very binding it was asked for
         * and when the session of the binding is still the same live session. A late answer of
         * an exchange therefore never installs a credential on a session that was stopped or
         * that was replaced in the meantime.
         */
        private fun handle(
            runtime: AndroidWorkerRuntime,
            nodeId: String,
            binding: AndroidWorkerCredentialBinding,
            key: String,
            result: NodeTokenExchangeResult,
        ) {
            when (result.outcome) {
                NodeTokenExchangeOutcome.ISSUED -> {
                    val token = result.token
                    if (token != null && runtime.installCredential(nodeId, binding, token, result.expiresAt)) forget(key)
                    else remember(key)
                }
                NodeTokenExchangeOutcome.REFUSED,
                NodeTokenExchangeOutcome.FORBIDDEN,
                NodeTokenExchangeOutcome.NOT_FOUND,
                NodeTokenExchangeOutcome.CONFLICT,
                -> {
                    // The control plane will not accept this binding, so the exchange of it is
                    // not tried again. The ticket of the session is not touched.
                    runtime.blockExchange(binding)
                    forget(key)
                }
                NodeTokenExchangeOutcome.CREDENTIAL,
                NodeTokenExchangeOutcome.RETRYABLE,
                -> {
                    // The exchange is tried again later, with a longer wait.
                    remember(key)
                }
            }
        }

        /** True when the binding may be exchanged now. */
        private fun isDue(key: String): Boolean = synchronized(attempts) {
            val attempt = attempts[key] ?: return true
            attempt.nextTryAt <= System.currentTimeMillis()
        }

        /**
         * Remembers that the exchange could not happen, so the next try waits a little longer.
         *
         * The wait grows with the number of tries and is bounded, so a control plane that
         * refuses never blocks the other exchanges and never spins the network.
         */
        private fun remember(key: String) = synchronized(attempts) {
            val tries = (attempts[key]?.tries ?: 0) + 1
            val delay = EXCHANGE_BACKOFF_MILLIS shl minOf(tries - 1, BACKOFF_SHIFT_LIMIT)
            attempts[key] = ExchangeAttempt(tries, System.currentTimeMillis() + delay)
            while (attempts.size > MAX_TRACKED_ATTEMPTS) {
                val oldest = attempts.keys.firstOrNull() ?: break
                attempts.remove(oldest)
            }
        }

        /** Forgets the binding, because the control plane answered it. */
        private fun forget(key: String) = synchronized(attempts) {
            attempts.remove(key)
        }
    }

    /** How often an exchange was tried, and when it may be tried again. */
    private data class ExchangeAttempt(val tries: Int, val nextTryAt: Long)

    /**
     * The key a binding of a credential is remembered under.
     *
     * The key names the session and the generations of the binding, so a session that is bound
     * again in another generation never collides with the binding of its earlier epoch.
     */
    private fun bindingKey(binding: AndroidWorkerCredentialBinding): String = listOf(
        binding.sessionId,
        binding.assignmentEpoch.toString(),
        binding.sessionLifecycleEpoch.toString(),
        binding.toolTokenVersion.toString(),
    ).joinToString(separator = "|")

    /**
     * The facts of the worker sessions that belong to one command.
     *
     * The facts of a command are staged while the command runs and are published after its
     * acknowledgement. The facts of a later turn arrive on their own and are published right away.
     * Every publication happens under the lock of the observations, so the order of the published
     * observations is the order of their sequence numbers.
     */
    private inner class FactStaging {
        private val staged = ArrayList<AndroidWorkerEvent>()
        private var open = false

        /** Takes a fact of the worker runtime. */
        fun offer(event: AndroidWorkerEvent) {
            synchronized(observationLock) {
                if (open) {
                    publishFact(event)
                } else {
                    staged += event
                }
            }
        }

        /** Publishes the staged facts. The lock of the observations is held. */
        fun open() {
            open = true
            while (staged.isNotEmpty()) {
                publishFact(staged.removeAt(0))
            }
        }

        /** Publishes one fact as the observations it becomes. */
        private fun publishFact(event: AndroidWorkerEvent) {
            for (observation in NodeWorkerWire.observationsOf(event)) {
                val seq = runState.nextStatusSequence()
                val at = NodeProcess.now()
                val body = when (observation.type) {
                    NodeObservations.TYPE_SESSION_STATUS -> NodeObservations.workerStatus(
                        nodeId = nodeId,
                        sessionId = observation.sessionId,
                        projectId = observation.projectId,
                        assignmentId = observation.assignmentId,
                        status = observation.status.orEmpty(),
                        seq = seq,
                        at = at,
                    )
                    else -> NodeObservations.workerEvent(
                        nodeId = nodeId,
                        sessionId = observation.sessionId,
                        projectId = observation.projectId,
                        assignmentId = observation.assignmentId,
                        kind = observation.kind.orEmpty(),
                        data = observation.data,
                        seq = seq,
                        at = at,
                    )
                }
                try {
                    // The facts of a turn are published from the thread of the runtime, so they
                    // never wait long for the queue: a queue that does not drain loses the fact
                    // of the turn, but it never blocks the node.
                    enqueue(PendingObservation(body, null, null, 0), FACT_ENQUEUE_TIMEOUT_MILLIS)
                } catch (failure: IOException) {
                    report(NodeStatusText.OBSERVATION_REJECTED)
                    return
                }
            }
        }
    }

    /** A lease of the stream, with the transport that owns it. */
    private data class Lease(val connectionId: String, val transport: NodeTransport)

    private data class PendingObservation(
        val body: String,
        /** The frame this observation answers, when it is the acknowledgement of a frame. */
        val eventId: NodeEventId?,
        /** The identifier the frame carried, as the control plane wrote it. */
        val rawId: String?,
        val attempts: Int,
    )

    companion object {
        private const val COMMAND_EVENT = "command"
        private const val QUEUE_CAPACITY = 64
        private const val POLL_MILLIS = 200L
        private const val POST_WITHOUT_LEASE_MILLIS = 100L
        private const val ENQUEUE_TIMEOUT_MILLIS = 10_000L
        private const val FACT_ENQUEUE_TIMEOUT_MILLIS = 1_000L
        private const val INITIAL_BACKOFF_MILLIS = 500L
        private const val MAX_BACKOFF_MILLIS = 30_000L
        private const val MAX_POST_ATTEMPTS = 5
        private const val SHUTDOWN_JOIN_MILLIS = 500L

        /** The number of receipts that are sent in one round of the uploader. */
        private const val UPLOAD_LIMIT = 16

        /** The time the uploader waits between two rounds. */
        private const val UPLOAD_POLL_MILLIS = 2_000L

        /** The time the uploader waits after a receipt could not be sent. */
        private const val UPLOAD_BACKOFF_MILLIS = 5_000L

        /** The largest number of steps the wait of a receipt may grow. */
        private const val BACKOFF_SHIFT_LIMIT = 4

        /** The largest number of receipts whose tries are remembered. */
        private const val MAX_TRACKED_ATTEMPTS = 256

        /** The largest number of receipts whose identity is remembered in this run. */
        private const val MAX_RECEIPT_CANDIDATES = 64

        /** The largest number of sessions whose state is remembered in this run. */
        private const val MAX_TRACKED_SESSIONS = 64

        /** The number of exchanges that are sent in one round of the exchange. */
        private const val EXCHANGE_LIMIT = 8

        /** The time the exchange waits between two rounds. */
        private const val EXCHANGE_POLL_MILLIS = 2_000L

        /** The time the exchange waits after an exchange could not be sent. */
        private const val EXCHANGE_BACKOFF_MILLIS = 5_000L

    }
}

/** Checks a configuration before it is used. */
internal object NodeConfigCheck {
    /** Returns the user facing reason why the configuration is unusable, or null when it is fine. */
    fun reason(config: NodeConnectionConfig): String? = when {
        config.nodeId.isBlank() -> NodeStatusText.INVALID_CONFIGURATION
        config.credential.isBlank() -> NodeStatusText.INVALID_CONFIGURATION
        runCatching { NodeUrls.base(config) }.isFailure -> NodeStatusText.INVALID_CONFIGURATION
        else -> null
    }
}
