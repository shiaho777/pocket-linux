package dev.pocketlinux.x11

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.x11.CmdEntryPoint
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "LorieDesktopView"

@Composable
fun LorieDesktopView(
    modifier: Modifier = Modifier,
    onSurfaceReady: (() -> Unit)? = null,
    onFirstFrame: (() -> Unit)? = null,
    onSurfaceViewReady: ((X11SurfaceView) -> Unit)? = null
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val surfaceReadyCb by rememberUpdatedState(onSurfaceReady)
    val firstFrameCb by rememberUpdatedState(onFirstFrame)
    val surfaceViewReadyCb by rememberUpdatedState(onSurfaceViewReady)

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            if (!CmdEntryPoint.isLoaded) {
                runCatching {
                    System.loadLibrary("Xlorie")
                    CmdEntryPoint.isLoaded = true
                    Log.i(TAG, "libXlorie loaded in UI process")
                }.onFailure {
                    Log.e(TAG, "load libXlorie failed: ${it.message}", it)
                }
            }

            val root = FrameLayout(ctx)
            root.setBackgroundColor(android.graphics.Color.parseColor("#1A5FB4"))
            root.clipChildren = false
            root.clipToPadding = false
            root.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )

            val transformHost = FrameLayout(ctx)
            transformHost.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            transformHost.clipChildren = false
            transformHost.clipToPadding = false
            val surface = X11SurfaceView(ctx)
            surface.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            transformHost.addView(surface)
            surface.setTransformHost(transformHost)
            root.addView(transformHost)
            surfaceViewReadyCb?.invoke(surface)

            val host = DesktopHost(root, surface, mainHandler, surfaceReadyCb, firstFrameCb)
            root.tag = host
            host.start()
            root
        },
        update = { root ->
            (root.tag as? DesktopHost)?.pulse()
        }
    )

    DisposableEffect(Unit) {
        onDispose { }
    }
}

private class DesktopHost(
    private val root: FrameLayout,
    private val surface: X11SurfaceView,
    private val mainHandler: Handler,
    private val surfaceReadyCb: (() -> Unit)?,
    private val firstFrameCb: (() -> Unit)?
) {
    private val started = AtomicBoolean(false)
    private val nativeAttached = AtomicBoolean(false)
    private val firstFrameSent = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        attachExecutor.execute { tryAttach("start") }
        mainHandler.postDelayed({ attachExecutor.execute { tryAttach("retry-1000") } }, 1000)
        mainHandler.postDelayed({ attachExecutor.execute { tryAttach("retry-3000") } }, 3000)
        mainHandler.postDelayed({ pollFirstFrame() }, 400)
    }

    fun pulse() {
        pollFirstFrame()
    }

    private fun pollFirstFrame() {
        if (firstFrameSent.get()) return
        if (X11NativeRenderer.isLoaded && X11NativeRenderer.nativeHasFirstFrame()) {
            if (firstFrameSent.compareAndSet(false, true)) {
                Log.i(TAG, "native first frame ready")
                surfaceReadyCb?.invoke()
                firstFrameCb?.invoke()
            }
            return
        }
        mainHandler.postDelayed({ pollFirstFrame() }, 200)
    }

    private fun targetFps(ctx: Context): Int {
        return try {
            val display: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ctx.display
            } else {
                @Suppress("DEPRECATION")
                (ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
            }
            var peak = display?.refreshRate ?: 60f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && display != null) {
                for (mode in display.supportedModes) {
                    if (mode.refreshRate > peak) peak = mode.refreshRate
                }
            }
            val snapped = when {
                peak >= 150f -> 165
                peak >= 130f -> 144
                peak >= 100f -> 120
                peak >= 75f -> 90
                peak >= 45f -> 60
                else -> 30
            }
            snapped.coerceAtMost((peak + 0.5f).toInt().coerceAtLeast(30))
        } catch (_: Throwable) {
            60
        }
    }

    private fun tryAttach(reason: String) {
        if (nativeAttached.get()) {
            Log.i(TAG, "already native-attached reason=$reason")
            return
        }
        try {
            val ctx = root.context.applicationContext
            if (!X11ConnectionClient.ensureBound(ctx)) {
                Log.w(TAG, "remote X11 not bound reason=$reason")
                return
            }
            if (!X11NativeRenderer.isLoaded) {
                Log.w(TAG, "x11-renderer not loaded reason=$reason")
                return
            }
            if (!X11NativeRenderer.nativeInit(ctx.cacheDir.absolutePath, 0)) {
                Log.w(TAG, "nativeInit failed reason=$reason")
            }
            val pfd = X11ConnectionClient.getXConnection(ctx) ?: run {
                Log.w(TAG, "getXConnection null reason=$reason")
                return
            }
            val fd = pfd.detachFd()
            val ok = X11NativeRenderer.nativeAttachConnectionFd(fd)
            Log.i(TAG, "nativeAttach fd=$fd ok=$ok reason=$reason")
            if (!ok) {
                runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
                return
            }
            nativeAttached.set(true)
            mainHandler.post {
                var ww = root.width
                var hh = root.height
                if (ww <= 1 || hh <= 1) {
                    ww = surface.width
                    hh = surface.height
                }
                if (ww <= 1 || hh <= 1) {
                    val dm = ctx.resources.displayMetrics
                    ww = dm.widthPixels
                    hh = dm.heightPixels
                }
                if (ww < hh) {
                    val tmp = ww
                    ww = hh
                    hh = tmp
                }
                ww = ww and 1.inv()
                hh = hh and 1.inv()
                val fps = targetFps(ctx)
                runCatching {
                    X11NativeRenderer.nativeSetScreenSizeFps(ww, hh, fps)
                }.onFailure {
                    Log.w(TAG, "setScreenSizeFps failed: ${it.message}")
                }
                Log.i(TAG, "requested geometry ${ww}x${hh}@${fps}")
                surfaceReadyCb?.invoke()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "attach failed reason=$reason: ${t.message}", t)
        }
    }
}

private val attachExecutor = Executors.newSingleThreadExecutor()
