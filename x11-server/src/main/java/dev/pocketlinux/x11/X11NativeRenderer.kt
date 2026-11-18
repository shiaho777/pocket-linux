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

    /** True while the self-built C client (connection.c + renderer.c) owns
     *  the session; false when the libXlorie built-in LorieView client does.
     *  Input/surface/clipboard calls route accordingly. */
    @Volatile
    var nativeActive: Boolean = false

    @Volatile
    private var currentSurface: Surface? = null
    @Volatile
    private var currentWidth: Int = 0
    @Volatile
    private var currentHeight: Int = 0

    private var lastX = 0f
    private var lastY = 0f
    private var stylusTipDown = false

    // ---- clipboard bridge (native C path) ----
    // The native recv thread calls these via JNI (see x11_jni.c). Keep the
    // same echo-suppression semantics as LorieView's sync.
    private var clipboardHookInstalled = false
    private var clipboardManager: android.content.ClipboardManager? = null
    private var clipboardListener: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null
    @Volatile private var lastPushedClipboard: String? = null
    @Volatile private var clipboardSuppressUntilMs = 0L
    @Volatile private var appContext: android.content.Context? = null

    fun setClipboardContext(context: android.content.Context) {
        appContext = context.applicationContext
    }

    private fun readClipboardText(): String? = try {
        val cm = appContext?.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager
        if (cm == null || !cm.hasPrimaryClip()) null
        else cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(appContext)?.toString()
    } catch (_: Throwable) {
        null
    }

    /** Called from native: an X client pastes and wants the Android clip. */
    @Suppress("unused")
    fun onNativeClipboardRequest() {
        val t = readClipboardText() ?: return
        runCatching { nativeSendClipboardText(t.toByteArray(Charsets.UTF_8)) }
    }

    /** Called from native: an X client copied — own the Android clipboard. */
    @Suppress("unused")
    fun onNativeClipboardText(bytes: ByteArray) {
        val text = String(bytes, Charsets.UTF_8)
        val cm = clipboardManager ?: return
        lastPushedClipboard = text
        clipboardSuppressUntilMs = System.currentTimeMillis() + 500
        runCatching {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("x11", text))
        }
    }

    fun enableNativeClipboardSync() {
        if (!nativeActive) return
        runCatching { nativeEnableClipboard(true) }
        if (clipboardHookInstalled) return
        val cm = appContext?.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager ?: return
        clipboardManager = cm
        clipboardHookInstalled = true
        clipboardListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
            try {
                if (!nativeActive || !nativeIsConnected()) return@OnPrimaryClipChangedListener
                if (System.currentTimeMillis() < clipboardSuppressUntilMs) {
                    // Echo of our own setPrimaryClip — consume the record so
                    // the next external copy of the same text isn't swallowed.
                    lastPushedClipboard = null
                    return@OnPrimaryClipChangedListener
                }
                val t = readClipboardText()
                if (t.isNullOrEmpty()) return@OnPrimaryClipChangedListener
                if (t == lastPushedClipboard) {
                    lastPushedClipboard = null
                    return@OnPrimaryClipChangedListener
                }
                // Push the bytes; the server announces ownership to X clients.
                nativeSendClipboardText(t.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
            }
        }
        cm.addPrimaryClipChangedListener(clipboardListener)
        // Seed the guest with whatever is already on the Android clipboard.
        readClipboardText()?.takeIf { it.isNotEmpty() }?.let {
            runCatching { nativeSendClipboardText(it.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun disableNativeClipboardSync() {
        runCatching {
            if (clipboardManager != null && clipboardListener != null) {
                clipboardManager?.removePrimaryClipChangedListener(clipboardListener)
            }
        }
        clipboardManager = null
        clipboardListener = null
        clipboardHookInstalled = false
        if (nativeActive) runCatching { nativeEnableClipboard(false) }
    }

    /** View size → guest framebuffer size, honoring renderScale and the
     *  same minimums LorieView applies. */
    private fun scaledGeometry(width: Int, height: Int): Pair<Int, Int> {
        var w = width
        var h = height
        val s = renderScale
        if (s > 0f && s < 1f) {
            w = (w * s).toInt()
            h = (h * s).toInt()
        }
        w = w and 1.inv()
        h = h and 1.inv()
        if (w < 320) w = 320
        if (h < 240) h = 240
        return w to h
    }

    /** Frame-production cap for the native path (0 = auto). */
    fun setNativeFrameRate(fps: Int) {
        frameRateOverride = fps
        if (!nativeActive) return
        runCatching {
            nativeSetFrameRate(fps)
            lastSentFps = fps
        }
    }

    /** Push the window geometry to the X server (native path). The frame
     *  ceiling follows the panel's peak rate unless an override (thermal /
     *  background) is active — same policy as LorieView.pushWindowGeometry. */
    fun pushNativeGeometry(width: Int, height: Int) {
        if (!nativeActive || width <= 0 || height <= 0) return
        val (w, h) = scaledGeometry(width, height)
        runCatching {
            val fps = if (frameRateOverride > 0) frameRateOverride else peakRefreshHz()
            if (fps != lastSentFps) {
                nativeSetFrameRate(fps)
                lastSentFps = fps
            }
            nativeSetScreenSize(w, h)
        }
    }

    @Volatile private var frameRateOverride = 0
    @Volatile private var lastSentFps = 0

    private fun peakRefreshHz(): Int = runCatching {
        val dm = appContext?.getSystemService(android.content.Context.DISPLAY_SERVICE)
            as? android.hardware.display.DisplayManager
        val d = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching 60
        var peak = d.refreshRate
        d.supportedModes?.forEach { if (it.refreshRate > peak) peak = it.refreshRate }
        peak.toInt().coerceAtLeast(30)
    }.getOrDefault(60)

    init {
        try {
            System.loadLibrary("x11-renderer")
            isLoaded = true
        } catch (_: UnsatisfiedLinkError) {

            isLoaded = false
        }
    }

    external fun nativeInstallFastPresent()

    external fun nativeInit(connectionFd: Int): Boolean

    fun nativeSetSurface(surface: Surface?, width: Int, height: Int) {
        currentSurface = surface
        currentWidth = width
        currentHeight = height
        surface ?: return
        if (nativeActive) {
            runCatching { nativeSetSurfaceRaw(surface, width, height) }
            pushNativeGeometry(width, height)
        } else {
            val lv = lorieView
            if (lv != null) {
                runCatching { lv.attachSurface(surface, width, height) }
            } else {
                // No client yet (surface created before the session starts):
                // hand it to the native layer, which parks it as the pending
                // window and applies it when nativeInit runs.
                runCatching { nativeSetSurfaceRaw(surface, width, height) }
            }
        }
    }

    /** Re-attach the last known surface after a client (re)connect — the
     *  surface may have been created long before the session started. */
    fun reapplyCurrentSurface() {
        val s = currentSurface ?: return
        if (nativeActive) {
            runCatching { nativeSetSurfaceRaw(s, currentWidth, currentHeight) }
            pushNativeGeometry(currentWidth, currentHeight)
        } else {
            lorieView?.let { runCatching { it.attachSurface(s, currentWidth, currentHeight) } }
        }
    }

    fun nativeDetachSurface() {
        currentSurface = null
        if (nativeActive) {
            runCatching { nativeDetachSurfaceRaw() }
        } else {
            val lv = lorieView
            if (lv != null) {
                runCatching { lv.detachSurface() }
            } else {
                // The surface may have been parked as pending_window before
                // any client existed — release that ANativeWindow reference
                // too, or a destroyed Surface stays held until nativeInit.
                runCatching { nativeDetachSurfaceRaw() }
            }
        }
    }

    external fun nativeDestroy()

    // Raw JNI surface entry points (C renderer path).
    external fun nativeSetSurfaceRaw(surface: Surface, width: Int, height: Int)
    external fun nativeDetachSurfaceRaw()

    external fun nativeRenderFrame(): Boolean

    external fun nativeHasFirstFrame(): Boolean

    external fun nativeIsFramePending(): Boolean

    private fun scaledX(x: Float): Float {
        val s = renderScale
        return if (s > 0f && s != 1f) x * s else x
    }

    fun nativeSendPointerEvent(action: Int, x: Float, y: Float, button: Int) {
        // View coordinates → X11 screen coordinates when rendering scaled.
        // The X screen is smaller than the view (xW = viewW * s), so view
        // pixels map onto X pixels by multiplying with the scale.
        val sx = scaledX(x)
        val sy = scaledX(y)
        lastX = sx
        lastY = sy
        if (nativeActive) {
            runCatching { nativeSendPointerEventRaw(action, sx, sy, button) }
            return
        }
        val v = lorieView ?: return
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
        val sx = scaledX(x)
        val sy = scaledX(y)
        if (nativeActive) {
            // The C client has no stylus channel yet — degrade to a plain
            // left-button pointer with edge detection on tip contact.
            runCatching {
                val down = pressure > 0 || buttons != 0
                if (down && !stylusTipDown) {
                    nativeSendPointerEventRaw(1, sx, sy, 1)
                } else if (!down && stylusTipDown) {
                    nativeSendPointerEventRaw(2, sx, sy, 1)
                } else {
                    nativeSendPointerEventRaw(0, sx, sy, if (down) 1 else 0)
                }
                stylusTipDown = down
            }
            return
        }
        val v = lorieView ?: return
        runCatching {
            v.sendStylusEvent(sx, sy, pressure, tiltX, tiltY, orientation, buttons, eraser, false)
        }
    }

    fun nativeSendScrollEvent(deltaX: Float, deltaY: Float) {
        if (nativeActive) {
            // Smooth scroll deltas; positive dy = scroll down (same
            // convention as the touch handler).
            runCatching { nativeSendScrollEventRaw(deltaX, deltaY) }
            return
        }
        val v = lorieView ?: return
        // InputStub: SCROLL_UP=5 SCROLL_DOWN=6 SCROLL_LEFT=7 SCROLL_RIGHT=8.
        // Positive deltaY means "scroll down": the two-finger path passes
        // -distanceY (finger up → content down) and the wheel path negates
        // AXIS_VSCROLL (Android reports wheel-down as negative).
        val btn = if (deltaY != 0f) (if (deltaY > 0) 6 else 5)
                  else (if (deltaX > 0) 8 else 7)
        runCatching {
            v.sendMouseEvent(lastX, lastY, btn, true, false)
            v.sendMouseEvent(lastX, lastY, btn, false, false)
        }
    }

    fun nativeSendKeyEvent(keySym: Int, down: Boolean) {
        if (nativeActive) {
            // The C path speaks X keysyms directly (unicode keysyms are
            // routed to EVENT_UNICODE inside input.c).
            runCatching { nativeSendKeyEventRaw(keySym, down) }
            return
        }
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

    /** UTF-8 text commit (IME). Native path decodes to unicode events. */
    fun nativeSendTextEvent(bytes: ByteArray) {
        if (nativeActive) {
            runCatching { nativeSendTextEventRaw(bytes) }
            return
        }
        lorieView?.let { runCatching { it.sendTextEvent(bytes) } }
    }

    // Raw JNI input entry points (C connection path).
    private external fun nativeSendPointerEventRaw(action: Int, x: Float, y: Float, button: Int)
    private external fun nativeSendScrollEventRaw(deltaX: Float, deltaY: Float)
    private external fun nativeSendKeyEventRaw(keySym: Int, down: Boolean)
    private external fun nativeSendTextEventRaw(text: ByteArray)
    external fun nativeIsConnected(): Boolean
    external fun nativeEnableClipboard(enable: Boolean)
    external fun nativeSendClipboardText(text: ByteArray)
    external fun nativeSetScreenSize(width: Int, height: Int)
    external fun nativeSetFrameRate(fps: Int)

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
