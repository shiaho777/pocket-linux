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
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Description

private data class ArchiveOp(val label: String, val fraction: Float?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onInstall: () -> Unit,
    onLaunch: (String) -> Unit,
    onSettings: () -> Unit,
    onInstanceSettings: (String) -> Unit = {},
    onConsole: (String) -> Unit = {},
    onLogs: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val registry = remember { Registry.get(context) }
    val systems by registry.systems.collectAsState()
    val runningId by LinuxSessionService.runningSystemId.collectAsState()

    /** Launch routing honors the instance's startup mode: shell goes
     *  straight to the console, desktop/command go through the X session. */
    fun launchRoute(id: String) {
        val cfg = dev.pocketlinux.core.InstanceConfigStore.get(context, id)
        if (cfg.startupMode == dev.pocketlinux.core.InstanceConfig.STARTUP_SHELL) {
            onConsole(id)
        } else {
            if (runningId != id) {
                LinuxSessionService.start(context, id)
            }
            onLaunch(id)
        }
    }

    var detailFor by remember { mutableStateOf<InstalledSystem?>(null) }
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

    // Sweep crash leftovers (rootfs.prev etc.) once per screen entry.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { InstanceArchive.sweepOrphans(context) }
    }

    // Snapshot counts shown on cards; recomputed whenever an archive op ends.
    val snapshotCounts by produceState<Map<String, Int>>(
        initialValue = emptyMap(), systems, archiveOp
    ) {
        value = withContext(Dispatchers.IO) {
            systems.associate {
                it.id to InstanceArchive.listSnapshots(context, it.id).size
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
                items(
                    systems.sortedByDescending { it.lastUsedAt },
                    key = { it.id }
                ) { system ->
                    SystemCard(
                        system = system,
                        running = runningId == system.id,
                        snapshotCount = snapshotCounts[system.id] ?: 0,
                        onClick = { launchRoute(system.id) },
                        onLongClick = { detailFor = system },
                        onMore = { detailFor = system }
                    )
                }
            }
        }
    }

    detailFor?.let { target ->
        InstanceDetailSheet(
            context = context,
            system = target,
            running = runningId == target.id,
            snapshotCount = snapshotCounts[target.id] ?: 0,
            busy = archiveOp != null,
            onDismiss = { detailFor = null },
            onLaunch = {
                detailFor = null
                launchRoute(target.id)
            },
            onOpenSettings = { onInstanceSettings(target.id); detailFor = null },
            onOpenConsole = { onConsole(target.id); detailFor = null },
            onOpenLogs = { onLogs(target.id); detailFor = null },
            onStop = {
                LinuxSessionService.stop(context)
                detailFor = null
            },
            onRename = { renameTarget = target; detailFor = null },
            onSnapshots = { snapshotsFor = target; detailFor = null },
            onClone = {
                detailFor = null
                runArchiveOp(context.getString(R.string.cloning)) { progress ->
                    InstanceArchive.cloneInstance(context, target, progress)
                }
            },
            onExport = {
                detailFor = null
                exportFor = target
                exportLauncher.launch(
                    "${InstanceArchive.sanitizeName(target.name)}.tar.zst"
                )
            },
            onDelete = { deleteTarget = target; detailFor = null }
        )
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
                    deleteTarget = null
                    scope.launch {
                        if (runningId == target.id) {
                            LinuxSessionService.stop(context)
                            // Stop is asynchronous — deleting files under the
                            // still-running guest corrupts it and races the
                            // service teardown. Wait for IDLE (bounded).
                            withContext(Dispatchers.IO) {
                                val deadline = System.currentTimeMillis() + 10_000
                                while (LinuxSessionService.phase.value !=
                                    dev.pocketlinux.service.SessionPhase.IDLE &&
                                    System.currentTimeMillis() < deadline
                                ) {
                                    kotlinx.coroutines.delay(100)
                                }
                            }
                        }
                        // Multi-GB trees: never delete on the main thread.
                        withContext(Dispatchers.IO) {
                            Config.getSystemDir(context, target.id).deleteRecursively()
                        }
                        registry.remove(target.id)
                    }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstanceDetailSheet(
    context: android.content.Context,
    system: InstalledSystem,
    running: Boolean,
    snapshotCount: Int,
    busy: Boolean,
    onDismiss: () -> Unit,
    onLaunch: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConsole: () -> Unit,
    onOpenLogs: () -> Unit,
    onRename: () -> Unit,
    onSnapshots: () -> Unit,
    onClone: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
) {
    val diskFree = remember {
        try {
            android.os.StatFs(context.filesDir.absolutePath).availableBytes
        } catch (_: Throwable) { -1L }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 32.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    system.name,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                if (running) {
                    Text(
                        stringResource(R.string.running),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Text(
                "${system.catalogId} · ${system.desktop.uppercase()} · ${system.backend}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            Text(
                buildString {
                    append(stringResource(R.string.detail_size, formatSize(system.sizeBytes)))
                    append("  ·  ")
                    append(
                        stringResource(
                            R.string.detail_snapshots_count,
                            snapshotCount
                        )
                    )
                    if (diskFree >= 0) {
                        append("  ·  ")
                        append(stringResource(R.string.detail_disk_free, formatSize(diskFree)))
                    }
                },
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                stringResource(
                    R.string.detail_dates,
                    android.text.format.DateFormat.getDateFormat(context).format(system.installedAt),
                    DateUtils.getRelativeTimeSpanString(system.lastUsedAt)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))

            FilledTonalButton(
                onClick = onLaunch,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (running) R.string.resume_session else R.string.launch
                    )
                )
            }
            if (running) {
                OutlinedButton(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Stop, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.stop_session))
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            ListItem(
                headlineContent = { Text(stringResource(R.string.instance_settings)) },
                supportingContent = { Text(stringResource(R.string.instance_settings_hint)) },
                leadingContent = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onOpenSettings)
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.console)) },
                supportingContent = { Text(stringResource(R.string.console_hint)) },
                leadingContent = { Icon(Icons.Outlined.Keyboard, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onOpenConsole)
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.session_log)) },
                supportingContent = { Text(stringResource(R.string.session_log_hint)) },
                leadingContent = { Icon(Icons.Outlined.Description, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onOpenLogs)
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.snapshots)) },
                supportingContent = {
                    Text(stringResource(R.string.detail_snapshots_count, snapshotCount))
                },
                leadingContent = { Icon(Icons.Outlined.Save, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onSnapshots)
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.clone_instance)) },
                supportingContent = { Text(stringResource(R.string.clone_hint)) },
                leadingContent = { Icon(Icons.Outlined.ContentCopy, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(
                    enabled = !busy && !running, onClick = onClone
                )
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.export_instance)) },
                supportingContent = { Text(stringResource(R.string.export_hint)) },
                leadingContent = { Icon(Icons.Outlined.FileUpload, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onExport)
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.rename)) },
                leadingContent = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onRename)
            )
            ListItem(
                headlineContent = {
                    Text(
                        stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error
                    )
                },
                leadingContent = {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error
                    )
                },
                colors = ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                modifier = Modifier.clickable(enabled = !busy, onClick = onDelete)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SystemCard(
    system: InstalledSystem,
    running: Boolean,
    snapshotCount: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit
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
                    buildString {
                        append(system.desktop.uppercase())
                        append(" · ")
                        append(formatSize(system.sizeBytes))
                        if (snapshotCount > 0) {
                            append(" · ")
                            append(
                                stringResource(
                                    R.string.detail_snapshots_count,
                                    snapshotCount
                                )
                            )
                        }
                        append(" · ")
                        append(DateUtils.getRelativeTimeSpanString(system.lastUsedAt))
                    },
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
            IconButton(onClick = onMore) {
                Icon(
                    Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.details)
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
