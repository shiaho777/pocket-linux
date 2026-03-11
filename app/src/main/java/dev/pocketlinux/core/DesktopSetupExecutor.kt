package dev.pocketlinux.core

import android.content.Context
import dev.pocketlinux.terminal.TerminalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File

/**
 * Executes first-run desktop setup inside rootfs and emits UI-friendly progress updates.
 */
class DesktopSetupExecutor(private val context: Context) {

    suspend fun runSetup(
        distroId: String,
        systemId: String? = null,
        environment: Map<String, String> = emptyMap(),
        onProgress: suspend (ProgressUpdate) -> Unit
    ): Result<Unit> {
        val rootfsDir = Config.resolveRootfsDir(context, distroId, systemId)
        val setupMarkerFile = File(rootfsDir, "root/.pocketlinux_setup_complete")
        val prootRunner = ProotRunner(context)
        var session: TerminalSession? = null

        var currentProgress = 0.05f
        var currentLog = "正在准备安装环境...\n"
        try {
            onProgress(ProgressUpdate(currentProgress, currentLog))

            val cmd = prootRunner.buildInteractiveShellCommand(
                distroId = distroId,
                systemId = systemId,
                environment = environment
            )

            val termSession = TerminalSession.create(
                shellPath = cmd.path,
                args = cmd.args,
                env = cmd.env,
                cwd = cmd.cwd
            )
            session = termSession

            val startResult = termSession.start()
            if (startResult.isFailure) {
                return Result.failure(startResult.exceptionOrNull() ?: Exception("启动会话失败"))
            }

            currentProgress = 0.1f
            currentLog += "会话已启动\n"
            onProgress(ProgressUpdate(currentProgress, currentLog))

            delay(1500)

            currentLog += "正在运行安装脚本...\n这可能需要几分钟时间，请耐心等待\n\n"
            onProgress(ProgressUpdate(currentProgress, currentLog))
            termSession.write("/pocketlinux-setup.sh\r")

            var lastOutput = ""
            var stableCount = 0

            while (!setupMarkerFile.exists() && stableCount < MAX_STABLE_COUNT) {
                delay(POLL_INTERVAL_MS)

                val currentOutput = termSession.emulator.screenState.value.lines
                    .takeLast(50)
                    .joinToString("\n")

                if (currentOutput != lastOutput) {
                    lastOutput = currentOutput
                    stableCount = 0

                    val header = when {
                        currentOutput.contains("[0/3]") || currentOutput.contains("检测镜像源") || currentOutput.contains("测试") -> {
                            currentProgress = 0.12f
                            "正在检测并选择最佳镜像源...\n\n"
                        }
                        currentOutput.contains("[1/3]") || currentOutput.contains("更新软件源") -> {
                            currentProgress = 0.2f
                            "正在更新软件源...\n\n"
                        }
                        currentOutput.contains("[2/3]") || currentOutput.contains("安装桌面环境") -> {
                            currentProgress = 0.4f
                            "正在安装桌面环境包...\n这是最耗时的步骤，可能需要 10-30 分钟\n\n"
                        }
                        currentOutput.contains("[3/3]") || currentOutput.contains("配置桌面环境") -> {
                            currentProgress = 0.85f
                            "正在配置桌面环境...\n\n"
                        }
                        currentOutput.contains("安装完成") -> {
                            currentProgress = 0.95f
                            "即将完成...\n\n"
                        }
                        currentOutput.contains("keepalive") -> {
                            // Keepalive output from setup script - reset stable count but keep current state
                            null
                        }
                        else -> null
                    }

                    val displayLines = currentOutput
                        .split("\n")
                        .takeLast(10)
                        .joinToString("\n")
                    currentLog = (header ?: currentLog) + displayLines
                    onProgress(ProgressUpdate(currentProgress, currentLog))
                } else {
                    stableCount++
                    if (stableCount % 5 == 0) {
                        currentLog += "."
                        onProgress(ProgressUpdate(currentProgress, currentLog))
                    }
                }
            }

            delay(1000)
            if (setupMarkerFile.exists()) {
                onProgress(ProgressUpdate(1f, "桌面环境安装完成！\n\n即将进入桌面..."))
                return Result.success(Unit)
            }

            if (stableCount >= MAX_STABLE_COUNT) {
                return Result.failure(Exception("安装超时 (超过 30 分钟无响应)，可能是网络问题或安装过程中出错\n\n建议：\n1. 检查网络连接\n2. 尝试重新安装"))
            }
            return Result.failure(Exception("安装可能未完成，请检查终端输出"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            runCatching { session?.terminate() }
        }
    }

    data class ProgressUpdate(
        val progress: Float,
        val logOutput: String
    )

    companion object {
        private const val POLL_INTERVAL_MS = 3000L
        // 30 minutes: desktop environment packages (300-800MB) take a long time to download & install
        private const val MAX_STABLE_COUNT = 600
    }
}
