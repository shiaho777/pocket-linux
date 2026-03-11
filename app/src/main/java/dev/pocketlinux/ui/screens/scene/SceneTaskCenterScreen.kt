package dev.pocketlinux.ui.screens.scene

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketlinux.core.SceneBootstrapCoordinator
import dev.pocketlinux.core.SceneAdaptiveSnapshot
import dev.pocketlinux.core.SceneBootstrapTask
import dev.pocketlinux.core.SceneTaskPriority
import dev.pocketlinux.core.SceneTaskResultRecord
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.model.ScenePackCatalog
import dev.pocketlinux.data.model.SceneSchedulerAdaptiveConfig
import dev.pocketlinux.data.model.SceneSchedulerPreset
import dev.pocketlinux.data.model.SceneSchedulerPresetCatalog
import dev.pocketlinux.data.model.SceneSchedulerTemplate
import dev.pocketlinux.data.model.SceneRuntimeStatus
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class ResultFilter {
    ALL,
    SUCCESS,
    FAILED,
    CANCELLED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SceneTaskCenterScreen(
    onBackClick: () -> Unit,
    onLaunchSystem: (distroId: String, systemId: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { DistroRepository(context) }
    val coordinator = remember { SceneBootstrapCoordinator.getInstance(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    val installedSystems by repository.getInstalledSystems().collectAsState(initial = emptyList())
    val sceneConfigs by repository.getSystemSceneConfigs().collectAsState(initial = emptyList())
    val runtimeStates by repository.getSystemSceneRuntimeStates().collectAsState(initial = emptyList())
    val customPresets by repository.getSceneSchedulerCustomPresets().collectAsState(initial = emptyList())
    val coordinatorState by coordinator.state.collectAsState()
    val schedulerPolicy by coordinator.policyState.collectAsState()
    val adaptiveEnabled by coordinator.adaptiveEnabled.collectAsState()
    val adaptiveConfig by coordinator.adaptiveConfigState.collectAsState()
    val adaptiveSnapshot by coordinator.adaptiveSnapshotState.collectAsState()
    val builtInPresets = remember { SceneSchedulerPresetCatalog.all }
    val presets = remember(builtInPresets, customPresets) { builtInPresets + customPresets }
    val activePresetId = remember(schedulerPolicy.template, adaptiveEnabled, adaptiveConfig, presets) {
        SceneSchedulerPresetCatalog.matchingPresetId(
            template = schedulerPolicy.template,
            adaptiveEnabled = adaptiveEnabled,
            adaptiveConfig = adaptiveConfig,
            presets = presets
        )
    }
    val activePreset = remember(activePresetId, presets) {
        presets.firstOrNull { it.id == activePresetId }
    }

    val systemById = remember(installedSystems) {
        installedSystems.associateBy { it.id }
    }
    val scenePackBySystem = remember(sceneConfigs) {
        sceneConfigs.associateBy({ it.systemId }, { it.scenePackId })
    }
    val runtimeBySystem = remember(runtimeStates) {
        runtimeStates.associateBy { it.systemId }
    }
    val activeSystemIds = remember(installedSystems) {
        installedSystems.map { it.id }.toSet()
    }
    var resultFilter by remember { mutableStateOf(ResultFilter.ALL) }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var showImportPresetDialog by remember { mutableStateOf(false) }
    var showEditPresetDialog by remember { mutableStateOf(false) }
    var savePresetName by remember { mutableStateOf("") }
    var savePresetDescription by remember { mutableStateOf("") }
    var importPresetJsonText by remember { mutableStateOf("") }
    var editPresetId by remember { mutableStateOf<String?>(null) }
    var editPresetName by remember { mutableStateOf("") }
    var editPresetDescription by remember { mutableStateOf("") }
    val presetJson = remember { Json { ignoreUnknownKeys = true } }

    val recentResults = remember(coordinatorState.recentResults, runtimeStates, activeSystemIds) {
        val derivedResults = runtimeStates
            .asSequence()
            .filter { state ->
                state.systemId in activeSystemIds &&
                    (state.status == SceneRuntimeStatus.READY ||
                        state.status == SceneRuntimeStatus.FAILED ||
                        state.status == SceneRuntimeStatus.CANCELLED)
            }
            .map { state ->
                SceneTaskResultRecord(
                    systemId = state.systemId,
                    scenePackId = state.scenePackId,
                    status = state.status,
                    message = state.message,
                    attempt = 1,
                    maxAttempts = 1,
                    durationMs = null,
                    timestamp = state.updatedAt
                )
            }
            .toList()
        (coordinatorState.recentResults + derivedResults)
            .sortedByDescending { it.timestamp }
            .distinctBy { "${it.systemId}-${it.status}-${it.scenePackId}-${it.message}-${it.timestamp}" }
            .take(30)
    }
    val successCount = remember(recentResults) {
        recentResults.count { it.status == SceneRuntimeStatus.READY }
    }
    val failedCount = remember(recentResults) {
        recentResults.count { it.status == SceneRuntimeStatus.FAILED }
    }
    val cancelledCount = remember(recentResults) {
        recentResults.count { it.status == SceneRuntimeStatus.CANCELLED }
    }
    val successRate = remember(successCount, failedCount, cancelledCount) {
        val terminal = successCount + failedCount + cancelledCount
        if (terminal == 0) 0 else ((successCount * 100.0) / terminal).roundToInt()
    }
    val avgReadyDurationMs = remember(recentResults) {
        val durations = recentResults
            .filter { it.status == SceneRuntimeStatus.READY }
            .mapNotNull { it.durationMs }
        if (durations.isEmpty()) null else durations.average().toLong()
    }
    val filteredResults = remember(recentResults, resultFilter) {
        when (resultFilter) {
            ResultFilter.ALL -> recentResults
            ResultFilter.SUCCESS -> recentResults.filter { it.status == SceneRuntimeStatus.READY }
            ResultFilter.FAILED -> recentResults.filter { it.status == SceneRuntimeStatus.FAILED }
            ResultFilter.CANCELLED -> recentResults.filter { it.status == SceneRuntimeStatus.CANCELLED }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("场景任务中心") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回"
                        )
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SchedulerPolicyCard(
                    template = schedulerPolicy.template,
                    adaptiveEnabled = adaptiveEnabled,
                    adaptiveConfig = adaptiveConfig,
                    adaptiveSnapshot = adaptiveSnapshot,
                    presets = presets,
                    customPresets = customPresets,
                    activePresetId = activePresetId,
                    maxAttempts = schedulerPolicy.maxAttempts,
                    retryDelaysMs = schedulerPolicy.retryDelaysMs,
                    allowPreemption = schedulerPolicy.allowPreemption,
                    onAdaptiveToggle = { enabled ->
                        scope.launch {
                            coordinator.setAdaptiveSchedulingEnabled(enabled)
                            snackbarHostState.showSnackbar(
                                if (enabled) "已启用自适应调度（含冷却窗口）"
                                else "已关闭自适应调度，使用手动模板"
                            )
                        }
                    },
                    onAdaptiveConfigChange = { config ->
                        scope.launch {
                            coordinator.updateAdaptiveConfig(config)
                        }
                    },
                    onResetAdaptiveConfig = {
                        scope.launch {
                            coordinator.updateAdaptiveConfig(SceneSchedulerAdaptiveConfig())
                            snackbarHostState.showSnackbar("已恢复自适应阈值默认配置")
                        }
                    },
                    onApplyPreset = { preset ->
                        scope.launch {
                            val policy = coordinator.applyPreset(preset)
                            snackbarHostState.showSnackbar(
                                "已应用预设：${preset.name}（${policyTemplateName(policy.template)}）"
                            )
                        }
                    },
                    onRequestSavePreset = {
                        savePresetName = activePreset?.name?.takeIf { it.isNotBlank() } ?: "自定义预设"
                        savePresetDescription = activePreset?.description.orEmpty()
                        showSavePresetDialog = true
                    },
                    onCopyCurrentPreset = {
                        val exportPreset = activePreset ?: SceneSchedulerPreset(
                            id = "export-${System.currentTimeMillis()}",
                            name = "当前配置",
                            description = "由任务中心导出",
                            template = schedulerPolicy.template,
                            adaptiveEnabled = adaptiveEnabled,
                            adaptiveConfig = adaptiveConfig.normalized()
                        )
                        val jsonText = runCatching { presetJson.encodeToString(exportPreset) }.getOrNull()
                        if (jsonText.isNullOrBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("导出失败：序列化异常") }
                        } else {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            if (clipboard == null) {
                                scope.launch { snackbarHostState.showSnackbar("导出失败：剪贴板不可用") }
                            } else {
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText("scene_scheduler_preset", jsonText)
                                )
                                scope.launch {
                                    snackbarHostState.showSnackbar("预设 JSON 已复制到剪贴板")
                                }
                            }
                        }
                    },
                    onShareCurrentPreset = {
                        val exportPreset = activePreset ?: SceneSchedulerPreset(
                            id = "export-${System.currentTimeMillis()}",
                            name = "当前配置",
                            description = "由任务中心导出",
                            template = schedulerPolicy.template,
                            adaptiveEnabled = adaptiveEnabled,
                            adaptiveConfig = adaptiveConfig.normalized()
                        )
                        val jsonText = runCatching { presetJson.encodeToString(exportPreset) }.getOrNull()
                        if (jsonText.isNullOrBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("分享失败：序列化异常") }
                        } else {
                            val shared = sharePresetJson(context, exportPreset.name, jsonText)
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    if (shared) "已调起系统分享" else "分享失败：系统未找到可处理应用"
                                )
                            }
                        }
                    },
                    onCopyAllCustomPresets = {
                        if (customPresets.isEmpty()) {
                            scope.launch { snackbarHostState.showSnackbar("暂无可导出的自定义预设") }
                        } else {
                            val jsonText = runCatching {
                                presetJson.encodeToString(customPresets)
                            }.getOrNull()
                            if (jsonText.isNullOrBlank()) {
                                scope.launch { snackbarHostState.showSnackbar("导出失败：序列化异常") }
                            } else {
                                val clipboard =
                                    context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                if (clipboard == null) {
                                    scope.launch { snackbarHostState.showSnackbar("导出失败：剪贴板不可用") }
                                } else {
                                    clipboard.setPrimaryClip(
                                        ClipData.newPlainText("scene_scheduler_preset_pack", jsonText)
                                    )
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            "已复制全部自定义预设 JSON（${customPresets.size} 项）"
                                        )
                                    }
                                }
                            }
                        }
                    },
                    onShareAllCustomPresets = {
                        if (customPresets.isEmpty()) {
                            scope.launch { snackbarHostState.showSnackbar("暂无可分享的自定义预设") }
                        } else {
                            val jsonText = runCatching {
                                presetJson.encodeToString(customPresets)
                            }.getOrNull()
                            if (jsonText.isNullOrBlank()) {
                                scope.launch { snackbarHostState.showSnackbar("分享失败：序列化异常") }
                            } else {
                                val shared = sharePresetJson(
                                    context = context,
                                    presetName = "Custom Presets (${customPresets.size})",
                                    jsonText = jsonText
                                )
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (shared) "已调起系统分享" else "分享失败：系统未找到可处理应用"
                                    )
                                }
                            }
                        }
                    },
                    onRequestImportPreset = {
                        importPresetJsonText = ""
                        showImportPresetDialog = true
                    },
                    onRequestEditPreset = { preset ->
                        editPresetId = preset.id
                        editPresetName = preset.name
                        editPresetDescription = preset.description
                        showEditPresetDialog = true
                    },
                    onMoveCustomPreset = { presetId, direction ->
                        scope.launch {
                            val moved = repository.moveSceneSchedulerCustomPreset(
                                presetId = presetId,
                                direction = direction
                            )
                            snackbarHostState.showSnackbar(
                                if (moved) "已调整自定义预设顺序" else "无法继续移动该预设"
                            )
                        }
                    },
                    onToggleCustomPresetPinned = { preset, pinned ->
                        scope.launch {
                            val updated = repository.setSceneSchedulerCustomPresetPinned(
                                presetId = preset.id,
                                pinned = pinned
                            )
                            snackbarHostState.showSnackbar(
                                when {
                                    updated && pinned -> "已收藏：${preset.name}"
                                    updated && !pinned -> "已取消收藏：${preset.name}"
                                    else -> "收藏状态未变化"
                                }
                            )
                        }
                    },
                    onDeletePreset = { preset ->
                        scope.launch {
                            val deleted = repository.deleteSceneSchedulerCustomPreset(preset.id)
                            snackbarHostState.showSnackbar(
                                if (deleted) "已删除自定义预设：${preset.name}" else "删除失败或预设不存在"
                            )
                        }
                    },
                    onTemplateChange = { template ->
                        scope.launch {
                            val applied = coordinator.applyPolicyTemplate(template)
                            snackbarHostState.showSnackbar("已切换调度策略：${policyTemplateName(applied.template)}")
                        }
                    }
                )
            }
            item {
                SchedulerInsightCard(
                    runningCount = if (coordinatorState.runningTask == null) 0 else 1,
                    queuedCount = coordinatorState.queuedTasks.size,
                    successCount = successCount,
                    failedCount = failedCount,
                    cancelledCount = cancelledCount,
                    successRate = successRate,
                    avgReadyDurationMs = avgReadyDurationMs
                )
            }

            item {
                BatchActionPanel(
                    onBoostAllQueued = {
                        scope.launch {
                            val boosted = coordinator.reprioritizeAllQueued(SceneTaskPriority.INTERACTIVE)
                            snackbarHostState.showSnackbar(
                                if (boosted > 0) "已提权 $boosted 个排队任务" else "没有可提权的排队任务"
                            )
                        }
                    },
                    onCancelAllQueued = {
                        scope.launch {
                            val cancelled = coordinator.cancelAllQueued()
                            snackbarHostState.showSnackbar(
                                if (cancelled > 0) "已取消 $cancelled 个排队任务" else "当前无排队任务"
                            )
                        }
                    },
                    onRetryFailedNow = {
                        scope.launch {
                            val retryTargets = runtimeStates
                                .asSequence()
                                .filter { state ->
                                    state.systemId in activeSystemIds &&
                                        (state.status == SceneRuntimeStatus.FAILED ||
                                            state.status == SceneRuntimeStatus.CANCELLED)
                                }
                                .map { it.systemId }
                                .distinct()
                                .toList()
                            var retriedCount = 0
                            retryTargets.forEach { systemId ->
                                if (coordinator.retryNow(systemId, SceneTaskPriority.INTERACTIVE)) {
                                    retriedCount += 1
                                }
                            }
                            snackbarHostState.showSnackbar(
                                if (retriedCount > 0) "已提交 $retriedCount 个失败任务重试" else "没有可重试的失败任务"
                            )
                        }
                    }
                )
            }
            item {
                Text(
                    text = "运行中任务",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            item {
                val runningTask = coordinatorState.runningTask
                if (runningTask == null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(
                            text = "当前没有正在执行的场景任务",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    RunningTaskCard(
                        task = runningTask,
                        system = systemById[runningTask.systemId],
                        scenePackId = scenePackBySystem[runningTask.systemId] ?: runningTask.scenePackId,
                        runtimeMessage = runtimeBySystem[runningTask.systemId]?.message,
                        onCancel = {
                            scope.launch {
                                val cancelled = coordinator.cancel(runningTask.systemId)
                                snackbarHostState.showSnackbar(
                                    if (cancelled) "已取消运行中任务" else "取消失败"
                                )
                            }
                        },
                        onLaunch = {
                            systemById[runningTask.systemId]?.let { system ->
                                onLaunchSystem(system.distroId, system.id)
                            }
                        }
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "排队队列（${coordinatorState.queuedTasks.size}）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (coordinatorState.queuedTasks.isEmpty()) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(
                            text = "暂无排队任务",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                itemsIndexed(
                    coordinatorState.queuedTasks,
                    key = { _, task -> task.systemId }
                ) { index, task ->
                    QueuedTaskCard(
                        index = index + 1,
                        task = task,
                        system = systemById[task.systemId],
                        runtimeMessage = runtimeBySystem[task.systemId]?.message,
                        onChangePriority = { targetPriority ->
                            scope.launch {
                                val changed = coordinator.updateQueuedTaskPriority(task.systemId, targetPriority)
                                snackbarHostState.showSnackbar(
                                    if (changed) "优先级已更新为${priorityText(targetPriority)}" else "优先级未变化"
                                )
                            }
                        },
                        onForceRun = {
                            scope.launch {
                                val forced = coordinator.forceRunNow(task.systemId)
                                snackbarHostState.showSnackbar(
                                    if (forced) "任务已提升并尝试立即执行" else "无法强制执行该任务"
                                )
                            }
                        },
                        onCancel = {
                            scope.launch {
                                val cancelled = coordinator.cancel(task.systemId)
                                snackbarHostState.showSnackbar(
                                    if (cancelled) "任务已取消" else "取消失败"
                                )
                            }
                        },
                        onLaunch = {
                            systemById[task.systemId]?.let { system ->
                                onLaunchSystem(system.distroId, system.id)
                            }
                        }
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "最近结果",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            scope.launch {
                                val removedRuntime = repository.clearSystemSceneRuntimeStatesByStatus(
                                    statuses = setOf(SceneRuntimeStatus.FAILED, SceneRuntimeStatus.CANCELLED),
                                    systemIds = activeSystemIds.takeIf { it.isNotEmpty() }
                                )
                                val removedHistory = coordinator.clearResultHistory(
                                    statuses = setOf(SceneRuntimeStatus.FAILED, SceneRuntimeStatus.CANCELLED)
                                )
                                snackbarHostState.showSnackbar(
                                    "已清理失败/取消记录：运行态 $removedRuntime 条，历史 $removedHistory 条"
                                )
                            }
                        }
                    ) {
                        Text("清理失败/取消")
                    }
                }
            }
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        label = "全部",
                        selected = resultFilter == ResultFilter.ALL,
                        onClick = { resultFilter = ResultFilter.ALL }
                    )
                    FilterChip(
                        label = "成功",
                        selected = resultFilter == ResultFilter.SUCCESS,
                        onClick = { resultFilter = ResultFilter.SUCCESS }
                    )
                    FilterChip(
                        label = "失败",
                        selected = resultFilter == ResultFilter.FAILED,
                        onClick = { resultFilter = ResultFilter.FAILED }
                    )
                    FilterChip(
                        label = "取消",
                        selected = resultFilter == ResultFilter.CANCELLED,
                        onClick = { resultFilter = ResultFilter.CANCELLED }
                    )
                }
            }

            if (filteredResults.isEmpty()) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(
                            text = "当前筛选条件下暂无任务结果",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                itemsIndexed(
                    filteredResults,
                    key = { index, item -> "${item.systemId}-${item.timestamp}-$index" }
                ) { _, result ->
                    ResultCard(
                        result = result,
                        system = systemById[result.systemId],
                        onRetry = {
                            scope.launch {
                                val retried = coordinator.retryNow(
                                    systemId = result.systemId,
                                    priority = SceneTaskPriority.INTERACTIVE
                                )
                                snackbarHostState.showSnackbar(
                                    if (retried) "已加入重试队列" else "无法重试：系统或场景配置不存在"
                                )
                            }
                        },
                        onLaunch = {
                            systemById[result.systemId]?.let { system ->
                                onLaunchSystem(system.distroId, system.id)
                            }
                        }
                    )
                }
            }
        }
    }

    if (showSavePresetDialog) {
        AlertDialog(
            onDismissRequest = { showSavePresetDialog = false },
            title = { Text("保存为自定义预设") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = savePresetName,
                        onValueChange = { savePresetName = it },
                        singleLine = true,
                        label = { Text("预设名称") }
                    )
                    OutlinedTextField(
                        value = savePresetDescription,
                        onValueChange = { savePresetDescription = it },
                        label = { Text("预设说明") }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val inputName = savePresetName.trim()
                        if (inputName.isBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("请输入预设名称") }
                            return@TextButton
                        }
                        val resolvedName = uniquePresetName(inputName, presets.map { it.name })
                        val preset = SceneSchedulerPreset(
                            id = "custom-${System.currentTimeMillis()}",
                            name = resolvedName,
                            description = savePresetDescription.trim().ifBlank { "用户自定义预设" },
                            template = schedulerPolicy.template,
                            adaptiveEnabled = adaptiveEnabled,
                            adaptiveConfig = adaptiveConfig.normalized()
                        )
                        scope.launch {
                            repository.saveSceneSchedulerCustomPreset(preset)
                            snackbarHostState.showSnackbar(
                                if (resolvedName == inputName) {
                                    "已保存自定义预设：${preset.name}"
                                } else {
                                    "名称重复，已自动保存为：${preset.name}"
                                }
                            )
                        }
                        showSavePresetDialog = false
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showSavePresetDialog = false }) { Text("取消") }
            }
        )
    }

    if (showImportPresetDialog) {
        AlertDialog(
            onDismissRequest = { showImportPresetDialog = false },
            title = { Text("导入预设 JSON") },
            text = {
                OutlinedTextField(
                    value = importPresetJsonText,
                    onValueChange = { importPresetJsonText = it },
                    label = { Text("粘贴 JSON 内容") }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val input = importPresetJsonText.trim()
                        if (input.isBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("导入失败：请输入 JSON 内容") }
                            return@TextButton
                        }
                        val singleResult = runCatching {
                            presetJson.decodeFromString<SceneSchedulerPreset>(input)
                        }
                        val listResult = runCatching {
                            presetJson.decodeFromString<List<SceneSchedulerPreset>>(input)
                        }
                        val parsedPresets = when {
                            singleResult.isSuccess -> listOfNotNull(singleResult.getOrNull())
                            listResult.isSuccess -> listResult.getOrNull().orEmpty()
                            else -> emptyList()
                        }
                        if (listResult.isSuccess && parsedPresets.isEmpty()) {
                            scope.launch { snackbarHostState.showSnackbar("导入失败：预设列表为空") }
                            return@TextButton
                        }
                        if (parsedPresets.isEmpty()) {
                            val errorMessage = formatPresetImportError(
                                singleResult.exceptionOrNull() ?: listResult.exceptionOrNull()
                            )
                            scope.launch { snackbarHostState.showSnackbar(errorMessage) }
                            return@TextButton
                        }
                        val seed = System.currentTimeMillis()
                        val occupiedNames = presets.map { it.name }.toMutableList()
                        val imported = parsedPresets.mapIndexed { index, source ->
                            val baseName = source.name.ifBlank {
                                if (parsedPresets.size > 1) "导入预设 ${index + 1}" else "导入预设"
                            }
                            val resolvedName = uniquePresetName(baseName, occupiedNames)
                            occupiedNames.add(resolvedName)
                            source.copy(
                                id = "custom-$seed-$index",
                                name = resolvedName,
                                description = source.description.ifBlank { "由 JSON 导入" },
                                adaptiveConfig = source.adaptiveConfig.normalized()
                            )
                        }
                        scope.launch {
                            imported.forEach { repository.saveSceneSchedulerCustomPreset(it) }
                            if (imported.size == 1) {
                                val preset = imported.first()
                                coordinator.applyPreset(preset)
                                snackbarHostState.showSnackbar("导入并应用预设：${preset.name}")
                            } else {
                                snackbarHostState.showSnackbar(
                                    "已导入 ${imported.size} 个预设（批量导入不自动应用）"
                                )
                            }
                        }
                        showImportPresetDialog = false
                    }
                ) { Text("导入") }
            },
            dismissButton = {
                TextButton(onClick = { showImportPresetDialog = false }) { Text("取消") }
            }
        )
    }

    if (showEditPresetDialog) {
        AlertDialog(
            onDismissRequest = { showEditPresetDialog = false },
            title = { Text("编辑自定义预设") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = editPresetName,
                        onValueChange = { editPresetName = it },
                        singleLine = true,
                        label = { Text("预设名称") }
                    )
                    OutlinedTextField(
                        value = editPresetDescription,
                        onValueChange = { editPresetDescription = it },
                        label = { Text("预设说明") }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val targetId = editPresetId
                        val inputName = editPresetName.trim()
                        if (targetId.isNullOrBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("编辑失败：目标预设不存在") }
                            return@TextButton
                        }
                        if (inputName.isBlank()) {
                            scope.launch { snackbarHostState.showSnackbar("请输入预设名称") }
                            return@TextButton
                        }
                        val resolvedName = uniquePresetName(
                            baseName = inputName,
                            existingNames = presets.filterNot { it.id == targetId }.map { it.name }
                        )
                        scope.launch {
                            val updated = repository.updateSceneSchedulerCustomPresetMeta(
                                presetId = targetId,
                                name = resolvedName,
                                description = editPresetDescription.trim()
                            )
                            snackbarHostState.showSnackbar(
                                when {
                                    !updated -> "编辑失败：预设不存在"
                                    resolvedName == inputName -> "已更新预设：$resolvedName"
                                    else -> "名称重复，已自动更名为：$resolvedName"
                                }
                            )
                        }
                        showEditPresetDialog = false
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showEditPresetDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SchedulerPolicyCard(
    template: SceneSchedulerTemplate,
    adaptiveEnabled: Boolean,
    adaptiveConfig: SceneSchedulerAdaptiveConfig,
    adaptiveSnapshot: SceneAdaptiveSnapshot,
    presets: List<SceneSchedulerPreset>,
    customPresets: List<SceneSchedulerPreset>,
    activePresetId: String?,
    maxAttempts: Int,
    retryDelaysMs: List<Long>,
    allowPreemption: Boolean,
    onAdaptiveToggle: (Boolean) -> Unit,
    onAdaptiveConfigChange: (SceneSchedulerAdaptiveConfig) -> Unit,
    onResetAdaptiveConfig: () -> Unit,
    onApplyPreset: (SceneSchedulerPreset) -> Unit,
    onRequestSavePreset: () -> Unit,
    onCopyCurrentPreset: () -> Unit,
    onShareCurrentPreset: () -> Unit,
    onCopyAllCustomPresets: () -> Unit,
    onShareAllCustomPresets: () -> Unit,
    onRequestImportPreset: () -> Unit,
    onRequestEditPreset: (SceneSchedulerPreset) -> Unit,
    onMoveCustomPreset: (String, Int) -> Unit,
    onToggleCustomPresetPinned: (SceneSchedulerPreset, Boolean) -> Unit,
    onDeletePreset: (SceneSchedulerPreset) -> Unit,
    onTemplateChange: (SceneSchedulerTemplate) -> Unit
) {
    val config = adaptiveConfig.normalized()
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "调度策略模板",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "自适应",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    androidx.compose.material3.Switch(
                        checked = adaptiveEnabled,
                        onCheckedChange = onAdaptiveToggle
                    )
                }
            }
            Text(
                text = "预设方案",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.forEach { preset ->
                    val presetLabel = if (preset.id.startsWith("custom-") && preset.isPinned) {
                        "★${preset.name}"
                    } else {
                        preset.name
                    }
                    AssistChip(
                        onClick = { onApplyPreset(preset) },
                        label = { Text(presetLabel) },
                        leadingIcon = if (preset.id == activePresetId) {
                            { Icon(Icons.Default.CheckCircle, contentDescription = null) }
                        } else {
                            null
                        }
                    )
                }
            }
            val activePreset = presets.firstOrNull { it.id == activePresetId }
            activePreset?.let { preset ->
                Text(
                    text = "当前预设：${preset.name} · ${preset.description}",
                    style = MaterialTheme.typography.bodySmall
                )
            } ?: Text(
                text = "当前配置：自定义",
                style = MaterialTheme.typography.bodySmall
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onRequestSavePreset) { Text("保存当前") }
                TextButton(onClick = onCopyCurrentPreset) { Text("复制JSON") }
                TextButton(onClick = onShareCurrentPreset) { Text("系统分享") }
                TextButton(onClick = onRequestImportPreset) { Text("导入JSON") }
            }
            if (customPresets.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onCopyAllCustomPresets) { Text("导出全部JSON") }
                    TextButton(onClick = onShareAllCustomPresets) { Text("分享全部") }
                }
            }
            Text(
                text = "自定义预设管理",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold
            )
            if (customPresets.isEmpty()) {
                Text(
                    text = "暂无自定义预设，可通过“保存当前”创建。",
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                customPresets.forEachIndexed { index, preset ->
                    val isActive = preset.id == activePresetId
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = if (isActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = MaterialTheme.shapes.small
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = buildString {
                                    if (preset.isPinned) append("★")
                                    append(preset.name)
                                    if (isActive) append(" · 当前")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = preset.description,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onApplyPreset(preset) }) { Text("应用") }
                                TextButton(onClick = { onRequestEditPreset(preset) }) { Text("编辑") }
                                TextButton(
                                    onClick = { onToggleCustomPresetPinned(preset, !preset.isPinned) }
                                ) { Text(if (preset.isPinned) "取消收藏" else "收藏") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    enabled = index > 0,
                                    onClick = { onMoveCustomPreset(preset.id, -1) }
                                ) { Text("上移") }
                                TextButton(
                                    enabled = index < customPresets.lastIndex,
                                    onClick = { onMoveCustomPreset(preset.id, 1) }
                                ) { Text("下移") }
                                TextButton(onClick = { onDeletePreset(preset) }) { Text("删除") }
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SceneSchedulerTemplate.values().forEach { candidate ->
                    AssistChip(
                        onClick = { onTemplateChange(candidate) },
                        label = { Text(policyTemplateName(candidate)) },
                        leadingIcon = if (candidate == template) {
                            { Icon(Icons.Default.CheckCircle, contentDescription = null) }
                        } else {
                            null
                        }
                    )
                }
            }
            Text(
                text = policyTemplateDescription(template),
                style = MaterialTheme.typography.bodySmall
            )
            if (adaptiveEnabled) {
                Text(
                    text = "自动规则：拥塞/失败升档到高峰，空闲稳定降档到省电。",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "实时：负载 ${adaptiveSnapshot.activeLoad} · 失败率 ${adaptiveSnapshot.failureRatePercent}%（样本 ${adaptiveSnapshot.terminalSampleSize}） · 推荐 ${policyTemplateName(adaptiveSnapshot.recommendedTemplate)}",
                    style = MaterialTheme.typography.bodySmall
                )
                if (adaptiveSnapshot.cooldownRemainingSeconds > 0) {
                    Text(
                        text = "冷却剩余 ${adaptiveSnapshot.cooldownRemainingSeconds}s",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                AdaptiveConfigStepperRow(
                    label = "高峰负载阈值",
                    valueText = "${config.peakLoadThreshold}",
                    onDecrease = {
                        onAdaptiveConfigChange(
                            config.copy(peakLoadThreshold = config.peakLoadThreshold - 1)
                        )
                    },
                    onIncrease = {
                        onAdaptiveConfigChange(
                            config.copy(peakLoadThreshold = config.peakLoadThreshold + 1)
                        )
                    }
                )
                AdaptiveConfigStepperRow(
                    label = "高峰失败率阈值",
                    valueText = "${config.peakFailureRateThresholdPercent}%",
                    onDecrease = {
                        onAdaptiveConfigChange(
                            config.copy(
                                peakFailureRateThresholdPercent =
                                    config.peakFailureRateThresholdPercent - 5
                            )
                        )
                    },
                    onIncrease = {
                        onAdaptiveConfigChange(
                            config.copy(
                                peakFailureRateThresholdPercent =
                                    config.peakFailureRateThresholdPercent + 5
                            )
                        )
                    }
                )
                AdaptiveConfigStepperRow(
                    label = "省电失败率阈值",
                    valueText = "${config.powersaveFailureRateThresholdPercent}%",
                    onDecrease = {
                        onAdaptiveConfigChange(
                            config.copy(
                                powersaveFailureRateThresholdPercent =
                                    config.powersaveFailureRateThresholdPercent - 5
                            )
                        )
                    },
                    onIncrease = {
                        onAdaptiveConfigChange(
                            config.copy(
                                powersaveFailureRateThresholdPercent =
                                    config.powersaveFailureRateThresholdPercent + 5
                            )
                        )
                    }
                )
                AdaptiveConfigStepperRow(
                    label = "省电最小样本",
                    valueText = "${config.powersaveMinTerminalSamples}",
                    onDecrease = {
                        onAdaptiveConfigChange(
                            config.copy(
                                powersaveMinTerminalSamples = config.powersaveMinTerminalSamples - 1
                            )
                        )
                    },
                    onIncrease = {
                        onAdaptiveConfigChange(
                            config.copy(
                                powersaveMinTerminalSamples = config.powersaveMinTerminalSamples + 1
                            )
                        )
                    }
                )
                AdaptiveConfigStepperRow(
                    label = "冷却窗口",
                    valueText = "${config.cooldownSeconds}s",
                    onDecrease = {
                        onAdaptiveConfigChange(
                            config.copy(cooldownSeconds = config.cooldownSeconds - 10)
                        )
                    },
                    onIncrease = {
                        onAdaptiveConfigChange(
                            config.copy(cooldownSeconds = config.cooldownSeconds + 10)
                        )
                    }
                )
                TextButton(onClick = onResetAdaptiveConfig) {
                    Text("恢复默认阈值")
                }
            }
            Text(
                text = "重试上限 $maxAttempts 次 · 退避 ${retryDelaysMs.joinToString(" / ") { "${it / 1000}s" }} · 抢占${if (allowPreemption) "开启" else "关闭"}",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun AdaptiveConfigStepperRow(
    label: String,
    valueText: String,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDecrease) {
                Icon(Icons.Default.Remove, contentDescription = null)
            }
            Text(
                text = valueText,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.width(72.dp)
            )
            IconButton(onClick = onIncrease) {
                Icon(Icons.Default.Add, contentDescription = null)
            }
        }
    }
}
@Composable
private fun SchedulerInsightCard(
    runningCount: Int,
    queuedCount: Int,
    successCount: Int,
    failedCount: Int,
    cancelledCount: Int,
    successRate: Int,
    avgReadyDurationMs: Long?
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "调度概览",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "运行中 $runningCount · 排队中 $queuedCount",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "成功 $successCount · 失败 $failedCount · 取消 $cancelledCount · 成功率 $successRate%",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "平均完成耗时：${avgReadyDurationMs?.let { formatDuration(it) } ?: "暂无数据"}",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun BatchActionPanel(
    onBoostAllQueued: () -> Unit,
    onCancelAllQueued: () -> Unit,
    onRetryFailedNow: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "批量调度",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onBoostAllQueued) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("全部提权")
                }
                TextButton(onClick = onCancelAllQueued) {
                    Icon(Icons.Default.Cancel, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("取消排队")
                }
                TextButton(onClick = onRetryFailedNow) {
                    Icon(Icons.Default.Sync, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("失败重试")
                }
            }
        }
    }
}

@Composable
private fun FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    AssistChip(
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.CheckCircle, contentDescription = null) }
        } else {
            null
        }
    )
}
@Composable
private fun RunningTaskCard(
    task: SceneBootstrapTask,
    system: InstalledSystem?,
    scenePackId: String?,
    runtimeMessage: String?,
    onCancel: () -> Unit,
    onLaunch: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "系统：${system?.getDisplayName() ?: task.systemId}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "场景：${sceneDisplayName(scenePackId ?: task.scenePackId)}",
                style = MaterialTheme.typography.bodySmall
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                AssistChip(
                    onClick = {},
                    label = { Text("优先级：${priorityText(task.priority)}") }
                )
                AssistChip(
                    onClick = {},
                    label = { Text("尝试：${task.attempt}/${task.maxAttempts}") }
                )
            }
            runtimeMessage?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onLaunch) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("进入系统")
                }
                TextButton(onClick = onCancel) {
                    Icon(Icons.Default.Cancel, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("取消")
                }
            }
        }
    }
}

@Composable
private fun QueuedTaskCard(
    index: Int,
    task: SceneBootstrapTask,
    system: InstalledSystem?,
    runtimeMessage: String?,
    onChangePriority: (SceneTaskPriority) -> Unit,
    onForceRun: () -> Unit,
    onCancel: () -> Unit,
    onLaunch: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "#$index ${system?.getDisplayName() ?: task.systemId}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                PriorityMenu(
                    currentPriority = task.priority,
                    onSelect = onChangePriority
                )
            }
            Text(
                text = "场景：${sceneDisplayName(task.scenePackId)}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "重试：${task.attempt}/${task.maxAttempts}",
                style = MaterialTheme.typography.bodySmall
            )
            runtimeMessage?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onForceRun) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("立即执行")
                }
                TextButton(onClick = onCancel) {
                    Icon(Icons.Default.Cancel, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("取消")
                }
                OutlinedButton(onClick = onLaunch) {
                    Text("进入系统")
                }
            }
        }
    }
}

@Composable
private fun ResultCard(
    result: SceneTaskResultRecord,
    system: InstalledSystem?,
    onRetry: () -> Unit,
    onLaunch: () -> Unit
) {
    val canRetry = result.status == SceneRuntimeStatus.FAILED || result.status == SceneRuntimeStatus.CANCELLED
    val containerColor = when (result.status) {
        SceneRuntimeStatus.READY -> MaterialTheme.colorScheme.tertiaryContainer
        SceneRuntimeStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
        SceneRuntimeStatus.CANCELLED -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val icon = when (result.status) {
        SceneRuntimeStatus.READY -> Icons.Default.CheckCircle
        SceneRuntimeStatus.FAILED -> Icons.Default.ErrorOutline
        SceneRuntimeStatus.CANCELLED -> Icons.Default.Cancel
        else -> Icons.Default.Schedule
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${statusText(result.status)} · ${system?.getDisplayName() ?: result.systemId}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = "场景：${sceneDisplayName(result.scenePackId)}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "时间：${formatTime(result.timestamp)}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = buildString {
                    append("尝试：${result.attempt}/${result.maxAttempts}")
                    result.durationMs?.let { duration ->
                        append(" · 耗时：${formatDuration(duration)}")
                    }
                },
                style = MaterialTheme.typography.bodySmall
            )
            result.message?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canRetry) {
                    TextButton(onClick = onRetry) {
                        Icon(Icons.Default.Sync, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("立即重试")
                    }
                }
                OutlinedButton(onClick = onLaunch) {
                    Text("进入系统")
                }
            }
        }
    }
}

@Composable
private fun PriorityMenu(
    currentPriority: SceneTaskPriority,
    onSelect: (SceneTaskPriority) -> Unit
) {
    var expanded by remember(currentPriority) { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { expanded = true },
            label = { Text(priorityText(currentPriority)) }
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            SceneTaskPriority.values().forEach { priority ->
                DropdownMenuItem(
                    text = { Text(priorityText(priority)) },
                    onClick = {
                        expanded = false
                        onSelect(priority)
                    }
                )
            }
        }
    }
}

private fun priorityText(priority: SceneTaskPriority): String = when (priority) {
    SceneTaskPriority.BACKGROUND -> "后台"
    SceneTaskPriority.NORMAL -> "普通"
    SceneTaskPriority.INTERACTIVE -> "交互"
}

private fun policyTemplateName(template: SceneSchedulerTemplate): String = when (template) {
    SceneSchedulerTemplate.BALANCED -> "平衡"
    SceneSchedulerTemplate.PEAK -> "高峰"
    SceneSchedulerTemplate.POWERSAVE -> "省电"
}

private fun policyTemplateDescription(template: SceneSchedulerTemplate): String = when (template) {
    SceneSchedulerTemplate.BALANCED -> "均衡吞吐和稳定性，适合日常场景。"
    SceneSchedulerTemplate.PEAK -> "强调交互优先和快速恢复，适合高频操作时段。"
    SceneSchedulerTemplate.POWERSAVE -> "降低抢占与重试频率，减少资源与电量消耗。"
}

private fun statusText(status: SceneRuntimeStatus): String = when (status) {
    SceneRuntimeStatus.IDLE -> "未初始化"
    SceneRuntimeStatus.QUEUED -> "排队中"
    SceneRuntimeStatus.INITIALIZING -> "初始化中"
    SceneRuntimeStatus.READY -> "已完成"
    SceneRuntimeStatus.FAILED -> "失败"
    SceneRuntimeStatus.CANCELLED -> "已取消"
}

private fun sceneDisplayName(scenePackId: String?): String {
    if (scenePackId.isNullOrBlank()) return "未绑定"
    return ScenePackCatalog.getById(scenePackId)?.name ?: scenePackId
}

private fun uniquePresetName(
    baseName: String,
    existingNames: Collection<String>
): String {
    val normalizedBase = baseName.trim().ifBlank { "自定义预设" }
    val normalizedSet = existingNames
        .map { it.trim().lowercase(Locale.ROOT) }
        .toSet()
    if (normalizedBase.lowercase(Locale.ROOT) !in normalizedSet) {
        return normalizedBase
    }
    var index = 2
    while (true) {
        val candidate = "$normalizedBase ($index)"
        if (candidate.lowercase(Locale.ROOT) !in normalizedSet) {
            return candidate
        }
        index += 1
    }
}

private fun formatPresetImportError(error: Throwable?): String {
    if (error == null) return "导入失败：JSON 格式无效"
    val detail = error.message
        ?.replace('\n', ' ')
        ?.trim()
        .orEmpty()
    return if (detail.isBlank()) {
        "导入失败：JSON 格式无效"
    } else {
        "导入失败：${detail.take(96)}"
    }
}

private fun sharePresetJson(
    context: Context,
    presetName: String,
    jsonText: String
): Boolean {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = "application/json"
        putExtra(Intent.EXTRA_SUBJECT, "Scene Preset: $presetName")
        putExtra(Intent.EXTRA_TEXT, jsonText)
    }
    val chooser = Intent.createChooser(shareIntent, "分享预设 JSON").apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching {
        context.startActivity(chooser)
        true
    }.getOrElse { false }
}

private fun formatTime(timestamp: Long): String {
    val formatter = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
    return formatter.format(Date(timestamp))
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return if (minutes > 0) "${minutes}分${seconds}秒" else "${seconds}秒"
}
