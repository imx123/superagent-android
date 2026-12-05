package superagent.android.node

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import superagent.android.memory.downlink.ApprovedMemorySync
import superagent.android.memory.downlink.ApprovedMemorySyncHost
import superagent.android.phoneuse.PhoneUseHost
import superagent.android.phoneuse.PhoneUseTool
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID
import superagent.android.permission.AndroidWorkerPermissionSyncBridge
import superagent.android.permission.OkHttpPermissionSyncTransport
import superagent.android.permission.PermissionSyncClient
import superagent.android.permission.PermissionSyncStore
import superagent.android.permission.PolicyStoreSyncBridge
import superagent.android.memory.candidate.MemoryCandidateBridge
import superagent.android.memory.candidate.MemoryCandidateStatus
import superagent.android.local.intent.WorkIntentBridge
import superagent.android.local.intent.WorkIntentStatus
import superagent.android.policy.CanonicalPolicyProvider
import superagent.android.policy.PolicyAppScope
import superagent.android.policy.PolicyDecision
import superagent.android.policy.PolicyScopeConfiguration
import superagent.android.policy.PolicySource
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyGate
import superagent.android.policy.PolicyReason
import superagent.android.policy.PolicyRestrictionEvents
import superagent.android.policy.PolicySessionDirectory
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicyStore
import superagent.android.worker.AndroidWorkerModelStore
import superagent.android.worker.AndroidWorkerReceiptOutbox
import superagent.android.worker.AndroidWorkerReportIntegration
import superagent.android.worker.AndroidWorkerReportOutbox
import superagent.android.worker.AndroidWorkerReportScope
import superagent.android.worker.AndroidWorkerReportTool
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The state of the node service, as the user interface sees it.
 *
 * [running] tells whether the node is up, [status] carries the latest generic text of it. A
 * start that was only requested and a connection that is reconnecting never look like an
 * established connection, the status says what is really going on. The status never names the
 * endpoint, the node id or the credential.
 */
internal data class NodeServiceState(val running: Boolean, val status: String)

/**
 * The foreground service that keeps the node connected.
 *
 * The screen provisions the credential and then hands the work over to this service: the user
 * leaves the screen, locks the device or puts the app into the background and the node keeps
 * running. The service owns the single client of the app and holds the credential it read from
 * the encrypted store in its memory, so the bearer never travels through an intent, a
 * notification, a log line or a file that is not the key store.
 *
 * The service is only started by an explicit act of the user, either from the screen or from the
 * debug surface of the same foreground app. The platform may restart it after it was killed, and
 * that restart only rebuilds the node when the user had enabled it and the credential is still
 * readable.
 *
 * The connection itself is owned by [OutboundNodeClient], which retries on its own. The service
 * only ends when the user stops it, when the credential is gone, when the node hit a fatal error
 * or when the platform ends it.
 *
 * The lifecycle, the identity of the client, the state and the notification are handled on the
 * main thread. The client reports from its reader and poster threads, so every report is handed
 * to the main thread first and the generation of the client is checked there.
 */
class NodeConnectionService : Service() {

    /** The single client of this service. There is never a second one. */
    private var client: OutboundNodeClient? = null

    /** The configuration the running client uses. */
    private var activeConfig: NodeConnectionConfig? = null

    /** The generation the running client was created with. */
    private var clientGeneration = 0L

    /**
     * The client of the permission sync of this node.
     *
     * The sync is a client of its own: it lives next to the node and not inside it, it runs
     * on a thread of its own and it never takes the node down. It is released with the
     * client of the node, so a node that is stopped or a node that runs with another
     * configuration never leaves a sync of the old configuration behind.
     */
    private var permissionSync: PermissionSyncClient? = null
    private var permissionRestrictions: AutoCloseable? = null
    private var approvedMemorySync: ApprovedMemorySync? = null
    private var connectedSinceStart = false

    /**
     * The queue of the memory candidates of this node.
     *
     * The queue is a client of its own: it lives next to the node and not inside it, it runs on
     * a thread of its own and it never takes the node down. It is released with the client of
     * the node, so a node that is stopped or a node that runs with another configuration never
     * leaves a queue of the old configuration behind.
     */
    private var memoryCandidates: MemoryCandidateBridge? = null

    /**
     * The queue of the intents the person of this device asked to hand to the control plane.
     *
     * It is a client of its own, exactly like the queue of the memory candidates: it lives next
     * to the node and not inside it, it runs on a thread of its own and it never takes the node
     * down. It is released with the client of the node, so a node that is stopped or a node that
     * runs with another configuration never leaves a queue of the old configuration behind.
     *
     * **It signs nothing and it decides nothing.** It sends what the person already confirmed on
     * the trusted screen, under the very same UUID, and it shows what the control plane really
     * answered.
     */
    private var workIntents: WorkIntentBridge? = null

    /** True while the service is in the foreground. */
    private var foreground = false

    /** The latest status of the node. */
    private var lastStatus: String = NodeServiceStatus.IDLE

    /** The reason the node ended, kept for the final published state. */
    private var endReason: String? = null

    override fun onCreate() {
        super.onCreate()
        serviceAlive = true
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown(NodeServiceStatus.STOPPED)
            return START_NOT_STICKY
        }
        if (!promote()) {
            // Without the foreground the service may not keep running, so it ends right away.
            shutdown(NodeServiceStatus.START_REFUSED)
            return START_NOT_STICKY
        }
        if (isStale(intent)) {
            // The node was stopped after this start was requested, so the request must not bring
            // it back. A node that another request brought up keeps running and stays sticky.
            if (client == null) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        // A null intent means the platform restarted the service after it was killed.
        val failure = run(restarting = intent == null || intent.action == ACTION_RESTORE)
        if (failure != null) {
            shutdown(failure)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        closeClient()
        if (foreground) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (failure: Exception) {
                // The notification is removed with the manager anyway.
            }
            foreground = false
        }
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (failure: Exception) {
            // The notification is gone with the service anyway.
        }
        publish(false, endReason ?: NodeServiceStatus.STOPPED)
        serviceAlive = false
        super.onDestroy()
    }

    /**
     * Called by the platform when the service has to end.
     *
     * The service does not come back on its own after a timeout, so a loop of restarts cannot
     * start.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            super.onTimeout(startId, fgsType)
        }
        shutdown(NodeServiceStatus.TIMED_OUT)
    }

    /**
     * Builds the node.
     *
     * A restart of the platform only rebuilds the node when the user had enabled it, so the
     * service never returns on its own. A start with the very same configuration keeps the
     * running connection and its boot state, a start with another one replaces the client.
     *
     * Returns the reason the node did not come up, or null when it runs.
     */
    private fun run(restarting: Boolean): String? {
        if (restarting) {
            if (!NodeResumeGate.mayRestore(isUserEnabled(), alreadyRunning = false)) return NodeServiceStatus.NOT_ENABLED
        } else {
            setUserEnabled(applicationContext, true)
        }
        val enrollment = try {
            NodeCredentialStore(applicationContext).read()
        } catch (unreadable: NodeCredentialUnreadableException) {
            return NodeServiceStatus.CREDENTIAL_UNREADABLE
        } ?: return NodeServiceStatus.NO_CREDENTIAL
        val config = NodeConnectionConfig(
            endpoint = enrollment.endpoint,
            nodeId = enrollment.nodeId,
            credential = enrollment.credential,
            tlsFingerprint = enrollment.tlsFingerprint,
        )
        if (client != null && activeConfig == config && clientGeneration == generation.get()) {
            // The same configuration is already running. The connection, the reading position
            // and the boot state stay exactly as they are.
            publish(true, lastStatus)
            return null
        }
        closeClient()
        val mine = generation.get()
        // The worker runtime is the one of this device. The model of the worker is the route that
        // was provisioned on the phone, so the control plane never names an endpoint here.
        val modelStore = AndroidWorkerModelStore(this)
        val worker = AndroidWorkerRuntime { provider, model ->
            modelStore.createClient(provider, model)
        }
        worker.attachReports(workerReporting(config))
        installPhoneUse(config)
        val created = OutboundNodeClient(worker, receiptOutbox(config), runtimeBootId = UUID.randomUUID().toString()) { text ->
            onClientStatus(mine, text)
        }
        client = created
        activeConfig = config
        clientGeneration = mine
        publish(true, NodeServiceStatus.STARTING)
        try {
            created.start(config)
        } catch (failure: Exception) {
            closeClient()
            return NodeServiceStatus.START_FAILED
        }
        // The sync of the permissions starts after the node, so the node is never held up by
        // it. The sync talks to the control plane on a thread of its own.
        startPermissionSync(config, worker)
        // The queue of the memory candidates belongs to the node as well: it is started with
        // the node and it is stopped with the node, so the candidates of the person of this
        // device are sent by the lifecycle of the node and by no other one.
        startMemoryCandidates(config)
        // The queue of the intents the person asked to hand to the control plane belongs to the node as well: it is
        // started with the node and it is stopped with the node, so the words of the person are sent by the lifecycle
        // of the node and by no other one.
        startWorkIntents(config)
        val approved = runCatching { ApprovedMemorySync.open(applicationContext, config) }.getOrNull()
        if (approved != null) {
            approvedMemorySync = approved
            approved.start()
            ApprovedMemorySyncHost.publish(approved)
        }
        return null
    }

    /**
     * Starts the queue of the memory candidates of this node.
     *
     * The queue uses the configuration of the node, so it reaches the same deployment with the
     * same credential and the same transport security, and it never crosses to another origin.
     * A queue that cannot be created is not fatal: the node still runs and the candidates wait
     * in the directory of the app until a later start.
     */
    private fun startMemoryCandidates(config: NodeConnectionConfig) {
        stopMemoryCandidates()
        val bridge = runCatching {
            MemoryCandidateBridge.open(applicationContext, config) { state ->
                MemoryCandidateStatus.publish(state)
            }
        }.getOrNull() ?: return
        memoryCandidates = bridge
        bridge.start()
        // The state of the queue is shown even when nothing was ever sent.
        MemoryCandidateStatus.publish(bridge.state())
    }

    /** Releases the queue of the memory candidates, so no round of it runs any more. */
    private fun stopMemoryCandidates() {
        val current = memoryCandidates
        memoryCandidates = null
        if (current == null) return
        try {
            current.stop()
        } catch (failure: Exception) {
            // The queue already ended its round.
        }
    }

    /**
     * Starts the queue of the intents the person asked to hand to the control plane.
     *
     * The queue uses the configuration of the node, so it reaches the same deployment with the
     * same credential and the same transport security, and it never crosses to another origin. A
     * queue that cannot be created is not fatal: the node still runs and the intents wait in the
     * directory of the app until a later start.
     */
    private fun startWorkIntents(config: NodeConnectionConfig) {
        stopWorkIntents()
        val bridge = runCatching {
            WorkIntentBridge.open(applicationContext, config) { state ->
                WorkIntentStatus.publish(state)
            }
        }.getOrNull() ?: return
        workIntents = bridge
        bridge.start()
        // The state of the queue is shown even when nothing was ever sent.
        WorkIntentStatus.publish(bridge.state())
    }

    /** Releases the queue of the intents, so no round of it runs any more. */
    private fun stopWorkIntents() {
        val current = workIntents
        workIntents = null
        if (current == null) return
        try {
            current.stop()
        } catch (failure: Exception) {
            // The queue already ended its round.
        }
    }

    /**
     * Starts the client of the permission sync of this node.
     *
     * The sync uses the configuration of the node, so it reaches the same deployment with the
     * same credential and the same transport security. It writes the state of one account of
     * that deployment, so a client of the same account that is already running is not
     * started a second time.
     */
    private fun startPermissionSync(config: NodeConnectionConfig, worker: AndroidWorkerRuntime?) {
        stopPermissionSync()
        val origin = PolicyAppScope.originOf(config.endpoint)
        val store = runCatching {
            PermissionSyncStore.open(applicationContext, origin, config.nodeId)
        }.getOrNull() ?: return
        val scope = PolicyAppScope.account(origin, config.nodeId)
        val policy = runCatching { PolicyStore.open(applicationContext, scope) }.getOrNull()
            ?.let { PolicyStoreSyncBridge(it) } ?: return
        val workerBridge = worker?.let(::AndroidWorkerPermissionSyncBridge)
        val client = PermissionSyncClient(
            config = config,
            store = store,
            transport = OkHttpPermissionSyncTransport(config),
            policy = policy,
            worker = workerBridge,
            partition = PermissionSyncStore.partition(origin, config.nodeId),
        )
        permissionSync = client
        if (workerBridge != null) {
            permissionRestrictions = PolicyRestrictionEvents.observe(scope) { sessionId ->
                mainHandler.post {
                    if (permissionSync === client && workerBridge.owns(sessionId)) workerBridge.interrupt(sessionId)
                }
            }
        }
        if (!client.start()) {
            mainHandler.postDelayed({
                if (permissionSync === client) client.start()
            }, 1_000L)
        }
    }

    /** Releases the client of the permission sync, so no round of it runs any more. */
    private fun stopPermissionSync() {
        permissionRestrictions?.close()
        permissionRestrictions = null
        val current = permissionSync
        permissionSync = null
        if (current == null) return
        try {
            current.close()
        } catch (failure: Exception) {
            // The client already ended its round.
        }
    }

    /**
     * Installs the read only gate of the controlled phone use of this node.
     *
     * The store is the store of the account scope of this node, so the policy that decides the
     * phone use of a canonical session is the policy of the very account and node the session
     * belongs to. Installing the gate grants nothing: a session still needs an explicit allow of
     * the tool scope and of the identity of every target, and the accessibility service still has
     * to be turned on by the user of this device by hand.
     *
     * A store that cannot be opened installs nothing, so the tools of the phone use are not even
     * offered to a role that names them.
     */
    private fun installPhoneUse(config: NodeConnectionConfig) {
        val scope = PolicyAppScope.account(PolicyAppScope.originOf(config.endpoint), config.nodeId)
        val workerToolBoundary = CanonicalPolicyProvider { _, capability, subject ->
            val available = capability == PolicyCapability.SESSION ||
                (capability == PolicyCapability.TOOL && subject in PhoneUseTool.QUALIFIED_TOOLS)
            if (available) PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
            else PolicyDecision.denied(PolicyReason.DENY_BY_DEFAULT, PolicySource.DEFAULT)
        }
        val store = runCatching {
            PolicyStore.open(applicationContext, scope, workerToolBoundary,
                PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true))
        }.getOrNull() ?: return
        PhoneUseHost.install(applicationContext, store, packageName)
    }

    private fun workerReporting(config: NodeConnectionConfig): AndroidWorkerReportIntegration {
        val scope = PolicyAppScope.account(PolicyAppScope.originOf(config.endpoint), config.nodeId)
        val gate: PolicyGate? = runCatching { PolicyStore.open(applicationContext, scope) }.getOrNull()
        fun permits(session: String, capability: PolicyCapability, subject: String? = null): Boolean {
            val decision = gate?.decide(PolicySessionKey.canonical(session), capability, subject) ?: return false
            // Remote authority is checked by its role profile in AndroidWorkerRuntime.
            return decision.reason !in setOf(PolicyReason.LOCAL_REVOKE, PolicyReason.EXPIRED, PolicyReason.STORE_UNREADABLE)
        }
        val reports = runCatching {
            AndroidWorkerReportOutbox(AndroidWorkerReportScope.directoryOf(noBackupFilesDir, config))
        }.getOrNull()
        return AndroidWorkerReportIntegration(
            outbox = reports,
            nodeId = config.nodeId,
            isAuthorized = { permits(it, PolicyCapability.TOOL, AndroidWorkerReportTool.QUALIFIED_NAME) },
            isSessionAllowed = { permits(it, PolicyCapability.SESSION) },
            onSessionCreated = { PolicySessionDirectory.register(scope, PolicySessionKey.canonical(it), it) },
        )
    }

    /**
     * The outbox of the terminal receipts of this node.
     *
     * The outbox lives in the private directory of the app, so no other app can read a receipt of
     * this node. The directory is scoped by the digest of the origin of the control plane and of
     * the node, so the receipts of two deployments and of two nodes never mix. The credential is
     * not part of the scope, so a rotated credential does not hide the receipts that were not
     * sent yet.
     *
     * A store that cannot be created is not fatal: the node still runs, and a stop is refused
     * instead of being claimed, because the node may not claim a terminal event it cannot
     * deliver.
     */
    private fun receiptOutbox(config: NodeConnectionConfig): AndroidWorkerReceiptOutbox? {
        return try {
            val scope = NodeDigest.sha256Hex(
                listOf(controlOrigin(config), config.nodeId.trim()).joinToString(separator = "|"),
            )
            val directory = File(noBackupFilesDir, "worker-receipts").resolve(scope)
            AndroidWorkerReceiptOutbox(directory)
        } catch (failure: Exception) {
            // The store is not there. The node runs, but it cannot record a stop.
            null
        }
    }

    /**
     * The origin of the control plane of a configuration, in one canonical form.
     *
     * The origin is the part of the endpoint that names the deployment, so two configurations
     * that name the same deployment share one scope. The credential is never part of it.
     */
    private fun controlOrigin(config: NodeConnectionConfig): String {
        // The origin of the deployment is the scheme, the host and the port. The path, the
        // query and the fragment never belong to it.
        val origin = runCatching { NodeUrls.base(config).toString().trimEnd('/') }.getOrNull()
        return origin ?: config.endpoint.trim().trimEnd('/').lowercase()
    }

    /**
     * Takes the status of the client over.
     *
     * The client reports from its reader and poster threads, so the report is moved to the main
     * thread first. Only there the generation of the client is checked, so a callback of a
     * replaced client and a callback that was queued before the stop can neither change the state
     * nor revive the node.
     */
    private fun onClientStatus(reported: Long, text: String) {
        mainHandler.post {
            if (reported != generation.get()) return@post
            if (text in FATAL_STATUSES) {
                // The node hit an error it cannot recover from, so it ends here.
                shutdown(text)
                return@post
            }
            if (text == NodeStatusText.CONNECTED) {
                if (connectedSinceStart) approvedMemorySync?.requestSync()
                memoryCandidates?.wake()
                workIntents?.wake()
                connectedSinceStart = true
            }
            publish(true, displayStatus(text))
        }
    }

    /** Releases the client, so no callback of it reaches the state any more. */
    private fun closeClient() {
        val current = client
        client = null
        activeConfig = null
        clientGeneration = 0L
        connectedSinceStart = false
        approvedMemorySync?.let { runCatching { it.close() } }
        approvedMemorySync = null
        // The sync of the permissions belongs to the client of the node, so it ends with it.
        stopPermissionSync()
        // The queue of the memory candidates belongs to the node as well, so it ends with it.
        // The candidates that wait stay in the directory of the app and are sent by the next
        // uploader, under the very same intent.
        stopMemoryCandidates()
        // The queue of the intents belongs to the node as well, so it ends with it. The intents that wait stay in the
        // directory of the app and are sent by the next uploader, under the very same UUID and the very same signature.
        stopWorkIntents()
        // The gate of the phone use belongs to the node as well, so it ends with it. Every
        // observation and every allow of the user of this device that is tied to the service
        // is dropped when the platform unbinds the service itself.
        PhoneUseHost.uninstall()
        // The generation moves on, so every callback of this client is stale from now on.
        generation.incrementAndGet()
        if (current == null) return
        try {
            current.close()
        } catch (failure: Exception) {
            // The client already tore the connection down.
        }
    }

    /**
     * Ends the node.
     *
     * The intent of the user is cleared, so a restart of the platform does not bring the node
     * back and no endless loop of restarts can start. The client is released by `onDestroy`,
     * which never runs on the thread of the client itself.
     */
    private fun shutdown(status: String) {
        setUserEnabled(applicationContext, false)
        // The generation moves on, so a callback that is already queued cannot revive the node.
        generation.incrementAndGet()
        // A start request that is still on its way is stale from now on.
        stopEpoch.incrementAndGet()
        endReason = status
        stopSelf()
    }

    /** True when the node was stopped after this start was requested. */
    private fun isStale(intent: Intent?): Boolean = intent != null &&
        intent.hasExtra(EXTRA_STOP_EPOCH) &&
        intent.getLongExtra(EXTRA_STOP_EPOCH, -1L) != stopEpoch.get()

    /** Builds the channel of the persistent notification. */
    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
            .apply {
                description = CHANNEL_DESCRIPTION
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        manager.createNotificationChannel(channel)
    }

    /** Puts the service into the foreground, so it keeps running in the background. */
    private fun promote(): Boolean {
        // The service is already in the foreground, so there is nothing to promote.
        if (foreground) return true
        val notification = buildNotification(NodeServiceStatus.STARTING)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foreground = true
            true
        } catch (failure: Exception) {
            // The system refused the promotion, the service may not run in the background.
            foreground = false
            false
        }
    }

    /** Shows the current status in the persistent notification. */
    private fun updateNotification(status: String) {
        if (!foreground) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(status))
        } catch (failure: Exception) {
            // The notification stays as it is.
        }
    }

    /**
     * Builds the persistent notification.
     *
     * The notification names the device node and carries a button that stops it. It never holds
     * an endpoint, a node id or a credential, only the generic status of the node.
     */
    private fun buildNotification(status: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, NodeConnectionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, NodeConnectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }
        return builder
            .setContentTitle(NOTIFICATION_TITLE)
            .setContentText(status)
            .setStyle(Notification.BigTextStyle().bigText("$NOTIFICATION_TEXT\n$status"))
            .setSmallIcon(SMALL_ICON)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    NOTIFICATION_STOP_LABEL,
                    stopIntent,
                ).build(),
            )
            .build()
    }

    /** Publishes the state of the service to every listener. */
    private fun publish(running: Boolean, status: String) {
        lastStatus = status
        publishShared(NodeServiceState(running, status))
        if (running) updateNotification(status)
    }

    /**
     * The text the user reads for a status of the client.
     *
     * A rejected observation does not end the connection, so the text of the client would say
     * the opposite of what is going on.
     */
    private fun displayStatus(text: String): String = when (text) {
        NodeStatusText.OBSERVATION_REJECTED -> NodeServiceStatus.OBSERVATION_REJECTED
        else -> text
    }

    /** Remembers whether the user wants the node to run. */
    private fun isUserEnabled(): Boolean = preferences(applicationContext)
        .getBoolean(KEY_USER_ENABLED, false)

    companion object {

        /** The action of the start command. */
        private const val ACTION_START = "superagent.android.node.action.START"
        private const val ACTION_RESTORE = "superagent.android.node.action.RESTORE"

        /** The action of the stop command, used by the button of the notification. */
        private const val ACTION_STOP = "superagent.android.node.action.STOP"

        /** The extra of the start command that carries the stop epoch of the request. */
        private const val EXTRA_STOP_EPOCH = "superagent.android.node.extra.STOP_EPOCH"

        /** The preferences of this service. They hold no secret. */
        private const val PREFS_NAME = "node_service_prefs"

        /** Whether the user wants the node to run. */
        private const val KEY_USER_ENABLED = "user_enabled"

        private const val CHANNEL_ID = "superagent_node"
        private const val CHANNEL_NAME = "设备节点"
        private const val CHANNEL_DESCRIPTION = "设备节点在线时的持续通知"
        private const val NOTIFICATION_ID = 4101
        private const val NOTIFICATION_TITLE = "Superagent 设备节点"
        private const val NOTIFICATION_TEXT = "设备节点正在运行，等待控制端指令"
        private const val NOTIFICATION_STOP_LABEL = "停止节点"
        private const val SMALL_ICON = android.R.drawable.stat_sys_upload_done

        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2

        /** The statuses that end the node, because the client cannot recover from them. */
        private val FATAL_STATUSES = setOf(
            NodeStatusText.CREDENTIAL_REJECTED,
            NodeStatusText.TRUST_REJECTED,
            NodeStatusText.CONFIGURATION_REJECTED,
            NodeStatusText.PROTOCOL_ERROR,
            NodeStatusText.INVALID_CONFIGURATION,
        )

        private val stateLock = Any()
        private var sharedState = NodeServiceState(false, NodeServiceStatus.IDLE)
        private val listeners = CopyOnWriteArrayList<(NodeServiceState) -> Unit>()

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * The generation of the client that may still speak.
         *
         * It moves on whenever a client is released, whenever the node is stopped and whenever
         * a new client takes over. A report of the client only counts when it carries the
         * current value.
         */
        private val generation = AtomicLong(0L)

        /**
         * The number of stops the node went through.
         *
         * A start request carries the value it was made with, so a request that is delivered
         * after a stop is recognized as stale and does not bring the node back.
         */
        private val stopEpoch = AtomicLong(0L)

        /** True while an instance of this service is alive. */
        @Volatile
        private var serviceAlive = false

        /**
         * Starts the node.
         *
         * The call is meant for the moment the user asks for the connection in the visible
         * screen, or for the debug surface of that same foreground app. The intent names the
         * service and nothing else, so no secret travels with it.
         *
         * Returns false when the system refused the start, so the caller can tell the user.
         */
        internal fun start(context: Context): Boolean = requestStart(context, ACTION_START)

        /** Saving a pairing is not consent to run a Worker. Recheck the durable opt-in and stop epoch
         * on delivery too, so a queued foreground restore cannot undo an explicit stop. */
        internal fun resumeFromForeground(context: Context) {
            if (!NodeResumeGate.mayRestore(preferences(context).getBoolean(KEY_USER_ENABLED, false), serviceAlive)) return
            requestStart(context, ACTION_RESTORE)
        }

        private fun requestStart(context: Context, action: String): Boolean {
            val app = context.applicationContext
            val intent = Intent(app, NodeConnectionService::class.java)
                .setAction(action)
                .putExtra(EXTRA_STOP_EPOCH, stopEpoch.get())
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
                true
            } catch (failure: Exception) {
                // The system refused the start, e.g. because the app is in the background. A
                // node that is already running is not disturbed by that.
                mainHandler.post {
                    if (!snapshot().running) {
                        publishShared(NodeServiceState(false, NodeServiceStatus.START_REFUSED))
                    }
                }
                false
            }
        }

        /**
         * Stops the node.
         *
         * The intent of the user is kept, so the platform does not bring the node back after it
         * was killed, and the service ends safely.
         */
        internal fun stop(context: Context) {
            val app = context.applicationContext
            setUserEnabled(app, false)
            // No report of a running client may change the state any more.
            generation.incrementAndGet()
            // A start request that is still on its way is stale from now on.
            stopEpoch.incrementAndGet()
            try {
                app.stopService(Intent(app, NodeConnectionService::class.java))
            } catch (failure: Exception) {
                // The service is not there, the intent of the user is stored anyway.
            }
            if (!serviceAlive) {
                // Nothing is running, so the state says so right away. A living service
                // publishes the end of the node itself.
                mainHandler.post {
                    publishShared(NodeServiceState(false, NodeServiceStatus.STOPPED))
                }
            }
        }

        /** The current state of the service. */
        internal fun snapshot(): NodeServiceState = synchronized(stateLock) { sharedState }

        /**
         * Watches the state of the service.
         *
         * The current state is replayed right away and every later change is delivered as well.
         * The listener is called on the main thread, so the caller can touch the user interface
         * right away. Closing the handle unbinds the listener.
         */
        internal fun observe(listener: (NodeServiceState) -> Unit): AutoCloseable {
            synchronized(stateLock) {
                listeners.add(listener)
                // The replay is queued under the lock, so a change that is published in parallel
                // is delivered after the replay and never before it.
                val replay = sharedState
                mainHandler.post { deliver(listener, replay) }
            }
            return AutoCloseable { listeners.remove(listener) }
        }

        /** Publishes a state to every listener that is bound right now. */
        private fun publishShared(state: NodeServiceState) {
            synchronized(stateLock) {
                if (sharedState == state) return
                sharedState = state
                // The deliveries are queued under the lock, so every listener sees the states in
                // the order they were published.
                listeners.forEach { listener -> mainHandler.post { deliver(listener, state) } }
            }
        }

        /** Hands a state to a listener, a broken listener never takes the service down. */
        private fun deliver(listener: (NodeServiceState) -> Unit, state: NodeServiceState) {
            try {
                listener(state)
            } catch (failure: RuntimeException) {
                // The listener is broken, the node keeps running.
            }
        }

        /** The preferences of this service. */
        private fun preferences(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** Remembers whether the user wants the node to run. */
        private fun setUserEnabled(context: Context, enabled: Boolean) {
            // The wish is committed, so a process that dies right after it keeps the wish.
            preferences(context).edit().putBoolean(KEY_USER_ENABLED, enabled).commit()
        }
    }
}

/** The generic texts of the node service. They never carry an endpoint or a credential. */
private object NodeServiceStatus {
    const val IDLE = "节点未运行"
    const val STARTING = "正在启动节点…"
    const val START_REFUSED = "系统拒绝了节点启动，节点未运行"
    const val START_FAILED = "节点启动失败"
    const val NO_CREDENTIAL = "本机没有可用的节点凭据，节点未启动"
    const val CREDENTIAL_UNREADABLE = "本机节点凭据无法解密，节点未启动"
    const val NOT_ENABLED = "节点未启用"
    const val OBSERVATION_REJECTED = "控制端未接受回执，节点继续运行"
    const val STOPPED = "节点已停止"
    const val TIMED_OUT = "节点被系统限制，已停止"
}
