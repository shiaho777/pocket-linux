package dev.pocketlinux.ui.screens.launch

import android.util.Log
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketlinux.core.AudioBridgeManager
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.GpuBridgeManager
import dev.pocketlinux.data.model.DistroCatalog
import dev.pocketlinux.data.model.InstalledSystem
import dev.pocketlinux.data.repository.DistroRepository
import dev.pocketlinux.x11.X11DisplayManager
import dev.pocketlinux.x11.X11NativeRenderer
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "DesktopLaunchScreen"

private enum class LaunchStage(val label: String) {
    INIT("正在初始化…"),
    X11("正在启动图形服务…"),
    GPU_AUDIO("正在配置 GPU / 音频…"),
    SESSION("正在启动桌面会话…"),
    FIRST_FRAME("等待桌面就绪…"),
    READY("启动完成")
}

@Composable
fun DesktopLaunchScreen(
    distroId: String,
    systemId: String? = null,
    onReady: () -> Unit,
    onError: (String) -> Unit,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { DistroRepository(context) }

    val x11 = remember { X11DisplayManager(context) }
    val gpuBridge = remember { GpuBridgeManager(context) }
    val audioBridge = remember { AudioBridgeManager(context) }

    var installedSystem by remember { mutableStateOf<InstalledSystem?>(null) }
    var stage by remember { mutableStateOf(LaunchStage.INIT) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val rootfsDir = remember(distroId, systemId) {
        Config.resolveRootfsDir(context, distroId, systemId)
    }

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(800, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    LaunchedEffect(distroId, systemId) {

        installedSystem = if (systemId != null) {
            repository.getInstalledSystemOnce(systemId)
        } else {
            repository.getInstalledSystemByDistroId(distroId)
        }
        if (installedSystem == null) {
            errorMsg = "找不到已安装的系统"
            return@LaunchedEffect
        }

        stage = LaunchStage.X11
        val x11Job = async {
            x11.startDisplayWithSocket(displayNumber = 0, rootfsPath = rootfsDir)
        }

        stage = LaunchStage.GPU_AUDIO
        val gpuEnabled = runCatching {
            repository.getGpuAccelerationEnabled().first()
        }.getOrDefault(true)
        val gpuJob = if (gpuEnabled) async { gpuBridge.start() } else null
        val audioJob = async { audioBridge.start() }

        val x11Result = x11Job.await()
        if (x11Result.isFailure) {
            errorMsg = "X11 启动失败: ${x11Result.exceptionOrNull()?.message}"
            return@LaunchedEffect
        }
        gpuJob?.await()
        audioJob.await()

        stage = LaunchStage.SESSION
        val effectiveSystemId = systemId ?: installedSystem?.id
        val sessionTarget = dev.pocketlinux.service.SessionTarget(distroId, effectiveSystemId)
        context.startService(
            dev.pocketlinux.service.LinuxSessionService.createStartIntent(context, sessionTarget)
        )

        stage = LaunchStage.FIRST_FRAME
        val startTime = System.currentTimeMillis()
        val timeoutMs = 15_000L
        while (!X11NativeRenderer.isLoaded || !X11NativeRenderer.nativeHasFirstFrame()) {
            if (System.currentTimeMillis() - startTime > timeoutMs) {

                Log.w(TAG, "Timed out waiting for first frame, proceeding")
                break
            }
            delay(100)
        }

        stage = LaunchStage.READY
        delay(300)
        onReady()
    }

    LaunchedEffect(errorMsg) {
        errorMsg?.let { msg ->
            delay(200)
            onError(msg)
        }
    }

    Scaffold { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {

                Text(
                    text = "PocketLinux",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                val distroName = installedSystem?.getDisplayName()
                    ?: DistroCatalog.getById(distroId)?.name
                    ?: distroId
                Text(
                    text = distroName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(16.dp))

                CircularProgressIndicator(
                    modifier = Modifier
                        .size(48.dp)
                        .alpha(pulseAlpha)
                )

                Text(
                    text = stage.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                errorMsg?.let { msg ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(onClick = onBackClick) {
                        Text("返回")
                    }
                }
            }
        }
    }
}
