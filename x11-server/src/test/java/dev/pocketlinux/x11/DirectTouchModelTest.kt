package dev.pocketlinux.x11

import org.junit.Assert.assertEquals
import org.junit.Test

class DirectTouchModelTest {
    @Test
    fun tapIsALeftClickWithoutAPressOnTheWayDown() {
        val model = DirectTouchModel()
        model.down()
        assertEquals(emptyList<PointerGesture>(), model.drag())
        assertEquals(listOf(PointerGesture.LEFT_CLICK), model.up())
    }

    @Test
    fun movementBecomesADrag() {
        val model = DirectTouchModel()
        model.down()
        assertEquals(listOf(PointerGesture.LEFT_DOWN), model.movePastSlop())
        assertEquals(listOf(PointerGesture.LEFT_MOVE), model.drag())
        assertEquals(listOf(PointerGesture.LEFT_UP), model.up())
    }

    @Test
    fun longPressIsOnlyARightClick() {
        val model = DirectTouchModel()
        model.down()
        assertEquals(listOf(PointerGesture.RIGHT_CLICK), model.longPress())
        assertEquals(emptyList<PointerGesture>(), model.up())
    }
}
