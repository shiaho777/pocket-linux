package dev.pocketlinux.x11

import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection

class X11ImeInputConnection(
    private val view: X11SurfaceView
) : BaseInputConnection(view, false) {

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (!X11NativeRenderer.isLoaded || text.isNullOrEmpty()) return false
        // Finish any composing region first (super replaces it in the
        // editable), then send the committed text as keysyms.
        super.commitText(text, newCursorPosition)
        // Iterate code points, not UTF-16 chars: astral characters (emoji,
        // rare CJK) are surrogate pairs — sending each half as its own
        // keysym produces garbage in the guest.
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val keySym = codePointToX11KeySym(cp)
            X11NativeRenderer.nativeSendKeyEvent(keySym, true)
            X11NativeRenderer.nativeSendKeyEvent(keySym, false)
            i += Character.charCount(cp)
        }
        // Keep the editable mirroring committed text with the cursor at the
        // end — deleteSurroundingText counts code points in it. Without this
        // the editable stayed empty and every backspace count collapsed to 0.
        getEditable()?.append(text)
        return true
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        if (!X11NativeRenderer.isLoaded) return false
        // The IME counts UTF-16 units; the guest deletes whole characters.
        // An astral character occupies 2 units but needs only 1 backspace.
        val editable = getEditable()
        val len = editable?.length ?: 0
        val beforeChars = if (editable != null && len > 0) {
            countCodePoints(editable, (len - beforeLength).coerceIn(0, len), len)
        } else beforeLength
        val afterChars = afterLength // nothing sits after the cursor here
        repeat(beforeChars) {
            X11NativeRenderer.nativeSendKeyEvent(0xFF08, true)
            X11NativeRenderer.nativeSendKeyEvent(0xFF08, false)
        }
        repeat(afterChars) {
            X11NativeRenderer.nativeSendKeyEvent(0xFFFF, true)
            X11NativeRenderer.nativeSendKeyEvent(0xFFFF, false)
        }
        // Mirror the deletion locally so the next count stays correct.
        if (editable != null && beforeLength > 0) {
            editable.delete((len - beforeLength).coerceIn(0, len), len)
        }
        return true
    }

    private fun countCodePoints(s: CharSequence, from: Int, to: Int): Int {
        var n = 0
        var i = from.coerceIn(0, s.length)
        val end = to.coerceIn(i, s.length)
        while (i < end) {
            val cp = Character.codePointAt(s, i)
            i += Character.charCount(cp)
            n++
        }
        return n
    }

    override fun sendKeyEvent(event: KeyEvent?): Boolean {
        if (!X11NativeRenderer.isLoaded || event == null) return false
        val keySym = resolveKeySym(event.keyCode, event.metaState, event.unicodeChar)
            ?: return super.sendKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        X11NativeRenderer.nativeSendKeyEvent(keySym, down)
        return true
    }

    private fun codePointToX11KeySym(codePoint: Int): Int =
        if (codePoint <= 0xFF) codePoint else (0x01000000 or codePoint)

    private fun androidKeyCodeToX11KeySym(keyCode: Int): Int? =
        androidKeyCodeToX11KeySymInternal(keyCode)
}

internal fun resolveKeySym(keyCode: Int, metaState: Int, unicodeChar: Int): Int? {
    val ctrl = metaState and (
        KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_CTRL_RIGHT_ON
    ) != 0
    if (!ctrl && unicodeChar in 0x20..0x7E) return unicodeChar
    androidKeyCodeToX11KeySymInternal(keyCode)?.let { return it }
    if (unicodeChar > 0xFF) return 0x01000000 or unicodeChar
    if (unicodeChar in 1..0xFF) return unicodeChar
    return null
}

internal fun androidKeyCodeToX11KeySymInternal(keyCode: Int): Int? = when (keyCode) {

    KeyEvent.KEYCODE_DPAD_LEFT      -> 0xFF51
    KeyEvent.KEYCODE_DPAD_UP        -> 0xFF52
    KeyEvent.KEYCODE_DPAD_RIGHT     -> 0xFF53
    KeyEvent.KEYCODE_DPAD_DOWN      -> 0xFF54
    KeyEvent.KEYCODE_HOME           -> 0xFF50
    KeyEvent.KEYCODE_MOVE_END       -> 0xFF57
    KeyEvent.KEYCODE_PAGE_UP        -> 0xFF55
    KeyEvent.KEYCODE_PAGE_DOWN      -> 0xFF56

    KeyEvent.KEYCODE_DEL            -> 0xFF08
    KeyEvent.KEYCODE_FORWARD_DEL    -> 0xFFFF
    KeyEvent.KEYCODE_ENTER          -> 0xFF0D
    KeyEvent.KEYCODE_NUMPAD_ENTER   -> 0xFF8D
    KeyEvent.KEYCODE_TAB            -> 0xFF09
    KeyEvent.KEYCODE_ESCAPE         -> 0xFF1B
    KeyEvent.KEYCODE_INSERT         -> 0xFF63

    KeyEvent.KEYCODE_F1             -> 0xFFBE
    KeyEvent.KEYCODE_F2             -> 0xFFBF
    KeyEvent.KEYCODE_F3             -> 0xFFC0
    KeyEvent.KEYCODE_F4             -> 0xFFC1
    KeyEvent.KEYCODE_F5             -> 0xFFC2
    KeyEvent.KEYCODE_F6             -> 0xFFC3
    KeyEvent.KEYCODE_F7             -> 0xFFC4
    KeyEvent.KEYCODE_F8             -> 0xFFC5
    KeyEvent.KEYCODE_F9             -> 0xFFC6
    KeyEvent.KEYCODE_F10            -> 0xFFC7
    KeyEvent.KEYCODE_F11            -> 0xFFC8
    KeyEvent.KEYCODE_F12            -> 0xFFC9

    KeyEvent.KEYCODE_SHIFT_LEFT     -> 0xFFE1
    KeyEvent.KEYCODE_SHIFT_RIGHT    -> 0xFFE2
    KeyEvent.KEYCODE_CTRL_LEFT      -> 0xFFE3
    KeyEvent.KEYCODE_CTRL_RIGHT     -> 0xFFE4
    KeyEvent.KEYCODE_ALT_LEFT       -> 0xFFE9
    KeyEvent.KEYCODE_ALT_RIGHT      -> 0xFFEA
    KeyEvent.KEYCODE_META_LEFT      -> 0xFFEB
    KeyEvent.KEYCODE_META_RIGHT     -> 0xFFEC

    KeyEvent.KEYCODE_CAPS_LOCK      -> 0xFFE5
    KeyEvent.KEYCODE_NUM_LOCK       -> 0xFF7F
    KeyEvent.KEYCODE_SCROLL_LOCK    -> 0xFF14

    KeyEvent.KEYCODE_A              -> 0x61
    KeyEvent.KEYCODE_B              -> 0x62
    KeyEvent.KEYCODE_C              -> 0x63
    KeyEvent.KEYCODE_D              -> 0x64
    KeyEvent.KEYCODE_E              -> 0x65
    KeyEvent.KEYCODE_F              -> 0x66
    KeyEvent.KEYCODE_G              -> 0x67
    KeyEvent.KEYCODE_H              -> 0x68
    KeyEvent.KEYCODE_I              -> 0x69
    KeyEvent.KEYCODE_J              -> 0x6A
    KeyEvent.KEYCODE_K              -> 0x6B
    KeyEvent.KEYCODE_L              -> 0x6C
    KeyEvent.KEYCODE_M              -> 0x6D
    KeyEvent.KEYCODE_N              -> 0x6E
    KeyEvent.KEYCODE_O              -> 0x6F
    KeyEvent.KEYCODE_P              -> 0x70
    KeyEvent.KEYCODE_Q              -> 0x71
    KeyEvent.KEYCODE_R              -> 0x72
    KeyEvent.KEYCODE_S              -> 0x73
    KeyEvent.KEYCODE_T              -> 0x74
    KeyEvent.KEYCODE_U              -> 0x75
    KeyEvent.KEYCODE_V              -> 0x76
    KeyEvent.KEYCODE_W              -> 0x77
    KeyEvent.KEYCODE_X              -> 0x78
    KeyEvent.KEYCODE_Y              -> 0x79
    KeyEvent.KEYCODE_Z              -> 0x7A

    KeyEvent.KEYCODE_0              -> 0x30
    KeyEvent.KEYCODE_1              -> 0x31
    KeyEvent.KEYCODE_2              -> 0x32
    KeyEvent.KEYCODE_3              -> 0x33
    KeyEvent.KEYCODE_4              -> 0x34
    KeyEvent.KEYCODE_5              -> 0x35
    KeyEvent.KEYCODE_6              -> 0x36
    KeyEvent.KEYCODE_7              -> 0x37
    KeyEvent.KEYCODE_8              -> 0x38
    KeyEvent.KEYCODE_9              -> 0x39

    KeyEvent.KEYCODE_SPACE          -> 0x20
    KeyEvent.KEYCODE_MINUS          -> 0x2D
    KeyEvent.KEYCODE_EQUALS         -> 0x3D
    KeyEvent.KEYCODE_LEFT_BRACKET   -> 0x5B
    KeyEvent.KEYCODE_RIGHT_BRACKET  -> 0x5D
    KeyEvent.KEYCODE_BACKSLASH      -> 0x5C
    KeyEvent.KEYCODE_SEMICOLON      -> 0x3B
    KeyEvent.KEYCODE_APOSTROPHE     -> 0x27
    KeyEvent.KEYCODE_GRAVE          -> 0x60
    KeyEvent.KEYCODE_COMMA          -> 0x2C
    KeyEvent.KEYCODE_PERIOD         -> 0x2E
    KeyEvent.KEYCODE_SLASH          -> 0x2F

    KeyEvent.KEYCODE_NUMPAD_0       -> 0xFFB0
    KeyEvent.KEYCODE_NUMPAD_1       -> 0xFFB1
    KeyEvent.KEYCODE_NUMPAD_2       -> 0xFFB2
    KeyEvent.KEYCODE_NUMPAD_3       -> 0xFFB3
    KeyEvent.KEYCODE_NUMPAD_4       -> 0xFFB4
    KeyEvent.KEYCODE_NUMPAD_5       -> 0xFFB5
    KeyEvent.KEYCODE_NUMPAD_6       -> 0xFFB6
    KeyEvent.KEYCODE_NUMPAD_7       -> 0xFFB7
    KeyEvent.KEYCODE_NUMPAD_8       -> 0xFFB8
    KeyEvent.KEYCODE_NUMPAD_9       -> 0xFFB9
    KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0xFFAA
    KeyEvent.KEYCODE_NUMPAD_ADD      -> 0xFFAB
    KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0xFFAD
    KeyEvent.KEYCODE_NUMPAD_DOT      -> 0xFFAE
    KeyEvent.KEYCODE_NUMPAD_DIVIDE   -> 0xFFAF
    else                             -> null
}
