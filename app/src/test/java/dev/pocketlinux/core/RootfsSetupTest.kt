package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootfsSetupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `xfce launcher starts the failsafe clients together`() {
        val rootfs = tmp.newFolder("rootfs")
        RootfsSetup.writeLauncher(rootfs, "xfce")
        val script = File(rootfs, "start-desktop.sh")
        val text = script.readText()
        assertTrue(script.canExecute())
        assertTrue(text.contains("""if [ "$1" = "--xfce-pieces" ]"""))
        assertTrue(text.contains("/usr/bin/xfdesktop --disable-wm-check &"))
        assertTrue(text.contains("/usr/bin/xfwm4 --compositor=off &"))
        assertTrue(text.contains("/usr/bin/xfce4-panel --disable-wm-check &"))
        assertTrue(text.contains("/usr/bin/xfsettingsd &"))
        assertTrue(text.contains("/usr/bin/thunar --daemon &"))
        assertTrue(text.contains("ICEauthority-c"))
        assertTrue(text.contains("exec dbus-run-session -- /bin/sh /start-desktop.sh --xfce-pieces"))
        assertTrue(text.contains("exec dbus-run-session -- xfce4-session"))
        assertTrue(text.contains("export LD_PRELOAD=/usr/lib/pocketlinux/libpocket-nogl.so"))
        assertTrue(text.contains("export LIBGL_ALWAYS_SOFTWARE=1"))
        assertTrue(text.contains("DESKTOP='xfce'"))
        // lxqt is a branch, not the xfce path.
        val lxqt = text.indexOf("exec dbus-launch --exit-with-session startlxqt")
        val pieces = text.indexOf("exec dbus-run-session -- /bin/sh /start-desktop.sh --xfce-pieces")
        assertTrue(lxqt in 0 until pieces)
        assertEquals(0, shSyntax(script))
    }

    @Test
    fun `lxqt launcher does not take the xfce piece path`() {
        val rootfs = tmp.newFolder("lxqt-rootfs")
        RootfsSetup.writeLauncher(rootfs, "lxqt")
        val text = File(rootfs, "start-desktop.sh").readText()
        assertTrue(text.contains("DESKTOP='lxqt'"))
        assertTrue(text.contains("exec dbus-launch --exit-with-session startlxqt"))
        assertEquals(0, shSyntax(File(rootfs, "start-desktop.sh")))
    }

    @Test
    fun `configure still writes the launcher for the catalog desktop`() {
        val rootfs = tmp.newFolder("configured")
        val entry = CatalogEntry(
            id = "ubuntu-xfce",
            name = "Ubuntu · XFCE",
            distro = "ubuntu",
            desktop = "xfce",
            archive = "ubuntu-xfce-arm64.tar.zst"
        )
        RootfsSetup.configure(rootfs, entry)
        val text = File(rootfs, "start-desktop.sh").readText()
        assertTrue(text.contains("DESKTOP='xfce'"))
        assertTrue(File(rootfs, "etc/resolv.conf").readText().contains("nameserver"))
        assertTrue(File(rootfs, "usr/bin/pm-is-supported").canExecute())
    }

    @Test
    fun `stale ice locks are removed and the x cookie is kept`() {
        val cache = tmp.newFolder("cache")
        val rootfs = tmp.newFolder("rootfs-locks")
        val runUser = File(cache, "run/user/0").apply { mkdirs() }
        File(runUser, "ICEauthority-c").writeText("")
        File(runUser, "ICEauthority-l").writeText("lock")
        val home = File(rootfs, "root").apply { mkdirs() }
        File(home, ".ICEauthority").writeText("")
        File(home, ".Xauthority").writeText("cookie")
        File(home, ".Xauthority-l").writeText("lock")

        RootfsSetup.clearStaleSessionLocks(cache, rootfs)

        assertFalse(File(runUser, "ICEauthority-c").exists())
        assertFalse(File(runUser, "ICEauthority-l").exists())
        assertFalse(File(home, ".ICEauthority").exists())
        assertFalse(File(home, ".Xauthority-l").exists())
        assertEquals("cookie", File(home, ".Xauthority").readText())
    }

    @Test
    fun `missing xubuntu wallpaper is pointed at the bundled xfce image`() {
        val rootfs = tmp.newFolder("backdrop")
        val source = File(rootfs, "usr/share/backgrounds/xfce").apply { mkdirs() }
        File(source, "xfce-blue.jpg").writeBytes(byteArrayOf(1, 2, 3))
        RootfsSetup.ensureBackdrop(rootfs)
        val link = File(rootfs, "usr/share/xfce4/backdrops/xubuntu-wallpaper.png")
        assertEquals(
            "../../backgrounds/xfce/xfce-blue.jpg",
            java.nio.file.Files.readSymbolicLink(link.toPath()).toString()
        )
        val xml = File(
            rootfs,
            "root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
        ).readText()
        assertTrue(xml.contains("monitorbuiltin"))
        assertTrue(xml.contains("/usr/share/backgrounds/xfce/xfce-blue.jpg"))
        RootfsSetup.ensureBackdrop(rootfs)
        val again = File(
            rootfs,
            "root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
        ).readText()
        assertEquals(4, again.split("last-image").size - 1)
    }

    private fun shSyntax(script: File): Int =
        ProcessBuilder("/bin/sh", "-n", script.absolutePath)
            .redirectErrorStream(true)
            .start()
            .waitFor()
}
