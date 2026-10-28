package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class Vm(private val context: Context) {

    private var process: Process? = null

    data class SessionResult(val code: Int, val detail: String)

    suspend fun start(
        system: InstalledSystem,
        displayConfig: DisplayConfigManager.DisplayConfig? = null,
        extraBinds: List<String> = emptyList(),
        onRunning: () -> Unit = {},
        onOutput: (String) -> Unit = {}
    ): SessionResult = withContext(Dispatchers.IO) {
        val rootfsDir = Config.getSystemRootfs(context, system.id)
        if (!rootfsDir.exists()) {
            return@withContext SessionResult(-1, "Rootfs is missing")
        }
        val guestTmp = Config.getGuestTmpDir(context).apply { mkdirs() }
        val sessionLog = File(guestTmp, DesktopLaunch.LOG_NAME)
        runCatching { sessionLog.writeText("") }
        val pidFile = Config.getSessionPidFile(context)
        pidFile.delete()

        val tallocLibDir = ensureTallocSymlink()
        val nativeLibDir = context.applicationInfo.nativeLibraryDir

        val androidLocale = java.util.Locale.getDefault()
        val lang = if (androidLocale.country.isNotEmpty()) {
            "${androidLocale.language}_${androidLocale.country.uppercase()}.UTF-8"
        } else {
            "en_US.UTF-8"
        }

        val command = buildList {
            add(Config.getProotBinary(context).absolutePath)
            add("--rootfs=${rootfsDir.absolutePath}")
            addAll(bindMounts())
            addAll(extraBinds)
            add("-0")
            add("--link2symlink")
            add("--kill-on-exit")
            add("--sysvipc")
            add("--kernel-release=6.1.0-pocketlinux")
            add("--pwd=/root")
            add("/usr/bin/env")
            add("-i")
            add("HOME=/root")
            add("USER=root")
            add("TERM=xterm-256color")
            add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add("TMPDIR=/tmp")
            add("MALLOC_ARENA_MAX=2")
            add("DISPLAY=${Config.X11_DISPLAY}")
            add("LANG=$lang")
            add("LC_ALL=$lang")
            add("TZ=${java.util.TimeZone.getDefault().id}")
            addAll(
                DesktopLaunch.environment(
                    desktop = system.desktop,
                    width = displayConfig?.width ?: 1280,
                    height = displayConfig?.height ?: 720,
                    dpi = displayConfig?.dpi ?: 144
                )
            )
            add("/bin/sh")
            add("/start-desktop.sh")
        }

        DesktopLaunch.installScript(rootfsDir, system.desktop)

        val launcher = File(context.filesDir, "run-session.sh")
        launcher.writeText(SessionProcess.launcherScript(pidFile, command))
        launcher.setExecutable(true, false)

        try {
            val processBuilder = ProcessBuilder("/system/bin/sh", launcher.absolutePath)
                .redirectErrorStream(true)
                .directory(context.filesDir)
            processBuilder.environment().apply {
                put("LD_LIBRARY_PATH", "$tallocLibDir:$nativeLibDir")
                put("PROOT_TMP_DIR", Config.getProotTmpDir(context).apply { mkdirs() }.absolutePath)
                put("PROOT_LOADER", Config.getProotLoader(context).absolutePath)
            }

            val started = processBuilder.start()
            process = started
            val hostLog = StringBuilder()
            val pump = Thread {
                started.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        synchronized(hostLog) {
                            hostLog.append(String(buffer, 0, n, Charsets.UTF_8))
                            if (hostLog.length > 24_000) hostLog.delete(0, hostLog.length - 16_000)
                        }
                    }
                }
            }.apply { isDaemon = true }
            pump.start()
            val watching = AtomicBoolean(true)
            val guestWatch = Thread {
                var last = ""
                while (watching.get()) {
                    val tail = runCatching { DesktopLaunch.tail(sessionLog.readText()) }.getOrDefault("")
                    if (tail.isNotBlank() && tail != last) {
                        last = tail
                        onOutput(tail)
                    }
                    try {
                        Thread.sleep(400)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }.apply { isDaemon = true; name = "pocket-session-log" }
            guestWatch.start()
            onRunning()
            val code = started.waitFor()
            watching.set(false)
            guestWatch.interrupt()
            guestWatch.join(1000)
            pump.join(1000)
            if (process === started) process = null
            val hostTail = synchronized(hostLog) { DesktopLaunch.tail(hostLog.toString()) }
            val guestTail = runCatching { DesktopLaunch.tail(sessionLog.readText()) }.getOrDefault("")
            val detail = listOf(hostTail, guestTail).filter { it.isNotBlank() }.joinToString("\n")
            SessionResult(code, detail.ifBlank { "Desktop exited ($code)" })
        } catch (e: Exception) {
            SessionResult(-1, e.message ?: "Failed to start the desktop")
        }
    }

    fun kill() {
        val started = process ?: return
        process = null
        val pid = SessionProcess.readPid(Config.getSessionPidFile(context)) ?: unixPid(started)
        if (pid == null) {
            started.destroy()
        } else {
            signal(pid, OsConstants.SIGTERM)
        }
        Thread {
            if (!awaitExit(started, 1_500)) {
                signal(pid, OsConstants.SIGKILL)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    started.destroyForcibly()
                } else {
                    started.destroy()
                }
            }
        }.apply {
            isDaemon = true
            name = "pocket-session-kill"
            start()
        }
    }

    private fun signal(pid: Int?, signo: Int) {
        if (pid == null) return
        // The group signal is a no-op when this pid is not a session leader.
        runCatching { Os.kill(-pid, signo) }
        runCatching { Os.kill(pid, signo) }
    }

    private fun awaitExit(started: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive(started)) return true
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                break
            }
        }
        return !isAlive(started)
    }

    private fun isAlive(started: Process): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            started.isAlive
        } else {
            try {
                started.exitValue()
                false
            } catch (_: IllegalThreadStateException) {
                true
            }
        }
    }

    private fun unixPid(started: Process): Int? {
        val method = runCatching { started.javaClass.methods.firstOrNull { it.name == "pid" && it.parameterCount == 0 } }.getOrNull()
        if (method != null) {
            val value = runCatching { method.invoke(started) }.getOrNull()
            when (value) {
                is Int -> if (value > 0) return value
                is Long -> if (value > 0) return value.toInt()
            }
        }
        var cls: Class<*>? = started.javaClass
        while (cls != null) {
            val field = runCatching { cls.getDeclaredField("pid") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                val value = runCatching { field.get(started) }.getOrNull()
                when (value) {
                    is Int -> if (value > 0) return value
                    is Long -> if (value > 0) return value.toInt()
                }
            }
            cls = cls.superclass
        }
        return null
    }

    fun isRunning(): Boolean {
        val p = process ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            p.isAlive
        } else {
            try { p.exitValue(); false } catch (_: IllegalThreadStateException) { true }
        }
    }

    private fun bindMounts(): List<String> = buildList {
        add("--bind=/dev")
        add("--bind=/dev/urandom:/dev/random")
        add("--bind=/proc")
        add("--bind=/proc/self/fd:/dev/fd")
        add("--bind=/sys")
        add("--bind=/dev/pts")
        add("--bind=/storage/emulated/0:/sdcard")
        val guestTmp = Config.getGuestTmpDir(context).also { it.mkdirs() }
        add("--bind=${guestTmp.absolutePath}:/tmp")

        val shmDir = File(context.filesDir, "shm").also { it.mkdirs() }
        add("--bind=${shmDir.absolutePath}:/dev/shm")

        val runDir = File(context.filesDir, "run").also { it.mkdirs() }
        add("--bind=${runDir.absolutePath}:/run")

        val dnsFile = File(context.filesDir, "resolv.conf")
        try {
            dnsFile.writeText(NetDns.resolvConf(NetDns.serversFrom(context)))
            add("--bind=${dnsFile.absolutePath}:/etc/resolv.conf")
        } catch (_: Exception) {}
    }

    @Volatile private var tallocLibDirCached: File? = null

    private fun ensureTallocSymlink(): File {
        tallocLibDirCached?.let { return it }
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val libDir = File(context.filesDir, "lib").apply { mkdirs() }
        val symlink = File(libDir, "libtalloc.so.2")
        val target = File(nativeLibDir, "libtalloc.so")
        if (!symlink.exists() || symlink.canonicalPath != target.canonicalPath) {
            symlink.delete()
            try {
                Os.symlink(target.absolutePath, symlink.absolutePath)
            } catch (_: Exception) {
                target.copyTo(symlink, overwrite = true)
            }
        }
        return libDir.also { tallocLibDirCached = it }
    }
}
