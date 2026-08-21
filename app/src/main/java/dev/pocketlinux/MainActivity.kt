package dev.pocketlinux

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import dev.pocketlinux.core.BootstrapManager
import dev.pocketlinux.ui.navigation.PocketLinuxNavHost
import dev.pocketlinux.ui.theme.PocketLinuxTheme
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_SEND &&
            intent.action != Intent.ACTION_SEND_MULTIPLE) return

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val sharedDir = File(
                    android.os.Environment.getExternalStorageDirectory(),
                    "PocketLinux/Shared"
                ).also { it.mkdirs() }

                val results = mutableListOf<String>()

                when (intent.action) {
                    Intent.ACTION_SEND -> {

                        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                        if (text != null) {
                            File(cacheDir, "clipboard-android-in").writeText(text)
                            results.add("文本已共享到 Linux 剪贴板")
                        }

                        @Suppress("DEPRECATION")
                        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                        if (uri != null) {
                            copyUriToSharedDir(uri, sharedDir)?.let { name ->
                                results.add("文件已共享：~/Android/PocketLinux/Shared/$name")
                            }
                        }
                    }
                    Intent.ACTION_SEND_MULTIPLE -> {
                        @Suppress("DEPRECATION")
                        val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                        uris?.forEach { uri ->
                            copyUriToSharedDir(uri, sharedDir)?.let { name ->
                                results.add("已共享：$name")
                            }
                        }
                    }
                }

                if (results.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@MainActivity,
                            results.joinToString("\n"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity,
                        "共享失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun copyUriToSharedDir(uri: Uri, destDir: File): String? {
        return try {
            val name = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndexOrThrow(
                    android.provider.OpenableColumns.DISPLAY_NAME)
                cursor.moveToFirst()
                cursor.getString(idx)
            } ?: uri.lastPathSegment ?: "shared_file_${System.currentTimeMillis()}"

            val dest = File(destDir, name)
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
            name
        } catch (e: Exception) {
            null
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val eventStr = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP   -> "volume_up"
                KeyEvent.KEYCODE_VOLUME_DOWN -> "volume_down"
                KeyEvent.KEYCODE_VOLUME_MUTE -> "volume_mute"
                else -> null
            }
            if (eventStr != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    try { File(cacheDir, "pocketlinux-power-event").writeText(eventStr) } catch (_: Exception) {}
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleShareIntent(intent)

        val bootstrapManager = BootstrapManager(this)
        val needsSetup = bootstrapManager.checkBootstrap().needsInstallation
        val launchSystemId = intent?.getStringExtra("LAUNCH_SYSTEM_ID")

        setContent {
            PocketLinuxTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PocketLinuxNavHost(
                        startWithSetup = needsSetup,
                        launchSystemId = launchSystemId
                    )
                }
            }
        }
    }
}
