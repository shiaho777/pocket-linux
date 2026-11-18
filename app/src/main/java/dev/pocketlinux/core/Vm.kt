package dev.pocketlinux.core

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Environment
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.Writer

class Vm(private val context: Context) {

    private var process: Process? = null
    /** A kill() that arrived before start() spawned its process; the spawn
     *  path consumes it so the late process dies immediately. */
    private var killRequested = false

    @Volatile
    var suspended = false
        private set

    /** The run of the most recent start()/spawnShell(). */
    @Volatile
    var lastLog: File? = null
        private set

    private fun buildSpec(
        system: InstalledSystem,
        cfg: InstanceConfig,
        displayConfig: DisplayConfigManager.DisplayConfig?,
        extraBinds: List<String>,
        command: List<String>
    ): ProotCommand.Spec {
        val androidLocale = java.util.Locale.getDefault()
        val lang = if (androidLocale.country.isNotEmpty()) {
            "${androidLocale.language}_${androidLocale.country.uppercase()}.UTF-8"
        } else {
            "en_US.UTF-8"
        }
        val extStorage = runCatching { Environment.getExternalStorageDirectory() }
            .getOrNull()?.takeIf { it.isDirectory }?.absolutePath
        return ProotCommand.Spec(
            prootBin = Config.getProotBinary(context).absolutePath,
            rootfs = Config.getSystemRootfs(context, system.id).absolutePath,
            cacheDir = context.cacheDir.absolutePath,
            extStorage = extStorage,
            extraBinds = extraBinds,
            displayEnv = displayConfig?.let {
                DisplayConfigManager(context).getEnvironment(it)
            }.orEmpty(),
            desktop = system.desktop,
            x11Display = Config.X11_DISPLAY,
            lang = lang,
            tz = java.util.TimeZone.getDefault().id,
            dnsServers = detectDns(),
            cfg = cfg,
            command = command
        )
    }

    private fun prootEnvironment(): Map<String, String> {
        val tallocLibDir = ensureTallocSymlink()
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return mapOf(
            "LD_LIBRARY_PATH" to "$tallocLibDir:$nativeLibDir",
            "PROOT_TMP_DIR" to context.cacheDir.absolutePath,
            "PROOT_LOADER" to Config.getProotLoader(context).absolutePath
        )
    }

    private fun spawn(argv: List<String>): Process =
        ProcessBuilder(argv)
            .redirectErrorStream(true)
            .directory(context.filesDir)
            .apply { environment().putAll(prootEnvironment()) }
            .start()

    private fun commandFor(cfg: InstanceConfig): List<String> = when (cfg.startupMode) {
        InstanceConfig.STARTUP_COMMAND ->
            if (cfg.startupCommand.isNotBlank()) ProotCommand.runCommand(cfg.startupCommand)
            else ProotCommand.desktopCommand()
        else -> ProotCommand.desktopCommand()
    }

    suspend fun start(
        system: InstalledSystem,
        cfg: InstanceConfig,
        displayConfig: DisplayConfigManager.DisplayConfig? = null,
        extraBinds: List<String> = emptyList(),
        gpuActive: Boolean = false,
        virglGuestSocket: String = "/tmp/.virgl_test",
        commandOverride: List<String>? = null
    ): Int = withContext(Dispatchers.IO) {
        val rootfsDir = Config.getSystemRootfs(context, system.id)
        if (!rootfsDir.exists()) return@withContext -1

        applyHostname(rootfsDir, cfg)
        // Existing installs keep the script that was baked at extract time.
        // Rewrite it on every start so a launcher fix reaches them, and drop
        // ICE lock files before the guest can sleep on a stale hardlink.
        installGlBypass(rootfsDir)
        RootfsSetup.writeLauncher(rootfsDir, system.desktop)
        RootfsSetup.ensureBackdrop(rootfsDir)
        RootfsSetup.clearStaleSessionLocks(context.cacheDir, rootfsDir)

        // GPU accel: tell the launcher script to use the virgl driver and
        // point Mesa at the host's vtest socket. The socket dir is already
        // bound at /tmp by ProotCommand's normal-mode binds.
        val gpuBinds = extraBinds.toMutableList()
        val gpuEnv = if (gpuActive) {
            mapOf(
                "POCKETLINUX_GPU" to "1",
                "VTEST_SOCKET_NAME" to virglGuestSocket
            )
        } else emptyMap()

        val logFile = sessionLogFile(system.id)
        val spec = buildSpec(system, cfg, displayConfig, gpuBinds, commandOverride ?: commandFor(cfg))
        val argv = ProotCommand.build(spec, gpuEnv)

        try {
            // A display-failure abort can land while we're still preparing:
            // kill() before spawn is a no-op, and without these checks the
            // proot would spawn afterwards with nobody left to stop it.
            currentCoroutineContext().ensureActive()
            val started: Process
            synchronized(this) {
                // ensureActive() ran just above; kill() racing this block is
                // handled by killRequested below (no suspension inside).
                started = spawn(argv)
                process = started
                if (killRequested) {
                    killRequested = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) started.destroyForcibly()
                    else started.destroy()
                }
            }
            Thread {
                pumpOutput(started, logFile)
            }.apply { isDaemon = true }.start()
            val code = started.waitFor()
            android.util.Log.i("Vm", "proot exited code=$code")
            synchronized(this) { if (process === started) process = null }
            code
        } catch (e: kotlinx.coroutines.CancellationException) {
            synchronized(this) {
                process?.let {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) it.destroyForcibly()
                    else it.destroy()
                }
                process = null
            }
            throw e
        } catch (e: Exception) {
            appendLog(logFile, "spawn failed: $e")
            -1
        }
    }

    /** Interactive variant for the console screen: the caller owns the
     *  process streams (stdin/stdout) instead of the log pump. */
    fun spawnShell(system: InstalledSystem, cfg: InstanceConfig): Process? {
        val rootfsDir = Config.getSystemRootfs(context, system.id)
        if (!rootfsDir.exists()) return null
        applyHostname(rootfsDir, cfg)
        // Bind the X socket dir anyway: DISPLAY is in the env, so a GUI app
        // launched from the shell connects as soon as the X server runs.
        val x11UnixDir = File(context.cacheDir, ".X11-unix").apply { mkdirs() }
        val argv = ProotCommand.build(
            buildSpec(
                system, cfg, null,
                listOf("--bind=${x11UnixDir.absolutePath}:/tmp/.X11-unix"),
                ProotCommand.shellCommand()
            )
        )
        lastLog = sessionLogFile(system.id)
        return runCatching { spawn(argv) }.getOrNull()
    }

    /** Mirror proot's stdout/stderr to logcat (rate-limited — a noisy guest
     *  can emit thousands of lines/s, each Log.i is a JNI+binder round-trip)
     *  and to the per-instance session log (unabridged, capped in size). */
    private fun pumpOutput(p: Process, logFile: File) {
        var writer: Writer? = null
        try {
            logFile.parentFile?.mkdirs()
            writer = logFile.bufferedWriter()
            var fileBytes = 0L
            var truncated = false
            var windowStart = System.currentTimeMillis()
            var budget = 40
            var dropped = 0
            p.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val now = System.currentTimeMillis()
                    if (now - windowStart > 1000) {
                        if (dropped > 0) android.util.Log.i("Vm", "… +$dropped more lines")
                        dropped = 0
                        windowStart = now
                        budget = 40
                    }
                    if (budget > 0) {
                        budget--
                        android.util.Log.i("Vm", line)
                    } else {
                        dropped++
                    }
                    if (!truncated) {
                        writer.write(line)
                        writer.write("\n")
                        fileBytes += line.length + 1
                        if (fileBytes > LOG_CAP_BYTES) {
                            truncated = true
                            writer.write("… log truncated at ${LOG_CAP_BYTES / 1_000_000}MB …\n")
                        }
                    }
                }
                writer.flush()
            }
        } catch (_: java.io.IOException) {
            // Pipe closed by kill()/process exit — normal teardown.
        } finally {
            runCatching { writer?.close() }
        }
    }

    private fun sessionLogFile(systemId: String): File =
        File(Config.getSystemDir(context, systemId), "session.log")
            .also { lastLog = it }

    private fun appendLog(f: File, msg: String) {
        runCatching {
            f.parentFile?.mkdirs()
            f.appendText("$msg\n")
        }
    }

    /** Copy the guest LD_PRELOAD that keeps the desktop shell off llvmpipe.
     *  A missing asset leaves the previous (slower) startup path in place. */
    private fun installGlBypass(rootfsDir: File) {
        runCatching {
            context.assets.open("libpocket-nogl.so").use { input ->
                val dir = File(rootfsDir, "usr/lib/pocketlinux").apply { mkdirs() }
                val out = File(dir, "libpocket-nogl.so")
                out.outputStream().use { output -> input.copyTo(output) }
                out.setReadable(true, false)
            }
        }
    }

    /** Hostname can't be faked syscall-side (proot spoofs only the release
     *  string), so persist it into the guest's /etc files — that's what
     *  hostname(1) and sudo actually read. */
    private fun applyHostname(rootfsDir: File, cfg: InstanceConfig) {
        val h = cfg.hostname.trim()
        if (h.isEmpty()) return
        runCatching {
            val etc = File(rootfsDir, "etc").apply { mkdirs() }
            File(etc, "hostname").writeText("$h\n")
            val hosts = File(etc, "hosts")
            val body = hosts.takeIf { it.exists() }?.readText().orEmpty()
            if (!body.contains(h)) {
                hosts.writeText(
                    body.trimEnd() + "\n127.0.1.1\t$h\n"
                )
            }
        }
    }

    private fun detectDns(): List<String> {
        // net.dns* system properties are unreadable to apps on modern
        // Android — ask ConnectivityManager for the active network's real
        // resolvers instead. glibc caps nameservers at 3 anyway.
        val dns = mutableListOf<String>()
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
            cm?.activeNetwork
                ?.let { cm.getLinkProperties(it) }
                ?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                ?.let { dns.addAll(it) }
        }
        if (dns.isEmpty()) dns.addAll(listOf("223.5.5.5", "119.29.29.29", "8.8.8.8"))
        return dns
    }

    fun kill() {
        val started: Process?
        val frozen: Boolean
        synchronized(this) {
            started = process
            frozen = suspended
            if (started == null) {
                // start() may be between its cancellation check and spawn —
                // remember the request so the spawn path kills it on arrival.
                killRequested = true
            }
            process = null
        }
        suspended = false
        if (started == null) return
        // A stopped task does not run a SIGTERM handler. Frozen sessions
        // are signalled with SIGKILL, which is delivered immediately.
        // Running ones get SIGTERM first so proot's --kill-on-exit reaps
        // the guest tree; escalate only if it doesn't exit in time.
        signalTree(if (frozen) OsConstants.SIGKILL else OsConstants.SIGTERM)
        started.destroy()
        Thread {
            if (!awaitExit(started, 1_500)) {
                signalTree(OsConstants.SIGKILL)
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

    private fun signalTree(sig: Int) {
        val root = findProotPid() ?: return
        descendantPids(root).forEach { signal(it, sig) }
        signal(root, sig)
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

    /**
     * Freeze/resume the whole proot process tree (SIGSTOP/SIGCONT). The
     * tracer itself is stopped last and resumed first: a stopped tracer
     * just leaves pending ptrace events queued, while the seccomp fast
     * path would keep un-intercepted children running — so every
     * descendant must be signalled explicitly. While suspended the
     * guest burns ~0 CPU yet keeps its memory, so resuming is instant
     * compared to a cold start. SIGKILL still works on stopped tasks,
     * so kill() needs no special-casing.
     */
    fun setSuspended(suspend: Boolean) {
        if (suspended == suspend) return
        suspended = suspend
        val root = findProotPid() ?: return
        val descendants = descendantPids(root)
        if (suspend) {
            descendants.forEach { signal(it, OsConstants.SIGSTOP) }
            signal(root, OsConstants.SIGSTOP)
        } else {
            signal(root, OsConstants.SIGCONT)
            descendants.forEach { signal(it, OsConstants.SIGCONT) }
        }
        android.util.Log.i("Vm", "session ${if (suspend) "frozen" else "resumed"} (proot=$root, ${descendants.size} tasks)")
    }

    private fun signal(pid: Int, sig: Int) {
        try { Os.kill(pid, sig) } catch (_: Exception) {}
    }

    private fun findProotPid(): Int? {
        // Only ever signal the process THIS Vm spawned. Scanning children by
        // cmdline could pick a concurrently running console ShellSession's
        // proot and freeze the wrong session.
        val p = process ?: return null
        val pid = processPid(p) ?: return null
        // Guard against pid reuse: confirm the pid still names a proot.
        val cmdline = runCatching {
            File("/proc/$pid/cmdline").readText().substringBefore('\u0000')
        }.getOrNull() ?: return null
        return if (cmdline.contains("proot")) pid else null
    }

    /** java.lang.Process keeps the pid in a private field on Android
     *  (UNIXProcess/ProcessImpl); there is no public pid() before API 26
     *  equivalents we can rely on across OEM builds. */
    private fun processPid(p: Process): Int? = runCatching {
        val f = p.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        f.getInt(p)
    }.getOrNull()

    private fun descendantPids(root: Int): List<Int> {
        val childrenOf = mutableMapOf<Int, MutableList<Int>>()
        forEachProcPid { pid, ppid ->
            childrenOf.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        val out = mutableListOf<Int>()
        val queue = ArrayDeque<Int>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            childrenOf[pid]?.forEach { child ->
                out += child
                queue.add(child)
            }
        }
        return out
    }

    private inline fun forEachProcPid(block: (pid: Int, ppid: Int) -> Unit) {
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            runCatching {
                // comm may contain spaces/parens — parse fields after the
                // last ')': state, ppid, ...
                val stat = File(dir, "stat").readText()
                val ppid = stat.substringAfterLast(')').trim()
                    .split(Regex("\\s+"))[1].toInt()
                block(pid, ppid)
            }
        }
    }

    fun isRunning(): Boolean {
        val p = process ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            p.isAlive
        } else {
            try { p.exitValue(); false } catch (_: IllegalThreadStateException) { true }
        }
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

    companion object {
        /** Per-session guest log ceiling — proot -v9 on a chatty rootfs can
         *  otherwise fill the disk. */
        private const val LOG_CAP_BYTES = 8L * 1024 * 1024

        fun sessionLogPath(context: Context, systemId: String): File =
            File(Config.getSystemDir(context, systemId), "session.log")
    }
}
