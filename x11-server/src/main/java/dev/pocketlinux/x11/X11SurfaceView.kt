package dev.pocketlinux.x11

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

private const val TAG = "X11SurfaceView"

class X11SurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback, Choreographer.FrameCallback {

    var isRendering: Boolean = false
        private set

    var onFirstFrameReady: (() -> Unit)? = null

    /** Fired when a pinch zoom or pan starts or returns to the normal view. */
    var onZoomActive: ((Boolean) -> Unit)? = null

    val touchHandler = X11TouchHandler(this)

    private var firstFrameReported = false
    private var surfaceReady = false
    private var lorieHookedView: com.termux.x11.LorieView? = null
    private val handler = Handler(Looper.getMainLooper())
    // Named so stopRendering can cancel a pending wake — an anonymous
    // postDelayed survived stop/start cycles and spawned parallel frame
    // callback chains (one more per background/foreground round-trip).
    private val lorieHeartbeat = Runnable {
        if (isRendering && surfaceReady) {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private var cachedFrame: Bitmap? = null
    private var savedDisplayModeId = -1

    private var backgroundMode = false
    private var lastBackgroundFrameNanos = 0L

    private var thermalFrameSkip = 0
    private var thermalSkipCounter = 0

    private companion object {

        const val BG_FRAME_INTERVAL_NS = 1_000_000_000L
        const val LORIE_HEARTBEAT_MS = 1000L
    }

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        touchHandler.onTransformActive = { active -> onZoomActive?.invoke(active) }

        holder.setFormat(PixelFormat.RGBX_8888)

        // Deliver each input sample as it arrives instead of waiting for
        // the vsync batch — the same mechanism drawing apps use to cut
        // ~4-8ms of input latency. Scoped to pointer-class sources so
        // nothing else is unbatched. History forwarding in the touch
        // handler still covers whatever batching remains.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                requestUnbufferedDispatch(
                    android.view.InputDevice.SOURCE_TOUCHSCREEN or
                        android.view.InputDevice.SOURCE_MOUSE or
                        android.view.InputDevice.SOURCE_STYLUS or
                        android.view.InputDevice.SOURCE_TOUCHPAD
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return touchHandler.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return touchHandler.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!X11NativeRenderer.isLoaded) return super.onKeyDown(keyCode, event)

        if (event.repeatCount > 0) return true
        val keySym = resolveKeySymForPhysicalKey(keyCode, event) ?: return super.onKeyDown(keyCode, event)
        X11NativeRenderer.nativeSendKeyEvent(keySym, true)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!X11NativeRenderer.isLoaded) return super.onKeyUp(keyCode, event)
        val keySym = resolveKeySymForPhysicalKey(keyCode, event) ?: return super.onKeyUp(keyCode, event)
        X11NativeRenderer.nativeSendKeyEvent(keySym, false)
        return true
    }

    private fun resolveKeySymForPhysicalKey(keyCode: Int, event: KeyEvent): Int? {

        androidKeyCodeToX11KeySymInternal(keyCode)?.let { return it }

        val unicode = event.getUnicodeChar(0)
        if (unicode > 0) {
            return if (unicode <= 0xFF) unicode else (0x01000000 or unicode)
        }
        return null
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // TYPE_CLASS_TEXT + NO_SUGGESTIONS: some IMEs (notably Gboard in
        // collapsed/voice mode) render only a minimal strip for TYPE_NULL.
        outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return X11ImeInputConnection(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceCreated")
        surfaceReady = true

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
            // ~9.5MB held only for the recreate transition — free it once
            // the new surface shows the last frame.
            bmp.recycle()
            cachedFrame = null
        }

        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)

            val deviceDpi = context.resources.displayMetrics.densityDpi
            X11NativeRenderer.nativeSetDpi(deviceDpi)
            startRendering()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Vote for the panel's fastest mode, not the current one —
                // Android parks apps at 60Hz unless they ask for more, and
                // FIXED_SOURCE is wrong here: that's for content producing
                // exactly at the declared rate (video), while our frames are
                // damage-driven bursts. DEFAULT is the "we'd like this rate"
                // compatibility mode.
                val peak = peakRefreshRate()
                runCatching {
                    holder.surface.setFrameRate(
                        peak, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                }
            }
            requestPeakDisplayMode()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.d(TAG, "surfaceChanged ${width}x${height}")
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)

            val deviceDpi = context.resources.displayMetrics.densityDpi
            X11NativeRenderer.nativeSetDpi(deviceDpi)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceDestroyed")

        captureFrame()
        surfaceReady = false
        stopRendering()
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeDetachSurface()
        }
    }

    /** Panel's fastest supported refresh at the current resolution. */
    private fun peakRefreshRate(): Float {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display
        } else {
            null
        } ?: run {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE)
                as? android.hardware.display.DisplayManager
            dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        } ?: return 60f
        var peak = display.refreshRate
        display.supportedModes?.forEach {
            if (it.refreshRate > peak) peak = it.refreshRate
        }
        return if (peak > 0f) peak else 60f
    }

    /** Window-level vote for the panel's fastest refresh mode. Surface
     *  setFrameRate is a hint some OEM builds ignore (and it needs API 30);
     *  preferredDisplayModeId exists since API 23 and forces the real mode
     *  switch while our window is focused. */
    private fun requestPeakDisplayMode() {
        val activity = findActivity() ?: return
        val window = activity.window ?: return
        val display = activity.windowManager.defaultDisplay ?: return
        val current = display.mode ?: return
        val best = display.supportedModes
            ?.filter {
                it.physicalWidth == current.physicalWidth &&
                    it.physicalHeight == current.physicalHeight
            }
            ?.maxByOrNull { it.refreshRate } ?: return
        if (best.modeId == current.modeId) return
        val lp = window.attributes
        if (lp.preferredDisplayModeId != best.modeId) {
            savedDisplayModeId = lp.preferredDisplayModeId
            lp.preferredDisplayModeId = best.modeId
            window.attributes = lp
            Log.i(TAG, "preferredDisplayModeId -> ${best.modeId} (${best.refreshRate}Hz)")
        }
    }

    private fun restoreDisplayMode() {
        val saved = savedDisplayModeId
        savedDisplayModeId = -1
        if (saved < 0) return
        val activity = findActivity() ?: return
        val lp = activity.window.attributes
        lp.preferredDisplayModeId = saved
        activity.window.attributes = lp
    }

    private fun findActivity(): android.app.Activity? {
        var ctx = context
        while (ctx is android.content.ContextWrapper) {
            if (ctx is android.app.Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        restoreDisplayMode()
    }

    private fun startRendering() {
        if (isRendering) return
        isRendering = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopRendering() {
        isRendering = false
        Choreographer.getInstance().removeFrameCallback(this)
        handler.removeCallbacks(lorieHeartbeat)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isRendering || !surfaceReady) return

        if (backgroundMode) {
            if (frameTimeNanos - lastBackgroundFrameNanos < BG_FRAME_INTERVAL_NS) {
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            lastBackgroundFrameNanos = frameTimeNanos
        }

        if (thermalFrameSkip > 0 && !backgroundMode) {
            if (thermalSkipCounter < thermalFrameSkip) {
                thermalSkipCounter++
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            thermalSkipCounter = 0
        }

        val lv = X11NativeRenderer.lorieView
        if (lv != null) {
            // libXlorie's client renders itself on its own looper thread; the
            // vsync loop is only needed to hook the first-frame signal once.
            // After that, wake ~1/s so a swapped lorieView (new session) is
            // still picked up without a 60Hz no-op callback storm.
            if (lorieHookedView !== lv) {
                lorieHookedView = lv
                firstFrameReported = false
                lv.setFirstFrameCallback {
                    if (!firstFrameReported) {
                        firstFrameReported = true
                        handler.post { onFirstFrameReady?.invoke() }
                    }
                }
                if (surfaceReady) {
                    X11NativeRenderer.nativeSetSurface(holder.surface, width, height)
                }
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                handler.removeCallbacks(lorieHeartbeat)
                handler.postDelayed(lorieHeartbeat, LORIE_HEARTBEAT_MS)
            }
            return
        }

        if (X11NativeRenderer.isLoaded) {

            val shouldRender = !firstFrameReported ||
                               X11NativeRenderer.nativeIsFramePending()
            if (shouldRender) {
                X11NativeRenderer.nativeRenderFrame()

                if (!firstFrameReported && X11NativeRenderer.nativeHasFirstFrame()) {
                    firstFrameReported = true
                    handler.post { onFirstFrameReady?.invoke() }
                }
            }
        }

        Choreographer.getInstance().postFrameCallback(this)
    }

    fun reattach() {
        if (surfaceReady && X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)
            startRendering()
        }
    }

    fun setBackgroundMode(enabled: Boolean) {
        backgroundMode = enabled
        X11NativeRenderer.backgrounded = enabled
        if (!enabled) {
            lastBackgroundFrameNanos = 0L
        }
        // The guest keeps producing frames nobody can see while we are in the
        // background. The framerate field of sendWindowChange is the server's
        // production cap — 2fps keeps the session warm for ~3% of the cost.
        if (X11NativeRenderer.nativeActive) {
            X11NativeRenderer.setNativeFrameRate(if (enabled) 2 else 0)
        } else {
            runCatching {
                X11NativeRenderer.lorieView?.setFrameRateOverride(if (enabled) 2 else 0)
            }
        }
        Log.d(TAG, "Background mode: $enabled")
    }

    fun setThermalFrameSkip(skipCount: Int) {
        thermalFrameSkip = skipCount
        thermalSkipCounter = 0

        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetFrameSkip(skipCount)
        }
        Log.d(TAG, "Thermal frame skip: $skipCount (effective ~${60 / (skipCount + 1)}fps)")
    }

    fun release() {
        stopRendering()
        cachedFrame?.recycle()
        cachedFrame = null
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeDetachSurface()
        }
    }

    private fun captureFrame() {
        if (!surfaceReady) return
        try {
            // Reuse the previous cached bitmap — a fresh ~9MB ARGB_8888
            // allocation on every backgrounding is needless GC churn.
            val reusable = cachedFrame
            val bmp = if (reusable != null && !reusable.isRecycled &&
                reusable.width == width && reusable.height == height
            ) {
                reusable
            } else {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }

            android.view.PixelCopy.request(
                this, bmp, { copyResult ->
                    if (copyResult == android.view.PixelCopy.SUCCESS) {
                        cachedFrame = bmp
                        Log.d(TAG, "Frame cached ${bmp.width}x${bmp.height}")
                    } else {
                        if (bmp !== cachedFrame) bmp.recycle()
                        Log.w(TAG, "PixelCopy failed: $copyResult")
                    }
                }, handler
            )
        } catch (e: Exception) {
            Log.w(TAG, "captureFrame failed", e)
        }
    }
}
