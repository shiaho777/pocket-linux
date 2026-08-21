package dev.pocketlinux.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketlinux.core.RecoveryActionId
import dev.pocketlinux.core.RecoverySuggestion
import dev.pocketlinux.core.SessionDiagnostics
import kotlinx.coroutines.launch

@Composable
fun DiagnosticsPanel(
    diagnostics: SessionDiagnostics,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    onRunRecovery: (suspend (RecoveryActionId) -> Result<String>)? = null,
    onNavigateSetup: ((distroId: String, systemId: String?) -> Unit)? = null,
    onNavigateReinstall: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    var busyAction by remember { mutableStateOf<RecoveryActionId?>(null) }
    var actionMessage by remember { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    val suggestions = diagnostics.suggestions
    val primary = diagnostics.primarySuggestion

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = 启动诊断,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = ${diagnostics.sessionState} · ${diagnostics.phase},
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (onRefresh != null) {
                    IconButton(onClick = onRefresh, enabled = busyAction == null) {
                        Icon(Icons.Default.Refresh, contentDescription = 刷新)
                    }
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) 收起 else 展开
                    )
                }
            }

            diagnostics.lastError?.let { err ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }

            diagnostics.lastRecoveryMessage?.let { msg ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            actionMessage?.let { msg ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))
            diagnostics.checklist.forEach { (label, ok) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.Error,
                        contentDescription = null,
                        tint = if (ok) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }

            if (suggestions.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = 建议修复,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(8.dp))
                suggestions.forEach { suggestion ->
                    SuggestionRow(
                        suggestion = suggestion,
                        busy = busyAction == suggestion.id,
                        enabled = busyAction == null,
                        onClick = {
                            when (suggestion.id) {
                                RecoveryActionId.OPEN_DESKTOP_SETUP -> {
                                    val target = diagnostics.target
                                    if (target != null && onNavigateSetup != null) {
                                        onNavigateSetup(target.distroId, target.systemId)
                                    } else {
                                        actionMessage = 请返回系统页安装桌面环境
                                    }
                                }
                                RecoveryActionId.REINSTALL_SYSTEM -> {
                                    if (onNavigateReinstall != null) {
                                        onNavigateReinstall()
                                    } else {
                                        actionMessage = 请返回首页重新安装系统
                                    }
                                }
                                RecoveryActionId.NONE -> {
                                    actionMessage = suggestion.description
                                }
                                else -> {
                                    if (onRunRecovery != null) {
                                        busyAction = suggestion.id
                                        actionMessage = 正在执行：${suggestion.title}
                                        scope.launch {
                                            val result = onRunRecovery(suggestion.id)
                                            busyAction = null
                                            actionMessage = result.getOrElse {
                                                it.message ?: 修复失败
                                            }
                                            onRefresh?.invoke()
                                        }
                                    } else {
                                        onRetry?.invoke()
                                    }
                                }
                            }
                        }
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }

            if (expanded) {
                Spacer(Modifier.height(4.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text(
                    text = 详细信息,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(6.dp))
                DetailLine(Rootfs, diagnostics.rootfsPath ?: -)
                DetailLine(X11 Server, diagnostics.x11ServerState)
                DetailLine(X11 Socket, if (diagnostics.x11SocketReady) ready else missing)
                DetailLine(Renderer, if (diagnostics.x11RendererLoaded) loaded else not loaded)
                DetailLine(First frame, if (diagnostics.x11FirstFrame) yes else no)
                DetailLine(Audio, diagnostics.audioState)
                DetailLine(GPU, diagnostics.gpuState)
                DetailLine(Exit code, diagnostics.lastExitCode?.toString() ?: -)
                DetailLine(start-desktop, if (diagnostics.startScriptExists) ok else missing)
                DetailLine(launch-app, if (diagnostics.launchAppScriptExists) ok else missing)
                DetailLine(.xinitrc, if (diagnostics.xinitrcExists) ok else missing)

                if (diagnostics.logLines.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = 最近日志,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(scroll)
                    ) {
                        diagnostics.logLines.takeLast(60).forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (primary != null && onRunRecovery != null &&
                    primary.id != RecoveryActionId.NONE &&
                    primary.id != RecoveryActionId.OPEN_DESKTOP_SETUP &&
                    primary.id != RecoveryActionId.REINSTALL_SYSTEM
                ) {
                    Button(
                        onClick = {
                            busyAction = primary.id
                            actionMessage = 正在执行：${primary.title}
                            scope.launch {
                                val result = onRunRecovery(primary.id)
                                busyAction = null
                                actionMessage = result.getOrElse { it.message ?: 修复失败 }
                                onRefresh?.invoke()
                            }
                        },
                        enabled = busyAction == null,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (busyAction == primary.id) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                        } else {
                            Icon(
                                Icons.Default.AutoFixHigh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(primary.title)
                    }
                } else if (onRetry != null) {
                    Button(
                        onClick = onRetry,
                        enabled = busyAction == null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(重试)
                    }
                }
                OutlinedButton(
                    onClick = { copyDiagnostics(context, diagnostics) },
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(复制诊断)
                }
            }
            if (!expanded) {
                TextButton(onClick = { expanded = true }) {
                    Text(查看完整诊断)
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    suggestion: RecoverySuggestion,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    if (suggestion.primary) {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            } else {
                Icon(
                    Icons.Default.AutoFixHigh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
            }
            Column(horizontalAlignment = Alignment.Start, modifier = Modifier.weight(1f)) {
                Text(suggestion.title, style = MaterialTheme.typography.labelLarge)
                Text(
                    suggestion.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(horizontalAlignment = Alignment.Start, modifier = Modifier.fillMaxWidth()) {
                Text(suggestion.title, style = MaterialTheme.typography.labelLarge)
                Text(
                    suggestion.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(110.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun copyDiagnostics(context: Context, diagnostics: SessionDiagnostics) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(pocketlinux-diagnostics, diagnostics.toShareText()))
    Toast.makeText(context, 诊断信息已复制, Toast.LENGTH_SHORT).show()
}
