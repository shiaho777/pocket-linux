package dev.pocketlinux.x11

import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

/**
 * Translates Android touch events into X11 pointer / scroll / key events
 * via [X11NativeRenderer].
 *
 * Gesture mapping:
 *  - Single-finger tap          → left click
 *  - Single-finger long-press   → right click
 *  - Single-finger drag         → mouse move + left-button drag
 *  - Two-finger vertical scroll → scroll wheel
 *  - Two-finger pinch           → view scale (does NOT send X11 events)
 *  - Three-finger horizontal swipe → Ctrl+Left / Ctrl+Right (virtual desktop switch)
 */
class X11TouchHandler(
    private val view: View,
    private val onScaleChange: ((Float) -> Unit)? = null
) {

    companion object {
        // X11 button constants
        private const val BUTTON_LEFT = 1
        private const val BUTTON_RIGHT = 3

        // nativeSendPointerEvent action constants
        private const val ACTION_MOVE = 0
        private const val ACTION_DOWN = 1
        private const val ACTION_UP = 2

        // Scroll thresholds
        private const val SCROLL_THRESHOLD = 10f
        // Three-finger swipe threshold in px
        private const val SWIPE_THRESHOLD = 100f
    }

    /** Current view scale factor (managed by pinch gesture). */
    var scaleFactor: Float = 1f
        private set

    /** Translate offset X (in view pixels) applied after scaling. */
    var translateX: Float = 0f
        private set

    /** Translate offset Y (in view pixels) applied after scaling. */
    var translateY: Float = 0f
        private set

    private var isDragging = false
    private var threeFingerStartX = 0f

    private val handler = Handler(Looper.getMainLooper())

    // ── Gesture detectors ───────────────────────────────────────────────

    private val gestureDetector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val (cx, cy) = viewToCompositor(e.x, e.y)
            sendPointer(ACTION_DOWN, cx, cy, BUTTON_LEFT)
            sendPointer(ACTION_UP, cx, cy, BUTTON_LEFT)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val (cx, cy) = viewToCompositor(e.x, e.y)
            sendPointer(ACTION_DOWN, cx, cy, BUTTON_RIGHT)
            sendPointer(ACTION_UP, cx, cy, BUTTON_RIGHT)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if ((e2.pointerCount) == 2) {
                // Two-finger scroll → wheel events
                if (abs(distanceY) > SCROLL_THRESHOLD) {
                    sendScroll(0f, -distanceY / 40f)
                }
                return true
            }
            // Single-finger drag → mouse move
            if (e2.pointerCount == 1) {
                val (cx, cy) = viewToCompositor(e2.x, e2.y)
                if (!isDragging) {
                    isDragging = true
                    sendPointer(ACTION_DOWN, cx, cy, BUTTON_LEFT)
                }
                sendPointer(ACTION_MOVE, cx, cy, BUTTON_LEFT)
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

    // ── Public API ──────────────────────────────────────────────────────

    /**
     * Must be called from [View.onTouchEvent].
     */
    fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    val (cx, cy) = viewToCompositor(event.x, event.y)
                    sendPointer(ACTION_UP, cx, cy, BUTTON_LEFT)
                    isDragging = false
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 3) {
                    threeFingerStartX = event.x
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount == 3) {
                    val deltaX = event.x - threeFingerStartX
                    if (abs(deltaX) > SWIPE_THRESHOLD) {
                        // Three-finger swipe → Ctrl+Arrow for virtual desktop switch
                        val arrowKeyCode = if (deltaX > 0) 114 else 113 // Right : Left (X11 keycodes)
                        sendKey(37, true)  // Ctrl down
                        sendKey(arrowKeyCode, true)
                        sendKey(arrowKeyCode, false)
                        sendKey(37, false) // Ctrl up
                    }
                }
            }
        }
        return true
    }

    /** Reset scale and translation to identity. */
    fun resetTransform() {
        scaleFactor = 1f
        translateX = 0f
        translateY = 0f
        onScaleChange?.invoke(scaleFactor)
    }

    // ── Coordinate helpers ──────────────────────────────────────────────

    /**
     * Converts Android view coordinates to X11 compositor coordinates,
     * accounting for current scale + translation.
     */
    private fun viewToCompositor(vx: Float, vy: Float): Pair<Float, Float> {
        val cx = (vx - translateX) / scaleFactor
        val cy = (vy - translateY) / scaleFactor
        return cx to cy
    }

    // ── JNI wrappers ────────────────────────────────────────────────────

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
