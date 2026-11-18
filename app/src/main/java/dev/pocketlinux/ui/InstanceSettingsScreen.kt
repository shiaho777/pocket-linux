package dev.pocketlinux.ui

import android.Manifest
import android.os.Build
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketlinux.R
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.DisplayConfigManager
import dev.pocketlinux.core.InstanceConfig
import dev.pocketlinux.core.InstanceConfigStore
import dev.pocketlinux.core.ProotCommand
import dev.pocketlinux.core.Registry
import java.io.File

/**
 * Per-instance configuration — the Winlator "container settings" counterpart.
 * Everything defaults sanely; only deviations from InstanceConfig() get
 * persisted, so untouched instances behave exactly as before.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstanceSettingsScreen(systemId: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val system = remember(systemId) { Registry.get(context).get(systemId) }
    var cfg by remember(systemId) {
        mutableStateOf(InstanceConfigStore.get(context, systemId))
    }

    fun update(f: InstanceConfig.() -> InstanceConfig) {
        cfg = cfg.f()
        InstanceConfigStore.save(context, systemId, cfg)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            R.string.instance_settings_title,
                            system?.name ?: systemId
                        )
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // ---------------- Display ----------------
            SectionHeader(stringResource(R.string.isect_display))
            ChoiceRow(
                label = stringResource(R.string.isect_resolution),
                options = listOf(
                    InstanceConfig.DISPLAY_AUTO to stringResource(R.string.isect_res_auto),
                    InstanceConfig.DISPLAY_NATIVE to stringResource(R.string.isect_res_native),
                    InstanceConfig.DISPLAY_CUSTOM to stringResource(R.string.isect_res_custom)
                ),
                selected = cfg.displayMode
            ) { update { copy(displayMode = it) } }

            if (cfg.displayMode == InstanceConfig.DISPLAY_CUSTOM) {
                val presets = remember { DisplayConfigManager(context).getPresetResolutions() }
                var w by remember { mutableStateOf(cfg.displayWidth.toString()) }
                var h by remember { mutableStateOf(cfg.displayHeight.toString()) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = w,
                        onValueChange = {
                            w = it.filter(Char::isDigit).take(4)
                            update { copy(displayWidth = w.toIntOrNull() ?: 0) }
                        },
                        label = { Text(stringResource(R.string.isect_width)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedTextField(
                        value = h,
                        onValueChange = {
                            h = it.filter(Char::isDigit).take(4)
                            update { copy(displayHeight = h.toIntOrNull() ?: 0) }
                        },
                        label = { Text(stringResource(R.string.isect_height)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.take(4).forEach { p ->
                        FilterChip(
                            selected = cfg.displayWidth == p.width && cfg.displayHeight == p.height,
                            onClick = {
                                w = p.width.toString(); h = p.height.toString()
                                update { copy(displayWidth = p.width, displayHeight = p.height) }
                            },
                            label = { Text(p.toResolutionString()) }
                        )
                    }
                }
            }

            var dpiAuto by remember { mutableStateOf(cfg.displayDpi == 0) }
            SwitchRow(
                label = stringResource(R.string.settings_dpi_auto),
                checked = dpiAuto,
                onCheckedChange = {
                    dpiAuto = it
                    update { copy(displayDpi = if (it) 0 else 160) }
                }
            )
            if (!dpiAuto) {
                SliderRow(
                    label = stringResource(R.string.settings_dpi_value, cfg.displayDpi),
                    value = cfg.displayDpi.toFloat(),
                    range = Config.MIN_DISPLAY_DPI.toFloat()..Config.MAX_DISPLAY_DPI.toFloat(),
                    onFinished = { update { copy(displayDpi = it.toInt()) } },
                    onChange = { cfg = cfg.copy(displayDpi = it.toInt()) }
                )
            }
            SwitchRow(
                label = stringResource(R.string.isect_gpu_accel),
                checked = cfg.gpuAccel,
                onCheckedChange = { update { copy(gpuAccel = it) } }
            )

            // ---------------- Input ----------------
            SectionHeader(stringResource(R.string.isect_input))
            SliderRow(
                label = stringResource(R.string.isect_pointer_speed, "%.1f".format(cfg.pointerSpeed)),
                value = cfg.pointerSpeed,
                range = 0.3f..3f,
                onFinished = { update { copy(pointerSpeed = it) } },
                onChange = { cfg = cfg.copy(pointerSpeed = it) }
            )
            SliderRow(
                label = stringResource(R.string.isect_scroll_speed, "%.1f".format(cfg.scrollSpeed)),
                value = cfg.scrollSpeed,
                range = 0.3f..3f,
                onFinished = { update { copy(scrollSpeed = it) } },
                onChange = { cfg = cfg.copy(scrollSpeed = it) }
            )
            SwitchRow(
                label = stringResource(R.string.isect_invert_scroll),
                checked = cfg.invertScroll,
                onCheckedChange = { update { copy(invertScroll = it) } }
            )
            ChoiceRow(
                label = stringResource(R.string.isect_right_click),
                options = listOf(
                    InstanceConfig.RIGHT_CLICK_LONG_PRESS to stringResource(R.string.isect_rc_longpress),
                    InstanceConfig.RIGHT_CLICK_TWO_FINGER to stringResource(R.string.isect_rc_twofinger)
                ),
                selected = cfg.rightClick
            ) { update { copy(rightClick = it) } }

            // ---------------- Storage ----------------
            SectionHeader(stringResource(R.string.isect_storage))
            SwitchRow(
                label = stringResource(R.string.isect_share_sdcard),
                checked = cfg.shareSdcard,
                onCheckedChange = { update { copy(shareSdcard = it) } }
            )
            MountsEditor(
                binds = cfg.binds,
                onChange = { update { copy(binds = it) } }
            )

            // ---------------- Startup ----------------
            SectionHeader(stringResource(R.string.isect_startup))
            ChoiceRow(
                label = stringResource(R.string.isect_startup_mode),
                options = listOf(
                    InstanceConfig.STARTUP_DESKTOP to stringResource(R.string.isect_mode_desktop),
                    InstanceConfig.STARTUP_SHELL to stringResource(R.string.isect_mode_shell),
                    InstanceConfig.STARTUP_COMMAND to stringResource(R.string.isect_mode_command)
                ),
                selected = cfg.startupMode
            ) { update { copy(startupMode = it) } }

            if (cfg.startupMode == InstanceConfig.STARTUP_COMMAND) {
                OutlinedTextField(
                    value = cfg.startupCommand,
                    onValueChange = { update { copy(startupCommand = it) } },
                    label = { Text(stringResource(R.string.isect_command)) },
                    placeholder = { Text("firefox --display=:0") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    stringResource(R.string.isect_command_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OutlinedTextField(
                value = cfg.startupUser,
                onValueChange = { update { copy(startupUser = it.trim()) } },
                label = { Text(stringResource(R.string.isect_user)) },
                placeholder = { Text("root") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                stringResource(R.string.isect_user_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(8.dp))
            EnvEditor(
                env = cfg.startupEnv,
                onChange = { update { copy(startupEnv = it) } }
            )

            // ---------------- Session ----------------
            SectionHeader(stringResource(R.string.isect_session))
            ChoiceRow(
                label = stringResource(R.string.isect_bg_policy),
                options = listOf(
                    InstanceConfig.BG_FREEZE to stringResource(R.string.isect_bg_freeze),
                    InstanceConfig.BG_KEEP_RUNNING to stringResource(R.string.isect_bg_keep)
                ),
                selected = cfg.backgroundPolicy
            ) { update { copy(backgroundPolicy = it) } }
            Text(
                stringResource(R.string.isect_bg_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // ---------------- Advanced ----------------
            SectionHeader(stringResource(R.string.isect_advanced))
            ChoiceRow(
                label = stringResource(R.string.isect_isolation),
                options = listOf(
                    InstanceConfig.ISOLATION_NORMAL to stringResource(R.string.isect_iso_normal),
                    InstanceConfig.ISOLATION_ISOLATED to stringResource(R.string.isect_iso_isolated),
                    InstanceConfig.ISOLATION_MINIMAL to stringResource(R.string.isect_iso_minimal)
                ),
                selected = cfg.isolation
            ) { update { copy(isolation = it) } }

            OutlinedTextField(
                value = cfg.hostname,
                onValueChange = { update { copy(hostname = it.trim()) } },
                label = { Text(stringResource(R.string.isect_hostname)) },
                placeholder = { Text("pocketlinux") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = cfg.kernelRelease,
                onValueChange = { update { copy(kernelRelease = it.trim()) } },
                label = { Text(stringResource(R.string.isect_kernel)) },
                placeholder = { Text(ProotCommand.DEFAULT_KERNEL_RELEASE) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = cfg.dns,
                onValueChange = { update { copy(dns = it.trim()) } },
                label = { Text(stringResource(R.string.isect_dns)) },
                placeholder = { Text("223.5.5.5, 8.8.8.8") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            SwitchRow(
                label = stringResource(R.string.isect_verbose),
                checked = cfg.prootVerbose,
                onCheckedChange = { update { copy(prootVerbose = it) } }
            )
            OutlinedTextField(
                value = cfg.extraArgs,
                onValueChange = { update { copy(extraArgs = it) } },
                label = { Text(stringResource(R.string.isect_extra_args)) },
                placeholder = { Text("--link2symlink") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                stringResource(R.string.isect_apply_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
    )
}

@Composable
private fun ChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { (value, text) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    label = { Text(text) }
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onFinished: (Float) -> Unit,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = { onFinished(value) },
            valueRange = range
        )
    }
}

@Composable
private fun EnvEditor(env: List<String>, onChange: (List<String>) -> Unit) {
    var newEntry by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.isect_env),
            style = MaterialTheme.typography.bodyMedium
        )
        env.forEachIndexed { idx, entry ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    entry,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { onChange(env.toMutableList().also { it.removeAt(idx) }) }) {
                    Icon(Icons.Outlined.Delete, contentDescription = null)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newEntry,
                onValueChange = { newEntry = it },
                placeholder = { Text("KEY=value") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                enabled = newEntry.contains('='),
                onClick = {
                    onChange(env + newEntry.trim())
                    newEntry = ""
                }
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null)
            }
        }
    }
}

@Composable
private fun MountsEditor(binds: List<InstanceConfig.Mount>, onChange: (List<InstanceConfig.Mount>) -> Unit) {
    val context = LocalContext.current
    var host by remember { mutableStateOf("") }
    var guest by remember { mutableStateOf("") }
    var askPerms by remember { mutableStateOf<(() -> Unit)?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { askPerms?.invoke().also { askPerms = null } }

    fun addMount() {
        val h = host.trim()
        val g = guest.trim().ifBlank { "/mnt/" + h.substringAfterLast('/') }
        if (h.isEmpty() || !File(h).isDirectory) return
        if (!h.startsWith("/sdcard") && !h.startsWith("/storage")) {
            onChange(binds + InstanceConfig.Mount(h, g))
            host = ""; return
        }
        // Shared storage needs media/storage permission to be non-empty.
        val perms = when {
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        askPerms = {
            onChange(binds + InstanceConfig.Mount(h, g))
            host = ""
        }
        permLauncher.launch(perms)
    }

    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.isect_mounts), style = MaterialTheme.typography.bodyMedium)
        binds.forEachIndexed { idx, m ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${m.host} → ${m.guest}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { onChange(binds.toMutableList().also { it.removeAt(idx) }) }) {
                    Icon(Icons.Outlined.Delete, contentDescription = null)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("Download", "DCIM", "Documents", "Pictures").forEach { name ->
                val p = Environment.getExternalStoragePublicDirectory(
                    when (name) {
                        "Download" -> Environment.DIRECTORY_DOWNLOADS
                        "DCIM" -> Environment.DIRECTORY_DCIM
                        "Documents" -> Environment.DIRECTORY_DOCUMENTS
                        else -> Environment.DIRECTORY_PICTURES
                    }
                ).absolutePath
                FilterChip(
                    selected = binds.any { it.host == p },
                    onClick = {
                        if (binds.none { it.host == p }) {
                            host = p; guest = "/mnt/$name"; addMount()
                        }
                    },
                    label = { Text(name) }
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                placeholder = { Text(stringResource(R.string.isect_mount_host)) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(6.dp))
            OutlinedTextField(
                value = guest,
                onValueChange = { guest = it },
                placeholder = { Text(stringResource(R.string.isect_mount_guest)) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                enabled = host.isNotBlank() && File(host.trim()).isDirectory,
                onClick = { addMount(); guest = "" }
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null)
            }
        }
    }
}
