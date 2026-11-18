package dev.pocketlinux.x11

import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

enum class TouchMode { TOUCH, TRACKPAD }

class X11TouchHandler(
    private val view: View,
    private val onScaleChange: ((Float) -> Unit)? = null
) {

    /** True while a two-finger pinch has zoomed or panned the view. */
    var onTransformActive: ((Boolean) -> Unit)? = null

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

        // Trackpad cursor travels faster than the finger so the whole screen
        // stays reachable without lifting.
        private const val TRACKPAD_SPEED = 1.8f
    }

    var touchMode: TouchMode = TouchMode.TOUCH

    // Per-instance input tuning (PocketLinux InstanceConfig.input).
    var pointerSpeed: Float = 1f
    var scrollSpeed: Float = 1f
    var invertScroll: Boolean = false
    /** "longpress" (default) | "twofinger" — two-finger tap otherwise sends
     *  a middle click, which is how paste-by-selection works under X. */
    var rightClickTwoFinger: Boolean = false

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

    private var downTimeMs = 0L
    private var downX = 0f
    private var downY = 0f
    private var longPressFired = false
    private var multiTouchActive = false

    // Virtual cursor for TRACKPAD mode; -1 means "not placed yet".
    private var cursorX = -1f
    private var cursorY = -1f

    // Pointer prediction (~1 vsync ahead) — the same latency-compensation
    // mechanism native drawing/stylus apps use. record() every event,
    // predict() only ever feeds MOVE packets, so a mis-prediction can
    // wobble the cursor but can never move a click.
    private val predictor = runCatching {
        androidx.input.motionprediction.MotionEventPredictor.newInstance(view)
    }.getOrNull()

    // Last position actually put on the wire — sub-pixel duplicates are
    // pure socket chatter, everything else is real data and gets sent.
    private var lastSentX = Float.NaN
    private var lastSentY = Float.NaN

    private val tapTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()

    @Suppress("unused")
    private val handler = Handler(Looper.getMainLooper())

    init {
        view.pivotX = 0f
        view.pivotY = 0f
    }

    private val gestureDetector = GestureDetector(view.context, object : GestureDetector.SimpleOnGestureListener() {

        override fun onLongPress(e: MotionEvent) {
            if (rightClickTwoFinger) return
            longPressFired = true
            val (cx, cy) = clickPoint(e)
            // The finger already held the left button down. Release it
            // before the right click so the two don't stay combined.
            if (isDragging) {
                sendPointer(ACTION_UP, cx, cy, BUTTON_LEFT)
                isDragging = false
            }
            sendPointer(ACTION_DOWN, cx, cy, BUTTON_RIGHT)
            sendPointer(ACTION_UP, cx, cy, BUTTON_RIGHT)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e2.pointerCount == 2) {

                twoFingerScrolled = true
                if (scaleFactor > 1.01f) {
                    // Zoomed in: two-finger drag pans the view.
                    translateX = clampTranslate(translateX - distanceX, view.width)
                    translateY = clampTranslate(translateY - distanceY, view.height)
                    applyTransform()
                } else if (abs(distanceY) >= abs(distanceX)) {
                    // Natural touch scrolling: finger up (distanceY > 0)
                    // scrolls content down (positive dy), like a touchscreen.
                    if (abs(distanceY) > SCROLL_THRESHOLD)
                        sendScroll(0f, distanceY / 40f * scrollSpeed)
                } else {
                    if (abs(distanceX) > SCROLL_THRESHOLD)
                        sendScroll(distanceX / 40f * scrollSpeed, 0f)
                }
                return true
            }

            if (e2.pointerCount == 1) {
                if (touchMode == TouchMode.TRACKPAD) {
                    moveCursor(
                        -distanceX * TRACKPAD_SPEED * pointerSpeed,
                        -distanceY * TRACKPAD_SPEED * pointerSpeed
                    )
                }
                // Direct touch is sent from ACTION_MOVE, including the
                // samples before this slop callback. Sending them here too
                // would put every point on the wire twice.
                return true
            }
            return false
        }
    })

    private val scaleDetector = ScaleGestureDetector(view.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val newScale = (scaleFactor * detector.scaleFactor).coerceIn(0.5f, 3.0f)
            // Keep the local point under the focal point stationary:
            // t' = t + f * (s - s')
            val dx = detector.focusX * (scaleFactor - newScale)
            val dy = detector.focusY * (scaleFactor - newScale)
            scaleFactor = newScale
            translateX = clampTranslate(translateX + dx, view.width)
            translateY = clampTranslate(translateY + dy, view.height)
            applyTransform()
            onScaleChange?.invoke(scaleFactor)
            return true
        }
    })

    fun onTouchEvent(event: MotionEvent): Boolean {
        predictor?.record(event)

        // Stylus and mouse bypass the finger-gesture machinery entirely —
        // they have their own protocol events with pressure/tilt/buttons.
        when (event.getToolType(0)) {
            MotionEvent.TOOL_TYPE_STYLUS,
            MotionEvent.TOOL_TYPE_ERASER -> return onStylusEvent(event)
            MotionEvent.TOOL_TYPE_MOUSE -> return onMouseEvent(event)
        }

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downTimeMs = System.currentTimeMillis()
                downX = event.x
                downY = event.y
                longPressFired = false
                multiTouchActive = false
                // A two-finger tap sets this to swallow the trailing single
                // finger-up; a fresh gesture must never inherit it.
                consumeNextSingleTap = false
                // Direct touch is a mouse button at the finger, on the same
                // sample as the press. Waiting for slop or for finger-up
                // is the lag between the finger and the cursor grab.
                if (touchMode == TouchMode.TOUCH && event.pointerCount == 1) {
                    isDragging = true
                    sendPointer(ACTION_DOWN, event.x, event.y, BUTTON_LEFT)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!multiTouchActive &&
                    event.pointerCount == 1 && touchMode == TouchMode.TOUCH && isDragging) {
                    for (i in 0 until event.historySize) {
                        sendMove(event.getHistoricalX(0, i), event.getHistoricalY(0, i), BUTTON_LEFT)
                    }
                    sendMove(event.x, event.y, BUTTON_LEFT)
                    sendPredictedMove(BUTTON_LEFT)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    sendPointer(ACTION_UP, event.x, event.y, BUTTON_LEFT)
                    isDragging = false
                } else if (event.actionMasked == MotionEvent.ACTION_UP &&
                    !longPressFired &&
                    !multiTouchActive &&
                    event.pointerCount == 1
                ) {
                    if (consumeNextSingleTap) {
                        consumeNextSingleTap = false
                    } else if (System.currentTimeMillis() - downTimeMs < tapTimeoutMs) {
                        // Instant click on release: no waiting for the
                        // double-tap confirmation window.
                        val (cx, cy) = clickPointAt(downX, downY)
                        sendPointer(ACTION_DOWN, cx, cy, BUTTON_LEFT)
                        sendPointer(ACTION_UP, cx, cy, BUTTON_LEFT)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouchActive = true
                // The first finger holds the left button down. Release it
                // before any two-finger gesture — otherwise scroll drags a
                // selection and the two-finger click is a left+right chord.
                if (isDragging) {
                    sendPointer(ACTION_UP, downX, downY, BUTTON_LEFT)
                    isDragging = false
                }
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
                            val (cx, cy) = clickPoint(event)
                            val btn =
                                if (rightClickTwoFinger) BUTTON_RIGHT else BUTTON_MIDDLE
                            sendPointer(ACTION_DOWN, cx, cy, btn)
                            sendPointer(ACTION_UP, cx, cy, btn)
                            consumeNextSingleTap = true
                        }
                    }
                    3 -> {
                        val deltaX = event.x - threeFingerStartX
                        if (abs(deltaX) > SWIPE_THRESHOLD) {
                            val arrowKeySym = if (deltaX > 0) 0xFF53 else 0xFF51
                            sendKey(0xFFE3, true)
                            sendKey(arrowKeySym, true)
                            sendKey(arrowKeySym, false)
                            sendKey(0xFFE3, false)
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
        applyTransform()
        onScaleChange?.invoke(scaleFactor)
    }

    /**
     * Event coordinates delivered to onTouchEvent are already in view-local
     * space (Android applies the inverse of the view's transform), so they map
     * 1:1 to X11 screen coordinates. In TRACKPAD mode clicks land on the
     * virtual cursor instead of the finger position.
     */
    private fun clickPoint(e: MotionEvent): Pair<Float, Float> = clickPointAt(e.x, e.y)

    private fun clickPointAt(x: Float, y: Float): Pair<Float, Float> =
        if (touchMode == TouchMode.TRACKPAD && cursorX >= 0f) cursorX to cursorY
        else x to y

    private fun moveCursor(dx: Float, dy: Float) {
        if (cursorX < 0f) {
            cursorX = view.width / 2f
            cursorY = view.height / 2f
        }
        cursorX = (cursorX + dx).coerceIn(0f, view.width.toFloat())
        cursorY = (cursorY + dy).coerceIn(0f, view.height.toFloat())
        sendMove(cursorX, cursorY, 0)
    }

    private fun clampTranslate(t: Float, size: Int): Float {
        val limit = size - size * scaleFactor
        return t.coerceIn(minOf(0f, limit), maxOf(0f, limit))
    }

    private fun applyTransform() {
        view.scaleX = scaleFactor
        view.scaleY = scaleFactor
        view.translationX = translateX
        view.translationY = translateY
        val active = scaleFactor > 1.01f || scaleFactor < 0.99f ||
            translateX != 0f || translateY != 0f
        onTransformActive?.invoke(active)
    }

    private fun sendPointer(action: Int, x: Float, y: Float, button: Int) {
        if (X11NativeRenderer.isLoaded) {
            if (action == ACTION_DOWN) {
                // Position sync before a click must not be deduplicated —
                // otherwise a tap lands on a stale cursor position.
                X11NativeRenderer.nativeSendPointerEvent(ACTION_MOVE, x, y, 0)
            }
            X11NativeRenderer.nativeSendPointerEvent(action, x, y, button)
            lastSentX = x
            lastSentY = y
        }
    }

    /** Unthrottled MOVE sender: the sensor already rate-limits us, and the
     *  X server drains the socket per-wakeup, so the only thing worth
     *  filtering is literal noise — sub-pixel repeats that can't change a
     *  single output pixel. */
    private fun sendMove(x: Float, y: Float, button: Int) {
        val lx = lastSentX
        val ly = lastSentY
        if (!lx.isNaN() && abs(x - lx) < 0.5f && abs(y - ly) < 0.5f) return
        sendPointer(ACTION_MOVE, x, y, button)
    }

    /** One predicted position per delivered event compensates for the
     *  pipeline latency (batch→socket→X→frame) — roughly a vsync of lead.
     *  Clamped to the view so an overshoot can't emit out-of-range coords. */
    private fun sendPredictedMove(button: Int) {
        val p = predictor?.predict() ?: return
        try {
            sendMove(
                p.x.coerceIn(0f, view.width.toFloat()),
                p.y.coerceIn(0f, view.height.toFloat()),
                button
            )
        } finally {
            p.recycle()
        }
    }

    // ---- Stylus ----

    private fun onStylusEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until e.historySize) {
                    sendStylus(
                        e.getHistoricalX(0, i), e.getHistoricalY(0, i),
                        (e.getHistoricalAxisValue(MotionEvent.AXIS_PRESSURE, 0, i) * 255f).toInt(),
                        e
                    )
                }
                sendStylus(
                    e.x, e.y,
                    (e.getAxisValue(MotionEvent.AXIS_PRESSURE) * 255f).toInt(),
                    e
                )
            }
        }
        return true
    }

    private fun sendStylus(x: Float, y: Float, pressure: Int, e: MotionEvent) {
        X11NativeRenderer.nativeSendStylusEvent(
            x, y, pressure,
            Math.toDegrees(e.getAxisValue(MotionEvent.AXIS_TILT).toDouble()).toInt(),
            0,
            Math.toDegrees(e.getAxisValue(MotionEvent.AXIS_ORIENTATION).toDouble()).toInt(),
            e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or
                MotionEvent.BUTTON_STYLUS_SECONDARY),
            e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER
        )
    }

    // ---- External mouse ----

    private fun onMouseEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_BUTTON_PRESS -> {
                sendPointer(ACTION_DOWN, e.x, e.y, mouseButton(e))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.historySize) {
                    sendMove(e.getHistoricalX(0, i), e.getHistoricalY(0, i), 0)
                }
                sendMove(e.x, e.y, 0)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE -> {
                sendPointer(ACTION_UP, e.x, e.y, mouseButton(e))
            }
        }
        return true
    }

    private fun mouseButton(e: MotionEvent): Int {
        val state = if (e.actionButton != 0) e.actionButton else e.buttonState
        return when {
            state and MotionEvent.BUTTON_SECONDARY != 0 -> BUTTON_RIGHT
            state and MotionEvent.BUTTON_TERTIARY != 0 -> BUTTON_MIDDLE
            else -> BUTTON_LEFT
        }
    }

    /** Generic-motion stream: mouse hover, scroll wheel, stylus hover. */
    fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.source and android.view.InputDevice.SOURCE_CLASS_POINTER == 0) return false
        return when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> {
                if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS ||
                    e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER
                ) {
                    onStylusEvent(e)
                } else {
                    for (i in 0 until e.historySize) {
                        sendMove(e.getHistoricalX(0, i), e.getHistoricalY(0, i), 0)
                    }
                    sendMove(e.x, e.y, 0)
                }
                true
            }
            MotionEvent.ACTION_SCROLL -> {
                // Android AXIS_VSCROLL is positive for wheel-up; our sendScroll
                // convention is positive = scroll down — negate both axes.
                val v = -e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val h = -e.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (v != 0f || h != 0f) {
                    sendScroll(h, v)
                    true
                } else false
            }
            else -> false
        }
    }

    private fun sendScroll(dx: Float, dy: Float) {
        if (X11NativeRenderer.isLoaded) {
            val sign = if (invertScroll) -1f else 1f
            X11NativeRenderer.nativeSendScrollEvent(dx * sign, dy * sign)
        }
    }

    /**
     * Inject a key chord: modifier keysyms down in order, the rest down/up,
     * then modifiers up in reverse — the equivalent of UTM's "send key
     * combination" menu (Ctrl+Alt+Del & friends).
     */
    fun sendKeyCombo(vararg keySyms: Int) {
        if (keySyms.isEmpty()) return
        val mods = keySyms.dropLast(1)
        mods.forEach { sendKey(it, true) }
        sendKey(keySyms.last(), true)
        sendKey(keySyms.last(), false)
        mods.asReversed().forEach { sendKey(it, false) }
    }

    private fun sendKey(keyCode: Int, down: Boolean) {
        if (X11NativeRenderer.isLoaded) {
            X11NativeRenderer.nativeSendKeyEvent(keyCode, down)
        }
    }
}
