package dev.pocketlinux.x11

import android.view.Surface

/**
 * JNI bridge to the embedded X11 compositor.
 *
 * The native side is compiled from Termux:X11's C/X server code. It renders
 * Xwayland-style shared-memory frames into an Android [Surface] supplied by
 * [X11SurfaceView].
 *
 * All methods in this class are **thread-safe on the native side** — the C
 * layer serialises calls through its own event loop.
 */
object X11NativeRenderer {

    /**
     * Whether the native library has been loaded successfully.
     */
    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("x11-compositor")
            isLoaded = true
        } catch (_: UnsatisfiedLinkError) {
            // Native library not yet compiled / bundled.
            // All JNI calls will return gracefully or no-op.
            isLoaded = false
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    /**
     * Initialise the X11 compositor.
     *
     * @param socketDir  directory for the X11 unix socket (.X11-unix)
     * @param display    display number, typically 0
     * @return `true` if initialisation succeeded
     */
    external fun nativeInit(socketDir: String, display: Int): Boolean

    /**
     * Attach (or re-attach) a drawing [Surface].  Called when the
     * SurfaceView becomes available or changes size.
     */
    external fun nativeSetSurface(surface: Surface?, width: Int, height: Int)

    /**
     * Detach the current drawing surface. Called on `surfaceDestroyed`.
     */
    external fun nativeDetachSurface()

    /**
     * Shut down the compositor and release all native resources.
     */
    external fun nativeDestroy()

    // ── Rendering ───────────────────────────────────────────────────────

    /**
     * Request a new frame from the compositor. Returns `true` if a
     * frame was rendered to the attached surface.
     */
    external fun nativeRenderFrame(): Boolean

    /**
     * Whether the compositor has received at least one valid frame from
     * the X clients (used by the launch screen to detect "first frame ready").
     */
    external fun nativeHasFirstFrame(): Boolean

    // ── Input injection ─────────────────────────────────────────────────

    /**
     * Send a pointer (mouse) event.
     *
     * @param action  0 = move, 1 = button down, 2 = button up
     * @param x       x coordinate (compositor-space)
     * @param y       y coordinate (compositor-space)
     * @param button  X11 button number (1 = left, 2 = middle, 3 = right)
     */
    external fun nativeSendPointerEvent(action: Int, x: Float, y: Float, button: Int)

    /**
     * Send a scroll (wheel) event.
     *
     * @param deltaX  horizontal scroll amount
     * @param deltaY  vertical scroll amount
     */
    external fun nativeSendScrollEvent(deltaX: Float, deltaY: Float)

    /**
     * Send a key event.
     *
     * @param keyCode  X11 key code
     * @param down     `true` for key-down, `false` for key-up
     */
    external fun nativeSendKeyEvent(keyCode: Int, down: Boolean)

    // ── Configuration ───────────────────────────────────────────────────

    /**
     * Update the compositor's DPI scaling.
     */
    external fun nativeSetDpi(dpi: Int)
}
