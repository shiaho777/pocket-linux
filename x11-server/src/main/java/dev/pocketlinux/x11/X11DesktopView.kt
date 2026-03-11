package dev.pocketlinux.x11

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Compose wrapper for [X11SurfaceView].
 *
 * Usage:
 * ```
 * X11DesktopView(
 *     modifier = Modifier.fillMaxSize(),
 *     onFirstFrame = { /* hide splash */ }
 * )
 * ```
 */
@Composable
fun X11DesktopView(
    modifier: Modifier = Modifier,
    onFirstFrame: (() -> Unit)? = null
) {
    var surfaceView by remember { mutableStateOf<X11SurfaceView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            surfaceView?.release()
        }
    }

    AndroidView(
        factory = { ctx ->
            X11SurfaceView(ctx).also { view ->
                view.onFirstFrameReady = onFirstFrame
                surfaceView = view
            }
        },
        modifier = modifier.fillMaxSize(),
        update = { view ->
            view.onFirstFrameReady = onFirstFrame
        }
    )
}
