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

    val touchHandler = X11TouchHandler(this)

    private var firstFrameReported = false
    private var surfaceReady = false
    private val handler = Handler(Looper.getMainLooper())

    private var cachedFrame: Bitmap? = null

    private var backgroundMode = false
    private var lastBackgroundFrameNanos = 0L

    private var thermalFrameSkip = 0
    private var thermalSkipCounter = 0

    private companion object {

        const val BG_FRAME_INTERVAL_NS = 1_000_000_000L
    }

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true

        holder.setFormat(PixelFormat.RGBX_8888)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return touchHandler.onTouchEvent(event)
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
        outAttrs.inputType = android.text.InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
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
        }

        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSetSurface(holder.surface, width, height)

            val deviceDpi = context.resources.displayMetrics.densityDpi
            X11NativeRenderer.nativeSetDpi(deviceDpi)
            startRendering()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val refreshRate = context.display?.refreshRate ?: 60f

                val compat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE else 0
                runCatching { holder.surface.setFrameRate(refreshRate, compat) }
            }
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
        if (!enabled) {
            lastBackgroundFrameNanos = 0L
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
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

            android.view.PixelCopy.request(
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
