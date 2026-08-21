package dev.pocketlinux.core

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "AudioBridgeManager"

class AudioBridgeManager(private val context: Context) {

    private val _state = MutableStateFlow(AudioState.STOPPED)
    val state: StateFlow<AudioState> = _state.asStateFlow()

    private var pulseProcess: Process? = null

    private fun getPulseAudioBinary(): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return File(nativeLibDir, "libpulseaudio-bridge.so")
    }

    fun isAvailable(): Boolean {
        val binary = getPulseAudioBinary()
        return binary.exists() && binary.canExecute()
    }

    suspend fun start(port: Int = Config.PULSE_AUDIO_PORT): Result<Unit> = withContext(Dispatchers.IO) {
        if (_state.value == AudioState.RUNNING) {
            Log.d(TAG, "PulseAudio already running")
            return@withContext Result.success(Unit)
        }

        val binary = getPulseAudioBinary()
        if (!binary.exists()) {
            Log.w(TAG, "PulseAudio binary not found: ${binary.absolutePath}")
            Log.i(TAG, "Audio bridge not available - binary not bundled yet")

            _state.value = AudioState.UNAVAILABLE
            return@withContext Result.success(Unit)
        }

        try {
            _state.value = AudioState.STARTING

            val pulseConfigDir = File(context.filesDir, "pulse")
            pulseConfigDir.mkdirs()

            val unixSocketPath = Config.getPulseUnixSocketPath(context)
            File(unixSocketPath).parentFile?.mkdirs()

            val configFile = File(pulseConfigDir, "default.pa")

            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val nativeSampleRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull() ?: 48000
            val nativeFramesPerBuffer = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
                ?.toIntOrNull() ?: 256

            val aaudioLatencyMs = maxOf(10, nativeFramesPerBuffer * 1000 / nativeSampleRate)

            val sinkModule = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                "load-module module-aaudio-sink latency_msec=$aaudioLatencyMs"
            } else {
                "load-module module-sles-sink"
            }

            val sourceModule = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                """
                .nofail
                load-module module-aaudio-source latency_msec=100
                .fail
                """.trimIndent()
            } else {
                ""
            }
            configFile.writeText("""
                # PocketLinux PulseAudio Configuration
                # Auto-generated - do not edit manually

                .fail

                # Load Android audio sink module (AAudio API26+ preferred)
                $sinkModule

                # 麦克风输入源（录音/语音识别/视频会议）
                $sourceModule

                # Unix domain socket 优先
                # PRoot 内 PULSE_SERVER=unix:<path> 连到此 socket
                load-module module-native-protocol-unix socket=$unixSocketPath auth-anonymous=1

                # TCP 备用（Unix socket 不可用时的密功）
                load-module module-native-protocol-tcp port=$port auth-anonymous=1

                # Auto-detect and configure audio devices
                load-module module-always-sink

                .nofail
            """.trimIndent())

            val daemonConf = File(pulseConfigDir, "daemon.conf")
            daemonConf.writeText("""
                # PocketLinux PulseAudio Daemon Configuration
                daemonize = no
                use-pid-file = no
                exit-idle-time = -1
                flat-volumes = yes
                # Phase 5: speex-float-1 is cheaper CPU than speex-float-3;
                # quality difference inaudible at phone speaker quality
                resample-method = speex-float-1
                default-sample-format = s16le
                # 使用设备原生采样率消除重采样 CPU 开销（现代 Android 硬件统一为 48000 Hz）
                default-sample-rate = $nativeSampleRate
                default-sample-channels = 2
                # 4 frags × 5ms = 20ms 总缓冲（vs 默认 ~200ms）
                # 5ms fragment：平衡延迟与 underrun 风险的最佳点
                default-fragments = 4
                default-fragment-size-msec = 5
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

            delay(500)

            val exitCode = try {
                process.exitValue()
            } catch (e: IllegalThreadStateException) {
                null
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

    fun isRunning(): Boolean {
        val process = pulseProcess ?: return false
        return try {
            process.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }
    }

    fun getEnvironment(): Map<String, String> = buildMap {
        if (_state.value == AudioState.RUNNING) {

            put("PULSE_SERVER", "unix:${Config.getPulseUnixSocketPath(context)}")
            put("PULSE_AUDIO_ENABLED", "1")
        } else {

            put("PULSE_SERVER", Config.PULSE_SERVER)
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
