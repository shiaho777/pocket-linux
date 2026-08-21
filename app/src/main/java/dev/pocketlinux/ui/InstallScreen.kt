package dev.pocketlinux.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketlinux.R
import dev.pocketlinux.core.Catalog
import dev.pocketlinux.core.CatalogEntry
import dev.pocketlinux.core.Installer
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstallScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val installer = remember { Installer.get(context) }
    val progress by installer.progress.collectAsState()
    val scope = rememberCoroutineScope()

    var activeEntry by remember { mutableStateOf<CatalogEntry?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun start(entry: CatalogEntry) {
        activeEntry = entry
        scope.launch {
            installer.install(entry)
                .onSuccess { onClose() }
                .onFailure { error = it.message ?: "install failed" }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.install_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                }
            )
        }
    ) { padding ->
        val entry = activeEntry
        if (entry == null) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Text(
                        stringResource(R.string.install_pick_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                items(Catalog.ALL, key = { it.id }) { candidate ->
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        onClick = { start(candidate) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(0.dp))
                            Column(Modifier.weight(1f).padding(start = 16.dp)) {
                                Text(candidate.name, style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    stringResource(R.string.install_image_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator(modifier = Modifier.height(48.dp))
                Spacer(Modifier.height(32.dp))
                Text(entry.name, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(24.dp))
                when (val p = progress) {
                    is Installer.Progress.Downloading -> {
                        ProgressRow(stringResource(R.string.install_download), p.fraction)
                        if (p.speedBps > 0) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "${"%.1f".format(p.speedBps / 1_048_576f)} MB/s",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    is Installer.Progress.Extracting ->
                        ProgressRow(stringResource(R.string.install_extract), p.fraction)
                    Installer.Progress.Verifying ->
                        PhaseText(stringResource(R.string.install_verify))
                    Installer.Progress.Configuring ->
                        PhaseText(stringResource(R.string.install_configure))
                    null -> {}
                }
                Spacer(Modifier.height(40.dp))
                TextButton(onClick = {
                    installer.cancel()
                    activeEntry = null
                }) { Text(stringResource(R.string.cancel)) }
            }
        }

        error?.let { message ->
            AlertDialog(
                onDismissRequest = { error = null },
                title = { Text(stringResource(R.string.install_failed_title)) },
                text = { Text(message) },
                confirmButton = {
                    TextButton(onClick = {
                        error = null
                        activeEntry = null
                    }) { Text(stringResource(R.string.ok)) }
                }
            )
        }
    }
}

@Composable
private fun ProgressRow(label: String, fraction: Float) {
    Text(label, style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(12.dp))
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    Text(
        "${(fraction * 100).toInt()}%",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun PhaseText(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.height(20.dp))
        Spacer(Modifier.height(0.dp))
        Text(
            label,
            modifier = Modifier.padding(start = 16.dp),
            style = MaterialTheme.typography.bodyLarge
        )
    }
}
