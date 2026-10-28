package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DesktopLaunchTest {
    @Test
    fun scriptIsValidShellAndNamesTheDesktop() {
        val script = DesktopLaunch.launchScript("lxqt")
        assertTrue(script.contains("POCKET_LINUX_DESKTOP"))
        assertTrue(script.contains("startlxqt"))
        assertTrue(script.contains("/tmp/.X11-unix/X0"))
        assertFalse(script.contains("xrandr"))
        assertFalse(script.contains("POCKET LINUX"))
        val file = File.createTempFile("start-desktop", ".sh")
        file.writeText(script)
        val check = ProcessBuilder("sh", "-n", file.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = check.inputStream.readBytes().decodeToString()
        assertEquals(output, 0, check.waitFor())
        file.delete()
    }

    @Test
    fun environmentAssignmentsAreShellIdentifiers() {
        val names = DesktopLaunch.environment("xfce", 1280, 720, 144)
        assertEquals(4, names.size)
        names.forEach { assignment ->
            assertTrue(assignment, assignment.matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")))
        }
        assertTrue(names.any { it == "POCKET_LINUX_DESKTOP=xfce" })
        assertTrue(names.any { it == "POCKET_LINUX_DISPLAY_WIDTH=1280" })
    }

    @Test
    fun tailKeepsTheLastLines() {
        val text = (1..30).joinToString("\n") { "line $it" }
        val tail = DesktopLaunch.tail(text, maxLines = 3, maxChars = 500)
        assertEquals("line 28\nline 29\nline 30", tail)
    }
}
