package dev.pocketlinux.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "ClipboardBridge"

class ClipboardBridge(
    private val context: Context,
    private val prootRunner: ProotRunner,
    private val distroId: String,
    private val systemId: String? = null
) {

    private val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private val _state = MutableStateFlow(BridgeState.STOPPED)
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    private var pollingJob: Job? = null
    private var lastAndroidClip: String? = null
    private var lastLinuxClip: String? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile var paused: Boolean = false
        private set

    fun setPaused(paused: Boolean) {
        this.paused = paused
        Log.d(TAG, "Clipboard bridge paused: $paused")
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboardManager.primaryClip
        val text = clip?.getItemAt(0)?.text?.toString()
        if (text != null && text != lastAndroidClip && text != lastLinuxClip) {
            lastAndroidClip = text
            scope.launch {
                syncToLinux(text)
            }
        }
    }

    fun start() {
        if (_state.value == BridgeState.RUNNING) return

        _state.value = BridgeState.RUNNING

        clipboardManager.addPrimaryClipChangedListener(clipListener)

        pollingJob = scope.launch {
            while (isActive) {
                try {
                    syncFromLinux()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Clipboard poll error: ${e.message}")
                }
                delay(2000)
            }
        }

        Log.i(TAG, "Clipboard bridge started")
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        clipboardManager.removePrimaryClipChangedListener(clipListener)
        _state.value = BridgeState.STOPPED
        Log.i(TAG, "Clipboard bridge stopped")
    }

    suspend fun syncToLinux(text: String? = null): Boolean {
        val content = text ?: clipboardManager.primaryClip?.getItemAt(0)?.text?.toString()
        if (content.isNullOrEmpty()) return false

        return try {
            if (!ensurePersistentShell()) {
                Log.w(TAG, "Persistent shell unavailable, skipping Android→Linux sync")
                return false
            }
            val writer = processWriter ?: return false
            val reader  = processReader  ?: return false

            val b64 = Base64.encodeToString(content.toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP)

            val delimiter = "__PL_CLIP_WRITE_${System.nanoTime()}__"
            val cmd = "printf '%s' '$b64' | base64 -d | xclip -selection clipboard 2>/dev/null" +
                      "; echo '$delimiter'\n"
            writer.write(cmd.toByteArray())
            writer.flush()

            val deadline = System.currentTimeMillis() + 2000
            var confirmed = false
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    if (line.contains(delimiter)) { confirmed = true; break }
                } else {
                    delay(20)
                }
            }

            if (confirmed) {
                lastLinuxClip = content
                Log.d(TAG, "Synced to Linux via persistent shell: ${content.take(50)}")
            } else {
                Log.w(TAG, "xclip write timed out (persistent shell)")
            }
            confirmed
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync to Linux: ${e.message}")

            persistentProcess?.destroy()
            persistentProcess = null
            false
        }
    }

    private var persistentProcess: Process? = null
    private var processWriter: java.io.OutputStream? = null
    private var processReader: java.io.BufferedReader? = null

    private fun ensurePersistentShell(): Boolean {
        val proc = persistentProcess
        if (proc != null) {

            val alive = try { proc.exitValue(); false } catch (_: IllegalThreadStateException) { true }
            if (alive) return true

            Log.w(TAG, "Persistent clipboard shell died, rebuilding")
        }

        return try {
            val cmd = prootRunner.buildInteractiveShellCommand(
                distroId = distroId,
                systemId = systemId,
                environment = mapOf("DISPLAY" to Config.X11_DISPLAY)
            )
            val pb = ProcessBuilder(listOf(cmd.path) + cmd.args.toList())
                .redirectErrorStream(true)
                .directory(java.io.File(cmd.cwd))
            val env = pb.environment()
            cmd.env.forEach { (k, v) -> env[k] = v }
            val process = pb.start()
            persistentProcess = process
            processWriter = process.outputStream
            processReader = process.inputStream.bufferedReader()

            Thread.sleep(300)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create persistent clipboard shell: ${e.message}")
            false
        }
    }

    private suspend fun syncFromLinux() {

        if (paused) return
        try {
            if (!ensurePersistentShell()) return
            val writer = processWriter ?: return
            val reader = processReader ?: return

            val delimiter = "__POCKETLINUX_CLIP_END_${System.nanoTime()}__"
            val cmd = "xclip -selection clipboard -o 2>/dev/null; echo '$delimiter'\n"
            writer.write(cmd.toByteArray())
            writer.flush()

            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    if (line.contains(delimiter)) break
                    sb.appendLine(line)
                } else {
                    delay(50)
                }
            }

            val linuxClip = sb.toString().trimEnd('\n')
            if (linuxClip.isNotEmpty() && linuxClip != lastLinuxClip && linuxClip != lastAndroidClip) {
                lastLinuxClip = linuxClip
                withContext(Dispatchers.Main) {
                    val clip = ClipData.newPlainText("PocketLinux", linuxClip)
                    clipboardManager.setPrimaryClip(clip)
                    lastAndroidClip = linuxClip
                }
                Log.d(TAG, "Synced from Linux: ${linuxClip.take(50)}...")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Cannot read Linux clipboard: ${e.message}")

            persistentProcess?.destroy()
            persistentProcess = null
        }
    }

    suspend fun syncNow(): Boolean {
        return syncToLinux()
    }

    fun destroy() {
        stop()
        persistentProcess?.destroy()
        persistentProcess = null
        processWriter = null
        processReader = null
        scope.cancel()
    }

    enum class BridgeState {
        STOPPED,
        RUNNING
    }
}
