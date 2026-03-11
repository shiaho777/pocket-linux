package dev.pocketlinux.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "AudioBridgeManager"

/**
 * PulseAudio 音频桥接管理器
 * 
 * 管理 PulseAudio 服务进程，通过 TCP 桥接将 Linux 容器内的音频
 * 转发到 Android 音频系统。
 * 
 * 工作原理:
 * 1. 在 Android 侧启动 PulseAudio TCP 服务端 (监听 127.0.0.1:4713)
 * 2. Linux rootfs 内通过 PULSE_SERVER=tcp:127.0.0.1:4713 连接
 * 3. PulseAudio 将音频流转发到 Android 的 AudioTrack/OpenSLES
 */
class AudioBridgeManager(private val context: Context) {

    private val _state = MutableStateFlow(AudioState.STOPPED)
    val state: StateFlow<AudioState> = _state.asStateFlow()

    private var pulseProcess: Process? = null

    /**
     * 获取 PulseAudio 二进制路径
     * 打包为 native library (libpulseaudio-bridge.so) 以绕过 SELinux
     */
    private fun getPulseAudioBinary(): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return File(nativeLibDir, "libpulseaudio-bridge.so")
    }

    /**
     * 检查 PulseAudio 二进制是否可用
     */
    fun isAvailable(): Boolean {
        val binary = getPulseAudioBinary()
        return binary.exists() && binary.canExecute()
    }

    /**
     * 启动 PulseAudio TCP 服务
     * 
     * @param port TCP 监听端口 (默认 4713)
     */
    suspend fun start(port: Int = Config.PULSE_AUDIO_PORT): Result<Unit> = withContext(Dispatchers.IO) {
        if (_state.value == AudioState.RUNNING) {
            Log.d(TAG, "PulseAudio already running")
            return@withContext Result.success(Unit)
        }

        val binary = getPulseAudioBinary()
        if (!binary.exists()) {
            Log.w(TAG, "PulseAudio binary not found: ${binary.absolutePath}")
            Log.i(TAG, "Audio bridge not available - binary not bundled yet")
            // 二进制尚未打包时，静默跳过而不是报错
            // 这允许代码框架先就位，待编译好二进制后自动生效
            _state.value = AudioState.UNAVAILABLE
            return@withContext Result.success(Unit)
        }

        try {
            _state.value = AudioState.STARTING

            // PulseAudio 配置目录
            val pulseConfigDir = File(context.filesDir, "pulse")
            pulseConfigDir.mkdirs()

            // 创建 PulseAudio 配置文件
            val configFile = File(pulseConfigDir, "default.pa")
            configFile.writeText("""
                # PocketLinux PulseAudio Configuration
                # Auto-generated - do not edit manually
                
                .fail
                
                # Load Android audio sink module
                load-module module-sles-sink
                
                # TCP server for Linux container connections
                load-module module-native-protocol-tcp port=$port auth-anonymous=1
                
                # Allow network access without authentication
                load-module module-native-protocol-unix
                
                # Auto-detect and configure audio devices
                load-module module-always-sink
                
                .nofail
            """.trimIndent())

            // 创建 daemon.conf
            val daemonConf = File(pulseConfigDir, "daemon.conf")
            daemonConf.writeText("""
                # PocketLinux PulseAudio Daemon Configuration
                daemonize = no
                use-pid-file = no
                exit-idle-time = -1
                flat-volumes = yes
                resample-method = speex-float-3
                default-sample-format = s16le
                default-sample-rate = 44100
                default-sample-channels = 2
            """.trimIndent())

            val processBuilder = ProcessBuilder(
                binary.absolutePath,
                "--config-file=${configFile.absolutePath}",
                "--no-cpu-limit",
                "--disable-shm=true",
                "--daemonize=no"
            )

            val env = processBuilder.environment()
            env["HOME"] = context.filesDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["PULSE_RUNTIME_PATH"] = pulseConfigDir.absolutePath
            env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir

            processBuilder.redirectErrorStream(true)
            val process = processBuilder.start()
            pulseProcess = process

            // 后台读取日志
            Thread {
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            Log.d(TAG, "PulseAudio: $line")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error reading PulseAudio output", e)
                }
            }.start()

            // 等待启动
            Thread.sleep(500)

            // 检查进程是否还在运行
            val exitCode = try {
                process.exitValue()
            } catch (e: IllegalThreadStateException) {
                null // 仍在运行
            }

            if (exitCode != null) {
                Log.e(TAG, "PulseAudio exited immediately with code: $exitCode")
                _state.value = AudioState.ERROR
                return@withContext Result.failure(Exception("PulseAudio exited with code $exitCode"))
            }

            Log.i(TAG, "PulseAudio started successfully on port $port")
            _state.value = AudioState.RUNNING
            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start PulseAudio", e)
            _state.value = AudioState.ERROR
            Result.failure(e)
        }
    }

    /**
     * 停止 PulseAudio 服务
     */
    fun stop() {
        pulseProcess?.let { process ->
            try {
                process.destroy()
                Log.i(TAG, "PulseAudio stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping PulseAudio", e)
            }
        }
        pulseProcess = null
        _state.value = AudioState.STOPPED
    }

    /**
     * 检查 PulseAudio 是否正在运行
     */
    fun isRunning(): Boolean {
        val process = pulseProcess ?: return false
        return try {
            process.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }
    }

    /**
     * 获取 PulseAudio 相关的环境变量
     */
    fun getEnvironment(): Map<String, String> = buildMap {
        put("PULSE_SERVER", Config.PULSE_SERVER)
        if (_state.value == AudioState.RUNNING) {
            put("PULSE_AUDIO_ENABLED", "1")
        }
    }

    enum class AudioState {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR,
        UNAVAILABLE
    }
}
