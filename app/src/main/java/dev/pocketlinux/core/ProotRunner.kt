package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import dev.pocketlinux.core.DisplayConfigManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.InputStream

private const val TAG = "ProotRunner"

class ProotRunner(private val context: Context) {

    private val _outputFlow = MutableSharedFlow<String>(replay = 100)
    val outputFlow: SharedFlow<String> = _outputFlow.asSharedFlow()

    private var currentProcess: Process? = null

    suspend fun execute(
        distroId: String,
        systemId: String? = null,
        command: String,
        user: String = Config.DEFAULT_USERNAME,
        workDir: String = "/root",
        environment: Map<String, String> = emptyMap(),
        extraBindMounts: List<String> = emptyList()
    ): Int = withContext(Dispatchers.IO) {
        val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)

        if (!rootfsDir.exists()) {
            throw IllegalStateException("Rootfs not found: ${rootfsDir.absolutePath}")
        }

        val prootCmd = buildProotCommand(
            rootfsDir = rootfsDir,
            user = user,
            workDir = workDir,
            command = command,
            environment = environment,
            extraBindMounts = extraBindMounts
        )

        executeProcess(prootCmd)
    }

    suspend fun startDesktop(
        distroId: String,
        systemId: String? = null,
        desktopCommand: String = "/start-desktop.sh",
        gpuBridge: GpuBridgeManager? = null,
        audioBridge: AudioBridgeManager? = null,
        displayConfig: DisplayConfigManager.DisplayConfig? = null,

        extraEnv: Map<String, String> = emptyMap()
    ): Int = withContext(Dispatchers.IO) {
        val commandToRun = if (desktopCommand.startsWith("/")) {
            desktopCommand
        } else {
            "/$desktopCommand"
        }

        val proxyHost = System.getProperty("http.proxyHost")?.takeIf { it.isNotBlank() }
        val proxyPort = System.getProperty("http.proxyPort")?.takeIf { it.isNotBlank() }
        val socksHost = System.getProperty("socksProxyHost")?.takeIf { it.isNotBlank() }
        val socksPort = System.getProperty("socksProxyPort")?.takeIf { it.isNotBlank() } ?: "1080"

        val androidLocale = java.util.Locale.getDefault()
        val linuxLang = if (androidLocale.country.isNotEmpty()) {
            "${androidLocale.language}_${androidLocale.country.uppercase()}.UTF-8"
        } else {
            "en_US.UTF-8"
        }
        val linuxTz = java.util.TimeZone.getDefault().id

        val environment = buildMap {
            put("DISPLAY", Config.X11_DISPLAY)
            put("PULSE_SERVER", Config.PULSE_SERVER)

            if (proxyHost != null && proxyPort != null) {
                val proxyUrl = "http://$proxyHost:$proxyPort"
                put("http_proxy", proxyUrl)
                put("https_proxy", proxyUrl)
                put("HTTP_PROXY", proxyUrl)
                put("HTTPS_PROXY", proxyUrl)
                put("no_proxy", "localhost,127.0.0.1,::1")
                put("NO_PROXY", "localhost,127.0.0.1,::1")
            }

            if (socksHost != null) {
                val socksUrl = "socks5://$socksHost:$socksPort"
                put("ALL_PROXY", socksUrl)
                put("all_proxy", socksUrl)
                if (proxyHost == null) {
                    put("http_proxy", socksUrl)
                    put("https_proxy", socksUrl)
                    put("HTTP_PROXY", socksUrl)
                    put("HTTPS_PROXY", socksUrl)
                }
                if (!containsKey("no_proxy")) {
                    put("no_proxy", "localhost,127.0.0.1,::1")
                    put("NO_PROXY", "localhost,127.0.0.1,::1")
                }
            }
            put("XDG_RUNTIME_DIR", "/tmp/runtime-user")
            put("LANG", linuxLang)
            put("LC_ALL", linuxLang)
            put("TZ", linuxTz)

            displayConfig?.let {
                putAll(DisplayConfigManager(context).getEnvironment(it))
            }

            gpuBridge?.getEnvironment()?.let { putAll(it) }

            audioBridge?.getEnvironment()?.let { putAll(it) }

            putAll(extraEnv)
        }

        execute(
            distroId = distroId,
            systemId = systemId,
            command = commandToRun,
            environment = environment,
            extraBindMounts = gpuBridge?.getBindMounts() ?: emptyList()
        )
    }

    private fun resolveProotBinary(): String {
        val prootBinary = Config.getProotBinary(context)
        if (prootBinary.exists() && prootBinary.canExecute()) {
            return prootBinary.absolutePath
        }

        val termuxProot = runCatching {
            val termuxInfo = context.packageManager.getApplicationInfo("com.termux", 0)
            File(termuxInfo.dataDir, "files/usr/bin/proot")
        }.getOrNull()

        return if (termuxProot?.exists() == true) termuxProot.absolutePath else "proot"
    }

    private fun getBindMounts(): List<String> = buildList {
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
            DnsHelper.writeResolvConf(context, dnsFile)
            add("--bind=${dnsFile.absolutePath}:/etc/resolv.conf")
        } catch (_: Exception) {

        }

        try {
            val storageDir = File("/storage")
            if (storageDir.isDirectory) {
                storageDir.listFiles()
                    ?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" }
                    ?.forEachIndexed { idx, usbDir ->
                        val mountTarget = "/media/usb${if (idx == 0) "" else idx.toString()}"
                        add("--bind=${usbDir.absolutePath}:$mountTarget")
                    }
            }
        } catch (_: Exception) {}

        if (File("/dev/kvm").exists()) add("--bind=/dev/kvm")
        if (File("/dev/net/tun").exists()) add("--bind=/dev/net/tun")
        val driDir = File("/dev/dri")
        if (driDir.exists() && driDir.isDirectory) add("--bind=/dev/dri")

        if (File("/dev/fuse").exists()) add("--bind=/dev/fuse")
    }

    private fun buildProotCommand(
        rootfsDir: File,
        user: String,
        workDir: String,
        command: String,
        environment: Map<String, String>,
        extraBindMounts: List<String> = emptyList()
    ): List<String> {
        val normalizedUser = user.ifBlank { Config.DEFAULT_USERNAME }
        val homeDir = if (normalizedUser == "root") "/root" else "/home/$normalizedUser"

        return buildList {
            add(resolveProotBinary())

            add("--rootfs=${rootfsDir.absolutePath}")

            addAll(getBindMounts())

            addAll(extraBindMounts)

            add("-0")
            if (Config.PROOT_LINK2SYMLINK) {
                add("--link2symlink")
            }
            add("--kill-on-exit")

            add("--sysvipc")
            add("--kernel-release=6.1.0-pocketlinux")

            if (File(rootfsDir, "usr/bin/qemu-x86_64-static").exists()) {
                add("--qemu=/usr/bin/qemu-x86_64-static")
            }

            add("--pwd=$workDir")

            add("/usr/bin/env")
            add("-i")
            add("HOME=$homeDir")
            add("USER=$normalizedUser")
            add("TERM=xterm-256color")
            add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add("TMPDIR=/tmp")

            add("MALLOC_ARENA_MAX=2")
            add("MALLOC_TRIM_THRESHOLD_=131072")
            add("MALLOC_MMAP_THRESHOLD_=131072")

            environment.forEach { (key, value) ->
                add("$key=$value")
            }

            add(Config.DEFAULT_SHELL)
            add("-c")
            add(command)
        }
    }

    private suspend fun executeProcess(command: List<String>): Int {
        return try {

            val tallocLibDir = ensureTallocSymlink()

            val processBuilder = ProcessBuilder(command)
                .redirectErrorStream(true)
                .directory(context.filesDir)

            val env = processBuilder.environment()
            val bootstrapDir = Config.getBootstrapDir(context)
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            val prootLoader = Config.getProotLoader(context)
            env["LD_LIBRARY_PATH"] = "${tallocLibDir.absolutePath}:$nativeLibDir:${bootstrapDir}/lib:${bootstrapDir}/usr/lib"
            env["PROOT_TMP_DIR"] = context.cacheDir.absolutePath
            env["PROOT_LOADER"] = prootLoader.absolutePath

            env["QEMU_CPU"] = "max"

            env["QEMU_STACK_SIZE"] = "67108864"

            val savedPriority = android.os.Process.getThreadPriority(android.os.Process.myTid())
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Exception) {}
            val process = processBuilder.start()
            try { android.os.Process.setThreadPriority(savedPriority) } catch (_: Exception) {}
            currentProcess = process

            val perfCores = CpuAffinityManager.getPerformanceCores()
            val prootPid = CpuAffinityManager.getProcessPid(process)
            if (perfCores != null && prootPid != null) {
                CpuAffinityManager.setAffinity(prootPid, perfCores)
            }

            coroutineScope {
                launch {
                    readStream(process.inputStream)
                }

                val exitCode = process.waitFor()
                currentProcess = null
                exitCode
            }

        } catch (e: Exception) {
            _outputFlow.emit("Error: ${e.message}")
            -1
        }
    }

    private suspend fun readStream(stream: InputStream) {
        try {

            java.io.BufferedReader(stream.reader(), 32768).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    line?.let { _outputFlow.emit(it) }
                }
            }
        } catch (e: Exception) {
            _outputFlow.emit("Stream error: ${e.message}")
        }
    }

    fun kill() {
        currentProcess?.let { process ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.destroyForcibly()
            } else {
                process.destroy()
            }
        }
        currentProcess = null
    }

    fun isRunning(): Boolean {
        val process = currentProcess ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.isAlive
        } else {
            try {
                process.exitValue()
                false
            } catch (_: IllegalThreadStateException) {
                true
            }
        }
    }

    @Volatile private var tallocLibDirCached: File? = null

    private fun ensureTallocSymlink(): File {
        tallocLibDirCached?.let { return it }
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val libDir = File(context.filesDir, "lib")
        libDir.mkdirs()

        val symlink = File(libDir, "libtalloc.so.2")
        val target = File(nativeLibDir, "libtalloc.so")

        if (!symlink.exists() || (symlink.exists() && symlink.canonicalPath != target.canonicalPath)) {
            symlink.delete()
            try {
                Os.symlink(target.absolutePath, symlink.absolutePath)
            } catch (e: Exception) {

                target.copyTo(symlink, overwrite = true)
            }
        }

        return libDir.also { tallocLibDirCached = it }
    }

    fun buildInteractiveShellCommand(
        distroId: String,
        systemId: String? = null,
        user: String = Config.DEFAULT_USERNAME,
        environment: Map<String, String> = emptyMap()
    ): ShellCommand {
        val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)
        val bootstrapDir = Config.getBootstrapDir(context)
        val normalizedUser = user.ifBlank { Config.DEFAULT_USERNAME }
        val homeDir = if (normalizedUser == "root") "/root" else "/home/$normalizedUser"

        val tallocLibDir = ensureTallocSymlink()
        val proot = resolveProotBinary()

        val args = buildList {

            add("--rootfs=${rootfsDir.absolutePath}")

            addAll(getBindMounts())

            add("-0")
            if (Config.PROOT_LINK2SYMLINK) {
                add("--link2symlink")
            }
            add("--kill-on-exit")

            add("--sysvipc")
            add("--kernel-release=6.1.0-pocketlinux")

            add("--pwd=$homeDir")

            add(Config.DEFAULT_SHELL)
            add("-l")
        }

        val nativeLibDir = context.applicationInfo.nativeLibraryDir

        val prootLoader = Config.getProotLoader(context)

        val env = buildMap {

            put("LD_LIBRARY_PATH", "${tallocLibDir.absolutePath}:$nativeLibDir:${bootstrapDir.absolutePath}/lib:${bootstrapDir.absolutePath}/usr/lib")
            put("PROOT_TMP_DIR", context.cacheDir.absolutePath)

            put("PROOT_LOADER", prootLoader.absolutePath)

            put("QEMU_CPU", "max")
            put("QEMU_STACK_SIZE", "67108864")
            put("HOME", homeDir)
            put("USER", normalizedUser)
            put("TERM", "xterm-256color")
            put("LANG", "C.UTF-8")
            put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")

            put("MALLOC_ARENA_MAX", "2")
            put("MALLOC_TRIM_THRESHOLD_", "131072")
            put("MALLOC_MMAP_THRESHOLD_", "131072")
            putAll(environment)
        }

        val cmd = ShellCommand(
            path = proot,
            args = args.toTypedArray(),
            env = env,
            cwd = rootfsDir.absolutePath
        )

        Log.d(TAG, "Proot binary: $proot")
        Log.d(TAG, "Proot args: ${args.joinToString(" ")}")
        Log.d(TAG, "Rootfs: ${rootfsDir.absolutePath}")
        Log.d(TAG, "Env: $env")

        return cmd
    }

    data class ShellCommand(
        val path: String,
        val args: Array<String>,
        val env: Map<String, String>,
        val cwd: String
    )

    companion object {

        fun isProotAvailable(context: Context): Boolean {
            val prootBinary = Config.getProotBinary(context)
            return prootBinary.exists() && prootBinary.canExecute()
        }
    }
}
