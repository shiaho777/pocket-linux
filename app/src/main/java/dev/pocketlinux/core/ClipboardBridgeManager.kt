package dev.pocketlinux.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import java.io.File

private const val TAG = "ClipboardBridge"

class ClipboardBridgeManager(private val context: Context) {

    private val clipboardManager =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private val x11OutFile = File(context.cacheDir, "clipboard-x11-out")

    private val androidInFile = File(context.cacheDir, "clipboard-android-in")

    private var pollJob: Job? = null

    private var lastX11Content = ""

    fun start(scope: CoroutineScope) {
        pollJob?.cancel()
        pollJob = scope.launch(Dispatchers.IO) {
            Log.d(TAG, "Clipboard bridge started")
            while (isActive) {
                try {
                    if (x11OutFile.exists()) {
                        val content = x11OutFile.readText()
                        if (content.isNotEmpty() && content != lastX11Content) {
                            lastX11Content = content
                            Log.d(TAG, "X11→Android: syncing ${content.length} chars")
                            withContext(Dispatchers.Main) {
                                try {
                                    clipboardManager.setPrimaryClip(
                                        ClipData.newPlainText("PocketLinux", content)
                                    )
                                } catch (e: Exception) {
                                    Log.w(TAG, "Failed to set Android clipboard: ${e.message}")
                                }
                            }
                        }
                    }
                } catch (e: Exception) {

                }
                delay(500)
            }
        }
    }

    fun syncAndroidToX11() {
        try {
            val clip = clipboardManager.primaryClip ?: return
            val item = clip.getItemAt(0) ?: return

            val uri = item.uri
            if (uri != null) {
                val mimeType = context.contentResolver.getType(uri)
                if (mimeType != null && mimeType.startsWith("image/")) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes != null && bytes.isNotEmpty()) {
                        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                        androidInFile.writeText("IMAGE_PNG:$b64")
                        Log.d(TAG, "Android→X11: queued image ${bytes.size} bytes")
                        return
                    }
                }
            }

            val text = item.coerceToText(context)?.toString() ?: return
            if (text.isNotEmpty()) {
                androidInFile.writeText(text)
                Log.d(TAG, "Android→X11: queued ${text.length} chars")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read Android clipboard: ${e.message}")
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        x11OutFile.delete()
        androidInFile.delete()
        lastX11Content = ""
        Log.d(TAG, "Clipboard bridge stopped")
    }
}
