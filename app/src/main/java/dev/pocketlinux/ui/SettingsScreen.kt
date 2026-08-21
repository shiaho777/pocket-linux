package dev.pocketlinux.ui

import android.content.Context

import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketlinux.R
import dev.pocketlinux.core.Config
import dev.pocketlinux.service.LinuxSessionService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(LinuxSessionService.PREFS, Context.MODE_PRIVATE) }
    var autoDpi by remember { mutableStateOf(prefs.getInt(LinuxSessionService.KEY_DISPLAY_DPI, 0) == 0) }
    var dpi by remember {
        mutableIntStateOf(
            prefs.getInt(LinuxSessionService.KEY_DISPLAY_DPI, 160)
                .coerceIn(Config.MIN_DISPLAY_DPI, Config.MAX_DISPLAY_DPI)
        )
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

            androidx.compose.foundation.layout.Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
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
                        prefs.edit()
                            .putInt(LinuxSessionService.KEY_DISPLAY_DPI, if (checked) 0 else dpi)
                            .apply()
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
                        prefs.edit().putInt(LinuxSessionService.KEY_DISPLAY_DPI, dpi).apply()
                    },
                    valueRange = Config.MIN_DISPLAY_DPI.toFloat()..Config.MAX_DISPLAY_DPI.toFloat()
                )
                Text(
                    stringResource(R.string.settings_dpi_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
