package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ShellSessionTest {

    private fun strip(s: String) =
        StringBuilder().also { it.appendAnsiStripped(s) }.toString()

    @Test
    fun `plain text passes through`() {
        assertEquals("hello\nworld\n", strip("hello\nworld\n"))
    }

    @Test
    fun `CSI sequences are stripped`() {
        assertEquals("ok", strip("\u001B[1;32mok\u001B[0m"))
        assertEquals("x", strip("\u001B[2J\u001B[Hx"))
    }

    @Test
    fun `OSC sequences are stripped`() {
        assertEquals("t", strip("\u001B]0;window title\u0007t"))
        assertEquals("t", strip("\u001B]8;;http://x\u001B\\t"))
    }

    @Test
    fun `carriage return and backspace work`() {
        assertEquals("abc", strip("abc\r"))
        assertEquals("abc", strip("abc\u0008c"))
        assertEquals("ac", strip("abc\u0008\u0008c"))
        assertEquals("prompt$ ls", strip("prompt$ ls"))
    }

    @Test
    fun `prompt line survives ansi`() {
        assertEquals(
            "root@box:~# ls",
            strip("\u001B[01;32mroot@box\u001B[00m:\u001B[01;34m~\u001B[00m# ls")
        )
    }
}
