package dev.pocketlinux.ui

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlinux.R
import dev.pocketlinux.core.Registry
import dev.pocketlinux.core.Vm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val LogBg = Color(0xFF0C0C0C)
private val LogFg = Color(0xFFB8B8B8)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(systemId: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val system = remember(systemId) { Registry.get(context).get(systemId) }
    val logFile = remember(systemId) { Vm.sessionLogPath(context, systemId) }

    var reloadTick by remember { mutableStateOf(0) }
    val content by produceState("", logFile, reloadTick) {
        // Tail-follow while the file keeps changing — cheap for an 8MB cap.
        while (true) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    if (logFile.exists()) logFile.readText() else ""
                }.getOrDefault("")
            }
            delay(1000)
            if (!isActive) break
        }
    }

    val scroll = rememberScrollState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.log_title, system?.name ?: systemId)) },
                navigationIcon = {
                    IconButton(onClick = onExit) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    IconButton(onClick = { reloadTick++ }) {
                        Icon(
                            Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.log_refresh)
                        )
                    }
                    IconButton(
                        enabled = content.isNotEmpty(),
                        onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "PocketLinux session log — ${system?.name ?: systemId}")
                                putExtra(Intent.EXTRA_TEXT, content.takeLast(400_000))
                            }
                            context.startActivity(
                                Intent.createChooser(send, null)
                            )
                        }
                    ) {
                        Icon(
                            Icons.Outlined.Share,
                            contentDescription = stringResource(R.string.log_share)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = LogBg,
                    titleContentColor = LogFg,
                    navigationIconContentColor = LogFg,
                    actionIconContentColor = LogFg
                )
            )
        },
        containerColor = LogBg
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scroll)
                .padding(12.dp)
        ) {
            if (content.isEmpty()) {
                Text(
                    stringResource(R.string.log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LogFg.copy(alpha = 0.6f)
                )
            } else {
                Text(
                    content,
                    color = LogFg,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }
    }
}
