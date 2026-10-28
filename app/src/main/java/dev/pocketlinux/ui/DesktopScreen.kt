package dev.pocketlinux.ui

import android.app.Activity
import android.content.Context
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import android.content.res.Configuration
import dev.pocketlinux.R
import dev.pocketlinux.core.DisplayConfigManager
import dev.pocketlinux.core.InstalledSystem
import dev.pocketlinux.core.Registry
import dev.pocketlinux.service.LinuxSessionService
import dev.pocketlinux.service.SessionPhase
import dev.pocketlinux.x11.FloatingToolbar
import dev.pocketlinux.x11.TouchMode
import dev.pocketlinux.x11.X11SurfaceView
import kotlinx.coroutines.delay

@Composable
fun DesktopScreen(systemId: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val phase by LinuxSessionService.phase.collectAsState()
    val failure by LinuxSessionService.failure.collectAsState()
    val display by LinuxSessionService.displayConfig.collectAsState()
    val sessionLog by LinuxSessionService.sessionLog.collectAsState()
    val system = remember(systemId) { Registry.get(context).get(systemId) }
    val vmBackend = system?.backend == InstalledSystem.BACKEND_VM
    var surfaceView by remember { mutableStateOf<X11SurfaceView?>(null) }
    var firstFrame by remember { mutableStateOf(false) }
    var trackpadMode by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var ctrlHeld by remember { mutableStateOf(false) }
    var altHeld by remember { mutableStateOf(false) }
    var sawStart by remember { mutableStateOf(phase != SessionPhase.IDLE) }
    val orientation = LocalConfiguration.current.orientation

    fun releaseModifiers() {
        if (ctrlHeld) surfaceView?.sendKey(KEY_CTRL, false)
        if (altHeld) surfaceView?.sendKey(KEY_ALT, false)
        ctrlHeld = false
        altHeld = false
    }

    fun stopAndExit() {
        releaseModifiers()
        LinuxSessionService.clearFailure()
        LinuxSessionService.stop(context)
        onExit()
    }

    BackHandler {
        releaseModifiers()
        onExit()
    }

    LaunchedEffect(orientation, display?.dpi) {
        val current = LinuxSessionService.displayConfig.value ?: return@LaunchedEffect
        val adjusted = DisplayConfigManager(context).adjustForOrientation(
            current,
            orientation == Configuration.ORIENTATION_LANDSCAPE
        )
        if (adjusted.width != current.width || adjusted.height != current.height) {
            LinuxSessionService.publishDisplay(adjusted)
        }
    }

    LaunchedEffect(phase) {
        if (phase == SessionPhase.STARTING || phase == SessionPhase.RUNNING) sawStart = true
    }
    LaunchedEffect(controlsVisible, firstFrame) {
        if (controlsVisible && firstFrame) {
            delay(4000)
            controlsVisible = false
        }
    }

    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, view) }
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            controller?.hide(WindowInsetsCompat.Type.systemBars())
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onDispose {
            if (window != null) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                WindowCompat.setDecorFitsSystemWindows(window, true)
            }
        }
    }

    val showFailure = phase == SessionPhase.IDLE && sawStart
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (vmBackend) {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                LinuxSessionService.attachVmSurfaceStatic(holder.surface)
                            }

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                LinuxSessionService.attachVmSurfaceStatic(holder.surface)
                                LinuxSessionService.pumpVmFrameStatic()
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                LinuxSessionService.attachVmSurfaceStatic(null)
                            }
                        })
                        setOnTouchListener { v, event ->
                            val w = v.width.coerceAtLeast(1)
                            val h = v.height.coerceAtLeast(1)
                            val bx = ((event.x / w) * 1280).toInt().coerceIn(0, 1279)
                            val by = ((event.y / h) * 720).toInt().coerceIn(0, 719)
                            val btn = if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN ||
                                event.actionMasked == android.view.MotionEvent.ACTION_MOVE) 1 else 0
                            LinuxSessionService.vmPointerStatic(bx, by, btn)
                            true
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            AndroidView(
                factory = { ctx ->
                    X11SurfaceView(ctx).apply {
                        onFirstFrameReady = { firstFrame = true }
                        surfaceView = this
                    }
                },
                update = { view ->
                    val cfg = display
                    if (cfg != null) view.setFramebuffer(cfg.width, cfg.height)
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (!firstFrame || showFailure) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!showFailure) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        stringResource(R.string.desktop_starting),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge
                    )
                    if (sessionLog.isNotBlank()) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            sessionLog,
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        )
                    }
                } else {
                    Text(
                        failure ?: stringResource(R.string.desktop_failed),
                        color = Color.White,
                        style = if (failure != null) {
                            MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        } else {
                            MaterialTheme.typography.bodyLarge
                        }
                    )
                    if (sessionLog.isNotBlank() && failure?.contains(sessionLog) != true) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            sessionLog,
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = {
                        firstFrame = false
                        sawStart = false
                        LinuxSessionService.start(context, systemId)
                    }) {
                        Text(stringResource(R.string.desktop_retry))
                    }
                    TextButton(onClick = { stopAndExit() }) {
                        Text(stringResource(R.string.back))
                    }
                }
            }
        }

        if (!vmBackend && firstFrame && !showFailure) {
            if (controlsVisible) {
                FloatingToolbar(
                    visible = true,
                    touchMode = if (trackpadMode) TouchMode.TRACKPAD else TouchMode.TOUCH,
                    ctrlHeld = ctrlHeld,
                    altHeld = altHeld,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 20.dp),
                    onToggleCtrl = {
                        controlsVisible = true
                        ctrlHeld = !ctrlHeld
                        surfaceView?.sendKey(KEY_CTRL, ctrlHeld)
                    },
                    onToggleAlt = {
                        controlsVisible = true
                        altHeld = !altHeld
                        surfaceView?.sendKey(KEY_ALT, altHeld)
                    },
                    onEsc = {
                        controlsVisible = true
                        surfaceView?.sendKey(KEY_ESC, true)
                        surfaceView?.sendKey(KEY_ESC, false)
                    },
                    onTab = {
                        controlsVisible = true
                        surfaceView?.sendKey(KEY_TAB, true)
                        surfaceView?.sendKey(KEY_TAB, false)
                    },
                    onToggleKeyboard = {
                        controlsVisible = true
                        surfaceView?.let { target ->
                            target.requestFocus()
                            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                            imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                        }
                    },
                    onToggleTouchMode = {
                        controlsVisible = true
                        trackpadMode = !trackpadMode
                        surfaceView?.touchHandler?.touchMode =
                            if (trackpadMode) TouchMode.TRACKPAD else TouchMode.TOUCH
                    },
                    onResetZoom = {
                        controlsVisible = true
                        surfaceView?.touchHandler?.resetTransform()
                    },
                    onStop = { stopAndExit() }
                )
            } else {
                TextButton(
                    onClick = { controlsVisible = true },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 8.dp, end = 8.dp)
                ) {
                    Text(stringResource(R.string.desktop_show_controls))
                }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, surfaceView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> if (vmBackend) {
                    LinuxSessionService.pumpVmFrameStatic()
                } else {
                    surfaceView?.reattach()
                }
                Lifecycle.Event.ON_PAUSE -> surfaceView?.setBackgroundMode(true)
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (ctrlHeld) surfaceView?.sendKey(KEY_CTRL, false)
            if (altHeld) surfaceView?.sendKey(KEY_ALT, false)
            if (!vmBackend) surfaceView?.release()
        }
    }
}

private const val KEY_CTRL = 0xFFE3
private const val KEY_ALT = 0xFFE9
private const val KEY_ESC = 0xFF1B
private const val KEY_TAB = 0xFF09
