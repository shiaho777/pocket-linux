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
    private var process: Process? = null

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

    suspend fun start(): Result<Unit> = withContext(Dispatchers.IO) {
        try {

            val result = createPty(columns, rows)

            if (result.process != null) {

                process = result.process
                inputStream = result.process.inputStream
                outputStream = result.process.outputStream
                pid = 0
            } else {

                ptmFd = result.fd
                pid = result.pid
                val fd = ptmFd?.fileDescriptor ?: throw IOException("Failed to get PTY fd")
                inputStream = FileInputStream(fd)
                outputStream = FileOutputStream(fd)
            }

            _state.value = SessionState.RUNNING

            startReading()

            Result.success(Unit)
        } catch (e: Exception) {
            e.printStackTrace()
            _state.value = SessionState.FAILED
            Result.failure(e)
        }
    }

    suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        try {
            outputStream?.write(data)
            outputStream?.flush()
        } catch (e: IOException) {

        }
    }

    suspend fun write(text: String) = write(text.toByteArray())

    fun resize(newColumns: Int, newRows: Int) {

        emulator.resize(newColumns, newRows)

        ptmFd?.let { pfd ->
            try {
                val fdInt = pfd.fd
                if (fdInt >= 0 && TerminalJNI.isAvailable()) {
                    TerminalJNI.setPtySize(fdInt, newColumns, newRows)
                }
            } catch (e: Exception) {

            }
        }
    }

    fun sendSignal(signal: Int) {
        if (pid > 0) {
            try {
                Os.kill(pid, signal)
            } catch (e: Exception) {

            }
        }
    }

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

            val buffer = ByteArray(16384)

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

        } finally {
            inputStream = null
            outputStream = null
            ptmFd = null
            process = null
            isCleaningUp = false
        }
    }

    private fun createPty(columns: Int, rows: Int): PtyResult {

        return try {
            if (TerminalJNI.isAvailable()) {

                val envArray = env.map { "${it.key}=${it.value}" }.toTypedArray()
                val result = TerminalJNI.createPty(shellPath, args, envArray, cwd, columns, rows)
                if (result != null && result.size >= 2) {

                    val fd = android.os.ParcelFileDescriptor.adoptFd(result[0])
                    PtyResult(fd = fd, pid = result[1], process = null)
                } else {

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

    data class PtyResult(
        val fd: ParcelFileDescriptor? = null,
        val pid: Int = 0,
        val process: Process? = null
    )

    enum class SessionState {
        CREATED, RUNNING, TERMINATED, FAILED
    }

    companion object {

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

    private object JNI {

        fun createPtyFallback(
            path: String,
            args: Array<String>,
            env: Map<String, String>,
            cwd: String,
            columns: Int,
            rows: Int
        ): PtyResult {

            val cmd = mutableListOf(path)
            cmd.addAll(args)

            val processBuilder = ProcessBuilder(cmd)

            val cwdFile = java.io.File(cwd)
            if (cwdFile.exists() && cwdFile.isDirectory) {
                processBuilder.directory(cwdFile)
            }

            processBuilder.environment().apply {
                putAll(env)

                if (!containsKey("TERM")) {
                    put("TERM", "xterm-256color")
                }
                put("COLUMNS", columns.toString())
                put("LINES", rows.toString())
            }

            processBuilder.redirectErrorStream(true)

            val process = processBuilder.start()

            return PtyResult(fd = null, pid = 0, process = process)
        }
    }
}
