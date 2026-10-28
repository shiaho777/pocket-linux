package dev.pocketlinux.x11

import android.view.Surface

object X11NativeRenderer {

    @JvmField var nativeRendererHandle: Long = 0L
    @JvmField var nativeConnectionHandle: Long = 0L

    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("x11-renderer")
            isLoaded = true
        } catch (_: UnsatisfiedLinkError) {

            isLoaded = false
        }
    }

    external fun nativeInit(socketDir: String, display: Int): Boolean

    external fun nativeSetSurface(surface: Surface?, width: Int, height: Int)

    external fun nativeDetachSurface()

    external fun nativeDestroy()

    /** Asks the in-process Lorie server to leave its main loop. */
    external fun nativeRequestServerStop()

    external fun nativeRenderFrame(): Boolean

    external fun nativeHasFirstFrame(): Boolean

    external fun nativeIsFramePending(): Boolean

    external fun nativeSendPointerEvent(action: Int, x: Float, y: Float, button: Int)

    external fun nativeSendScrollEvent(deltaX: Float, deltaY: Float)

    external fun nativeSendKeyEvent(keyCode: Int, down: Boolean)

    external fun nativeSetDpi(dpi: Int)

    external fun nativeSetFrameSkip(skipCount: Int)

    external fun nativeSetScreenSize(width: Int, height: Int)

    external fun nativeSetViewport(x: Int, top: Int, width: Int, height: Int)

    external fun nativeSendUnicode(codepoint: Int)
}
