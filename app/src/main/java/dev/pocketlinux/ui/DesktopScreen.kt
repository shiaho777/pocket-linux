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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.pocketlinux.R
import dev.pocketlinux.service.LinuxSessionService
import dev.pocketlinux.service.SessionPhase
import dev.pocketlinux.x11.FloatingToolbar
import dev.pocketlinux.x11.TouchMode
import dev.pocketlinux.x11.X11SurfaceView

@Composable
fun DesktopScreen(systemId: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val phase by LinuxSessionService.phase.collectAsState()
    var surfaceView by remember { mutableStateOf<X11SurfaceView?>(null) }
    var firstFrame by remember { mutableStateOf(false) }
    var trackpadMode by remember { mutableStateOf(false) }

    fun stopAndExit() {
        LinuxSessionService.stop(context)
        onExit()
    }

    BackHandler { stopAndExit() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                X11SurfaceView(ctx).apply {
                    onFirstFrameReady = { firstFrame = true }
                    surfaceView = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )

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
                if (phase == SessionPhase.IDLE) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.desktop_failed),
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { stopAndExit() }) {
                        Text(stringResource(R.string.back))
                    }
                }
            }
        }

        FloatingToolbar(
            visible = true,
            touchMode = if (trackpadMode) TouchMode.TRACKPAD else TouchMode.TOUCH,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp),
            onToggleKeyboard = {
                surfaceView?.let { view ->
                    view.requestFocus()
                    val imm =
                        context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0)
                }
            },
            onToggleTouchMode = {
                trackpadMode = !trackpadMode
                surfaceView?.touchHandler?.touchMode =
                    if (trackpadMode) TouchMode.TRACKPAD else TouchMode.TOUCH
            },
            onResetZoom = { surfaceView?.touchHandler?.resetTransform() },
            onStop = { stopAndExit() }
        )
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, surfaceView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> surfaceView?.reattach()
                Lifecycle.Event.ON_PAUSE -> surfaceView?.setBackgroundMode(true)
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            surfaceView?.release()
        }
    }
}
