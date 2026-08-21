package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class Vm(private val context: Context) {

    private var process: Process? = null

    suspend fun start(
        system: InstalledSystem,
        displayConfig: DisplayConfigManager.DisplayConfig? = null,
        extraBinds: List<String> = emptyList()
    ): Int = withContext(Dispatchers.IO) {
        val rootfsDir = Config.getSystemRootfs(context, system.id)
        if (!rootfsDir.exists()) {
            return@withContext -1
        }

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
            add("POCKETLINUX_DESKTOP=${system.desktop}")
            add("DISPLAY=${Config.X11_DISPLAY}")
            add("LANG=$lang")
            add("LC_ALL=$lang")
            add("TZ=${java.util.TimeZone.getDefault().id}")
            displayConfig?.let {
                addAll(
                    DisplayConfigManager(context).getEnvironment(it).map { (k, v) -> "$k=$v" }
                )
            }
            add("/bin/sh")
            add("-c")
            add("/start-desktop.sh")
        }

        try {
            val processBuilder = ProcessBuilder(command)
                .redirectErrorStream(true)
                .directory(context.filesDir)
            processBuilder.environment().apply {
                put("LD_LIBRARY_PATH", "$tallocLibDir:$nativeLibDir")
                put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
                put("PROOT_LOADER", Config.getProotLoader(context).absolutePath)
            }

            val started = processBuilder.start()
            process = started
            Thread {
                started.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (input.read(buffer) != -1) { /* drain, never buffer */ }
                }
            }.apply { isDaemon = true }.start()
            started.waitFor().also { if (process === started) process = null }
        } catch (_: Exception) {
            -1
        }
    }

    fun kill() {
        process?.let { p ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) p.destroyForcibly() else p.destroy()
        }
        process = null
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
        add("--bind=${context.cacheDir.absolutePath}:/tmp")

        val shmDir = File(context.cacheDir, "shm").also { it.mkdirs() }
        add("--bind=${shmDir.absolutePath}:/dev/shm")

        val runDir = File(context.cacheDir, "run").also { it.mkdirs() }
        add("--bind=${runDir.absolutePath}:/run")

        val dnsFile = File(context.cacheDir, "resolv.conf")
        try {
            dnsFile.writeText(buildDnsConf())
            add("--bind=${dnsFile.absolutePath}:/etc/resolv.conf")
        } catch (_: Exception) {}
    }

    private fun buildDnsConf(): String {
        val dns = mutableListOf<String>()
        runCatching {
            val props = System.getProperties()
            (props.getProperty("net.dns1") ?: "").takeIf { it.isNotBlank() }?.let { dns.add(it) }
        }
        if (dns.isEmpty()) dns.addAll(listOf("223.5.5.5", "119.29.29.29", "8.8.8.8"))
        return dns.joinToString("\n") { "nameserver $it" }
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
