package dev.pocketlinux.x11

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

@Composable
fun X11DesktopView(
    modifier: Modifier = Modifier,
    onFirstFrame: (() -> Unit)? = null,
    onSurfaceViewReady: ((X11SurfaceView) -> Unit)? = null
) {
    var surfaceView by remember { mutableStateOf<X11SurfaceView?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {

                    surfaceView?.setBackgroundMode(true)
                }
                Lifecycle.Event.ON_START -> {

                    surfaceView?.setBackgroundMode(false)
                    surfaceView?.reattach()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            surfaceView?.release()
        }
    }

    AndroidView(
        factory = { ctx ->
            X11SurfaceView(ctx).also { view ->
                view.onFirstFrameReady = onFirstFrame
                surfaceView = view
                onSurfaceViewReady?.invoke(view)
            }
        },
        modifier = modifier.fillMaxSize(),
        update = { view ->
            view.onFirstFrameReady = onFirstFrame
        }
    )
}
