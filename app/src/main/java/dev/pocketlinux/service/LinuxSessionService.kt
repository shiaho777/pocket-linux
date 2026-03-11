package dev.pocketlinux.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import dev.pocketlinux.MainActivity
import dev.pocketlinux.PocketLinuxApp
import dev.pocketlinux.R
import dev.pocketlinux.core.AudioBridgeManager
import dev.pocketlinux.core.GpuBridgeManager
import dev.pocketlinux.core.ProotRunner
import dev.pocketlinux.core.SessionPersistence
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
private fun normalizeSystemId(systemId: String?): String? = systemId?.takeIf { it.isNotBlank() }
private fun normalizeTarget(target: SessionTarget): SessionTarget =
    target.copy(systemId = normalizeSystemId(target.systemId))

/**
 * Foreground service for keeping Linux session alive
 */
class LinuxSessionService : Service() {

    private val binder = LocalBinder()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var sessionJob: Job? = null

    private var prootRunner: ProotRunner? = null
    private var audioBridge: AudioBridgeManager? = null
    private var gpuBridge: GpuBridgeManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionPersistence: SessionPersistence? = null

    /**
     * When `true` the app is in the foreground and we don't need a WakeLock
     * (the system keeps the process alive). WakeLock is only held in background
     * to prevent CPU sleep while a desktop session is running.
     */
    private var appInForeground = true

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
        else -> START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        prootRunner = ProotRunner(this)
        audioBridge = AudioBridgeManager(this)
        gpuBridge = GpuBridgeManager(this)
        sessionPersistence = SessionPersistence(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nonNullIntent = intent ?: return START_STICKY
        return dispatchServiceAction(nonNullIntent)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        releaseWakeLock()
        prootRunner?.kill()
        audioBridge?.stop()
        gpuBridge?.stop()
        sessionPersistence?.clearActiveSession()
    }

    /**
     * Start a Linux session
     */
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

        // Start foreground service
        startForeground(
            NOTIFICATION_ID,
            createNotification(normalizedTarget, getString(R.string.service_notification_status_starting))
        )

        // Acquire wake lock only if currently in background
        if (!appInForeground) {
            acquireWakeLock()
        }

        // Persist session for crash recovery
        sessionPersistence?.saveActiveSession(
            distroId = normalizedTarget.distroId,
            systemId = normalizedTarget.systemId,
            sessionType = SessionPersistence.SESSION_TYPE_DESKTOP
        )

        // Start proot session
        sessionJob?.cancel()
        val job = scope.launch {
            try {
                setRunningState(normalizedTarget)
                updateNotification(normalizedTarget, getString(R.string.service_notification_status_running))

                // Start audio bridge
                launch {
                    audioBridge?.start()
                }

                // Start GPU bridge if available
                launch {
                    gpuBridge?.start()
                }

                // Wait for bridges to initialize
                delay(800)

                // WakeLock renewal in background - reacquire every 8 minutes
                launch {
                    while (isActive) {
                        delay(8 * 60 * 1000L)
                        if (!appInForeground) {
                            reacquireWakeLock()
                        }
                    }
                }

                // Collect output
                launch {
                    prootRunner?.outputFlow?.collect { line ->
                        // Handle output (log or send to terminal)
                    }
                }

                // Start desktop with bridge support
                val exitCode = prootRunner?.startDesktop(
                    distroId = normalizedTarget.distroId,
                    systemId = normalizedTarget.systemId,
                    gpuBridge = gpuBridge,
                    audioBridge = audioBridge
                ) ?: -1
                if (exitCode == 0) {
                    setStoppedState()
                } else {
                    setErrorState(
                        target = normalizedTarget,
                        message = getString(R.string.service_error_exit_code, exitCode)
                    )
                }

            } catch (e: Exception) {
                setErrorState(
                    target = normalizedTarget,
                    message = e.message ?: getString(R.string.session_error_unknown)
                )
            } finally {
                releaseWakeLock()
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

    /**
     * Stop the current session
     */
    fun stopSession(stopService: Boolean = true) {
        sessionJob?.cancel()
        sessionJob = null
        setStoppingState(currentTarget)
        prootRunner?.kill()
        audioBridge?.stop()
        gpuBridge?.stop()
        releaseWakeLock()
        sessionPersistence?.clearActiveSession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (stopService) {
            stopSelf()
        }
        currentTarget = null
        setStoppedState()
    }

    /**
     * Create foreground notification
     */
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

        return NotificationCompat.Builder(this, PocketLinuxApp.CHANNEL_SESSION)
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
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    /**
     * Update notification
     */
    private fun updateNotification(target: SessionTarget, status: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, createNotification(target, status))
    }

    /**
     * Acquire wake lock to prevent CPU sleep
     */
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "PocketLinux::SessionWakeLock"
            )
        }
        wakeLock?.acquire() // No timeout - foreground service guarantees visibility
    }

    /**
     * Reacquire wake lock to prevent stale lock issues
     */
    private fun reacquireWakeLock() {
        releaseWakeLock()
        acquireWakeLock()
    }

    /**
     * Release wake lock
     */
    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }

    /**
     * Notify the service that the app has moved to the foreground or background.
     * In foreground: release WakeLock (system keeps process alive).
     * In background: acquire WakeLock to keep CPU running for the session.
     */
    fun setAppForeground(foreground: Boolean) {
        appInForeground = foreground
        val sessionActive = _sessionState.value.let {
            it is SessionState.Running || it is SessionState.Starting
        }
        if (!sessionActive) return

        if (foreground) {
            releaseWakeLock()
        } else {
            acquireWakeLock()
        }
    }

    companion object {
        const val ACTION_START = "dev.pocketlinux.action.START_SESSION"
        const val ACTION_STOP = "dev.pocketlinux.action.STOP_SESSION"
        const val EXTRA_DISTRO_ID = "distro_id"
        const val EXTRA_SYSTEM_ID = "system_id"
        private const val NOTIFICATION_ID = 1001

        private fun Intent.putTargetExtras(target: SessionTarget): Intent = apply {
            putExtra(EXTRA_DISTRO_ID, target.distroId)
            if (!target.systemId.isNullOrBlank()) {
                putExtra(EXTRA_SYSTEM_ID, target.systemId)
            }
        }

        private fun readTargetFromIntent(intent: Intent): SessionTarget? {
            val distroId = intent.getStringExtra(EXTRA_DISTRO_ID) ?: return null
            val systemId = normalizeSystemId(intent.getStringExtra(EXTRA_SYSTEM_ID))
            return SessionTarget(distroId, systemId)
        }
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

/**
 * Session state
 */
sealed class SessionState {
    data object Stopped : SessionState()
    data class Starting(val target: SessionTarget) : SessionState()
    data class Running(val target: SessionTarget) : SessionState()
    data class Stopping(val target: SessionTarget?) : SessionState()
    data class Error(val target: SessionTarget?, val message: String) : SessionState()
}
