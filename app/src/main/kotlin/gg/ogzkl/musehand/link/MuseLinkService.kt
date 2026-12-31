// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.link

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import gg.ogzkl.musehand.AppStatus
import gg.ogzkl.musehand.BuildConfig
import gg.ogzkl.musehand.a11y.AndroidClock
import gg.ogzkl.musehand.a11y.DevicePerception
import gg.ogzkl.musehand.a11y.shizuku.ShizukuBridge
import gg.ogzkl.musehand.a11y.shizuku.ShizukuState
import gg.ogzkl.musehand.core.command.OwnerPolicy
import gg.ogzkl.musehand.core.command.PhoneDispatcher
import gg.ogzkl.musehand.core.link.DefaultNetwork
import gg.ogzkl.musehand.core.link.GadgetConnection
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.core.link.LinkState
import gg.ogzkl.musehand.cue.Notifications
import gg.ogzkl.musehand.cue.TaskEnd
import gg.ogzkl.musehand.cue.WorkNotifier
import gg.ogzkl.musehand.museHand
import gg.ogzkl.musehand.talk.TalkController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Holds the gadget link to the owner's Muse while the owner has pressed Start (DESIGN.md 12): the connection with
 * reconnection, the command dispatcher, the talk controller and the working/finished cues.
 */
class MuseLinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val app by lazy { museHand }
    private lateinit var work: WorkNotifier
    private lateinit var dispatcher: PhoneDispatcher
    lateinit var talk: TalkController
        private set
    @Volatile private var connection: GadgetConnection? = null
    private var portraitJob: Job? = null
    private var portraitVm = ""
    private var linkJob: Job? = null
    private var notificationJob: Job? = null
    private val defaultNetwork = DefaultNetwork()
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) { app.evaluation.lifecycle("network_lost") }
        override fun onAvailable(network: Network) {
            app.evaluation.lifecycle("network_available")
            if (defaultNetwork.available(network.networkHandle)) connection?.networkChanged()
            else connection?.reconnectNow()
        }
    }

    /** Revokes execution permit immediately on screen off / lock (#05). */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    app.evaluation.lifecycle("screen_off_revoke_permit")
                    dispatcher.onScreenLocked()
                    work.stopped(TaskEnd.PAUSE)
                }
                Intent.ACTION_USER_PRESENT -> {
                    dispatcher.onScreenUnlocked()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        android.util.Log.i("MuseLifecycle", "link_service_start")
        work = WorkNotifier(this)
        val perception = DevicePerception(this, app, scope, ::ownerPolicy)
        dispatcher = PhoneDispatcher(
            preparation = perception.preparation,
            phone = perception.buffered,
            clock = AndroidClock,
            owner = ::ownerPolicy,
            museConnected = { connection?.session?.isRegistered == true },
            upload = ::upload,
            listener = work,
            trace = app.status.trace,
            gate = app.actionGate,
            awaitOwner = {
                gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.actionGuard
                    ?.confirm("", null, manual = true) == true
            },
            onHandoff = { work.stopped(TaskEnd.HANDOFF); app.prefs.setPaused(true) },
        )
        val launcherPrewarm = gg.ogzkl.musehand.a11y.AppLauncher(this)
        talk = TalkController(
            context = this,
            scope = scope,
            session = { connection?.session },
            nodeId = { connection?.record?.nodeId },
            onReply = work::replied,
            invalidate = { dispatcher.requireResync(); dispatcher.stopAll() },
            onSteer = { app.evaluation.lifecycle("cancel_requested"); dispatcher.steer(); work.stopped(TaskEnd.STOP) },
            prepareListening = { perception.prepareListening(launcherPrewarm) },
            prepareSending = {
                scope.launch(Dispatchers.IO) { launcherPrewarm.warmApps() }
                perception.prepareSending()
            },
            onTaskChanged = { taskId -> dispatcher.onTaskChanged(taskId) },
            pairingScope = { connection?.record?.let { "${it.nodeId}/${it.preferredVmId}" }.orEmpty() },
        )
        work.onProgress = talk::onProgress
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, screenFilter)
        }
        scope.launch {
            combine(
                combine(app.status.working, app.status.talk, app.status.link, app.status.textInFlight) { w, t, l, f ->
                    arrayOf<Any>(w, t, l, f)
                },
                app.prefs.policy,
                gg.ogzkl.musehand.a11y.PilotAccessibilityService.connected,
            ) { st, policy, access ->
                AppStatus.canSendNow(
                    running = true, essentials = access, paused = policy.paused,
                    working = st[0] as Boolean, link = st[2] as AppStatus.Link,
                    talk = st[1] as gg.ogzkl.musehand.core.cue.TalkPhase, textInFlight = st[3] as Boolean,
                )
            }.distinctUntilChanged().collect { if (it) app.evaluation.inputReady() }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        // However the owner pauses (the Home switch, the notification, withdrawing consent), what runs stops at once.
        scope.launch {
            combine(app.prefs.policy, app.prefs.agreed) { policy, agreed -> policy.paused || !agreed }
                .distinctUntilChanged()
                .collect { paused ->
                    if (paused) {
                        dispatcher.requireResync()
                        dispatcher.stopAll()
                        work.stopped(TaskEnd.PAUSE)
                    }
                }
        }
        scope.launch {
            val executing = combine(app.status.working, app.prefs.policy) { working, policy ->
                working && !policy.guideOnly && !policy.paused
            }.distinctUntilChanged()
            val active = combine(executing, app.prefs.shizukuEnabled, ShizukuBridge.state, ShizukuBridge.taskConnection) { working, enabled, state, backend ->
                working && enabled && state == ShizukuState.READY && backend != null
            }
            combine(
                active,
                combine(app.prefs.taskNoAnimation, app.prefs.taskScale) { on, v -> if (on) v else null },
                app.prefs.taskNoKeyboard,
                gg.ogzkl.musehand.a11y.PilotAccessibilityService.connected,
                executing,
            ) { running, animations, keyboard, connected, working ->
                animations?.takeIf { running } to (working && keyboard && connected)
            }.distinctUntilChanged().collect { (animations, keyboard) ->
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    runCatching { gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.suppressKeyboard(keyboard) }
                }
                ShizukuBridge.setTaskBoost(this@MuseLinkService, app.prefs, animations != null)
            }
        }
        scope.launch {
            var wasConnected = gg.ogzkl.musehand.a11y.PilotAccessibilityService.connected.value
            var lastRecoverMs = 0L
            gg.ogzkl.musehand.a11y.PilotAccessibilityService.connected.collect { online ->
                if (wasConnected && !online && app.prefs.shouldRun && !app.prefs.policy.value.paused &&
                    !gg.ogzkl.musehand.a11y.PilotAccessibilityService.stoppedByPayment
                ) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastRecoverMs >= 30_000L) {
                        lastRecoverMs = now
                        val component = "$packageName/${gg.ogzkl.musehand.a11y.PilotAccessibilityService::class.java.name}"
                        ShizukuBridge.recoverAccessibility(this@MuseLinkService, app.prefs, component)
                    }
                }
                wasConnected = online
            }
        }
        scope.launch {
            while (isActive) {
                if (app.actionGate.waiting == 0 && connection?.session?.hasPendingInvocations != true) work.tick()
                delay(TICK_MS)
            }
        }
        instance = this
        running.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> { app.evaluation.lifecycle("pause_requested"); app.prefs.setPaused(true); dispatcher.stopAll() }
            ACTION_RESUME -> app.prefs.setPaused(false)
            ACTION_STOP_WORK -> {
                app.evaluation.lifecycle("cancel_requested")
                talk.cancelCurrent()
                dispatcher.requireResync()
                dispatcher.stopAll()
                work.stopped()
            }
            ACTION_QUIT -> {
                work.stopped(TaskEnd.EXIT)
                app.prefs.shouldRun = false
                stopSelf()
            }
            else -> {
                if (!promote(intent?.getBooleanExtra(EXTRA_MIC, false) == true)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                app.prefs.shouldRun = true
                followStatusInNotification()
                ensureLink()
                if (intent?.action == ACTION_TALK) talk.press()
            }
        }
        return START_STICKY
    }

    internal fun modeChanged() {
        gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.cursor?.clear()
        dispatcher.requireResync()
        interruptTask(TaskEnd.STOP)
    }

    internal fun ownerTouched() {
        if (!app.status.working.value || app.prefs.policy.value.paused) return
        dispatcher.requireResync()
        if (app.prefs.policy.value.guideOnly) {
            gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.cursor?.clear()
            dispatcher.stopAll()
            return
        }
        app.evaluation.lifecycle("handoff_owner_touch")
        work.stopped(TaskEnd.HANDOFF)
        app.prefs.setPaused(true)
        dispatcher.stopAll()
    }

    internal fun interruptTask(reason: TaskEnd) {
        if (::talk.isInitialized) talk.stopNarration()
        app.evaluation.lifecycle("cancel_requested")
        work.stopped(reason)
        dispatcher.stopAll()
    }

    override fun onDestroy() {
        android.util.Log.i("MuseLifecycle", "link_service_destroy")
        work.stopped(TaskEnd.INTERRUPTED)
        instance = null
        running.value = false
        micReady.value = false
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        talk.shutdown()
        dispatcher.stopAll()
        scope.cancel()
        runCatching { gg.ogzkl.musehand.a11y.PilotAccessibilityService.current?.suppressKeyboard(false) }
        ShizukuBridge.setTaskBoost(this, app.prefs, false)
        app.status.link.value = AppStatus.Link.Off
        getSystemService(NotificationManager::class.java).cancel(Notifications.ID_WORK)
        super.onDestroy()
    }

    /** Starts the link again with a newly imported pairing. */
    fun restartLink() {
        val old = linkJob
        linkJob = scope.launch {
            old?.cancelAndJoin()
            linkLoop()
        }
    }

    private fun followStatusInNotification() {
        if (notificationJob != null) return
        notificationJob = scope.launch {
            combine(app.status.link, app.prefs.policy, app.status.talk) { link, policy, phase -> Triple(link, policy.paused, phase) }
                .collect { (link, paused, phase) ->
                    getSystemService(NotificationManager::class.java)
                        .notify(Notifications.ID_LINK, Notifications.link(this@MuseLinkService, link, paused, phase))
                }
        }
    }

    private fun ensureLink() {
        if (linkJob?.isActive == true) return
        linkJob = scope.launch { linkLoop() }
    }

    private suspend fun linkLoop() {
        while (true) {
            val record = app.pairing.load()
            if (record == null) {
                app.status.link.value = AppStatus.Link.NotPaired
                if (app.pairing.paired.value) delay(LOAD_RETRY_MS) else app.pairing.paired.first { it }
                continue
            }
            val bridge = MuseInvocationBridge(
                record = record,
                evaluation = app.evaluation,
                dispatcher = dispatcher,
                journal = app.journal,
                workNotifier = work,
                connectionGeneration = { connection?.session?.connectionGeneration ?: 0L },
            )
            val current = GadgetConnection(
                record = record,
                http = OkHttpMuseHttp(),
                sockets = OkHttpSockets { kind, count, bytes, lag ->
                    if (kind == "overflow") dispatcher.requireResync()
                    app.evaluation.networkQueue(kind, count, bytes, lag)
                },
                appVersion = BuildConfig.VERSION_NAME,
                audit = bridge.audit,
                onInvoke = bridge::invoke,
                onState = ::onLinkState,
                onRecordChanged = app.pairing::save,
            )
            connection = current
            try {
                current.run()
            } finally {
                connection = null
                portraitJob?.cancel()
                work.stopped(TaskEnd.LOST)
                dispatcher.museGone()
            }
            app.pairing.clear()
            app.status.link.value = AppStatus.Link.PairAgain
            app.pairing.paired.first { it }
        }
    }

    private fun onLinkState(state: LinkState) {
        portraitJob?.cancel()
        if (state is LinkState.Connecting) {
            portraitVm = state.sessionId
            connection?.record?.nodeId?.let { app.pairing.portrait.restoreMotion(it, portraitVm) }
        }
        if (state == LinkState.Connected) {
            val current = connection
            val session = current?.session
            session?.let { dispatcher.onConnectionChanged(it.connectionGeneration) }
            app.evaluation.registered()
            if (current != null && session != null && portraitVm.isNotBlank()) {
                val store = app.pairing.portrait
                val binding = store.bind(current.record.nodeId, portraitVm)
                portraitJob = scope.launch(Dispatchers.IO) {
                    store.watch(binding, session) {
                        app.pairing.paired.value && !app.prefs.policy.value.paused &&
                            getSystemService(android.os.PowerManager::class.java).isInteractive
                    }
                }
            }
        }
        android.util.Log.i("MuseLifecycle", "link_state=${state.javaClass.simpleName}")
        app.evaluation.lifecycle(when (state) {
            LinkState.Connected -> "connected"
            is LinkState.Retrying -> "retrying"
            else -> "connecting"
        }, (state as? LinkState.Retrying)?.reason, (state as? LinkState.Retrying)?.delayMs)
        app.status.link.value = when (state) {
            LinkState.Connected -> AppStatus.Link.Ready
            is LinkState.Retrying -> AppStatus.Link.Retrying(state.reason)
            else -> AppStatus.Link.Connecting
        }
        if (state != LinkState.Connected) {
            work.stopped(TaskEnd.LOST)
            dispatcher.museGone()
        }
    }

    internal fun cancelPendingTurn() {
        if (!app.status.working.value && app.status.talk.value != gg.ogzkl.musehand.core.cue.TalkPhase.IDLE)
            talk.cancelCurrent()
    }

    private fun ownerPolicy(): OwnerPolicy {
        val policy = app.prefs.policy.value
        val own = if (BuildConfig.DEBUG) emptySet() else setOf(packageName)
        return policy.copy(
            deferUpdates = app.prefs.deferUpdates.value && app.evaluation.testGuard == null,
            paused = policy.paused || !app.prefs.agreed.value,
            blockedPackages = policy.blockedPackages + own,
        )
    }

    private suspend fun upload(jpeg: ByteArray): String? {
        val session = connection?.session ?: return null
        val path = GadgetTools.SCREEN_UPLOAD_PATH
        return if (session.uploadFile(path, jpeg, path.substringAfterLast('/'), "image/jpeg")) path else null
    }

    private fun promote(withMic: Boolean): Boolean {
        val notification = Notifications.link(this, app.status.link.value, app.prefs.policy.value.paused, app.status.talk.value)
        val micAllowed = withMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(Notifications.ID_LINK, notification)
            } else {
                val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                try {
                    startForeground(
                        Notifications.ID_LINK, notification,
                        if (micAllowed) special or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else special,
                    )
                } catch (e: SecurityException) {
                    startForeground(Notifications.ID_LINK, notification, special)
                    return true
                }
            }
            if (micAllowed) micReady.value = true
            true
        } catch (e: IllegalStateException) {
            false
        }
    }

    companion object {
        const val ACTION_START = "gg.ogzkl.musehand.START"
        const val ACTION_TALK = "gg.ogzkl.musehand.TALK"
        const val ACTION_PAUSE = "gg.ogzkl.musehand.PAUSE"
        const val ACTION_RESUME = "gg.ogzkl.musehand.RESUME"
        const val ACTION_STOP_WORK = "gg.ogzkl.musehand.STOP_WORK"
        const val ACTION_QUIT = "gg.ogzkl.musehand.QUIT"
        private const val EXTRA_MIC = "microphone"
        private const val TICK_MS = 500L
        private const val LOAD_RETRY_MS = 5_000L

        val running = MutableStateFlow(false)
        val micReady = MutableStateFlow(false)
        @Volatile var instance: MuseLinkService? = null
            private set

        fun start(context: Context, withMicrophone: Boolean, talk: Boolean = false): Boolean {
            val intent = Intent(context, MuseLinkService::class.java)
                .setAction(if (talk) ACTION_TALK else ACTION_START)
                .putExtra(EXTRA_MIC, withMicrophone)
            return runCatching { context.startForegroundService(intent) }.isSuccess
        }

        fun pendingAction(context: Context, action: String): PendingIntent = PendingIntent.getService(
            context, action.hashCode(), Intent(context, MuseLinkService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun quit(context: Context) {
            context.startService(Intent(context, MuseLinkService::class.java).setAction(ACTION_QUIT))
        }
    }
}
