package dev.pocketlinux.x11

/**
 * Direct-touch pointer decisions.
 * A finger down is not a click yet. Movement becomes a drag.
 * A long press is only a right click, so it does not also activate the widget under the finger.
 */
internal class DirectTouchModel {
    private var pressed = false
    private var moved = false
    private var leftDown = false
    private var longPressed = false

    fun down() {
        pressed = true
        moved = false
        leftDown = false
        longPressed = false
    }

    fun movePastSlop(): List<PointerGesture> {
        if (!pressed || moved) return emptyList()
        moved = true
        leftDown = true
        return listOf(PointerGesture.LEFT_DOWN)
    }

    fun drag(): List<PointerGesture> =
        if (leftDown) listOf(PointerGesture.LEFT_MOVE) else emptyList()

    fun longPress(): List<PointerGesture> {
        if (!pressed || moved) return emptyList()
        longPressed = true
        pressed = false
        leftDown = false
        return listOf(PointerGesture.RIGHT_CLICK)
    }

    fun up(): List<PointerGesture> {
        val actions = when {
            longPressed -> emptyList()
            leftDown -> listOf(PointerGesture.LEFT_UP)
            pressed && !moved -> listOf(PointerGesture.LEFT_CLICK)
            else -> emptyList()
        }
        pressed = false
        leftDown = false
        longPressed = false
        return actions
    }

    fun cancel(): List<PointerGesture> {
        val actions = if (leftDown) listOf(PointerGesture.LEFT_UP) else emptyList()
        pressed = false
        moved = false
        leftDown = false
        longPressed = false
        return actions
    }
}

internal enum class PointerGesture {
    LEFT_DOWN,
    LEFT_MOVE,
    LEFT_UP,
    LEFT_CLICK,
    RIGHT_CLICK
}
