package dev.pocketlinux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class TerminalEmulatorTest {

    @Test
    fun `prints simple text`() {
        val term = TerminalEmulator(columns = 10, rows = 3)
        term.processInput("hi")
        val state = term.screenState.value
        assertEquals("hi        ", state.lines[0])
    }

    @Test
    fun `handles newline and carriage return`() {
        val term = TerminalEmulator(columns = 5, rows = 3)
        term.processInput("abc\nDEF\rX")
        val s = term.screenState.value
        assertEquals("abc  ", s.lines[0])
        assertEquals("XEF  ", s.lines[1])
    }

    @Test
    fun `CSI cursor movement`() {
        val term = TerminalEmulator(columns = 5, rows = 3)
        term.processInput("abcde\n12")
        term.processInput("\u001B[A\u001B[DZ")
        val s = term.screenState.value
        assertEquals("aZcde", s.lines[0])
        assertEquals("12   ", s.lines[1])
    }

    @Test
    fun `clear line and screen`() {
        val term = TerminalEmulator(columns = 5, rows = 2)
        term.processInput("hello")
        term.processInput("\u001B[2K")
        var s = term.screenState.value
        assertEquals("     ", s.lines[0])

        term.processInput("world\nabc")
        term.processInput("\u001B[2J")
        s = term.screenState.value
        assertEquals("     ", s.lines[0])
        assertEquals("     ", s.lines[1])
    }

    @Test
    fun `resize keeps visible content and clamps cursor`() {
        val term = TerminalEmulator(columns = 5, rows = 2)
        term.processInput("abcde")
        term.resize(newColumns = 3, newRows = 3)
        val s = term.screenState.value
        assertEquals(3, s.lines.size)
        assertEquals("abc", s.lines[0])
        assertTrue(s.cursorCol in 0..2)
    }

    // --- True color SGR ---

    @Test
    fun `SGR 24-bit true color foreground`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("\u001B[38;2;255;128;0mA")
        val fg = term.screenState.value.cells[0][0].attrs.fg
        assertTrue(fg is TermColor.Rgb)
        assertEquals(255, (fg as TermColor.Rgb).r)
        assertEquals(128, fg.g)
        assertEquals(0, fg.b)
    }

    @Test
    fun `SGR 24-bit true color background`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("\u001B[48;2;10;20;30mB")
        val bg = term.screenState.value.cells[0][0].attrs.bg
        assertTrue(bg is TermColor.Rgb)
        assertEquals(10, (bg as TermColor.Rgb).r)
    }

    @Test
    fun `SGR 256-color foreground`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("\u001B[38;5;196mC")
        val fg = term.screenState.value.cells[0][0].attrs.fg
        assertTrue(fg is TermColor.Indexed)
        assertEquals(196, (fg as TermColor.Indexed).index)
    }

    @Test
    fun `SGR bold italic underline strikethrough`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("\u001B[1;3;4;9mX")
        val attrs = term.screenState.value.cells[0][0].attrs
        assertTrue(attrs.bold)
        assertTrue(attrs.italic)
        assertTrue(attrs.underline)
        assertTrue(attrs.strikethrough)
    }

    @Test
    fun `SGR reset clears attributes`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("\u001B[1;3mA\u001B[0mB")
        val cellA = term.screenState.value.cells[0][0]
        val cellB = term.screenState.value.cells[0][1]
        assertTrue(cellA.attrs.bold)
        assertFalse(cellB.attrs.bold)
    }

    @Test
    fun `SGR bright colors`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("\u001B[91mR")
        val fg = term.screenState.value.cells[0][0].attrs.fg
        assertEquals(TermColor.Indexed(9), fg)
    }

    // --- DECSC/DECRC ---

    @Test
    fun `DECSC and DECRC save and restore cursor`() {
        val term = TerminalEmulator(columns = 10, rows = 3)
        term.processInput("abc")
        term.processInput("\u001B7")
        term.processInput("\u001B[2;5H")
        term.processInput("X")
        term.processInput("\u001B8")
        term.processInput("D")
        val s = term.screenState.value
        assertEquals('D', s.lines[0][3])
        assertEquals('X', s.lines[1][4])
    }

    // --- DECSTBM ---

    @Test
    fun `DECSTBM sets scroll region`() {
        val term = TerminalEmulator(columns = 5, rows = 5)
        term.processInput("AAAAA\nBBBBB\nCCCCC\nDDDDD\nEEEEE")
        term.processInput("\u001B[2;4r")
        term.processInput("\u001B[4;1H")
        term.processInput("\nNEW")
        val s = term.screenState.value
        assertEquals("AAAAA", s.lines[0])
        assertEquals("EEEEE", s.lines[4])
    }

    // --- Alt screen buffer ---

    @Test
    fun `alternate screen buffer switch and restore`() {
        val term = TerminalEmulator(columns = 5, rows = 2)
        term.processInput("MAIN!")
        term.processInput("\u001B[?1049h")
        assertEquals("     ", term.screenState.value.lines[0])
        term.processInput("ALT!!")
        term.processInput("\u001B[?1049l")
        assertEquals("MAIN!", term.screenState.value.lines[0])
    }

    // --- Line operations ---

    @Test
    fun `CSI L inserts lines`() {
        val term = TerminalEmulator(columns = 3, rows = 3)
        term.processInput("AAA\nBBB\nCCC")
        term.processInput("\u001B[2;1H\u001B[1L")
        val s = term.screenState.value
        assertEquals("AAA", s.lines[0])
        assertEquals("   ", s.lines[1])
        assertEquals("BBB", s.lines[2])
    }

    @Test
    fun `CSI M deletes lines`() {
        val term = TerminalEmulator(columns = 3, rows = 3)
        term.processInput("AAA\nBBB\nCCC")
        term.processInput("\u001B[2;1H\u001B[1M")
        val s = term.screenState.value
        assertEquals("AAA", s.lines[0])
        assertEquals("CCC", s.lines[1])
        assertEquals("   ", s.lines[2])
    }

    @Test
    fun `CSI P deletes characters`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("ABCDE")
        term.processInput("\u001B[1;2H\u001B[2P")
        assertEquals("ADE  ", term.screenState.value.lines[0])
    }

    @Test
    fun `CSI @ inserts blank characters`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("ABCDE")
        term.processInput("\u001B[1;2H\u001B[2@")
        assertEquals("A  BC", term.screenState.value.lines[0])
    }

    // --- Scroll ---

    @Test
    fun `CSI S scrolls up`() {
        val term = TerminalEmulator(columns = 3, rows = 3)
        term.processInput("AAA\nBBB\nCCC")
        term.processInput("\u001B[1S")
        val s = term.screenState.value
        assertEquals("BBB", s.lines[0])
        assertEquals("CCC", s.lines[1])
        assertEquals("   ", s.lines[2])
    }

    @Test
    fun `CSI T scrolls down`() {
        val term = TerminalEmulator(columns = 3, rows = 3)
        term.processInput("AAA\nBBB\nCCC")
        term.processInput("\u001B[1T")
        val s = term.screenState.value
        assertEquals("   ", s.lines[0])
        assertEquals("AAA", s.lines[1])
        assertEquals("BBB", s.lines[2])
    }

    // --- Mouse mode ---

    @Test
    fun `DECSET 1000 enables normal mouse mode`() {
        val term = TerminalEmulator(columns = 10, rows = 5)
        assertEquals(MouseMode.NONE, term.mouseMode)
        term.processInput("\u001B[?1000h")
        assertEquals(MouseMode.NORMAL, term.mouseMode)
        term.processInput("\u001B[?1000l")
        assertEquals(MouseMode.NONE, term.mouseMode)
    }

    @Test
    fun `DECSET 1006 enables SGR mouse format`() {
        val term = TerminalEmulator(columns = 10, rows = 5)
        assertFalse(term.isSgrMouseMode())
        term.processInput("\u001B[?1006h")
        assertTrue(term.isSgrMouseMode())
    }

    // --- DSR ---

    @Test
    fun `DSR reports cursor position`() {
        val term = TerminalEmulator(columns = 10, rows = 5)
        term.processInput("abc\ndef")
        var response: String? = null
        term.onDsr = { response = it }
        term.processInput("\u001B[6n")
        assertEquals("\u001B[2;4R", response)
    }

    // --- VPA and CHA ---

    @Test
    fun `VPA sets row position`() {
        val term = TerminalEmulator(columns = 5, rows = 5)
        term.processInput("\u001B[3d")
        term.processInput("X")
        assertEquals('X', term.screenState.value.lines[2][0])
    }

    @Test
    fun `CHA sets column position`() {
        val term = TerminalEmulator(columns = 10, rows = 1)
        term.processInput("\u001B[5G")
        term.processInput("X")
        assertEquals('X', term.screenState.value.lines[0][4])
    }

    // --- CSI s/u ---

    @Test
    fun `CSI s and u save and restore cursor`() {
        val term = TerminalEmulator(columns = 10, rows = 3)
        term.processInput("abc")
        term.processInput("\u001B[s")
        term.processInput("\u001B[2;1H")
        term.processInput("X")
        term.processInput("\u001B[u")
        term.processInput("D")
        assertEquals('D', term.screenState.value.lines[0][3])
    }

    // --- OSC 52 ---

    @Test
    fun `OSC 52 clipboard callback`() {
        val term = TerminalEmulator(columns = 10, rows = 1)
        var clipboardText: String? = null
        term.onOsc52Clipboard = { clipboardText = it }
        term.processInput("\u001B]52;c;aGVsbG8=\u0007")
        assertEquals("hello", clipboardText)
    }

    // --- Cursor visibility ---

    @Test
    fun `DECSET 25 controls cursor visibility`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        assertTrue(term.screenState.value.cursorVisible)
        term.processInput("\u001B[?25l")
        assertFalse(term.screenState.value.cursorVisible)
        term.processInput("\u001B[?25h")
        assertTrue(term.screenState.value.cursorVisible)
    }

    // --- DECCKM ---

    @Test
    fun `DECSET 1 enables application cursor keys`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        assertFalse(term.isApplicationCursorKeys())
        term.processInput("\u001B[?1h")
        assertTrue(term.isApplicationCursorKeys())
    }

    // --- Edge cases ---

    @Test
    fun `ESC D at bottom scrolls up`() {
        val term = TerminalEmulator(columns = 3, rows = 3)
        term.processInput("AAA\nBBB\nCCC")
        term.processInput("\u001B[3;1H")
        term.processInput("\u001BD")
        assertEquals("BBB", term.screenState.value.lines[0])
    }

    @Test
    fun `ECH erases characters without moving cursor`() {
        val term = TerminalEmulator(columns = 5, rows = 1)
        term.processInput("ABCDE")
        term.processInput("\u001B[1;2H")
        term.processInput("\u001B[2X")
        val s = term.screenState.value
        assertEquals("A  DE", s.lines[0])
        assertEquals(1, s.cursorCol)
    }

    @Test
    fun `cells carry correct color attributes`() {
        val term = TerminalEmulator(columns = 3, rows = 1)
        term.processInput("\u001B[31mR\u001B[32mG\u001B[0mW")
        val cells = term.screenState.value.cells[0]
        assertEquals(TermColor.Indexed(1), cells[0].attrs.fg)
        assertEquals(TermColor.Indexed(2), cells[1].attrs.fg)
        assertEquals(TermColor.Default, cells[2].attrs.fg)
    }
}
