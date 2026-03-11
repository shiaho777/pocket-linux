package dev.pocketlinux.x11

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView

private const val TAG = "X11SurfaceView"

/**
 * A [SurfaceView] that displays frames rendered by the embedded X11 compositor
 * via [X11NativeRenderer].
 *
 * Lifecycle:
 *  1. `surfaceCreated`  → attaches the surface to the native compositor
 *  2. `surfaceChanged`  → updates the surface dimensions
 *  3. Each vsync         → calls [X11NativeRenderer.nativeRenderFrame]
 *  4. `surfaceDestroyed` → detaches the surface
 *
 * Touch input is handled externally (Phase 3) via [onTouchEvent] overrides.
 */
class X11SurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback, Choreographer.FrameCallback {

    /** Whether the view is actively rendering frames. */
    var isRendering: Boolean = false
        private set

    /** Listener notified when the first X11 frame has been composited. */
    var onFirstFrameReady: (() -> Unit)? = null

    /** Touch-to-X11 input handler. */
    val touchHandler = X11TouchHandler(this)

    private var firstFrameReported = false
    private var surfaceReady = false
    private val handler = Handler(Looper.getMainLooper())

    // ── Phase 6: pause/resume frame cache + background throttling ───────

    /** Last captured frame, shown immediately on reattach to avoid black flash. */
    private var cachedFrame: Bitmap? = null

    /**
     * When `true` the view is in the background and the frame loop runs at
     * ~1 fps instead of vsync. Call [setBackgroundMode] to toggle.
     */
    private var backgroundMode = false
    private var lastBackgroundFrameNanos = 0L
    private companion object {
        /** Minimum interval between frames in background mode (~1 fps). */
        const val BG_FRAME_INTERVAL_NS = 1_000_000_000L
    }

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return touchHandler.onTouchEvent(event)
    }

    // ── SurfaceHolder.Callback ──────────────────────────────────────────

    override fun surfaceCreated(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceCreated")
        surfaceReady = true

        // Immediately blit cached frame so user never sees a black flash
        cachedFrame?.let { bmp ->
            try {
                val canvas = holder.lockCanvas()
                if (canvas != null) {
                    canvas.drawBitmap(bmp, 0f, 0f, null)
                    holder.unlockCanvasAndPost(canvas)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to draw cached frame", e)
            }
        }

        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)
            startRendering()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.d(TAG, "surfaceChanged ${width}x${height}")
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceDestroyed")
        // Capture last frame before destroying the surface
        captureFrame()
        surfaceReady = false
        stopRendering()
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeDetachSurface()
        }
    }

    // ── Frame loop ──────────────────────────────────────────────────────

    private fun startRendering() {
        if (isRendering) return
        isRendering = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopRendering() {
        isRendering = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isRendering || !surfaceReady) return

        // In background mode, throttle to ~1 fps
        if (backgroundMode) {
            if (frameTimeNanos - lastBackgroundFrameNanos < BG_FRAME_INTERVAL_NS) {
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            lastBackgroundFrameNanos = frameTimeNanos
        }

        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeRenderFrame()

            // Check first-frame notification
            if (!firstFrameReported && X11NativeRenderer.nativeHasFirstFrame()) {
                firstFrameReported = true
                handler.post { onFirstFrameReady?.invoke() }
            }
        }
        // Schedule next frame
        Choreographer.getInstance().postFrameCallback(this)
    }

    // ── Public API ──────────────────────────────────────────────────────

    /** Re-attach to a running compositor after coming back from background. */
    fun reattach() {
        if (surfaceReady && X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)
            startRendering()
        }
    }

    /**
     * Toggle background mode. When enabled, the frame loop throttles to
     * ~1 fps to save CPU/battery while the app is not visible.
     */
    fun setBackgroundMode(enabled: Boolean) {
        backgroundMode = enabled
        if (!enabled) {
            lastBackgroundFrameNanos = 0L
        }
        Log.d(TAG, "Background mode: $enabled")
    }

    fun release() {
        stopRendering()
        cachedFrame?.recycle()
        cachedFrame = null
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeDetachSurface()
        }
    }

    // ── Internal ─────────────────────────────────────────────────────────

    /**
     * Capture the current surface content into [cachedFrame].
     * Uses [PixelCopy] on API 24+ which is our minSdk.
     */
    private fun captureFrame() {
        if (!surfaceReady) return
        try {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val success = android.view.PixelCopy.request(
                this, bmp, { copyResult ->
                    if (copyResult == android.view.PixelCopy.SUCCESS) {
                        cachedFrame?.recycle()
                        cachedFrame = bmp
                        Log.d(TAG, "Frame cached ${bmp.width}x${bmp.height}")
                    } else {
                        bmp.recycle()
                        Log.w(TAG, "PixelCopy failed: $copyResult")
                    }
                }, handler
            )
        } catch (e: Exception) {
            Log.w(TAG, "captureFrame failed", e)
        }
    }
}
