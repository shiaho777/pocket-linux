package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.InputStream

private const val TAG = "ProotRunner"

/**
 * PRoot runner for executing commands in Linux rootfs
 */
class ProotRunner(private val context: Context) {

    private val _outputFlow = MutableSharedFlow<String>(replay = 100)
    val outputFlow: SharedFlow<String> = _outputFlow.asSharedFlow()

    private var currentProcess: Process? = null

    /**
     * Execute a command in the specified rootfs
     */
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

    /**
     * Execute a command to start the desktop environment
     * 
     * @param gpuBridge 可选的 GPU 桥接管理器，用于传递 VirGL 环境变量
     * @param audioBridge 可选的音频桥接管理器，用于传递 PulseAudio 环境变量
     */
    suspend fun startDesktop(
        distroId: String,
        systemId: String? = null,
        desktopCommand: String = "/start-desktop.sh",
        gpuBridge: GpuBridgeManager? = null,
        audioBridge: AudioBridgeManager? = null
    ): Int = withContext(Dispatchers.IO) {
        val commandToRun = if (desktopCommand.startsWith("/")) {
            desktopCommand
        } else {
            "/$desktopCommand"
        }
        val environment = buildMap {
            put("DISPLAY", Config.X11_DISPLAY)
            put("PULSE_SERVER", Config.PULSE_SERVER)
            put("XDG_RUNTIME_DIR", "/tmp/runtime-user")
            put("LANG", "en_US.UTF-8")
            put("LC_ALL", "en_US.UTF-8")
            // 合并 GPU 加速环境变量
            gpuBridge?.getEnvironment()?.let { putAll(it) }
            // 合并音频环境变量
            audioBridge?.getEnvironment()?.let { putAll(it) }
        }

        execute(
            distroId = distroId,
            systemId = systemId,
            command = commandToRun,
            environment = environment,
            extraBindMounts = gpuBridge?.getBindMounts() ?: emptyList()
        )
    }

    /**
     * Resolve the path to the proot binary with fallback logic
     */
    private fun resolveProotBinary(): String {
        val prootBinary = Config.getProotBinary(context)
        if (prootBinary.exists() && prootBinary.canExecute()) {
            return prootBinary.absolutePath
        }

        // Try Termux proot as fallback without hardcoding app data paths.
        val termuxProot = runCatching {
            val termuxInfo = context.packageManager.getApplicationInfo("com.termux", 0)
            File(termuxInfo.dataDir, "files/usr/bin/proot")
        }.getOrNull()

        return if (termuxProot?.exists() == true) termuxProot.absolutePath else "proot"
    }

    /**
     * Get common bind mount arguments for proot
     */
    private fun getBindMounts(): List<String> = listOf(
        "--bind=/dev",
        "--bind=/dev/urandom:/dev/random",
        "--bind=/proc",
        "--bind=/sys",
        "--bind=/dev/pts",
        "--bind=/storage/emulated/0:/sdcard",
        // 绑定 cache 目录到 /tmp - X11 socket 会在这里创建
        "--bind=${context.cacheDir.absolutePath}:/tmp"
    )

    /**
     * Build proot command with all necessary arguments
     */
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

            // Root filesystem
            add("--rootfs=${rootfsDir.absolutePath}")

            // Bind mounts
            addAll(getBindMounts())
            // Extra bind mounts (e.g. VirGL socket)
            addAll(extraBindMounts)

            // PRoot options - simulate root
            add("-0")
            if (Config.PROOT_LINK2SYMLINK) {
                add("--link2symlink")
            }
            add("--kill-on-exit")
            add("--kernel-release=6.1.0-pocketlinux")

            // Working directory
            add("--pwd=$workDir")

            // Environment variables
            add("/usr/bin/env")
            add("-i")
            add("HOME=$homeDir")
            add("USER=$normalizedUser")
            add("TERM=xterm-256color")
            add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add("TMPDIR=/tmp")
            
            // Custom environment
            environment.forEach { (key, value) ->
                add("$key=$value")
            }

            // The actual command
            add(Config.DEFAULT_SHELL)
            add("-c")
            add(command)
        }
    }

    /**
     * Execute a process and capture output
     */
    private suspend fun executeProcess(command: List<String>): Int {
        return try {
            // 确保 libtalloc.so.2 符号链接存在
            val tallocLibDir = ensureTallocSymlink()
            
            val processBuilder = ProcessBuilder(command)
                .redirectErrorStream(true)
                .directory(context.filesDir)

            // Set LD_LIBRARY_PATH for proot
            val env = processBuilder.environment()
            val bootstrapDir = Config.getBootstrapDir(context)
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            val prootLoader = Config.getProotLoader(context)
            env["LD_LIBRARY_PATH"] = "${tallocLibDir.absolutePath}:$nativeLibDir:${bootstrapDir}/lib:${bootstrapDir}/usr/lib"
            env["PROOT_TMP_DIR"] = context.cacheDir.absolutePath
            env["PROOT_LOADER"] = prootLoader.absolutePath

            val process = processBuilder.start()
            currentProcess = process

            // Read output in a separate coroutine
            coroutineScope {
                launch {
                    readStream(process.inputStream)
                }
            
                // Wait for process to complete
                val exitCode = process.waitFor()
                currentProcess = null
                exitCode
            }

        } catch (e: Exception) {
            _outputFlow.emit("Error: ${e.message}")
            -1
        }
    }

    /**
     * Read stream and emit to flow
     */
    private suspend fun readStream(stream: InputStream) {
        try {
            stream.bufferedReader().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    line?.let { _outputFlow.emit(it) }
                }
            }
        } catch (e: Exception) {
            _outputFlow.emit("Stream error: ${e.message}")
        }
    }

    /**
     * Kill current process
     */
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

    /**
     * Check if a process is running
     */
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

    /**
     * 确保 libtalloc.so.2 符号链接存在
     * proot 依赖 libtalloc.so.2（SONAME），但 jniLibs 只支持 libXXX.so 命名
     */
    private fun ensureTallocSymlink(): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val libDir = File(context.filesDir, "lib")
        libDir.mkdirs()
        
        val symlink = File(libDir, "libtalloc.so.2")
        val target = File(nativeLibDir, "libtalloc.so")
        
        // 如果符号链接不存在或指向错误目标，重新创建
        if (!symlink.exists() || (symlink.exists() && symlink.canonicalPath != target.canonicalPath)) {
            symlink.delete()
            try {
                Os.symlink(target.absolutePath, symlink.absolutePath)
            } catch (e: Exception) {
                // 如果符号链接失败，尝试复制文件
                target.copyTo(symlink, overwrite = true)
            }
        }
        
        return libDir
    }

    /**
     * 获取交互式 shell 的命令行参数
     * 用于 TerminalSession 启动 proot shell
     */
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
        // 确保 libtalloc.so.2 符号链接存在
        val tallocLibDir = ensureTallocSymlink()
        val proot = resolveProotBinary()

        val args = buildList {
            // Root filesystem
            add("--rootfs=${rootfsDir.absolutePath}")

            // Bind mounts
            addAll(getBindMounts())

            // PRoot options - simulate root (required for rootfs to work properly)
            add("-0")  // Simulate root user
            if (Config.PROOT_LINK2SYMLINK) {
                add("--link2symlink")
            }
            add("--kill-on-exit")
            add("--kernel-release=6.1.0-pocketlinux")

            // Working directory
            add("--pwd=$homeDir")

            // Login shell
            add(Config.DEFAULT_SHELL)
            add("-l")
        }

        // Native library 目录（包含 libtalloc.so）
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        
        // Proot loader path
        val prootLoader = Config.getProotLoader(context)
        
        val env = buildMap {
            // LD_LIBRARY_PATH 包含符号链接目录、native lib 目录和 bootstrap 目录
            // tallocLibDir 包含 libtalloc.so.2 -> libtalloc.so 的符号链接
            put("LD_LIBRARY_PATH", "${tallocLibDir.absolutePath}:$nativeLibDir:${bootstrapDir.absolutePath}/lib:${bootstrapDir.absolutePath}/usr/lib")
            put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
            // PROOT_LOADER 是关键 - proot 需要这个 loader 来执行程序
            put("PROOT_LOADER", prootLoader.absolutePath)
            put("HOME", homeDir)
            put("USER", normalizedUser)
            put("TERM", "xterm-256color")
            put("LANG", "C.UTF-8")
            put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            putAll(environment)
        }

        val cmd = ShellCommand(
            path = proot,
            args = args.toTypedArray(),
            env = env,
            cwd = rootfsDir.absolutePath
        )
        
        // Log the full command for debugging
        Log.d(TAG, "Proot binary: $proot")
        Log.d(TAG, "Proot args: ${args.joinToString(" ")}")
        Log.d(TAG, "Rootfs: ${rootfsDir.absolutePath}")
        Log.d(TAG, "Env: $env")
        
        return cmd
    }

    /**
     * Shell 命令配置
     */
    data class ShellCommand(
        val path: String,
        val args: Array<String>,
        val env: Map<String, String>,
        val cwd: String
    )

    companion object {
        /**
         * Check if proot is available
         */
        fun isProotAvailable(context: Context): Boolean {
            val prootBinary = Config.getProotBinary(context)
            return prootBinary.exists() && prootBinary.canExecute()
        }
    }
}
