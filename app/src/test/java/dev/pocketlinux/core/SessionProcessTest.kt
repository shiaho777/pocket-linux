package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SessionProcessTest {
    @Test
    fun launcherRecordsItsPidThenExecsTheCommand() {
        val script = SessionProcess.launcherScript(
            File("/data/user/0/dev.pocketlinux/session.pid"),
            listOf("/data/lib/libproot.so", "--rootfs=/data/rootfs", "/bin/sh")
        )
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(script.contains("echo $$ > '/data/user/0/dev.pocketlinux/session.pid'"))
        assertTrue(script.contains("exec '/data/lib/libproot.so' '--rootfs=/data/rootfs' '/bin/sh'\n"))
        assertFalse(script.contains("setsid"))
    }

    @Test
    fun quotesSpacesAndQuotes() {
        assertEquals("'a b'", SessionProcess.shellQuote("a b"))
        assertEquals("'a'\\''b'", SessionProcess.shellQuote("a'b"))
    }
}
