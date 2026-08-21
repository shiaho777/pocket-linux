package dev.pocketlinux.x11

import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

enum class TouchMode { TOUCH, TRACKPAD }

class X11TouchHandler(
    private val view: View,
    private val onScaleChange: ((Float) -> Unit)? = null
) {

    companion object {
        private const val BUTTON_LEFT   = 1
        private const val BUTTON_MIDDLE = 2
        private const val BUTTON_RIGHT  = 3

        private const val ACTION_MOVE = 0
        private const val ACTION_DOWN = 1
        private const val ACTION_UP   = 2

        private const val SCROLL_THRESHOLD      = 10f
        private const val SWIPE_THRESHOLD       = 100f
        private const val TWO_FINGER_TAP_MAX_MS = 250L
    }

    var touchMode: TouchMode = TouchMode.TOUCH

    var scaleFactor: Float = 1f
        private set
    var translateX: Float = 0f
        private set
    var translateY: Float = 0f
        private set

    private var isDragging = false
    private var threeFingerStartX = 0f

    private var twoFingerTapStartMs = 0L
    private var twoFingerScrolled = false
    private var consumeNextSingleTap = false

    @Suppress("unused")
    private val handler = Handler(Looper.getMainLooper())

    private val gestureDetector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {

            if (consumeNextSingleTap) {
                consumeNextSingleTap = false
                return true
            }
            val cx = (e.x - translateX) / scaleFactor
            val cy = (e.y - translateY) / scaleFactor
            sendPointer(ACTION_DOWN, cx, cy, BUTTON_LEFT)
            sendPointer(ACTION_UP, cx, cy, BUTTON_LEFT)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val cx = (e.x - translateX) / scaleFactor
            val cy = (e.y - translateY) / scaleFactor
            sendPointer(ACTION_DOWN, cx, cy, BUTTON_RIGHT)
            sendPointer(ACTION_UP, cx, cy, BUTTON_RIGHT)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e2.pointerCount == 2) {

                twoFingerScrolled = true
                if (abs(distanceY) >= abs(distanceX)) {
                    if (abs(distanceY) > SCROLL_THRESHOLD) sendScroll(0f, -distanceY / 40f)
                } else {
                    if (abs(distanceX) > SCROLL_THRESHOLD) sendScroll(-distanceX / 40f, 0f)
                }
                return true
            }

            if (e2.pointerCount == 1) {
                val cx = (e2.x - translateX) / scaleFactor
                val cy = (e2.y - translateY) / scaleFactor
                if (touchMode == TouchMode.TRACKPAD) {

                    sendPointer(ACTION_MOVE, cx, cy, 0)
                } else {

                    if (!isDragging) {
                        isDragging = true
                        sendPointer(ACTION_DOWN, cx, cy, BUTTON_LEFT)
                    }
                    sendPointer(ACTION_MOVE, cx, cy, BUTTON_LEFT)
                }
                return true
            }
            return false
        }
    })

    private val scaleDetector = ScaleGestureDetector(view.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(0.5f, 3.0f)
            onScaleChange?.invoke(scaleFactor)
            return true
        }
    })

    fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    val cx = (event.x - translateX) / scaleFactor
                    val cy = (event.y - translateY) / scaleFactor
                    sendPointer(ACTION_UP, cx, cy, BUTTON_LEFT)
                    isDragging = false
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                when (event.pointerCount) {
                    2 -> {

                        twoFingerTapStartMs = System.currentTimeMillis()
                        twoFingerScrolled = false
                    }
                    3 -> threeFingerStartX = event.x
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                when (event.pointerCount) {
                    2 -> {

                        val elapsed = System.currentTimeMillis() - twoFingerTapStartMs
                        if (!twoFingerScrolled && elapsed < TWO_FINGER_TAP_MAX_MS) {
                            val cx = (event.x - translateX) / scaleFactor
                            val cy = (event.y - translateY) / scaleFactor
                            sendPointer(ACTION_DOWN, cx, cy, BUTTON_MIDDLE)
                            sendPointer(ACTION_UP, cx, cy, BUTTON_MIDDLE)
                            consumeNextSingleTap = true
                        }
                    }
                    3 -> {
                        val deltaX = event.x - threeFingerStartX
                        if (abs(deltaX) > SWIPE_THRESHOLD) {
                            val arrowKeyCode = if (deltaX > 0) 114 else 113
                            sendKey(37, true)
                            sendKey(arrowKeyCode, true)
                            sendKey(arrowKeyCode, false)
                            sendKey(37, false)
                        }
                    }
                }
            }
        }
        return true
    }

    fun resetTransform() {
        scaleFactor = 1f
        translateX = 0f
        translateY = 0f
        onScaleChange?.invoke(scaleFactor)
    }

    private fun sendPointer(action: Int, x: Float, y: Float, button: Int) {
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSendPointerEvent(action, x, y, button)
        }
    }

    private fun sendScroll(dx: Float, dy: Float) {
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSendScrollEvent(dx, dy)
        }
    }

    private fun sendKey(keyCode: Int, down: Boolean) {
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSendKeyEvent(keyCode, down)
        }
    }
}
