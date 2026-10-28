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
import dev.pocketlinux.core.InstanceConfigStore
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
import kotlinx.coroutines.flow.collect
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
    private var thermalGovernor: dev.pocketlinux.x11.ThermalGovernor? = null
    private var x11WatchJob: Job? = null
    private var virglServer: dev.pocketlinux.core.VirglServer? = null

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
            val system = last?.let { Registry.get(this).get(it) }
            if (system != null) {
                startForegroundNotification(system)
                startSession(system)
            } else {
                // startForegroundService was called — we must enter the
                // foreground before stopping or Android 12+ crashes the app.
                startForegroundNotification(null)
                stopSession()
            }
            return START_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                // A STOP intent may arrive via startForegroundService on some
                // paths; satisfy the foreground contract before tearing down.
                startForegroundNotification(null)
                stopSession()
            }
            ACTION_START -> {
                val systemId = intent.getStringExtra(EXTRA_SYSTEM_ID)
                val system = systemId?.let { Registry.get(this).get(it) }
                if (system == null) {
                    startForegroundNotification(null)
                    stopSession()
                    return START_NOT_STICKY
                }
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
        // Tear the previous session down completely before spawning a new
        // one: cancelling the job alone leaves the old proot alive (waitFor
        // is not cancellable), and its late `finally` would stop the NEW
        // session. destroySession kills the guest and nulls sessionJob.
        if (_phase.value != SessionPhase.IDLE || sessionJob != null) {
            destroySession()
        }
        _failure.value = null
        _phase.value = SessionPhase.STARTING
        _runningSystemId.value = system.id
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_SYSTEM, system.id).apply()
        Registry.get(this).update(system.copy(lastUsedAt = System.currentTimeMillis()))
        acquireWakeLock()

        if (system.backend == InstalledSystem.BACKEND_VM) {
            startVmSession(system)
        } else {
            startProotSession(system)
        }
    }

    /** Display resolution for this session: per-instance mode first, global
     *  DPI override second. */
    private fun resolveDisplayConfig(
        icfg: dev.pocketlinux.core.InstanceConfig
    ): DisplayConfigManager.DisplayConfig {
        val dcm = DisplayConfigManager(this)
        var config = when (icfg.displayMode) {
            dev.pocketlinux.core.InstanceConfig.DISPLAY_NATIVE ->
                dcm.getNativeDisplayMetrics().copy(scaleFactor = 1f)
            dev.pocketlinux.core.InstanceConfig.DISPLAY_CUSTOM ->
                if (icfg.displayWidth > 0 && icfg.displayHeight > 0) {
                    DisplayConfigManager.DisplayConfig(
                        width = icfg.displayWidth,
                        height = icfg.displayHeight,
                        dpi = icfg.displayDpi.takeIf { it > 0 } ?: 144,
                        scaleFactor = 1f
                    )
                } else dcm.getAutoDisplayConfig()
            else -> dcm.getAutoDisplayConfig()
        }
        val dpi = icfg.displayDpi.takeIf { it > 0 }
            ?: dev.pocketlinux.core.AppSettings.displayDpi(this).takeIf { it > 0 }
        if (dpi != null && icfg.displayMode != dev.pocketlinux.core.InstanceConfig.DISPLAY_CUSTOM) {
            config = config.copy(dpi = dpi)
        }
        return config
    }

    private fun startProotSession(system: InstalledSystem) {
        lateinit var job: Job
        job = scope.launch {
            try {
                val icfg = InstanceConfigStore.get(this@LinuxSessionService, system.id)
                val config = resolveDisplayConfig(icfg)

                // Must be set before the X display starts: LorieView reads it
                // when pushing the screen geometry. 1 is a 1:1 framebuffer.
                dev.pocketlinux.x11.X11NativeRenderer.renderScale = config.scaleFactor
                thermalGovernor = dev.pocketlinux.x11.ThermalGovernor(this@LinuxSessionService)
                    .also { it.start(config.scaleFactor) }

                // The socket dir must exist before proot starts (it is the
                // bind target). The guest waits for the X0 node inside
                // start-desktop.sh, so display bring-up (binder + native
                // init + socket bind) overlaps the proot spawn instead of
                // serializing behind it.
                val x11UnixDir = File(cacheDir, ".X11-unix").apply { mkdirs() }
                val binds = x11?.getBindMounts().orEmpty().toMutableList()
                if (binds.none { it.contains(".X11-unix") }) {
                    binds.add("--bind=${x11UnixDir.absolutePath}:/tmp/.X11-unix")
                }

                // GPU acceleration: start the virgl server before the guest so
                // its Mesa virgl driver can connect. Failure is non-fatal — the
                // launcher script falls back to llvmpipe when the socket is absent.
                var gpuActive = false
                if (icfg.gpuAccel) {
                    val virgl = dev.pocketlinux.core.VirglServer(this@LinuxSessionService)
                    virglServer = virgl
                    gpuActive = virgl.start()
                    if (gpuActive) {
                        Log.i(TAG, "GPU accel: virgl server active")
                    } else {
                        Log.i(TAG, "GPU accel unavailable — using software rendering")
                    }
                }

                startWhenDisplayReady(
                    startDisplay = {
                        x11?.startDisplayWithSocket(0)
                            ?: Result.failure(IllegalStateException("X11 display manager unavailable"))
                    },
                    startSession = {
                        val code = vm?.start(
                            system, icfg, config, binds,
                            gpuActive = gpuActive,
                            virglGuestSocket = virglServer?.guestSocketPath ?: "/tmp/.virgl_test"
                        ) ?: -1
                        if (code != 0) {
                            // Spawn failure (-1) or the guest exited non-zero:
                            // surface it instead of publishing a dead session.
                            throw IllegalStateException("guest exited with code $code")
                        }
                    },
                    commitSession = { publishRunningDisplay() },
                    abortSession = { cause ->
                        vm?.kill()
                        _failure.value = cause.message?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.desktop_display_failed)
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "proot session failed", e)
                if (_failure.value == null) {
                    _failure.value = e.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.desktop_failed)
                }
            } finally {
                // Only tear down if this job still owns the session — a
                // superseded job must not stop the session that replaced it.
                if (sessionJob === job || sessionJob == null) {
                    stopSession()
                }
            }
        }
        sessionJob = job
    }

    /** X socket is up and the guest has been spawned. A first framebuffer
     *  is still the UI's job — this only publishes the session handoff. */
    private fun publishRunningDisplay() {
        _phase.value = SessionPhase.RUNNING
        x11WatchJob?.cancel()
        val displayManager = x11
        x11WatchJob = scope.launch {
            if (displayManager == null) return@launch
            displayManager.serverProcess.state.collect { s ->
                if (s == dev.pocketlinux.x11.X11ServerProcess.ServerState.STOPPED &&
                    _phase.value == SessionPhase.RUNNING
                ) {
                    // Every guest X client dies with the server. Restarting
                    // just the display would publish an empty desktop as
                    // RUNNING — end the session with a visible error instead.
                    Log.e(TAG, "X server died mid-session; ending session")
                    _failure.value = getString(R.string.desktop_display_failed)
                    stopSession()
                }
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

    /**
     * Freeze the guest while nothing can see it (app backgrounded / screen
     * off) and thaw it on return. The partial wakelock is dropped while
     * suspended so the device can actually deep-sleep — keeping it held
     * would drain the battery for a session nobody is looking at.
     */
    fun setSessionSuspended(suspend: Boolean) {
        vm?.setSuspended(suspend)
        wakeLock?.let { wl ->
            if (suspend) {
                if (wl.isHeld) wl.release()
            } else if (!wl.isHeld) {
                wl.acquire()
            }
        }
    }

    private fun stopSession() {
        destroySession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun destroySession() {
        // STOPPING first: the x11 watcher only reacts while RUNNING, and our
        // own stopDisplay() flips the server state to DISCONNECTED below.
        _phase.value = SessionPhase.STOPPING
        x11WatchJob?.cancel()
        x11WatchJob = null
        sessionJob?.cancel()
        sessionJob = null
        thermalGovernor?.stop()
        thermalGovernor = null
        ddvmThread?.let { t ->
            try { t.join(2000) } catch (_: Exception) {}
        }
        ddvmThread = null
        ddvm?.stop()
        vm?.kill()
        virglServer?.stop()
        virglServer = null
        x11?.stopDisplay()
        releaseWakeLock()
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_LAST_SYSTEM).apply()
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

    private fun startForegroundNotification(system: InstalledSystem?) {
        val intent = Intent(this, MainActivity::class.java).apply {
            // CLEAR_TASK wiped the running desktop from the back stack —
            // tapping the notification must return to the live session.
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
                .setContentTitle(
                    getString(R.string.session_notification_title, system?.name ?: getString(R.string.app_name))
                )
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

        fun setSessionSuspendedStatic(suspend: Boolean) {
            instance?.setSessionSuspended(suspend)
        }

        @Volatile private var instance: LinuxSessionService? = null
    }
}

enum class SessionPhase { IDLE, STARTING, RUNNING, STOPPING }
