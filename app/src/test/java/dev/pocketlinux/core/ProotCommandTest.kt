package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProotCommandTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun spec(
        cfg: InstanceConfig = InstanceConfig(),
        rootfs: File = tmp.newFolder(),
        cache: File = tmp.newFolder(),
        command: List<String> = ProotCommand.desktopCommand()
    ) = ProotCommand.Spec(
        prootBin = "/data/app/lib/libproot.so",
        rootfs = rootfs.absolutePath,
        cacheDir = cache.absolutePath,
        extStorage = "/storage/emulated/0",
        extraBinds = listOf("--bind=/x11dir:/tmp/.X11-unix"),
        displayEnv = mapOf("POCKETLINUX_DISPLAY_DPI" to "144"),
        desktop = "xfce",
        x11Display = ":0",
        lang = "en_US.UTF-8",
        tz = "UTC",
        dnsServers = listOf("8.8.8.8"),
        cfg = cfg,
        command = command
    )

    @Test
    fun `default build contains baseline binds and desktop command`() {
        val argv = ProotCommand.build(spec())
        val s = argv.joinToString(" ")
        assertTrue(s.contains("--bind=/dev"))
        assertTrue(s.contains("--bind=/proc"))
        assertTrue(s.contains("--bind=/storage/emulated/0:/sdcard"))
        assertTrue(s.contains("--bind=/x11dir:/tmp/.X11-unix"))
        assertTrue(s.contains("-0"))
        assertTrue(s.contains("--sysvipc"))
        assertTrue(s.contains("--kernel-release=6.1.0-pocketlinux"))
        assertEquals(listOf("/bin/sh", "-c", "/start-desktop.sh"),
            argv.takeLast(3))
    }

    @Test
    fun `isolated drops sdcard but keeps app binds`() {
        val cfg = InstanceConfig(isolation = InstanceConfig.ISOLATION_ISOLATED)
        val s = ProotCommand.build(spec(cfg = cfg)).joinToString(" ")
        assertFalse(s.contains("/sdcard"))
        assertTrue(s.contains("--bind=/x11dir:/tmp/.X11-unix"))
        assertTrue(s.contains("--bind=/dev/pts"))
    }

    @Test
    fun `minimal drops sdcard and custom binds but keeps baseline`() {
        val cfg = InstanceConfig(
            isolation = InstanceConfig.ISOLATION_MINIMAL,
            binds = listOf(InstanceConfig.Mount("/x", "/y"))
        )
        val s = ProotCommand.build(spec(cfg = cfg)).joinToString(" ")
        assertFalse(s.contains("/sdcard"))
        assertFalse(s.contains("--bind=/x:/y"))
        assertFalse(s.contains("--sysvipc"))
        assertTrue(s.contains("--bind=/dev"))
        assertTrue(s.contains("--bind=/proc"))
        assertTrue(s.contains("--bind=/sys"))
    }

    @Test
    fun `custom binds are emitted`() {
        val cfg = InstanceConfig(
            binds = listOf(InstanceConfig.Mount("/storage/emulated/0/Download", "/mnt/dl"))
        )
        val s = ProotCommand.build(spec(cfg = cfg)).joinToString(" ")
        assertTrue(s.contains("--bind=/storage/emulated/0/Download:/mnt/dl"))
    }

    @Test
    fun `env overrides base entries`() {
        val cfg = InstanceConfig(startupEnv = listOf("FOO=bar", "LANG=zh_CN.UTF-8"))
        val env = ProotCommand.envOf(spec(cfg = cfg))
        assertEquals("bar", env["FOO"])
        assertEquals("zh_CN.UTF-8", env["LANG"])
        assertEquals(":0", env["DISPLAY"])
        assertEquals("/root", env["HOME"])
    }

    @Test
    fun `numeric user maps to change-id`() {
        val cfg = InstanceConfig(startupUser = "1000:1001")
        val argv = ProotCommand.build(spec(cfg = cfg))
        assertTrue(argv.contains("--change-id=1000:1001"))
        assertFalse(argv.contains("-0"))
    }

    @Test
    fun `named user resolves via passwd`() {
        val rootfs = tmp.newFolder("passwdrootfs")
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n" +
                "alice:x:1000:1000:Alice:/home/alice:/bin/sh\n"
        )
        val cfg = InstanceConfig(startupUser = "alice")
        val argv = ProotCommand.build(spec(cfg = cfg, rootfs = rootfs))
        assertTrue(argv.contains("--change-id=1000:1000"))
        assertTrue(argv.contains("--pwd=/home/alice"))
        val env = ProotCommand.envOf(spec(cfg = cfg, rootfs = rootfs))
        assertEquals("/home/alice", env["HOME"])
        assertEquals("alice", env["USER"])
    }

    @Test
    fun `unknown user falls back to root`() {
        val cfg = InstanceConfig(startupUser = "nobody_who_doesnt_exist")
        val argv = ProotCommand.build(spec(cfg = cfg))
        assertTrue(argv.contains("-0"))
    }

    @Test
    fun `command startup mode runs raw command`() {
        val argv = ProotCommand.build(
            spec(
                cfg = InstanceConfig(startupMode = InstanceConfig.STARTUP_COMMAND),
                command = ProotCommand.runCommand("firefox")
            )
        )
        assertEquals(listOf("/bin/sh", "-c", "firefox"), argv.takeLast(3))
    }

    @Test
    fun `dns override wins over detected servers`() {
        val cfg = InstanceConfig(dns = "1.1.1.1, 9.9.9.9")
        val conf = ProotCommand.dnsConf(spec(cfg = cfg))
        assertEquals("nameserver 1.1.1.1\nnameserver 9.9.9.9", conf)
    }

    @Test
    fun `extra args are split and appended`() {
        val cfg = InstanceConfig(extraArgs = "--link2symlink --pwd=/etc")
        val argv = ProotCommand.build(spec(cfg = cfg))
        assertTrue(argv.contains("--link2symlink"))
        // later --pwd overrides the earlier default
        assertEquals("/etc", argv.last { it.startsWith("--pwd=") }.removePrefix("--pwd="))
    }

    @Test
    fun `verbose adds -v9`() {
        val cfg = InstanceConfig(prootVerbose = true)
        val argv = ProotCommand.build(spec(cfg = cfg))
        val i = argv.indexOf("-v")
        assertTrue(i >= 0 && argv[i + 1] == "9")
    }

    @Test
    fun `hostname lands in env`() {
        val cfg = InstanceConfig(hostname = "mybox")
        val env = ProotCommand.envOf(spec(cfg = cfg))
        assertEquals("mybox", env["HOSTNAME"])
    }

    @Test
    fun `default config roundtrips through json`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val cfg = InstanceConfig(
            displayDpi = 240,
            binds = listOf(InstanceConfig.Mount("/a", "/b"))
        )
        val decoded = json.decodeFromString<InstanceConfig>(
            json.encodeToString(InstanceConfig.serializer(), cfg)
        )
        assertEquals(cfg, decoded)
    }

    @Test
    fun `gpu extra env is injected into argv`() {
        val gpuEnv = mapOf(
            "POCKETLINUX_GPU" to "1",
            "VTEST_SOCKET_NAME" to "/tmp/.virgl_test"
        )
        val argv = ProotCommand.build(spec(), gpuEnv)
        assertTrue(argv.contains("POCKETLINUX_GPU=1"))
        assertTrue(argv.contains("VTEST_SOCKET_NAME=/tmp/.virgl_test"))
    }

    @Test
    fun `no gpu env by default`() {
        val argv = ProotCommand.build(spec())
        assertFalse(argv.any { it.startsWith("POCKETLINUX_GPU=") })
    }

    @Test
    fun `user startupEnv overrides gpu flag`() {
        val cfg = InstanceConfig(startupEnv = listOf("POCKETLINUX_GPU=0"))
        val gpuEnv = mapOf("POCKETLINUX_GPU" to "1")
        val argv = ProotCommand.build(spec(cfg = cfg), gpuEnv)
        assertTrue(argv.contains("POCKETLINUX_GPU=0"))
        assertFalse(argv.contains("POCKETLINUX_GPU=1"))
    }

    @Test
    fun `gpuAccel defaults on and roundtrips`() {
        assertTrue(InstanceConfig().gpuAccel)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val cfg = InstanceConfig(gpuAccel = false)
        val decoded = json.decodeFromString<InstanceConfig>(
            json.encodeToString(InstanceConfig.serializer(), cfg)
        )
        assertFalse(decoded.gpuAccel)
    }
}
