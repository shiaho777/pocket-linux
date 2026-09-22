package dev.pocketlinux.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketlinux.R
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.InstalledSystem
import dev.pocketlinux.core.InstanceArchive
import dev.pocketlinux.core.Registry
import dev.pocketlinux.service.LinuxSessionService
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import kotlinx.coroutines.launch

private data class ArchiveOp(val label: String, val fraction: Float?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onInstall: () -> Unit,
    onLaunch: (String) -> Unit,
    onSettings: () -> Unit
) {
    val context = LocalContext.current
    val registry = remember { Registry.get(context) }
    val systems by registry.systems.collectAsState()
    val runningId by LinuxSessionService.runningSystemId.collectAsState()

    var menuFor by remember { mutableStateOf<InstalledSystem?>(null) }
    var renameTarget by remember { mutableStateOf<InstalledSystem?>(null) }
    var deleteTarget by remember { mutableStateOf<InstalledSystem?>(null) }
    var snapshotsFor by remember { mutableStateOf<InstalledSystem?>(null) }
    var exportFor by remember { mutableStateOf<InstalledSystem?>(null) }
    var archiveOp by remember { mutableStateOf<ArchiveOp?>(null) }
    var opError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun runArchiveOp(label: String, block: suspend (progress: (Float) -> Unit) -> Result<*>) {
        if (archiveOp != null) return
        archiveOp = ArchiveOp(label, null)
        scope.launch {
            val r = block { f -> archiveOp = ArchiveOp(label, f) }
            archiveOp = null
            r.exceptionOrNull()?.let { opError = it.message ?: it.toString() }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val target = exportFor
        exportFor = null
        if (uri != null && target != null) {
            runArchiveOp(context.getString(R.string.exporting)) { progress ->
                val out = context.contentResolver.openOutputStream(uri)
                    ?: return@runArchiveOp Result.failure<Unit>(Exception("cannot open destination"))
                out.use { InstanceArchive.exportInstance(context, target, it, progress) }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runArchiveOp(context.getString(R.string.importing)) { progress ->
                val name = uri.lastPathSegment
                    ?.substringAfterLast('/')?.substringAfterLast(':')
                    ?.substringBeforeLast('.') ?: "Imported system"
                InstanceArchive.importInstance(context, uri, name, progress)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    IconButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = stringResource(R.string.import_instance))
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = stringResource(R.string.settings))
                    }
                }
            )
        },
        floatingActionButton = {
            if (systems.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = onInstall,
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.install_system)) }
                )
            }
        }
    ) { padding ->
        if (systems.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    Icons.Outlined.Computer,
                    contentDescription = null,
                    modifier = Modifier.size(72.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(24.dp))
                Text(
                    stringResource(R.string.home_empty_title),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.home_empty_text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(32.dp))
                ExtendedFloatingActionButton(
                    onClick = onInstall,
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.install_system)) }
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(systems, key = { it.id }) { system ->
                    SystemCard(
                        system = system,
                        running = runningId == system.id,
                        onClick = {
                            if (runningId != system.id) {
                                LinuxSessionService.start(context, system.id)
                            }
                            onLaunch(system.id)
                        },
                        onLongClick = { menuFor = system }
                    )
                }
            }
        }
    }

    menuFor?.let { target ->
        Box {
            DropdownMenu(expanded = true, onDismissRequest = { menuFor = null }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.rename)) },
                    leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                    onClick = { renameTarget = target; menuFor = null }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.snapshots)) },
                    leadingIcon = { Icon(Icons.Outlined.Save, contentDescription = null) },
                    onClick = { snapshotsFor = target; menuFor = null }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.clone_instance)) },
                    leadingIcon = { Icon(Icons.Outlined.ContentCopy, contentDescription = null) },
                    enabled = runningId != target.id,
                    onClick = {
                        menuFor = null
                        runArchiveOp(context.getString(R.string.cloning)) { progress ->
                            InstanceArchive.cloneInstance(context, target, progress)
                        }
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.export_instance)) },
                    leadingIcon = { Icon(Icons.Outlined.FileUpload, contentDescription = null) },
                    onClick = {
                        menuFor = null
                        exportFor = target
                        exportLauncher.launch("${target.name}.tar.zst")
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delete)) },
                    leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                    onClick = { deleteTarget = target; menuFor = null }
                )
            }
        }
    }

    renameTarget?.let { target ->
        var name by remember(target.id) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.rename)) },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    registry.update(target.copy(name = name.trim()))
                    renameTarget = null
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = { Text(stringResource(R.string.delete_confirm_text, target.name)) },
            confirmButton = {
                TextButton(onClick = {
                    if (runningId == target.id) LinuxSessionService.stop(context)
                    Config.getSystemDir(context, target.id).deleteRecursively()
                    registry.remove(target.id)
                    deleteTarget = null
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    snapshotsFor?.let { target ->
        SnapshotsDialog(
            context = context,
            system = target,
            busy = archiveOp != null,
            running = runningId == target.id,
            onDismiss = { snapshotsFor = null },
            runOp = { label, block -> runArchiveOp(label, block) }
        )
    }

    archiveOp?.let { op ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(op.label) },
            text = {
                if (op.fraction != null) {
                    LinearProgressIndicator(
                        progress = { op.fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {}
        )
    }

    opError?.let { err ->
        AlertDialog(
            onDismissRequest = { opError = null },
            title = { Text(stringResource(R.string.operation_failed)) },
            text = { Text(err) },
            confirmButton = {
                TextButton(onClick = { opError = null }) {
                    Text(stringResource(R.string.ok))
                }
            }
        )
    }
}

@Composable
private fun SnapshotsDialog(
    context: android.content.Context,
    system: InstalledSystem,
    busy: Boolean,
    running: Boolean,
    onDismiss: () -> Unit,
    runOp: (String, suspend ((Float) -> Unit) -> Result<*>) -> Unit
) {
    var snapshots by remember(system.id, busy) {
        mutableStateOf(InstanceArchive.listSnapshots(context, system.id))
    }
    var newName by remember { mutableStateOf("") }
    var restoreTarget by remember { mutableStateOf<InstanceArchive.Snapshot?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.snapshots)) },
        text = {
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        singleLine = true,
                        enabled = !busy && !running,
                        placeholder = { Text(stringResource(R.string.snapshot_name_hint)) },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        enabled = !busy && !running,
                        onClick = {
                            val name = newName.ifBlank {
                                android.text.format.DateFormat
                                    .format("yyyy-MM-dd-HHmm", System.currentTimeMillis())
                                    .toString()
                            }
                            newName = ""
                            runOp(context.getString(R.string.snapshot_creating)) { progress ->
                                InstanceArchive.createSnapshot(context, system, name, progress)
                            }
                        }
                    ) {
                        Text(stringResource(R.string.create))
                    }
                }
                if (running) {
                    Text(
                        stringResource(R.string.snapshots_running_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (snapshots.isEmpty()) {
                    Text(
                        stringResource(R.string.snapshots_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                        items(snapshots, key = { it.name }) { snap ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(snap.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "${formatSize(snap.sizeBytes)} · " +
                                            DateUtils.getRelativeTimeSpanString(snap.createdAt),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    enabled = !busy && !running,
                                    onClick = { restoreTarget = snap }
                                ) {
                                    Icon(
                                        Icons.Outlined.Restore,
                                        contentDescription = stringResource(R.string.restore)
                                    )
                                }
                                IconButton(
                                    enabled = !busy,
                                    onClick = {
                                        InstanceArchive.deleteSnapshot(context, system.id, snap.name)
                                        snapshots = snapshots.filter { it.name != snap.name }
                                    }
                                ) {
                                    Icon(
                                        Icons.Outlined.Delete,
                                        contentDescription = stringResource(R.string.delete)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    )

    restoreTarget?.let { snap ->
        AlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = { Text(stringResource(R.string.restore_snapshot)) },
            text = { Text(stringResource(R.string.restore_snapshot_message, snap.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        restoreTarget = null
                        onDismiss()
                        runOp(context.getString(R.string.restoring)) { progress ->
                            InstanceArchive.restoreSnapshot(context, system, snap.name, progress)
                        }
                    }
                ) { Text(stringResource(R.string.restore)) }
            },
            dismissButton = {
                TextButton(onClick = { restoreTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SystemCard(
    system: InstalledSystem,
    running: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (running) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Outlined.Computer,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.size(16.dp))
            Column(Modifier.weight(1f)) {
                Text(system.name, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(
                    "${system.desktop.uppercase()} · ${formatSize(system.sizeBytes)} · " +
                        DateUtils.getRelativeTimeSpanString(system.lastUsedAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (running) {
                Text(
                    stringResource(R.string.running),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes.toFloat() / (1L shl 30))
    bytes >= 1L shl 20 -> "%.0f MB".format(bytes.toFloat() / (1L shl 20))
    bytes >= 1L shl 10 -> "%.0f KB".format(bytes.toFloat() / (1L shl 10))
    else -> "$bytes B"
}
