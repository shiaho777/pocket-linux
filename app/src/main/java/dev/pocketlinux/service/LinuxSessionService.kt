package dev.pocketlinux.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.pocketlinux.MainActivity
import dev.pocketlinux.PocketLinuxApp
import dev.pocketlinux.R
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.DisplayConfigManager
import dev.pocketlinux.core.InstalledSystem
import dev.pocketlinux.core.Registry
import dev.pocketlinux.core.Vm
import dev.pocketlinux.ddvm.DdVm
import dev.pocketlinux.x11.X11DisplayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

class LinuxSessionService : Service(), DdVm.Callback {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var sessionJob: Job? = null
    private var vm: Vm? = null
    private var x11: X11DisplayManager? = null
    private var ddvm: DdVm? = null
    private var ddvmThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val stopLock = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        vm = Vm(this)
        x11 = X11DisplayManager(this)
    }

    // The Darwin backend is experimental: create it on first VM use so a
    // missing or broken libpocketddvm never takes down Linux (proot) sessions.
    private fun obtainDdVm(): DdVm? = synchronized(this) {
        ddvm?.let { return it }
        return try {
            DdVm().also {
                if (!it.create()) return null
                it.setCallback(this)
                ddvm = it
            }
        } catch (e: LinkageError) {
            Log.e(TAG, "VM native library unavailable", e)
            null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // Sticky restart after process death: restore the last session so
            // startForeground is called promptly instead of ANR-ing.
            val last = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST_SYSTEM, null)
            if (last != null && Registry.get(this).get(last) != null) {
                startForegroundNotification(Registry.get(this).get(last)!!)
                startSession(Registry.get(this).get(last)!!)
            } else {
                stopSelf()
            }
            return START_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> stopSession()
            ACTION_START -> {
                val systemId = intent.getStringExtra(EXTRA_SYSTEM_ID)
                    ?: return START_NOT_STICKY
                val system = Registry.get(this).get(systemId)
                    ?: return START_NOT_STICKY
                if (runningSystemId.value != systemId ||
                    phase.value == SessionPhase.IDLE ||
                    phase.value == SessionPhase.STOPPING
                ) {
                    startForegroundNotification(system)
                    startSession(system)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        destroySession()
        scope.cancel()
        instance = null
    }

    private fun startSession(system: InstalledSystem) {
        sessionJob?.cancel()
        _failure.value = null
        _sessionLog.value = ""
        _phase.value = SessionPhase.STARTING
        _runningSystemId.value = system.id
        acquireWakeLock()
        Registry.get(this).update(system.copy(lastUsedAt = System.currentTimeMillis()))

        if (system.backend == InstalledSystem.BACKEND_VM) {
            startVmSession(system)
        } else {
            startProotSession(system)
        }
    }

    private fun startProotSession(system: InstalledSystem) {
        sessionJob = scope.launch {
            try {
                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val userDpi = prefs.getInt(KEY_DISPLAY_DPI, 0)
                val displays = DisplayConfigManager(this@LinuxSessionService)
                var config = displays.getAutoDisplayConfig()
                if (userDpi > 0) config = config.copy(dpi = userDpi)
                config = displays.adjustForOrientation(config, displays.isLandscape())
                _displayConfig.value = config
                startAfterDisplayReady(
                    startDisplay = {
                        x11?.startDisplayWithSocket(0, config.dpi)
                            ?: Result.failure(IllegalStateException("X11 display manager unavailable"))
                    },
                    startSession = {
                        val result = vm?.start(
                            system,
                            config,
                            x11?.getBindMounts().orEmpty(),
                            onRunning = { _phase.value = SessionPhase.RUNNING },
                            onOutput = { _sessionLog.value = it }
                        )
                        if (result == null || result.code != 0) {
                            _failure.value = result?.detail?.ifBlank { null }
                                ?: "Desktop exited"
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "proot session failed", e)
                _failure.value = e.message ?: "Desktop failed to start"
            } finally {
                stopSession()
            }
        }
    }

    private fun startVmSession(system: InstalledSystem) {
        sessionJob = scope.launch {
            try {
                val kernelcache = File(Config.getSystemDir(this@LinuxSessionService, system.id), "kernelcache")
                if (!kernelcache.exists()) {
                    Log.e(TAG, "VM session: kernelcache missing for ${system.id}")
                    return@launch
                }
                val runner = obtainDdVm() ?: run {
                    Log.e(TAG, "VM session: ddvm backend unavailable")
                    return@launch
                }
                val rootVol = File(Config.getSystemDir(this@LinuxSessionService, system.id), "root.img")
                runner.attachBdif(rootVol.absolutePath, "")
                val bytes = kernelcache.readBytes()
                val ok = runner.darwinSetup(bytes, "debug=0x14e")
                if (!ok) {
                    Log.e(TAG, "VM session: darwinSetup failed: ${runner.bootError()}")
                    return@launch
                }
                _phase.value = SessionPhase.RUNNING
                runner.start()
            } catch (e: Exception) {
                Log.e(TAG, "VM session failed", e)
            } finally {
                stopSession()
            }
        }
    }

    override fun onUart(b: Byte) {
    }

    override fun onState(state: Int) {
        if (state == DdVm.HALTED || state == DdVm.ERROR) {
            scope.launch { stopSession() }
        }
    }

    private fun attachVmSurface(surface: android.view.Surface?) {
        ddvm?.setSurface(surface)
    }

    private fun pumpVmFrame() {
        ddvm?.pumpFrame()
    }

    private fun vmPointer(x: Int, y: Int, buttons: Int) {
        ddvm?.pointer(x, y, buttons)
    }

    private fun stopSession() {
        synchronized(stopLock) {
            destroySession()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    private fun destroySession() {
        sessionJob?.cancel()
        sessionJob = null
        ddvmThread?.let { t ->
            try { t.join(2000) } catch (_: Exception) {}
        }
        ddvmThread = null
        ddvm?.stop()
        vm?.kill()
        x11?.stopDisplay()
        releaseWakeLock()
        _phase.value = SessionPhase.IDLE
        _runningSystemId.value = null
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketLinux::Session").apply {
                setReferenceCounted(false)
            }
        }
        wakeLock?.acquire()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun startForegroundNotification(system: InstalledSystem) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_DESKTOP, true)
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, LinuxSessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification =
            NotificationCompat.Builder(this, PocketLinuxApp.CHANNEL_SESSION)
                .setContentTitle(getString(R.string.session_notification_title, system.name))
                .setContentText(getString(R.string.session_notification_text))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setOngoing(true)
                .setContentIntent(contentIntent)
                .addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    getString(R.string.session_stop),
                    stopIntent
                )
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        const val PREFS = "pocketlinux_settings"
        const val KEY_DISPLAY_DPI = "display_dpi"
        const val KEY_LAST_SYSTEM = "last_system_id"

        const val ACTION_START = "dev.pocketlinux.action.START"
        const val ACTION_STOP = "dev.pocketlinux.action.STOP"
        const val EXTRA_SYSTEM_ID = "system_id"
        private const val TAG = "LinuxSessionService"

        private val _phase = MutableStateFlow(SessionPhase.IDLE)
        val phase: StateFlow<SessionPhase> = _phase.asStateFlow()

        private val _runningSystemId = MutableStateFlow<String?>(null)
        val runningSystemId: StateFlow<String?> = _runningSystemId.asStateFlow()

        private val _failure = MutableStateFlow<String?>(null)
        val failure: StateFlow<String?> = _failure.asStateFlow()

        private val _displayConfig = MutableStateFlow<DisplayConfigManager.DisplayConfig?>(null)
        val displayConfig: StateFlow<DisplayConfigManager.DisplayConfig?> = _displayConfig.asStateFlow()

        private val _sessionLog = MutableStateFlow("")
        val sessionLog: StateFlow<String> = _sessionLog.asStateFlow()

        fun clearFailure() {
            _failure.value = null
        }

        fun publishDisplay(config: DisplayConfigManager.DisplayConfig) {
            _displayConfig.value = config
        }

        fun start(context: Context, systemId: String) {
            context.startForegroundService(
                Intent(context, LinuxSessionService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_SYSTEM_ID, systemId)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, LinuxSessionService::class.java).setAction(ACTION_STOP)
            )
        }

        fun attachVmSurfaceStatic(surface: android.view.Surface?) {
            instance?.attachVmSurface(surface)
        }

        fun pumpVmFrameStatic() {
            instance?.pumpVmFrame()
        }

        fun vmPointerStatic(x: Int, y: Int, buttons: Int) {
            instance?.vmPointer(x, y, buttons)
        }

        @Volatile private var instance: LinuxSessionService? = null
    }
}

enum class SessionPhase { IDLE, STARTING, RUNNING, STOPPING }
