package dev.pocketlinux.x11

import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicReference

object DesktopInputBridge {
    private val handlerRef = AtomicReference<X11TouchHandler?>(null)

    @Volatile
    var volumeAsMouse: Boolean = false

    private var volumeUpHeld = false
    private var volumeDownHeld = false
    private var activeButton = 0

    fun attach(handler: X11TouchHandler?) {
        val previous = handlerRef.getAndSet(handler)
        if (handler == null) {
            previous?.releaseAllVolumeButtons()
            volumeAsMouse = false
            volumeUpHeld = false
            volumeDownHeld = false
            activeButton = 0
        }
    }

    fun handleVolumeKey(event: KeyEvent): Boolean {
        if (!volumeAsMouse) return false
        val handler = handlerRef.get() ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> Unit
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
            return true
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) volumeUpHeld = true
                if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) volumeDownHeld = true
                syncButtons(handler)
            }
            KeyEvent.ACTION_UP -> {
                if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) volumeUpHeld = false
                if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) volumeDownHeld = false
                syncButtons(handler)
            }
            else -> return false
        }
        return true
    }

    private fun syncButtons(handler: X11TouchHandler) {
        val desired = when {
            volumeUpHeld && volumeDownHeld -> 2
            volumeUpHeld -> 1
            volumeDownHeld -> 3
            else -> 0
        }
        if (desired == activeButton) return
        if (activeButton != 0) {
            handler.sendMouseButton(activeButton, false)
        }
        activeButton = desired
        if (activeButton != 0) {
            handler.sendMouseButton(activeButton, true)
        }
    }
}
