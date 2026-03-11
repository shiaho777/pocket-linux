package dev.pocketlinux.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "ClipboardBridge"

/**
 * 剪贴板双向桥接器
 * 
 * 在 Android 和 Linux 容器之间同步剪贴板内容。
 * 
 * 工作原理:
 * - Android → Linux: 监听 Android ClipboardManager 变化，通过 PRoot 执行 xclip 写入
 * - Linux → Android: 定时轮询 xclip 读取 Linux 剪贴板，检测变化后写入 Android
 */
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

    /**
     * 启动剪贴板同步
     */
    fun start() {
        if (_state.value == BridgeState.RUNNING) return

        _state.value = BridgeState.RUNNING
        
        // 监听 Android 剪贴板变化
        clipboardManager.addPrimaryClipChangedListener(clipListener)

        // 启动 Linux 剪贴板轮询
        pollingJob = scope.launch {
            while (isActive) {
                try {
                    syncFromLinux()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Clipboard poll error: ${e.message}")
                }
                delay(2000) // 每 2 秒轮询一次
            }
        }

        Log.i(TAG, "Clipboard bridge started")
    }

    /**
     * 停止剪贴板同步
     */
    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        clipboardManager.removePrimaryClipChangedListener(clipListener)
        _state.value = BridgeState.STOPPED
        Log.i(TAG, "Clipboard bridge stopped")
    }

    /**
     * 手动从 Android 同步到 Linux
     */
    suspend fun syncToLinux(text: String? = null): Boolean {
        val content = text ?: clipboardManager.primaryClip?.getItemAt(0)?.text?.toString()
        if (content.isNullOrEmpty()) return false

        return try {
            // 通过 PRoot 使用 xclip 写入 Linux 剪贴板
            // 使用 printf 而不是 echo 避免转义问题
            val escapedText = content.replace("'", "'\\''")
            val command = "printf '%s' '$escapedText' | xclip -selection clipboard 2>/dev/null"
            
            val exitCode = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = command,
                environment = mapOf("DISPLAY" to Config.X11_DISPLAY)
            )

            if (exitCode == 0) {
                lastLinuxClip = content
                Log.d(TAG, "Synced to Linux: ${content.take(50)}...")
                true
            } else {
                Log.w(TAG, "xclip write failed with exit code: $exitCode")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync to Linux: ${e.message}")
            false
        }
    }

    /**
     * 从 Linux 读取剪贴板并同步到 Android
     */
    private suspend fun syncFromLinux() {
        try {
            // 通过 PRoot 使用 xclip 读取 Linux 剪贴板
            val outputCollector = StringBuilder()
            val runner = ProotRunner(context)
            
            // 收集输出
            val collectJob = scope.launch {
                runner.outputFlow.collect { line ->
                    outputCollector.appendLine(line)
                }
            }

            val exitCode = runner.execute(
                distroId = distroId,
                systemId = systemId,
                command = "xclip -selection clipboard -o 2>/dev/null",
                environment = mapOf("DISPLAY" to Config.X11_DISPLAY)
            )

            collectJob.cancel()

            if (exitCode == 0) {
                val linuxClip = outputCollector.toString().trimEnd('\n')
                if (linuxClip.isNotEmpty() && linuxClip != lastLinuxClip && linuxClip != lastAndroidClip) {
                    lastLinuxClip = linuxClip
                    // 更新 Android 剪贴板
                    withContext(Dispatchers.Main) {
                        val clip = ClipData.newPlainText("PocketLinux", linuxClip)
                        clipboardManager.setPrimaryClip(clip)
                        lastAndroidClip = linuxClip
                    }
                    Log.d(TAG, "Synced from Linux: ${linuxClip.take(50)}...")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // xclip 可能未安装或 X11 未运行，静默处理
            Log.d(TAG, "Cannot read Linux clipboard: ${e.message}")
        }
    }

    /**
     * 手动触发一次完整同步 (Android → Linux)
     */
    suspend fun syncNow(): Boolean {
        return syncToLinux()
    }

    /**
     * 释放资源
     */
    fun destroy() {
        stop()
        scope.cancel()
    }

    enum class BridgeState {
        STOPPED,
        RUNNING
    }
}
