package dev.pocketlinux.x11

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot

enum class TouchMode { TOUCH, TRACKPAD }

class X11TouchHandler(
    private val view: View
) {
    var touchMode: TouchMode = TouchMode.TOUCH
    var frameWidth: Int = 1280
    var frameHeight: Int = 720
    var mapToFramebuffer: (Float, Float) -> Pair<Float, Float> = { x, y -> x to y }
    var onTransform: (scale: Float, panX: Float, panY: Float) -> Unit = { _, _, _ -> }

    var scaleFactor: Float = 1f
        private set
    var panX: Float = 0f
        private set
    var panY: Float = 0f
        private set

    private val direct = DirectTouchModel()
    private val handler = Handler(Looper.getMainLooper())
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

    private var pressed = false
    private var moved = false
    private var longPressed = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorReady = false
    private var scrollLastX = 0f
    private var scrollLastY = 0f
    private var scrolling = false

    private val longPress = Runnable {
        if (touchMode == TouchMode.TOUCH) {
            if (direct.longPress().isEmpty()) return@Runnable
            val (x, y) = mapToFramebuffer(lastX, lastY)
            sendPointer(ACTION_DOWN, x, y, BUTTON_RIGHT)
            sendPointer(ACTION_UP, x, y, BUTTON_RIGHT)
            pressed = false
            longPressed = true
            return@Runnable
        }
        if (!pressed || moved) return@Runnable
        sendPointer(ACTION_DOWN, cursorX, cursorY, BUTTON_RIGHT)
        sendPointer(ACTION_UP, cursorX, cursorY, BUTTON_RIGHT)
        pressed = false
        longPressed = true
    }

    private val scaleDetector = ScaleGestureDetector(
        view.context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1f, 4f)
                if (scaleFactor <= 1f) {
                    panX = 0f
                    panY = 0f
                }
                onTransform(scaleFactor, panX, panY)
                return true
            }
        }
    )

    fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount >= 2) {
            cancelPress()
            handleScroll(event)
            return true
        }
        scrolling = false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                moved = false
                longPressed = false
                if (touchMode == TouchMode.TRACKPAD) {
                    if (!cursorReady) {
                        cursorX = frameWidth / 2f
                        cursorY = frameHeight / 2f
                        cursorReady = true
                    }
                    pressed = true
                    handler.postDelayed(longPress, longPressMs)
                } else {
                    direct.down()
                    pressed = true
                    handler.postDelayed(longPress, longPressMs)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (!moved && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                    moved = true
                    if (touchMode == TouchMode.TOUCH) {
                        handler.removeCallbacks(longPress)
                        val (x, y) = mapToFramebuffer(downX, downY)
                        direct.movePastSlop().forEach { sendGesture(it, x, y) }
                    }
                }
                if (touchMode == TouchMode.TRACKPAD) {
                    cursorX = (cursorX + (event.x - lastX) * TRACKPAD_GAIN)
                        .coerceIn(0f, (frameWidth - 1).coerceAtLeast(0).toFloat())
                    cursorY = (cursorY + (event.y - lastY) * TRACKPAD_GAIN)
                        .coerceIn(0f, (frameHeight - 1).coerceAtLeast(0).toFloat())
                    sendPointer(ACTION_MOVE, cursorX, cursorY, 0)
                } else if (pressed) {
                    val (x, y) = mapToFramebuffer(event.x, event.y)
                    direct.drag().forEach { sendGesture(it, x, y) }
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                if (touchMode == TouchMode.TRACKPAD) {
                    if (!longPressed && !moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        sendPointer(ACTION_DOWN, cursorX, cursorY, BUTTON_LEFT)
                        sendPointer(ACTION_UP, cursorX, cursorY, BUTTON_LEFT)
                    }
                } else {
                    val (x, y) = mapToFramebuffer(event.x, event.y)
                    direct.up().forEach { sendGesture(it, x, y) }
                }
                pressed = false
            }
        }
        return true
    }

    fun resetTransform() {
        scaleFactor = 1f
        panX = 0f
        panY = 0f
        onTransform(1f, 0f, 0f)
    }

    private fun handleScroll(event: MotionEvent) {
        if (scaleDetector.isInProgress) return
        val cx = (event.getX(0) + event.getX(1)) / 2f
        val cy = (event.getY(0) + event.getY(1)) / 2f
        if (!scrolling || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            scrolling = true
            scrollLastX = cx
            scrollLastY = cy
            return
        }
        val dx = cx - scrollLastX
        val dy = cy - scrollLastY
        scrollLastX = cx
        scrollLastY = cy
        if (abs(dx) < 1f && abs(dy) < 1f) return
        if (scaleFactor > 1f) {
            panX += dx
            panY += dy
            onTransform(scaleFactor, panX, panY)
        } else if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSendScrollEvent(-dx / 40f, -dy / 40f)
        }
    }

    private fun cancelPress() {
        handler.removeCallbacks(longPress)
        if (touchMode == TouchMode.TOUCH) {
            val (x, y) = mapToFramebuffer(lastX, lastY)
            direct.cancel().forEach { sendGesture(it, x, y) }
        }
        pressed = false
    }

    private fun sendGesture(gesture: PointerGesture, x: Float, y: Float) {
        when (gesture) {
            PointerGesture.LEFT_DOWN -> sendPointer(ACTION_DOWN, x, y, BUTTON_LEFT)
            PointerGesture.LEFT_MOVE -> sendPointer(ACTION_MOVE, x, y, BUTTON_LEFT)
            PointerGesture.LEFT_UP -> sendPointer(ACTION_UP, x, y, BUTTON_LEFT)
            PointerGesture.LEFT_CLICK -> {
                sendPointer(ACTION_DOWN, x, y, BUTTON_LEFT)
                sendPointer(ACTION_UP, x, y, BUTTON_LEFT)
            }
            PointerGesture.RIGHT_CLICK -> {
                sendPointer(ACTION_DOWN, x, y, BUTTON_RIGHT)
                sendPointer(ACTION_UP, x, y, BUTTON_RIGHT)
            }
        }
    }

    private fun sendPointer(action: Int, x: Float, y: Float, button: Int) {
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSendPointerEvent(action, x, y, button)
        }
    }

    private companion object {
        const val BUTTON_LEFT = 1
        const val BUTTON_RIGHT = 3
        const val ACTION_MOVE = 0
        const val ACTION_DOWN = 1
        const val ACTION_UP = 2
        const val TRACKPAD_GAIN = 1.7f
    }
}
