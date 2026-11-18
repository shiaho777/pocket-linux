package dev.pocketlinux.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketlinux.R
import dev.pocketlinux.core.AppSettings
import dev.pocketlinux.core.Config
import dev.pocketlinux.service.LinuxSessionService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onClose: () -> Unit, onOpenLogs: (String) -> Unit = {}) {
    val context = LocalContext.current
    var autoDpi by remember {
        mutableStateOf(AppSettings.displayDpi(context) == 0)
    }
    var dpi by remember {
        mutableIntStateOf(
            AppSettings.displayDpi(context)
                .coerceIn(Config.MIN_DISPLAY_DPI, Config.MAX_DISPLAY_DPI)
                .takeIf { it > 0 } ?: 160
        )
    }
    var proxy by remember { mutableStateOf(AppSettings.downloadProxy(context)) }
    var mirrors by remember { mutableStateOf(AppSettings.downloadMirrors(context).joinToString("\n")) }

    val lastSystemId = remember {
        context.getSharedPreferences(LinuxSessionService.PREFS, android.content.Context.MODE_PRIVATE)
            .getString(LinuxSessionService.KEY_LAST_SYSTEM, null)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(stringResource(R.string.settings_display), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.settings_dpi_auto),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = autoDpi,
                    onCheckedChange = { checked ->
                        autoDpi = checked
                        AppSettings.setDisplayDpi(context, if (checked) 0 else dpi)
                    }
                )
            }
            Spacer(Modifier.height(8.dp))

            if (!autoDpi) {
                Text(
                    stringResource(R.string.settings_dpi_value, dpi),
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = dpi.toFloat(),
                    onValueChange = { dpi = it.toInt() },
                    onValueChangeFinished = {
                        AppSettings.setDisplayDpi(context, dpi)
                    },
                    valueRange = Config.MIN_DISPLAY_DPI.toFloat()..Config.MAX_DISPLAY_DPI.toFloat()
                )
                Text(
                    stringResource(R.string.settings_dpi_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(24.dp))
            Text(stringResource(R.string.settings_network), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = proxy,
                onValueChange = {
                    proxy = it
                    AppSettings.setDownloadProxy(context, it)
                },
                label = { Text(stringResource(R.string.settings_proxy)) },
                placeholder = { Text("127.0.0.1:7890") },
                singleLine = true,
                supportingText = {
                    Text(stringResource(R.string.settings_proxy_hint))
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = mirrors,
                onValueChange = {
                    mirrors = it
                    AppSettings.setDownloadMirrors(context, it)
                },
                label = { Text(stringResource(R.string.settings_mirrors)) },
                placeholder = { Text("https://mirror.example.com/pocketlinux/images-v1") },
                minLines = 2,
                maxLines = 4,
                supportingText = {
                    Text(stringResource(R.string.settings_mirrors_hint))
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (lastSystemId != null) {
                Spacer(Modifier.height(24.dp))
                Text(
                    stringResource(R.string.settings_diagnostics),
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { onOpenLogs(lastSystemId) }) {
                    Text(stringResource(R.string.settings_last_log))
                }
            }
        }
    }
}
