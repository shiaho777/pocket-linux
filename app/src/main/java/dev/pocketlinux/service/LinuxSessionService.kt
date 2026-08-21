package dev.pocketlinux.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.app.NotificationCompat
import dev.pocketlinux.MainActivity
import dev.pocketlinux.PocketLinuxApp
import dev.pocketlinux.R
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dev.pocketlinux.core.AudioBridgeManager
import dev.pocketlinux.core.CpuAffinityManager
import dev.pocketlinux.core.ClipboardBridgeManager
import dev.pocketlinux.core.DnsHelper
import dev.pocketlinux.core.NotificationBridgeManager
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.DisplayConfigManager
import dev.pocketlinux.core.GpuBridgeManager
import dev.pocketlinux.core.MemoryPressureLevel
import dev.pocketlinux.core.MemoryPressureMonitor
import dev.pocketlinux.core.PowerEventBridge
import dev.pocketlinux.core.ProcessSupervisor
import dev.pocketlinux.core.ProotRunner
import dev.pocketlinux.core.SessionPersistence
import dev.pocketlinux.core.ThermalLevel
import dev.pocketlinux.core.ThermalThrottleMonitor
import dev.pocketlinux.data.repository.DistroRepository
import dev.pocketlinux.x11.X11DisplayManager
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
private fun normalizeSystemId(systemId: String?): String? = systemId?.takeIf { it.isNotBlank() }
private fun normalizeTarget(target: SessionTarget): SessionTarget =
    target.copy(systemId = normalizeSystemId(target.systemId))

class LinuxSessionService : Service() {

    private val binder = LocalBinder()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var sessionJob: Job? = null

    private var prootRunner: ProotRunner? = null
    private var audioBridge: AudioBridgeManager? = null
    private var gpuBridge: GpuBridgeManager? = null
    private var x11DisplayManager: X11DisplayManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionPersistence: SessionPersistence? = null
    private var processSupervisor: ProcessSupervisor? = null
    private var memoryMonitor: MemoryPressureMonitor? = null
    private var thermalMonitor: ThermalThrottleMonitor? = null
    private var clipboardBridge: ClipboardBridgeManager? = null
    private var powerEventBridge: PowerEventBridge? = null
    private var notifBridge: NotificationBridgeManager? = null
    private var displayManager: DisplayManager? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val displayRotationListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val display = displayManager?.getDisplay(displayId) ?: return
            val rot = display.rotation
            val arg = when (rot) {
                Surface.ROTATION_0   -> "normal"
                Surface.ROTATION_90  -> "right"
                Surface.ROTATION_180 -> "inverted"
                Surface.ROTATION_270 -> "left"
                else -> return
            }

            @Suppress("DEPRECATION")
            val point = android.graphics.Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            scope.launch(Dispatchers.IO) {
                try { File(cacheDir, "pocketlinux-power-event").writeText("screen:$arg:${point.x}x${point.y}") } catch (_: Exception) {}
            }
        }
    }

    private var appInForeground = true

    private var notificationEscalated = false

    private var sessionStartTimeMs = 0L

    private val _sessionState = MutableStateFlow<SessionState>(SessionState.Stopped)
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()
    private var currentTarget: SessionTarget? = null

    inner class LocalBinder : Binder() {
        fun getService(): LinuxSessionService = this@LinuxSessionService
    }

    private fun setStartingState(target: SessionTarget) {
        _sessionState.value = SessionState.Starting(target)
    }

    private fun setRunningState(target: SessionTarget) {
        _sessionState.value = SessionState.Running(target)
    }

    private fun setStoppingState(target: SessionTarget?) {
        _sessionState.value = SessionState.Stopping(target)
    }

    private fun setErrorState(target: SessionTarget?, message: String) {
        _sessionState.value = SessionState.Error(target, message)
    }

    private fun setStoppedState() {
        _sessionState.value = SessionState.Stopped
    }
    private fun handleStartAction(intent: Intent): Int {
        val requestedTarget = readTargetFromIntent(intent) ?: return START_NOT_STICKY
        val activeTarget = _sessionState.value.targetOrNull()
        if (activeTarget != null && activeTarget != requestedTarget) {
            stopSession(stopService = false)
        }
        startSession(requestedTarget)
        return START_STICKY
    }
    private fun handleStopAction(intent: Intent) {
        val requestedStopTarget = readTargetFromIntent(intent)
        if (requestedStopTarget == null || requestedStopTarget == currentTarget) {
            stopSession()
        }
    }

    private fun dispatchServiceAction(intent: Intent): Int = when (intent.action) {
        ACTION_START -> handleStartAction(intent)
        ACTION_STOP -> {
            handleStopAction(intent)
            START_STICKY
        }
        ACTION_SET_FOREGROUND -> {
            val isForeground = intent.getBooleanExtra(EXTRA_IS_FOREGROUND, true)
            setAppForeground(isForeground)
            START_STICKY
        }
        else -> START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        prootRunner = ProotRunner(this)
        audioBridge = AudioBridgeManager(this)
        gpuBridge = GpuBridgeManager(this)
        x11DisplayManager = X11DisplayManager(this)
        sessionPersistence = SessionPersistence(this)
        memoryMonitor = MemoryPressureMonitor(this)
        thermalMonitor = ThermalThrottleMonitor(this)
        clipboardBridge = ClipboardBridgeManager(this)
        powerEventBridge = PowerEventBridge(this).also { it.start() }
        notifBridge = NotificationBridgeManager(this)
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

        val supervisor = ProcessSupervisor()
        audioBridge?.let { audio ->
            supervisor.register(
                name = "audio",
                startFn = { audio.start() },
                stopFn = { audio.stop() },
                isRunningFn = { audio.isRunning() }
            )
        }
        gpuBridge?.let { gpu ->
            supervisor.register(
                name = "gpu",
                startFn = { gpu.start() },
                stopFn = { gpu.stop() },
                isRunningFn = { gpu.isRunning() }
            )
        }

        x11DisplayManager?.let { x11 ->
            supervisor.register(
                name = "x11-server",
                startFn = { x11.serverProcess.start(); Result.success(Unit) },
                stopFn = { x11.serverProcess.stop() },
                isRunningFn = { x11.serverProcess.isRunning() }
            )
        }

        prootRunner?.let { proot ->
            supervisor.register(
                name = "proot",
                startFn = {

                    val target = currentTarget
                    if (target != null && !proot.isRunning()) {
                        proot.startDesktop(
                            distroId = target.distroId,
                            systemId = target.systemId,
                            gpuBridge = gpuBridge,
                            audioBridge = audioBridge
                        )
                    }
                    Result.success(Unit)
                },
                stopFn = { proot.kill() },
                isRunningFn = { proot.isRunning() }
            )
        }
        processSupervisor = supervisor
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {

            val persistence = sessionPersistence
            if (persistence != null && persistence.hasUncleanSession()) {
                val lastTarget = persistence.getLastActiveSession()
                val lastType = persistence.getLastSessionType()
                if (lastTarget != null && lastType == SessionPersistence.SESSION_TYPE_DESKTOP) {
                    Log.i(TAG, "OOM recovery: restarting last desktop session ${lastTarget.distroId}")
                    startForeground(
                        NOTIFICATION_ID,
                        createNotification(lastTarget, getString(R.string.service_notification_status_starting))
                    )
                    startSession(lastTarget)
                }
            }
            return START_STICKY
        }
        return dispatchServiceAction(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        memoryMonitor?.stop()
        thermalMonitor?.stop()
        displayManager?.unregisterDisplayListener(displayRotationListener)
        clipboardBridge?.stop()
        notifBridge?.stop()
        powerEventBridge?.stop()
        releaseWakeLock()
        prootRunner?.kill()
        processSupervisor?.destroy()
        x11DisplayManager?.stopDisplay()
        sessionPersistence?.clearActiveSession()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val sessionActive = _sessionState.value.let {
            it is SessionState.Running || it is SessionState.Starting
        }

        when {

            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                Log.w(TAG, "TRIM_MEMORY_COMPLETE — saving emergency checkpoint")
                if (sessionActive) saveSessionCheckpoint()
            }

            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                Log.w(TAG, "TRIM_MEMORY_MODERATE (background) — checkpointing")
                if (sessionActive) saveSessionCheckpoint()
            }

            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                Log.w(TAG, "TRIM_MEMORY_RUNNING_CRITICAL — clearing caches + escalating notification")
                clearExpendableCaches()
                if (sessionActive) {
                    escalateNotification()
                    saveSessionCheckpoint()

                    scope.launch(Dispatchers.IO) {
                        try { File(cacheDir, "pocketlinux-power-event").writeText("memory_critical") } catch (_: Exception) {}
                    }
                }
            }

            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                Log.w(TAG, "TRIM_MEMORY_RUNNING_LOW — clearing download cache")
                Config.getDownloadsDir(this).listFiles()?.forEach { it.delete() }
            }

            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                Log.d(TAG, "TRIM_MEMORY_RUNNING_MODERATE — monitoring")
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)

        android.util.Log.i("LinuxSessionService", "Task removed — stopping session")
        stopSession()
    }

    fun startSession(distroId: String, systemId: String? = null) {
        startSession(SessionTarget(distroId, systemId))
    }

    fun startSession(target: SessionTarget) {
        val normalizedTarget = normalizeTarget(target)
        val sameTargetAlreadyActive = _sessionState.value
            .isStartingOrRunningForTarget(normalizedTarget)
        if (sameTargetAlreadyActive) {
            return
        }
        currentTarget = normalizedTarget
        setStartingState(normalizedTarget)

        startForeground(
            NOTIFICATION_ID,
            createNotification(normalizedTarget, getString(R.string.service_notification_status_starting))
        )

        if (!appInForeground) {
            acquireWakeLock()
        }

        sessionPersistence?.saveActiveSession(
            distroId = normalizedTarget.distroId,
            systemId = normalizedTarget.systemId,
            sessionType = SessionPersistence.SESSION_TYPE_DESKTOP
        )
        sessionStartTimeMs = System.currentTimeMillis()

        memoryMonitor?.start()
        thermalMonitor?.start()

        displayManager?.registerDisplayListener(displayRotationListener, null)

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refreshDns()
                override fun onLost(network: Network) = refreshDns()
                override fun onCapabilitiesChanged(
                    network: Network, caps: NetworkCapabilities) = refreshDns()
            }
            try {
                cm.registerNetworkCallback(
                    NetworkRequest.Builder().build(), cb)
                networkCallback = cb
                Log.d(TAG, "Network DNS callback registered")
            } catch (_: Exception) {}
        }

        sessionJob?.cancel()
        val job = scope.launch {
            try {
                setRunningState(normalizedTarget)
                updateNotification(normalizedTarget, getString(R.string.service_notification_status_running))

                val displayConfig = DisplayConfigManager(this@LinuxSessionService)
                    .getAutoDisplayConfig()

                val gpuEnabled = runCatching {
                    DistroRepository(this@LinuxSessionService)
                        .getGpuAccelerationEnabled()
                        .first()
                }.getOrDefault(true)

                clipboardBridge?.start(this)

                notifBridge?.start(this)

                coroutineScope {
                    launch { x11DisplayManager?.startDisplayWithSocket(displayNumber = 0) }
                    launch { processSupervisor?.startProcess("audio") }
                    if (gpuEnabled) {
                        launch { processSupervisor?.startProcess("gpu") }
                    } else {
                        Log.i(TAG, "GPU acceleration disabled by user setting")
                    }

                }

                launch(Dispatchers.IO) {
                    val x11Pid = x11DisplayManager?.serverProcess?.getServerPid()
                    val perfCores = CpuAffinityManager.getPerformanceCores()
                    if (x11Pid != null && perfCores != null) {
                        CpuAffinityManager.setAffinity(x11Pid, perfCores)
                    }
                }

                launch {
                    while (isActive) {
                        delay(8 * 60 * 1000L)
                        if (!appInForeground) {
                            reacquireWakeLock()
                        }
                    }
                }

                launch {
                    memoryMonitor?.pressureLevel?.collect { level ->
                        onMemoryPressureChanged(level)
                    }
                }

                launch {
                    thermalMonitor?.thermalLevel?.collect { level ->
                        onThermalLevelChanged(level)
                    }
                }

                launch {
                    while (isActive) {
                        delay(CHECKPOINT_INTERVAL_MS)
                        saveSessionCheckpoint()
                    }
                }

                launch {
                    prootRunner?.outputFlow?.collect { line ->

                    }
                }

                val desktopCommand = if (normalizedTarget.isAppMode) {
                    "/pocketlinux-launch-app.sh"
                } else {
                    "/start-desktop.sh"
                }
                val appModeEnv: Map<String, String> = if (normalizedTarget.isAppMode) {
                    mapOf("POCKETLINUX_APP_CMD" to (normalizedTarget.appCommand ?: ""))
                } else emptyMap()

                val exitCode = prootRunner?.startDesktop(
                    distroId = normalizedTarget.distroId,
                    systemId = normalizedTarget.systemId,
                    desktopCommand = desktopCommand,
                    gpuBridge = gpuBridge,
                    audioBridge = audioBridge,
                    displayConfig = displayConfig,
                    extraEnv = appModeEnv
                ) ?: -1

                if (exitCode != 0) {
                    Log.w(TAG, "Desktop exited with code $exitCode — supervisor will restart")

                    processSupervisor?.startProcess("proot")

                    processSupervisor?.processStates?.collect { states ->
                        val prootHealth = states["proot"]
                        if (prootHealth?.state == dev.pocketlinux.core.ProcessState.FAILED) {
                            setErrorState(
                                target = normalizedTarget,
                                message = "Desktop process failed after max retries"
                            )
                            return@collect
                        }
                    }
                } else {
                    setStoppedState()
                }

            } catch (e: Exception) {
                setErrorState(
                    target = normalizedTarget,
                    message = e.message ?: getString(R.string.session_error_unknown)
                )
            } finally {
                memoryMonitor?.stop()
                thermalMonitor?.stop()
                releaseWakeLock()
                deescalateNotification()
                val thisJob = currentCoroutineContext()[Job]
                if (sessionJob != null && sessionJob === thisJob) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    currentTarget = null
                    sessionJob = null
                }
            }
        }
        sessionJob = job
    }

    private fun refreshDns() {
        scope.launch(Dispatchers.IO) {
            try {
                DnsHelper.writeResolvConf(this@LinuxSessionService,
                    java.io.File(cacheDir, "resolv.conf"))
                Log.d(TAG, "DNS refreshed after network change")
            } catch (_: Exception) {}
        }
    }

    fun stopSession(stopService: Boolean = true) {
        sessionJob?.cancel()
        sessionJob = null
        setStoppingState(currentTarget)
        memoryMonitor?.stop()
        thermalMonitor?.stop()
        displayManager?.unregisterDisplayListener(displayRotationListener)

        networkCallback?.let { cb ->
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {}
        }
        networkCallback = null
        clipboardBridge?.stop()
        notifBridge?.stop()
        prootRunner?.kill()
        processSupervisor?.stopAll()
        x11DisplayManager?.stopDisplay()
        releaseWakeLock()
        deescalateNotification()
        sessionPersistence?.clearActiveSession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (stopService) {
            stopSelf()
        }
        currentTarget = null
        sessionStartTimeMs = 0L
        setStoppedState()
    }

    private fun createNotification(target: SessionTarget, status: String): Notification {
        val title = if (target.systemId.isNullOrBlank()) {
            getString(R.string.service_notification_title, target.distroId)
        } else {
            getString(
                R.string.service_notification_title_with_system,
                target.distroId,
                target.systemId.take(8)
            )
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = createStopIntent(this, target)
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val channel = if (notificationEscalated) {
            PocketLinuxApp.CHANNEL_SESSION_PRIORITY
        } else {
            PocketLinuxApp.CHANNEL_SESSION
        }
        val priority = if (notificationEscalated) {
            NotificationCompat.PRIORITY_MAX
        } else {
            NotificationCompat.PRIORITY_LOW
        }

        return NotificationCompat.Builder(this, channel)
            .setContentTitle(title)
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.service_notification_action_stop),
                stopPendingIntent
            )
            .setPriority(priority)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(target: SessionTarget, status: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, createNotification(target, status))
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "PocketLinux::SessionWakeLock"
            )
        }
        wakeLock?.acquire()
    }

    private fun reacquireWakeLock() {
        releaseWakeLock()
        acquireWakeLock()
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }

    fun setAppForeground(foreground: Boolean) {
        appInForeground = foreground
        val sessionActive = _sessionState.value.let {
            it is SessionState.Running || it is SessionState.Starting
        }
        if (!sessionActive) return

        if (foreground) {
            releaseWakeLock()

            scope.launch(Dispatchers.IO) { clipboardBridge?.syncAndroidToX11() }
        } else {
            acquireWakeLock()
        }
    }

    private fun onThermalLevelChanged(level: ThermalLevel) {
        Log.i(TAG, "Thermal level: ${level.label} — frameSkip=${level.frameSkipCount}")
        x11DisplayManager?.setThermalFrameSkip(level.frameSkipCount)

        val eventStr = when (level) {
            ThermalLevel.HOT      -> "thermal_hot"
            ThermalLevel.CRITICAL -> "thermal_critical"

            ThermalLevel.NORMAL, ThermalLevel.WARM -> "thermal_normal"
        }
        scope.launch(Dispatchers.IO) {
            try {
                File(cacheDir, "pocketlinux-power-event").writeText(eventStr)
            } catch (_: Exception) {}
        }
    }

    private fun onMemoryPressureChanged(level: MemoryPressureLevel) {
        when (level) {
            MemoryPressureLevel.CRITICAL -> {
                Log.w(TAG, "Proactive: memory CRITICAL — escalating notification + clearing caches")
                clearExpendableCaches()
                escalateNotification()
                saveSessionCheckpoint()

                scope.launch(Dispatchers.IO) {
                    try { File(cacheDir, "pocketlinux-power-event").writeText("memory_critical") } catch (_: Exception) {}
                }
            }
            MemoryPressureLevel.LOW -> {
                Log.w(TAG, "Proactive: memory LOW — clearing download cache")
                Config.getDownloadsDir(this).listFiles()?.forEach { it.delete() }

                scope.launch(Dispatchers.IO) {
                    try { File(cacheDir, "pocketlinux-power-event").writeText("memory_low") } catch (_: Exception) {}
                }
            }
            MemoryPressureLevel.NORMAL -> {
                if (notificationEscalated) {
                    Log.i(TAG, "Proactive: memory NORMAL — de-escalating notification")
                    deescalateNotification()
                }
            }
        }
    }

    private fun escalateNotification() {
        if (notificationEscalated) return
        notificationEscalated = true
        val target = currentTarget ?: return
        val snap = memoryMonitor?.snapshot?.value
        val memStatus = if (snap != null) {
            "${snap.availableMb}MB free (${snap.availablePercent}%)"
        } else {
            "low memory"
        }
        updateNotification(target, getString(R.string.service_notification_status_running) + " · $memStatus")
        Log.i(TAG, "Notification escalated to priority channel")
    }

    private fun deescalateNotification() {
        if (!notificationEscalated) return
        notificationEscalated = false
        val target = currentTarget ?: return
        updateNotification(target, getString(R.string.service_notification_status_running))
        Log.i(TAG, "Notification de-escalated to normal channel")
    }

    private fun clearExpendableCaches() {
        Config.getDownloadsDir(this).listFiles()?.forEach { it.delete() }
        Config.getTmpDir(this).listFiles()?.forEach { it.deleteRecursively() }

        val preserved = setOf(
            ".X11-unix", Config.VIRGL_SOCKET_NAME,
            "shm", "run", "pulse",
            "clipboard-x11-out", "pocketlinux-notification",
            "pocketlinux-power-event",
            "pocketlinux-battery",
            "pocketlinux-xdg-open",
            "resolv.conf"
        )
        cacheDir.listFiles()?.forEach { file ->
            if (file.name !in preserved) {
                file.deleteRecursively()
            }
        }
    }

    private fun saveSessionCheckpoint() {
        val healthSnapshot = processSupervisor?.getHealthSnapshot() ?: return
        val bridgeStates = healthSnapshot.mapValues { (_, health) -> health.state.name }
        val uptimeMs = if (sessionStartTimeMs > 0) {
            System.currentTimeMillis() - sessionStartTimeMs
        } else 0L
        sessionPersistence?.saveCheckpoint(bridgeStates, uptimeMs)
    }

    companion object {
        private const val TAG = "LinuxSessionService"

        private const val CHECKPOINT_INTERVAL_MS = 30_000L
        const val ACTION_START = "dev.pocketlinux.action.START_SESSION"
        const val ACTION_STOP = "dev.pocketlinux.action.STOP_SESSION"

        const val ACTION_SET_FOREGROUND = "dev.pocketlinux.action.SET_FOREGROUND"
        const val EXTRA_IS_FOREGROUND = "is_foreground"
        const val EXTRA_DISTRO_ID = "distro_id"
        const val EXTRA_SYSTEM_ID = "system_id"
        const val EXTRA_APP_COMMAND = "app_command"
        private const val NOTIFICATION_ID = 1001

        private fun Intent.putTargetExtras(target: SessionTarget): Intent = apply {
            putExtra(EXTRA_DISTRO_ID, target.distroId)
            if (!target.systemId.isNullOrBlank()) {
                putExtra(EXTRA_SYSTEM_ID, target.systemId)
            }
            if (!target.appCommand.isNullOrBlank()) {
                putExtra(EXTRA_APP_COMMAND, target.appCommand)
            }
        }

        private fun readTargetFromIntent(intent: Intent): SessionTarget? {
            val distroId = intent.getStringExtra(EXTRA_DISTRO_ID) ?: return null
            val systemId = normalizeSystemId(intent.getStringExtra(EXTRA_SYSTEM_ID))
            val appCommand = intent.getStringExtra(EXTRA_APP_COMMAND)?.takeIf { it.isNotBlank() }
            return SessionTarget(distroId, systemId, appCommand)
        }

        fun createStartIntent(
            context: Context,
            distroId: String,
            systemId: String? = null,
            appCommand: String? = null
        ): Intent = createStartIntent(context, SessionTarget(distroId, systemId, appCommand))
        fun createStartIntent(context: Context, target: SessionTarget): Intent =
            Intent(context, LinuxSessionService::class.java).apply {
                val normalizedTarget = normalizeTarget(target)
                action = ACTION_START
                putTargetExtras(normalizedTarget)
            }

        fun createStartIntent(context: Context, distroId: String, systemId: String? = null): Intent =
            createStartIntent(context, SessionTarget(distroId, systemId))

        fun createStopIntent(context: Context, target: SessionTarget): Intent =
            Intent(context, LinuxSessionService::class.java).apply {
                val normalizedTarget = normalizeTarget(target)
                action = ACTION_STOP
                putTargetExtras(normalizedTarget)
            }

        fun createStopIntent(context: Context): Intent =
            Intent(context, LinuxSessionService::class.java).apply {
                action = ACTION_STOP
            }
    }
}

sealed class SessionState {
    data object Stopped : SessionState()
    data class Starting(val target: SessionTarget) : SessionState()
    data class Running(val target: SessionTarget) : SessionState()
    data class Stopping(val target: SessionTarget?) : SessionState()
    data class Error(val target: SessionTarget?, val message: String) : SessionState()
}
