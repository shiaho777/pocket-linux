package dev.pocketlinux.terminal

import android.os.ParcelFileDescriptor
import android.os.Build
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * 终端会话
 * 
 * 管理 PTY、进程和 I/O
 */
class TerminalSession private constructor(
    val id: String,
    private val shellPath: String,
    private val args: Array<String>,
    private val env: Map<String, String>,
    private val cwd: String,
    private val columns: Int,
    private val rows: Int
) {
    private var ptmFd: ParcelFileDescriptor? = null
    private var pid: Int = -1
    private var process: Process? = null // 用于 fallback 模式
    
    private var inputStream: java.io.InputStream? = null
    private var outputStream: java.io.OutputStream? = null
    
    private var readJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO)
    private var isCleaningUp = false
    
    val emulator = TerminalEmulator(columns, rows)
    
    private val _state = MutableStateFlow(SessionState.CREATED)
    val state: StateFlow<SessionState> = _state.asStateFlow()
    
    private val _exitCode = MutableStateFlow<Int?>(null)
    val exitCode: StateFlow<Int?> = _exitCode.asStateFlow()
    
    private val _outputFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    val outputFlow: SharedFlow<ByteArray> = _outputFlow.asSharedFlow()
    
    /**
     * 启动会话
     */
    suspend fun start(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            // 尝试创建 PTY
            val result = createPty(columns, rows)
            
            if (result.process != null) {
                // Fallback 模式 - 使用 Process
                process = result.process
                inputStream = result.process.inputStream
                outputStream = result.process.outputStream
                pid = 0
            } else {
                // PTY 模式
                ptmFd = result.fd
                pid = result.pid
                val fd = ptmFd?.fileDescriptor ?: throw IOException("Failed to get PTY fd")
                inputStream = FileInputStream(fd)
                outputStream = FileOutputStream(fd)
            }
            
            _state.value = SessionState.RUNNING
            
            // 启动读取协程
            startReading()
            
            Result.success(Unit)
        } catch (e: Exception) {
            e.printStackTrace()
            _state.value = SessionState.FAILED
            Result.failure(e)
        }
    }
    
    /**
     * 向终端写入数据
     */
    suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        try {
            outputStream?.write(data)
            outputStream?.flush()
        } catch (e: IOException) {
            // PTY 可能已关闭
        }
    }
    
    /**
     * 向终端写入字符串
     */
    suspend fun write(text: String) = write(text.toByteArray())
    
    /**
     * 调整终端大小
     */
    fun resize(newColumns: Int, newRows: Int) {
        // 更新模拟器大小
        emulator.resize(newColumns, newRows)
        
        // 尝试更新 PTY 大小（如果使用真正的 PTY）
        ptmFd?.let { pfd ->
            try {
                val fdInt = pfd.fd
                if (fdInt >= 0 && TerminalJNI.isAvailable()) {
                    TerminalJNI.setPtySize(fdInt, newColumns, newRows)
                }
            } catch (e: Exception) {
                // 忽略 - fallback 模式不支持调整大小
            }
        }
    }
    
    /**
     * 发送信号
     */
    fun sendSignal(signal: Int) {
        if (pid > 0) {
            try {
                Os.kill(pid, signal)
            } catch (e: Exception) {
                // 忽略
            }
        }
    }
    
    /**
     * 终止会话
     */
    suspend fun terminate() {
        process?.let { runningProcess ->
            runCatching { runningProcess.destroy() }
            delay(500)
            val stillRunning = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runningProcess.isAlive
            } else {
                runCatching {
                    runningProcess.exitValue()
                    false
                }.getOrElse { true }
            }
            if (stillRunning) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { runningProcess.destroyForcibly() }
                } else {
                    runCatching { runningProcess.destroy() }
                }
            }
        } ?: run {
            sendSignal(OsConstants.SIGTERM)
            delay(500)
            if (state.value == SessionState.RUNNING) {
                sendSignal(OsConstants.SIGKILL)
            }
        }

        cleanup(fromReadLoop = false)
        if (_exitCode.value == null) {
            _exitCode.value = -1
        }
        _state.value = SessionState.TERMINATED
    }
    
    private fun startReading() {
        readJob = scope.launch {
            val buffer = ByteArray(4096)
            
            while (isActive && state.value == SessionState.RUNNING) {
                try {
                    val bytesRead = inputStream?.read(buffer) ?: -1
                    
                    if (bytesRead > 0) {
                        val data = buffer.copyOf(bytesRead)
                        emulator.processInput(data)
                        _outputFlow.emit(data)
                    } else if (bytesRead < 0) {
                        break
                    }
                } catch (e: IOException) {
                    break
                }
            }
            
            // 进程结束
            waitForExit()
        }
    }
    
    private suspend fun waitForExit() {
        withContext(Dispatchers.IO) {
            val code = when {
                process != null -> runCatching { process?.waitFor() ?: -1 }.getOrDefault(-1)
                pid > 0 -> waitForPtyExit(pid)
                else -> null
            }

            _exitCode.value = code
            cleanup(fromReadLoop = true)
            _state.value = SessionState.TERMINATED
        }
    }

    private suspend fun waitForPtyExit(pid: Int): Int? {
        if (TerminalJNI.isAvailable()) {
            while (true) {
                val status = TerminalJNI.waitPid(pid)
                when (status) {
                    -1 -> delay(100)
                    -2 -> return null
                    else -> return status
                }
            }
        }

        // 回退：无法 waitpid 时，轮询检测进程是否消失
        while (true) {
            try {
                Os.kill(pid, 0)
                delay(100)
            } catch (_: android.system.ErrnoException) {
                return 0
            } catch (_: Exception) {
                return null
            }
        }
    }

    private suspend fun cleanup(fromReadLoop: Boolean) {
        if (isCleaningUp) return
        isCleaningUp = true

        if (!fromReadLoop) {
            readJob?.cancelAndJoin()
        } else {
            readJob?.cancel()
        }
        
        try {
            inputStream?.close()
            outputStream?.close()
            ptmFd?.close()
            process?.destroy()
        } catch (e: Exception) {
            // 忽略
        } finally {
            inputStream = null
            outputStream = null
            ptmFd = null
            process = null
            isCleaningUp = false
        }
    }
    
    private fun createPty(columns: Int, rows: Int): PtyResult {
        // 优先使用 TerminalJNI，如不可用则回退
        return try {
            if (TerminalJNI.isAvailable()) {
                // 转换 env Map 为 Array<String>
                val envArray = env.map { "${it.key}=${it.value}" }.toTypedArray()
                val result = TerminalJNI.createPty(shellPath, args, envArray, cwd, columns, rows)
                if (result != null && result.size >= 2) {
                    // 将 master_fd 包装为 ParcelFileDescriptor
                    val fd = android.os.ParcelFileDescriptor.adoptFd(result[0])
                    PtyResult(fd = fd, pid = result[1], process = null)
                } else {
                    // JNI 返回 null，使用 fallback
                    JNI.createPtyFallback(shellPath, args, env, cwd, columns, rows)
                }
            } else {
                JNI.createPtyFallback(shellPath, args, env, cwd, columns, rows)
            }
        } catch (e: UnsatisfiedLinkError) {
            JNI.createPtyFallback(shellPath, args, env, cwd, columns, rows)
        } catch (e: NoSuchMethodError) {
            JNI.createPtyFallback(shellPath, args, env, cwd, columns, rows)
        } catch (e: Exception) {
            e.printStackTrace()
            JNI.createPtyFallback(shellPath, args, env, cwd, columns, rows)
        }
    }
    
    /**
     * PTY 创建结果
     */
    data class PtyResult(
        val fd: ParcelFileDescriptor? = null,
        val pid: Int = 0,
        val process: Process? = null
    )
    
    enum class SessionState {
        CREATED, RUNNING, TERMINATED, FAILED
    }
    
    companion object {
        /**
         * 创建新会话
         */
        fun create(
            shellPath: String = "/bin/sh",
            args: Array<String> = arrayOf("-l"),
            env: Map<String, String> = emptyMap(),
            cwd: String = "/",
            columns: Int = 80,
            rows: Int = 24
        ): TerminalSession {
            return TerminalSession(
                id = UUID.randomUUID().toString(),
                shellPath = shellPath,
                args = args,
                env = env,
                cwd = cwd,
                columns = columns,
                rows = rows
            )
        }
    }
    
    /**
     * Fallback 实现工具类
     */
    private object JNI {
        /**
         * Fallback 实现（当 native 库不可用时）
         * 使用 ProcessBuilder 代替 PTY
         */
        fun createPtyFallback(
            path: String,
            args: Array<String>,
            env: Map<String, String>,
            cwd: String,
            columns: Int,
            rows: Int
        ): PtyResult {
            // 使用 ProcessBuilder 作为 fallback
            val cmd = mutableListOf(path)
            cmd.addAll(args)
            
            val processBuilder = ProcessBuilder(cmd)
            
            // 设置工作目录（如果不存在则使用 /）
            val cwdFile = java.io.File(cwd)
            if (cwdFile.exists() && cwdFile.isDirectory) {
                processBuilder.directory(cwdFile)
            }
            
            // 设置环境变量
            processBuilder.environment().apply {
                putAll(env)
                // 使用 xterm-256color 以支持终端颜色和控制序列
                // 虽然没有真正的 PTY，但大多数程序仍能正常工作
                if (!containsKey("TERM")) {
                    put("TERM", "xterm-256color")
                }
                put("COLUMNS", columns.toString())
                put("LINES", rows.toString())
            }
            
            // 合并 stderr 到 stdout
            processBuilder.redirectErrorStream(true)
            
            val process = processBuilder.start()
            
            return PtyResult(fd = null, pid = 0, process = process)
        }
    }
}
