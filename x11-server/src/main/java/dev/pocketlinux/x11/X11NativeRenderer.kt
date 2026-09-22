package dev.pocketlinux.x11

import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import com.termux.x11.LorieView

object X11NativeRenderer {

    @JvmField var nativeRendererHandle: Long = 0L
    @JvmField var nativeConnectionHandle: Long = 0L

    @Volatile
    var isLoaded: Boolean = false
        private set

    /**
     * The version-matched lorie client living inside libXlorie. When set, it
     * owns the frame channel (socketpair from CmdEntryPoint.getXConnection)
     * and renders into whatever Surface we hand it via attachSurface.
     */
    /**
     * Ratio of X11 screen pixels to view pixels (0 < s <= 1). The guest
     * renders at this fraction of the surface size — llvmpipe pixel work
     * scales quadratically — and the EGL blit upscales the frame to fill the
     * view. Input coordinates are mapped back by dividing by the same scale.
     * Set by the app layer from DisplayConfigManager before display start.
     */
    @JvmField
    @Volatile
    var renderScale: Float = 1f

    /** True while the surface is backgrounded — ThermalGovernor leaves the
     *  ~2fps idle throttle alone in that state. */
    @Volatile
    var backgrounded: Boolean = false

    @Volatile
    var lorieView: LorieView? = null
        set(v) {
            field = v
            val s = currentSurface
            if (v != null && s != null) {
                runCatching { v.attachSurface(s, currentWidth, currentHeight) }
            }
        }

    @Volatile
    private var currentSurface: Surface? = null
    @Volatile
    private var currentWidth: Int = 0
    @Volatile
    private var currentHeight: Int = 0

    private var lastX = 0f
    private var lastY = 0f

    init {
        try {
            System.loadLibrary("x11-renderer")
            isLoaded = true
        } catch (_: UnsatisfiedLinkError) {

            isLoaded = false
        }
    }

    external fun nativeInit(connectionFd: Int): Boolean

    fun nativeSetSurface(surface: Surface?, width: Int, height: Int) {
        currentSurface = surface
        currentWidth = width
        currentHeight = height
        surface ?: return
        lorieView?.let { runCatching { it.attachSurface(surface, width, height) } }
    }

    fun nativeDetachSurface() {
        currentSurface = null
        lorieView?.let { runCatching { it.detachSurface() } }
    }

    external fun nativeDestroy()

    external fun nativeRenderFrame(): Boolean

    external fun nativeHasFirstFrame(): Boolean

    external fun nativeIsFramePending(): Boolean

    fun nativeSendPointerEvent(action: Int, x: Float, y: Float, button: Int) {
        val v = lorieView ?: return
        // View coordinates → X11 screen coordinates when rendering scaled.
        // The X screen is smaller than the view (xW = viewW * s), so view
        // pixels map onto X pixels by multiplying with the scale.
        val s = renderScale
        val sx = if (s > 0f && s != 1f) x * s else x
        val sy = if (s > 0f && s != 1f) y * s else y
        lastX = sx
        lastY = sy
        runCatching {
            when (action) {
                0 -> v.sendMouseEvent(sx, sy, 0, false, false)
                1 -> v.sendMouseEvent(sx, sy, button, true, false)
                2 -> v.sendMouseEvent(sx, sy, button, false, false)
            }
        }
    }

    fun nativeSendStylusEvent(
        x: Float, y: Float, pressure: Int, tiltX: Int, tiltY: Int,
        orientation: Int, buttons: Int, eraser: Boolean
    ) {
        val v = lorieView ?: return
        val s = renderScale
        val sx = if (s > 0f && s != 1f) x * s else x
        val sy = if (s > 0f && s != 1f) y * s else y
        runCatching {
            v.sendStylusEvent(sx, sy, pressure, tiltX, tiltY, orientation, buttons, eraser, false)
        }
    }

    fun nativeSendScrollEvent(deltaX: Float, deltaY: Float) {
        val v = lorieView ?: return
        // InputStub: SCROLL_UP=5 SCROLL_DOWN=6 SCROLL_LEFT=7 SCROLL_RIGHT=8
        val btn = if (deltaY != 0f) (if (deltaY > 0) 6 else 5)
                  else (if (deltaX > 0) 8 else 7)
        runCatching {
            v.sendMouseEvent(lastX, lastY, btn, true, false)
            v.sendMouseEvent(lastX, lastY, btn, false, false)
        }
    }

    fun nativeSendKeyEvent(keySym: Int, down: Boolean) {
        val v = lorieView ?: return
        runCatching {
            val androidKey = keySymToAndroidKeyCode(keySym)
            if (androidKey != null) {
                v.sendKeyEvent(0, androidKey, down, 0)
            } else if (down) {
                val cp = if (keySym and 0x01000000 != 0) keySym and 0xFFFFFF else keySym
                if (cp in 0x20..0x10FFFF) {
                    v.sendTextEvent(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    fun nativeSetDpi(dpi: Int) {
        // DPI is passed to the X server at start (-dpi); nothing to push here.
    }

    external fun nativeSetFrameSkip(skipCount: Int)

    private fun keySymToAndroidKeyCode(keySym: Int): Int? = when (keySym) {
        0xFF51 -> KeyEvent.KEYCODE_DPAD_LEFT
        0xFF52 -> KeyEvent.KEYCODE_DPAD_UP
        0xFF53 -> KeyEvent.KEYCODE_DPAD_RIGHT
        0xFF54 -> KeyEvent.KEYCODE_DPAD_DOWN
        0xFF50 -> KeyEvent.KEYCODE_HOME
        0xFF57 -> KeyEvent.KEYCODE_MOVE_END
        0xFF55 -> KeyEvent.KEYCODE_PAGE_UP
        0xFF56 -> KeyEvent.KEYCODE_PAGE_DOWN
        0xFF08 -> KeyEvent.KEYCODE_DEL
        0xFFFF -> KeyEvent.KEYCODE_FORWARD_DEL
        0xFF0D -> KeyEvent.KEYCODE_ENTER
        0xFF8D -> KeyEvent.KEYCODE_NUMPAD_ENTER
        0xFF09 -> KeyEvent.KEYCODE_TAB
        0xFF1B -> KeyEvent.KEYCODE_ESCAPE
        0xFF63 -> KeyEvent.KEYCODE_INSERT
        in 0xFFBE..0xFFC9 -> KeyEvent.KEYCODE_F1 + (keySym - 0xFFBE)
        0xFFE1 -> KeyEvent.KEYCODE_SHIFT_LEFT
        0xFFE2 -> KeyEvent.KEYCODE_SHIFT_RIGHT
        0xFFE3 -> KeyEvent.KEYCODE_CTRL_LEFT
        0xFFE4 -> KeyEvent.KEYCODE_CTRL_RIGHT
        0xFFE9 -> KeyEvent.KEYCODE_ALT_LEFT
        0xFFEA -> KeyEvent.KEYCODE_ALT_RIGHT
        0xFFEB -> KeyEvent.KEYCODE_META_LEFT
        0xFFEC -> KeyEvent.KEYCODE_META_RIGHT
        0xFFE5 -> KeyEvent.KEYCODE_CAPS_LOCK
        0xFF7F -> KeyEvent.KEYCODE_NUM_LOCK
        0xFF14 -> KeyEvent.KEYCODE_SCROLL_LOCK
        else -> null
    }
}
