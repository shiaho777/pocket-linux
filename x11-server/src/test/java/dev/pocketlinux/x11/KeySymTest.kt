package dev.pocketlinux.x11

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class KeySymTest {
    @Test
    fun shiftProducesTheShiftedCharacter() {
        assertEquals(
            '!'.code,
            resolveKeySym(KeyEvent.KEYCODE_1, KeyEvent.META_SHIFT_ON, '!'.code)
        )
        assertEquals(
            'A'.code,
            resolveKeySym(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, 'A'.code)
        )
    }

    @Test
    fun ctrlKeepsTheLetter() {
        assertEquals(
            'c'.code,
            resolveKeySym(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON, 0x03)
        )
    }
}
