package dev.pocketlinux.ui

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.pocketlinux.R
import dev.pocketlinux.core.InstanceConfig
import dev.pocketlinux.core.InstanceConfigStore
import dev.pocketlinux.core.InstalledSystem
import dev.pocketlinux.core.Registry
import dev.pocketlinux.service.LinuxSessionService
import dev.pocketlinux.service.SessionPhase
import dev.pocketlinux.x11.FloatingToolbar
import dev.pocketlinux.x11.TouchMode
import dev.pocketlinux.x11.X11SurfaceView

@Composable
fun DesktopScreen(systemId: String, onExit: () -> Unit, onOpenLogs: (String) -> Unit = {}) {
    val context = LocalContext.current
    val phase by LinuxSessionService.phase.collectAsState()
    val failure by LinuxSessionService.failure.collectAsState()
    val system = remember(systemId) { Registry.get(context).get(systemId) }
    val icfg = remember(systemId) { InstanceConfigStore.get(context, systemId) }
    val vmBackend = system?.backend == InstalledSystem.BACKEND_VM
    val freezeInBackground = icfg.backgroundPolicy != InstanceConfig.BG_KEEP_RUNNING
    var surfaceView by remember { mutableStateOf<X11SurfaceView?>(null) }
    var vmSurface by remember { mutableStateOf<SurfaceView?>(null) }
    var firstFrame by remember { mutableStateOf(false) }
    var trackpadMode by remember { mutableStateOf(false) }
    var zoomed by remember { mutableStateOf(false) }
    var startAbortVisible by remember { mutableStateOf(false) }

    // A hung boot looks identical to a slow one — after 20s without a first
    // frame, give the user a way out instead of an infinite spinner.
    LaunchedEffect(phase) {
        if (phase == SessionPhase.STARTING || phase == SessionPhase.RUNNING) {
            startAbortVisible = false
            kotlinx.coroutines.delay(20_000)
            if (!firstFrame) startAbortVisible = true
        } else {
            startAbortVisible = false
        }
    }

    fun stopAndExit() {
        LinuxSessionService.stop(context)
        onExit()
    }

    // Leave the session alive. Re-entering the card reattaches to the same
    // desktop instead of starting proot again. Freeze (SIGSTOP) when the
    // instance policy says so, so a paused session burns no guest CPU.
    fun pauseAndExit() {
        surfaceView?.setBackgroundMode(true)
        if (freezeInBackground) {
            LinuxSessionService.setSessionSuspendedStatic(true)
        }
        onExit()
    }

    // Full-bleed desktop: hide the status/nav bars while a session is up
    // and keep the screen awake — auto-sleep mid-session is a worse UX
    // than the manual-lock path that freezes the guest anyway.
    val rootView = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(vmBackend) {
        val activity = findActivity(context)
        val window = activity?.window
        val controller = window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, rootView)
        }
        if (!vmBackend) {
            controller?.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            rootView.keepScreenOn = true
        }
        onDispose {
            if (!vmBackend) {
                controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                rootView.keepScreenOn = false
            }
        }
    }

    // Coming back from the home card: thaw a paused guest and clear the
    // 2fps override the moment the surface exists again.
    LaunchedEffect(Unit) {
        if (!vmBackend) LinuxSessionService.setSessionSuspendedStatic(false)
    }
    LaunchedEffect(surfaceView) {
        if (!vmBackend) surfaceView?.setBackgroundMode(false)
    }

    // A visible IME owns the first BACK press — collapsing the keyboard
    // must not tear down the whole session.
    BackHandler {
        val view = surfaceView
        val imeVisible = view != null && androidx.core.view.ViewCompat
            .getRootWindowInsets(view)
            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
        if (imeVisible) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } else if (phase == SessionPhase.RUNNING || phase == SessionPhase.STARTING) {
            pauseAndExit()
        } else {
            onExit()
        }
    }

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
                        vmSurface = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            AndroidView(
                factory = { ctx ->
                    X11SurfaceView(ctx).apply {
                        touchHandler.pointerSpeed = icfg.pointerSpeed
                        touchHandler.scrollSpeed = icfg.scrollSpeed
                        touchHandler.invertScroll = icfg.invertScroll
                        touchHandler.rightClickTwoFinger =
                            icfg.rightClick == InstanceConfig.RIGHT_CLICK_TWO_FINGER
                        onFirstFrameReady = { firstFrame = true }
                        onZoomActive = { zoomed = it }
                        surfaceView = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (!firstFrame) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.desktop_starting),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge
                )
                val detail = failure
                if (detail != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        detail,
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall
                    )
                } else if (phase == SessionPhase.IDLE) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.desktop_failed),
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (phase == SessionPhase.IDLE || startAbortVisible) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { onOpenLogs(systemId) }) {
                        Text(stringResource(R.string.view_log))
                    }
                    TextButton(onClick = { stopAndExit() }) {
                        Text(stringResource(R.string.back))
                    }
                }
            }
        } else if (phase == SessionPhase.IDLE) {
            // The session died under us — don't leave the user staring at a
            // frozen framebuffer.
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    failure ?: stringResource(R.string.desktop_failed),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { onOpenLogs(systemId) }) {
                    Text(stringResource(R.string.view_log))
                }
                TextButton(onClick = { stopAndExit() }) {
                    Text(stringResource(R.string.back))
                }
            }
        }

        if (!vmBackend) {
        FloatingToolbar(
            visible = true,
            touchMode = if (trackpadMode) TouchMode.TRACKPAD else TouchMode.TOUCH,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp),
            onToggleKeyboard = {
                surfaceView?.let { view ->
                    val imm =
                        context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    val imeVisible = androidx.core.view.ViewCompat
                        .getRootWindowInsets(view)
                        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
                    if (imeVisible) {
                        imm.hideSoftInputFromWindow(view.windowToken, 0)
                    } else {
                        view.isFocusableInTouchMode = true
                        view.requestFocusFromTouch()
                        view.postDelayed(
                            { imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT) },
                            50
                        )
                    }
                }
            },
            onToggleTouchMode = {
                trackpadMode = !trackpadMode
                surfaceView?.touchHandler?.touchMode =
                    if (trackpadMode) TouchMode.TRACKPAD else TouchMode.TOUCH
            },
            onSendKeys = { keys -> surfaceView?.touchHandler?.sendKeyCombo(*keys) },
            showResetZoom = zoomed,
            onResetZoom = { surfaceView?.touchHandler?.resetTransform() },
            onMinimize = { pauseAndExit() },
            onStop = { stopAndExit() }
        )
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
                // Freeze the whole guest when nothing can see it (screen
                // off / app switched): ~0 guest CPU, instant resume. The
                // "keep running" policy skips the freeze for users who want
                // background compute at the cost of battery.
                Lifecycle.Event.ON_STOP -> if (!vmBackend) {
                    surfaceView?.setBackgroundMode(true)
                    if (freezeInBackground) {
                        LinuxSessionService.setSessionSuspendedStatic(true)
                    }
                }
                Lifecycle.Event.ON_START -> if (!vmBackend) {
                    LinuxSessionService.setSessionSuspendedStatic(false)
                    surfaceView?.setBackgroundMode(false)
                    surfaceView?.reattach()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (!vmBackend) {
                // Leaving the desktop route while the session keeps running
                // (minimize) — idle the guest until re-entry reattaches.
                surfaceView?.setBackgroundMode(true)
                surfaceView?.release()
            }
        }
    }
}

private fun findActivity(context: Context): android.app.Activity? {
    var c = context
    while (c is android.content.ContextWrapper) {
        if (c is android.app.Activity) return c
        c = c.baseContext
    }
    return null
}
