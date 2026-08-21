package dev.pocketlinux.ui.screens.session
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketlinux.R
import dev.pocketlinux.core.AudioBridgeManager
import dev.pocketlinux.core.ClipboardBridge
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.DisplayConfigManager
import dev.pocketlinux.core.GpuBridgeManager
import dev.pocketlinux.core.ProotRunner
import dev.pocketlinux.core.SceneBootstrapCoordinator
import dev.pocketlinux.core.SceneBootstrapTask
import dev.pocketlinux.core.SceneTaskPriority
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.DistroCatalog
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.model.SceneRuntimeStatus
import dev.pocketlinux.data.model.ScenePackCatalog
import dev.pocketlinux.data.model.SystemSceneRuntimeState
import dev.pocketlinux.data.repository.DistroRepository
import dev.pocketlinux.service.LinuxSessionService
import dev.pocketlinux.service.SessionState
import dev.pocketlinux.service.SessionTarget
import dev.pocketlinux.service.filterByExactTarget
import dev.pocketlinux.terminal.TerminalView
import dev.pocketlinux.terminal.TerminalSession
import android.view.inputmethod.InputMethodManager
import dev.pocketlinux.x11.FloatingToolbar
import dev.pocketlinux.x11.TouchMode
import dev.pocketlinux.x11.X11DesktopView
import dev.pocketlinux.x11.X11DisplayManager
import dev.pocketlinux.x11.X11SurfaceView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.ui.Alignment

private const val TAG = "SessionScreen"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(
    distroId: String,
    systemId: String? = null,

    appCommand: String? = null,
    onBackClick: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val repository = remember { DistroRepository(context) }

    val x11 = remember { X11DisplayManager(context) }
    val gpuBridge = remember { GpuBridgeManager(context) }
    val audioBridge = remember { AudioBridgeManager(context) }
    val gpuState by gpuBridge.state.collectAsState()
    val audioState by audioBridge.state.collectAsState()

    val prootRunner = remember { ProotRunner(context) }
    val displayConfigManager = remember { DisplayConfigManager(context) }
    val sceneBootstrapCoordinator = remember { SceneBootstrapCoordinator.getInstance(context) }

    var installedSystem by remember { mutableStateOf<InstalledSystem?>(null) }
    var selectedScenePackId by remember { mutableStateOf<String?>(null) }
    var sceneRuntimeState by remember { mutableStateOf<SystemSceneRuntimeState?>(null) }
    var sceneRefreshInFlight by remember { mutableStateOf(false) }
    LaunchedEffect(systemId) {
        if (systemId != null) {
            installedSystem = repository.getInstalledSystemOnce(systemId)

            repository.updateLastUsedTime(systemId)
        } else {

            installedSystem = repository.getInstalledSystemByDistroId(distroId)
        }
    }

    val effectiveSystemId = systemId ?: installedSystem?.id
    val systemDisplayName = installedSystem?.getDisplayName() ?: distroId
    val selectedScenePack = remember(selectedScenePackId) {
        ScenePackCatalog.getById(selectedScenePackId)
    }

    LaunchedEffect(effectiveSystemId) {
        val activeSystemId = effectiveSystemId
        if (activeSystemId == null) {
            selectedScenePackId = null
            sceneRuntimeState = null
            return@LaunchedEffect
        }
        selectedScenePackId = repository.getSystemSceneConfigOnce(activeSystemId)?.scenePackId
    }

    LaunchedEffect(effectiveSystemId) {
        val activeSystemId = effectiveSystemId ?: run {
            sceneRuntimeState = null
            return@LaunchedEffect
        }
        repository.getSystemSceneRuntimeState(activeSystemId).collect { runtimeState ->
            sceneRuntimeState = runtimeState
        }
    }

    val desktopEnv = installedSystem?.getDesktopEnvironment() ?: DesktopEnvironment.CLI
    val isGraphicalSession = desktopEnv != DesktopEnvironment.CLI
    val sceneQuickCommands = remember(selectedScenePackId, isGraphicalSession) {
        ScenePackCatalog.getQuickCommands(selectedScenePackId, isGraphicalSession)
    }
    val packageManager = remember(installedSystem, distroId) {
        installedSystem?.getDistro()?.packageManager ?: DistroCatalog.getById(distroId)?.packageManager
    }
    val sceneActionInFlight = sceneRefreshInFlight ||
        sceneRuntimeState?.status == SceneRuntimeStatus.INITIALIZING ||
        sceneRuntimeState?.status == SceneRuntimeStatus.QUEUED
    val sceneReady = sceneRuntimeState?.status == SceneRuntimeStatus.READY &&
        sceneRuntimeState?.scenePackId == selectedScenePackId
    val sceneMessage = sceneRuntimeState?.message

    val prootAvailable = remember {
        ProotRunner.isProotAvailable(context)
    }

    val rootfsDir = remember(distroId, effectiveSystemId) {
        Config.resolveRootfsDir(context, distroId, effectiveSystemId)
    }
    val rootfsValid = remember(distroId, effectiveSystemId) {
        if (!rootfsDir.exists()) {
            Log.d(TAG, "Rootfs dir does not exist: ${rootfsDir.absolutePath}")
            false
        } else {
            val usrDir = File(rootfsDir, "usr")
            val valid = usrDir.exists() && usrDir.isDirectory
            Log.d(TAG, "Rootfs valid: $valid (usr exists: ${usrDir.exists()})")
            valid
        }
    }

    val canStartProot = prootAvailable && rootfsValid

    var errorMessage by remember { mutableStateOf<String?>(null) }
    var serviceState by remember { mutableStateOf<SessionState>(SessionState.Stopped) }
    var serviceCollectorJob by remember { mutableStateOf<Job?>(null) }

    val effectiveAppCommand = appCommand?.takeIf { it.isNotBlank() }

    val sessionTarget = SessionTarget(distroId, effectiveSystemId, effectiveAppCommand)
    val targetServiceState = serviceState.filterByExactTarget(sessionTarget)

    val serviceActive =
        targetServiceState is SessionState.Running || targetServiceState is SessionState.Starting
    val serviceTransitioning =
        targetServiceState is SessionState.Starting || targetServiceState is SessionState.Stopping
    val serviceErrorMessage = (targetServiceState as? SessionState.Error)?.message
    val topErrorMessage = errorMessage?.takeIf { message ->
        !(isGraphicalSession && serviceErrorMessage != null && message == serviceErrorMessage)
    }

    val clipboardBridge = remember(distroId, effectiveSystemId, canStartProot) {
        if (canStartProot) {
            ClipboardBridge(context, prootRunner, distroId, effectiveSystemId)
        } else null
    }

    val displayConfig = remember { displayConfigManager.getAutoDisplayConfig() }
    val displayEnv = remember(displayConfig) { displayConfigManager.getEnvironment(displayConfig) }

    val session = remember(distroId, effectiveSystemId, canStartProot) {
        if (canStartProot) {

            val cmd = prootRunner.buildInteractiveShellCommand(
                distroId = distroId,
                systemId = effectiveSystemId,
                environment = x11.getX11Environment() + displayEnv
            )
            TerminalSession.create(
                shellPath = cmd.path,
                args = cmd.args,
                env = cmd.env,
                cwd = cmd.cwd
            )
        } else {

            val cwd = context.filesDir.absolutePath
            TerminalSession.create(
                shellPath = "/system/bin/sh",
                args = arrayOf(),
                env = mapOf(
                    "TERM" to "dumb",
                    "HOME" to cwd,
                    "PATH" to "/system/bin:/system/xbin"
                ),
                cwd = cwd
            )
        }
    }
    val screenState = session.emulator.screenState
    val latestServiceActive by rememberUpdatedState(serviceActive)
    val latestIsGraphicalSession by rememberUpdatedState(isGraphicalSession)

    val serviceConnection = remember {
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val localBinder = binder as? LinuxSessionService.LocalBinder ?: return
                val service = localBinder.getService()
                serviceCollectorJob?.cancel()
                serviceCollectorJob = scope.launch {
                    service.sessionState.collect { state ->
                        serviceState = state
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceCollectorJob?.cancel()
                serviceCollectorJob = null
                serviceState = SessionState.Stopped
            }
        }
    }

    DisposableEffect(context, serviceConnection, isGraphicalSession) {
        if (!isGraphicalSession) {
            serviceCollectorJob?.cancel()
            serviceCollectorJob = null
            serviceState = SessionState.Stopped
            onDispose { }
        } else {
            val bindIntent = Intent(context, LinuxSessionService::class.java)
            context.bindService(bindIntent, serviceConnection, Context.BIND_AUTO_CREATE)
            onDispose {
                serviceCollectorJob?.cancel()
                serviceCollectorJob = null
                runCatching { context.unbindService(serviceConnection) }
            }
        }
    }

    LaunchedEffect(targetServiceState) {
        if (targetServiceState is SessionState.Running) {
            errorMessage = null
        }
    }

    DisposableEffect(session) {
        onDispose {
            clipboardBridge?.stop()
            clipboardBridge?.destroy()
            scope.launch { session.terminate() }
            x11.stopDisplay()
            if (latestIsGraphicalSession && latestServiceActive) {
                context.startService(LinuxSessionService.createStopIntent(context, sessionTarget))
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, clipboardBridge) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP  -> clipboardBridge?.setPaused(true)
                Lifecycle.Event.ON_START -> clipboardBridge?.setPaused(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    var started by remember(session) { mutableStateOf(false) }
    var desktopStarted by remember(session) { mutableStateOf(false) }
    var desktopActionInFlight by remember(session) { mutableStateOf(false) }
    var terminalExpanded by remember { mutableStateOf(!isGraphicalSession) }
    var desktopFirstFrameReady by remember { mutableStateOf(false) }
    var toolbarVisible by remember { mutableStateOf(true) }
    var x11SurfaceView by remember { mutableStateOf<X11SurfaceView?>(null) }
    var touchMode by remember { mutableStateOf(TouchMode.TOUCH) }
    val inputMethodManager = remember(context) {
        context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager
    }
    val desktopActionIsStart = !serviceActive
    val desktopActionEnabled = !desktopActionInFlight && !serviceTransitioning && (serviceActive || canStartProot)
    val desktopActionLabel = when {
        desktopActionInFlight -> stringResource(R.string.session_action_processing)
        targetServiceState is SessionState.Starting -> stringResource(R.string.session_action_starting)
        targetServiceState is SessionState.Stopping -> stringResource(R.string.session_action_stopping)
        targetServiceState is SessionState.Error -> stringResource(R.string.session_action_retry_start)
        desktopActionIsStart -> stringResource(R.string.session_action_start_desktop)
        else -> stringResource(R.string.session_action_stop_desktop)
    }
    val desktopQuickActionLabel = when {
        desktopActionInFlight -> stringResource(R.string.session_action_processing)
        targetServiceState is SessionState.Starting ->
            stringResource(R.string.session_action_starting_desktop_env, desktopEnv.displayName)
        targetServiceState is SessionState.Stopping ->
            stringResource(R.string.session_action_stopping_desktop_env, desktopEnv.displayName)
        targetServiceState is SessionState.Error ->
            stringResource(R.string.session_action_retry_start_desktop_env, desktopEnv.displayName)
        desktopActionIsStart ->
            stringResource(R.string.session_action_start_desktop_env, desktopEnv.displayName)
        else -> stringResource(R.string.session_action_stop_desktop_env, desktopEnv.displayName)
    }

    suspend fun startDesktopSession() {
        if (desktopActionInFlight || serviceActive || !canStartProot || serviceTransitioning) {
            return
        }
        desktopActionInFlight = true
        errorMessage = null
        try {
            val x11Result = x11.startDisplayWithSocket(0, rootfsDir)
            if (x11Result.isFailure) {
                val x11Error = x11Result.exceptionOrNull()?.message
                    ?: context.getString(R.string.session_error_unknown)
                errorMessage = context.getString(R.string.session_error_x11_start_failed, x11Error)
                return
            }
            delay(2000)
            if (!serviceActive) {
                context.startService(
                    LinuxSessionService.createStartIntent(context, sessionTarget)
                )
            }
        } finally {
            desktopActionInFlight = false
        }
    }

    suspend fun refreshSceneStatus() {
        val packId = selectedScenePackId ?: run {
            val activeSystemId = effectiveSystemId
            if (activeSystemId != null) {
                repository.deleteSystemSceneRuntimeState(activeSystemId)
            }
            return
        }
        val activeSystemId = effectiveSystemId ?: run {
            return
        }
        if (!canStartProot) {
            return
        }
        sceneRefreshInFlight = true
        try {
            val markerPath = ScenePackCatalog.markerPath(packId)
            val exitCode = prootRunner.execute(
                distroId = distroId,
                systemId = activeSystemId,
                command = "test -f $markerPath"
            )
            if (exitCode == 0) {
                repository.saveSystemSceneRuntimeState(
                    SystemSceneRuntimeState(
                        systemId = activeSystemId,
                        scenePackId = packId,
                        status = SceneRuntimeStatus.READY,
                        progress = 100,
                        message = context.getString(R.string.scene_status_ready),
                        updatedAt = System.currentTimeMillis()
                    )
                )
            } else {
                repository.saveSystemSceneRuntimeState(
                    SystemSceneRuntimeState(
                        systemId = activeSystemId,
                        scenePackId = packId,
                        status = SceneRuntimeStatus.IDLE,
                        progress = 0,
                        message = context.getString(R.string.scene_status_not_ready),
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        } catch (e: Exception) {
            repository.saveSystemSceneRuntimeState(
                SystemSceneRuntimeState(
                    systemId = activeSystemId,
                    scenePackId = packId,
                    status = SceneRuntimeStatus.FAILED,
                    progress = 0,
                    message = context.getString(
                        R.string.scene_status_check_failed,
                        e.message ?: context.getString(R.string.session_error_unknown)
                    ),
                    updatedAt = System.currentTimeMillis()
                )
            )
        } finally {
            sceneRefreshInFlight = false
        }
    }

    suspend fun initializeScenePack() {
        val packId = selectedScenePackId ?: return
        val activeSystemId = effectiveSystemId ?: return
        val pm = packageManager ?: return
        if (sceneActionInFlight) return
        sceneBootstrapCoordinator.enqueue(
            SceneBootstrapTask(
                distroId = distroId,
                systemId = activeSystemId,
                scenePackId = packId,
                packageManager = pm,
                priority = SceneTaskPriority.INTERACTIVE
            )
        )
    }

    suspend fun cancelScenePackInitialization() {
        val activeSystemId = effectiveSystemId ?: return
        val cancelled = sceneBootstrapCoordinator.cancel(activeSystemId)
        if (!cancelled) {
            repository.saveSystemSceneRuntimeState(
                SystemSceneRuntimeState(
                    systemId = activeSystemId,
                    scenePackId = selectedScenePackId,
                    status = SceneRuntimeStatus.CANCELLED,
                    progress = 0,
                    message = context.getString(R.string.scene_status_cancelled),
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun stopDesktopSession() {
        if (desktopActionInFlight || !serviceActive || serviceTransitioning) {
            return
        }
        desktopActionInFlight = true
        try {
            x11.stopDisplay()
            if (serviceActive) {
                context.startService(LinuxSessionService.createStopIntent(context, sessionTarget))
            }
        } finally {
            desktopActionInFlight = false
        }
    }

    LaunchedEffect(session, prootAvailable, rootfsValid, rootfsDir, distroId) {
        if (!started) {
            val result = session.start()
            if (result.isFailure) {
                errorMessage = result.exceptionOrNull()?.message
                    ?: context.getString(R.string.session_error_start_failed)
            } else {

                clipboardBridge?.start()
            }
            if (!prootAvailable) {

                errorMessage = context.getString(R.string.session_error_runtime_not_installed)
            } else if (!rootfsValid) {

                errorMessage = context.getString(
                    R.string.session_error_system_not_installed_or_damaged,
                    distroId,
                    rootfsDir.absolutePath
                )
            }
            started = true
        }
    }

    LaunchedEffect(session, started, isGraphicalSession, canStartProot, rootfsDir, serviceActive, desktopActionInFlight) {
        if (started && isGraphicalSession && canStartProot && !desktopStarted && !serviceActive && !desktopActionInFlight) {
            desktopStarted = true
            startDesktopSession()
        }
    }

    LaunchedEffect(serviceActive, isGraphicalSession) {
        if (serviceActive && isGraphicalSession) {
            clipboardBridge?.start()
        } else {
            clipboardBridge?.stop()
        }
    }

    LaunchedEffect(selectedScenePackId, effectiveSystemId, canStartProot) {
        val activeSystemId = effectiveSystemId
        if (selectedScenePackId.isNullOrBlank() || activeSystemId == null || !canStartProot) {
            if (activeSystemId != null && selectedScenePackId.isNullOrBlank()) {
                repository.deleteSystemSceneRuntimeState(activeSystemId)
            }
            return@LaunchedEffect
        }
        refreshSceneStatus()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (isGraphicalSession)
                            stringResource(
                                R.string.session_title_graphical,
                                desktopEnv.displayName,
                                systemDisplayName
                            )
                        else
                            stringResource(R.string.session_title_terminal, systemDisplayName)
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.session_back)
                        )
                    }
                },
                actions = {

                    if (isGraphicalSession) {
                        TextButton(
                            enabled = desktopActionEnabled,
                            onClick = {
                                if (desktopActionIsStart) {
                                    scope.launch { startDesktopSession() }
                                } else {
                                    stopDesktopSession()
                                }
                            }
                        ) {
                            Icon(
                                if (desktopActionIsStart) Icons.Default.PlayArrow else Icons.Default.Stop,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(desktopActionLabel)
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {

            topErrorMessage?.let { msg ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    color = if (!canStartProot) MaterialTheme.colorScheme.tertiaryContainer
                           else MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        text = msg,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!canStartProot) MaterialTheme.colorScheme.onTertiaryContainer
                               else MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }

            if (isGraphicalSession) {
                val sessionStatusText = when (targetServiceState) {
                    SessionState.Stopped -> stringResource(R.string.session_status_stopped)
                    is SessionState.Starting -> stringResource(R.string.session_status_starting)
                    is SessionState.Running -> stringResource(R.string.session_status_running)
                    is SessionState.Stopping -> stringResource(R.string.session_status_stopping)
                    is SessionState.Error -> stringResource(R.string.session_status_error)
                }
                val statusActionLabel = when (targetServiceState) {
                    SessionState.Stopped ->
                        if (canStartProot) stringResource(R.string.session_action_start_desktop) else null
                    is SessionState.Error ->
                        if (canStartProot) stringResource(R.string.session_action_retry_start) else null
                    else -> null
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.small
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            text = sessionStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        val gpuLabel = when (gpuState) {
                            GpuBridgeManager.GpuState.RUNNING -> "GPU: 加速中"
                            GpuBridgeManager.GpuState.STARTING -> "GPU: 启动中…"
                            GpuBridgeManager.GpuState.ERROR -> "GPU: 错误"
                            GpuBridgeManager.GpuState.UNAVAILABLE -> "GPU: 未就绪"
                            GpuBridgeManager.GpuState.UNSUPPORTED -> "GPU: 设备不支持"
                            GpuBridgeManager.GpuState.STOPPED -> null
                        }
                        val audioLabel = when (audioState) {
                            AudioBridgeManager.AudioState.RUNNING -> "音频: 已连接"
                            AudioBridgeManager.AudioState.STARTING -> "音频: 启动中…"
                            AudioBridgeManager.AudioState.ERROR -> "音频: 错误"
                            AudioBridgeManager.AudioState.UNAVAILABLE -> "音频: 未就绪"
                            AudioBridgeManager.AudioState.STOPPED -> null
                        }
                        if (gpuLabel != null || audioLabel != null) {
                            Spacer(Modifier.height(4.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                gpuLabel?.let {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (gpuState == GpuBridgeManager.GpuState.ERROR)
                                            MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                audioLabel?.let {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (audioState == AudioBridgeManager.AudioState.ERROR)
                                            MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        serviceErrorMessage?.let { message ->
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        statusActionLabel?.let { label ->
                            Spacer(Modifier.height(6.dp))
                            TextButton(
                                enabled = desktopActionEnabled,
                                onClick = { scope.launch { startDesktopSession() } }
                            ) {
                                Text(label)
                            }
                        }
                    }
                }
            }

            selectedScenePack?.let { scenePack ->
                val sceneStatusText = when {
                    sceneRefreshInFlight -> stringResource(R.string.scene_status_checking)
                    sceneRuntimeState?.status == SceneRuntimeStatus.QUEUED ->
                        sceneRuntimeState?.message
                            ?: stringResource(R.string.scene_status_queued)
                    sceneRuntimeState?.status == SceneRuntimeStatus.INITIALIZING ->
                        stringResource(
                            R.string.scene_status_initializing_progress,
                            sceneRuntimeState?.progress ?: 0
                        )
                    sceneReady -> stringResource(R.string.scene_status_ready)
                    sceneRuntimeState?.status == SceneRuntimeStatus.FAILED ->
                        stringResource(R.string.scene_status_failed)
                    sceneRuntimeState?.status == SceneRuntimeStatus.CANCELLED ->
                        stringResource(R.string.scene_status_cancelled)
                    sceneRuntimeState?.status == SceneRuntimeStatus.IDLE ->
                        stringResource(R.string.scene_status_not_ready)
                    else -> stringResource(R.string.scene_status_unknown)
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            text = "${scenePack.iconEmoji} ${scenePack.name}",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = scenePack.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = sceneStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        if (sceneRuntimeState?.status == SceneRuntimeStatus.INITIALIZING) {
                            Spacer(Modifier.height(4.dp))
                            LinearProgressIndicator(
                                progress = { (sceneRuntimeState?.progress ?: 0) / 100f },
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        sceneMessage?.let { message ->
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        Row(
                            modifier = Modifier.padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val runtimeStatus = sceneRuntimeState?.status
                            val canInitialize = canStartProot && !sceneReady &&
                                runtimeStatus != SceneRuntimeStatus.INITIALIZING &&
                                runtimeStatus != SceneRuntimeStatus.QUEUED
                            val canCancel = runtimeStatus == SceneRuntimeStatus.INITIALIZING ||
                                runtimeStatus == SceneRuntimeStatus.QUEUED
                            if (canInitialize) {
                                TextButton(
                                    enabled = !sceneActionInFlight,
                                    onClick = { scope.launch { initializeScenePack() } }
                                ) {
                                    val actionLabel =
                                        if (runtimeStatus == SceneRuntimeStatus.FAILED)
                                            stringResource(R.string.scene_action_retry)
                                        else stringResource(R.string.scene_action_initialize)
                                    Text(actionLabel)
                                }
                            }
                            if (canStartProot && canCancel) {
                                TextButton(
                                    enabled = !sceneRefreshInFlight,
                                    onClick = { scope.launch { cancelScenePackInitialization() } }
                                ) {
                                    Text(stringResource(R.string.scene_action_cancel))
                                }
                            }
                            if (canStartProot) {
                                OutlinedButton(
                                    enabled = !sceneActionInFlight,
                                    onClick = { scope.launch { refreshSceneStatus() } }
                                ) {
                                    Text(stringResource(R.string.scene_action_refresh))
                                }
                            }
                        }
                    }
                }
            }

            if (isGraphicalSession) {

                Box(modifier = Modifier.weight(1f)) {
                    X11DesktopView(
                        modifier = Modifier.fillMaxSize(),
                        onFirstFrame = { desktopFirstFrameReady = true },
                        onSurfaceViewReady = { x11SurfaceView = it }
                    )

                    FloatingToolbar(
                        visible = toolbarVisible,
                        touchMode = touchMode,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 16.dp),
                        onToggleKeyboard = {
                            @Suppress("DEPRECATION")
                            inputMethodManager.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0)
                        },
                        onToggleTouchMode = {
                            touchMode = if (touchMode == TouchMode.TOUCH) TouchMode.TRACKPAD else TouchMode.TOUCH
                            x11SurfaceView?.touchHandler?.touchMode = touchMode
                        },
                        onResetZoom = {
                            x11SurfaceView?.touchHandler?.resetTransform()
                        },
                        onToggleTerminal = { terminalExpanded = !terminalExpanded }
                    )
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    onClick = { terminalExpanded = !terminalExpanded }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Terminal,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.session_title_terminal, "").trim(),
                            style = MaterialTheme.typography.labelMedium
                        )
                        Spacer(Modifier.weight(1f))
                        Icon(
                            if (terminalExpanded) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = terminalExpanded,
                    enter = expandVertically(),
                    exit = shrinkVertically()
                ) {
                    TerminalView(
                        screenState = screenState,
                        onInput = { text -> scope.launch { session.write(text) } },
                        modifier = Modifier.heightIn(min = 120.dp, max = 240.dp)
                    )
                }
            } else {

                TerminalView(
                    screenState = screenState,
                    onInput = { text -> scope.launch { session.write(text) } },
                    modifier = Modifier.weight(1f)
                )
            }

            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val send = { cmd: String -> scope.launch { session.write(cmd) } }
                item {
                    AssistChip(onClick = { send("ls\r") }, label = { Text("ls") })
                }
                item {
                    AssistChip(onClick = { send("pwd\r") }, label = { Text("pwd") })
                }
                items(sceneQuickCommands, key = { it.id }) { command ->
                    AssistChip(
                        onClick = { send("${command.command}\r") },
                        label = { Text(command.label) }
                    )
                }
                if (isGraphicalSession) {
                    item {

                        AssistChip(
                            onClick = { scope.launch { clipboardBridge?.syncNow() } },
                            label = { Text("剪贴板同步") },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.ContentPaste,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        )
                    }
                    item {

                        AssistChip(
                            enabled = desktopActionEnabled,
                            onClick = {
                                if (desktopActionIsStart) {
                                    scope.launch { startDesktopSession() }
                                } else {
                                    stopDesktopSession()
                                }
                            },
                            label = { Text(desktopQuickActionLabel) }
                        )
                    }
                } else {
                    item {
                        AssistChip(onClick = { send("echo \$DISPLAY\r") }, label = { Text("echo \$DISPLAY") })
                    }
                }
            }
        }
    }
}
