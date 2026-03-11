package dev.pocketlinux.x11

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow

/**
 * X11 显示视图
 * 
 * 提供启动和管理 X11 显示的 UI
 */
@Composable
fun X11View(
    displayState: StateFlow<X11DisplayManager.DisplayState>,
    onStartDisplay: () -> Unit,
    onStopDisplay: () -> Unit,
    onInstallTermuxX11: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by displayState.collectAsState()
    val context = LocalContext.current
    
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        when (state) {
            X11DisplayManager.DisplayState.DISCONNECTED -> {
                DisconnectedView(
                    onStartDisplay = onStartDisplay,
                    onInstallTermuxX11 = onInstallTermuxX11
                )
            }
            X11DisplayManager.DisplayState.CONNECTING -> {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(16.dp))
                Text("正在连接 X11 显示...")
            }
            X11DisplayManager.DisplayState.CONNECTED -> {
                ConnectedView(onStopDisplay = onStopDisplay)
            }
            X11DisplayManager.DisplayState.ERROR -> {
                ErrorView(onRetry = onStartDisplay)
            }
        }
    }
}

@Composable
private fun DisconnectedView(
    onStartDisplay: () -> Unit,
    onInstallTermuxX11: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "X11 显示未启动",
            style = MaterialTheme.typography.headlineSmall
        )
        
        Text(
            text = "启动 X11 显示以运行图形界面应用程序",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        
        Spacer(modifier = Modifier.height(8.dp))
        
        Button(
            onClick = onStartDisplay,
            modifier = Modifier.fillMaxWidth(0.7f)
        ) {
            Text("启动 X11 显示")
        }
        
        OutlinedButton(
            onClick = onInstallTermuxX11,
            modifier = Modifier.fillMaxWidth(0.7f)
        ) {
            Text("安装 Termux:X11")
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        Card(
            modifier = Modifier.fillMaxWidth(0.9f)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "使用说明",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "1. 需要安装 Termux:X11 应用\n" +
                           "2. 启动 X11 显示后会自动打开 Termux:X11\n" +
                           "3. 在终端中设置 DISPLAY=:0\n" +
                           "4. 运行 X11 应用（如 xfce4-session）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ConnectedView(onStopDisplay: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        
        Text(
            text = "X11 显示已启动",
            style = MaterialTheme.typography.headlineSmall
        )
        
        Text(
            text = "Termux:X11 正在运行\n可以在终端中启动图形界面应用",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        
        Spacer(modifier = Modifier.height(8.dp))
        
        OutlinedButton(
            onClick = onStopDisplay,
            modifier = Modifier.fillMaxWidth(0.7f)
        ) {
            Text("停止显示")
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        Card(
            modifier = Modifier.fillMaxWidth(0.9f),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
            )
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "环境变量",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "DISPLAY=:0",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun ErrorView(onRetry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.Warning,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.error
        )
        
        Text(
            text = "连接失败",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error
        )
        
        Text(
            text = "无法启动 X11 显示\n请确保 Termux:X11 已正确安装",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        
        Button(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth(0.7f)
        ) {
            Text("重试")
        }
    }
}

/**
 * 打开 Termux:X11 下载页面
 */
fun openTermuxX11Download(context: android.content.Context) {
    val intent = Intent(Intent.ACTION_VIEW).apply {
        data = Uri.parse("https://github.com/termux/termux-x11/releases")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}
