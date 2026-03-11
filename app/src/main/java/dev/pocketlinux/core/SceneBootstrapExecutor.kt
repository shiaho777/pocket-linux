package dev.pocketlinux.core

import android.content.Context
import dev.pocketlinux.data.model.PackageManager
import dev.pocketlinux.data.model.ScenePackCatalog
import kotlinx.coroutines.CancellationException

class SceneBootstrapExecutor(private val context: Context) {

    private val prootRunner = ProotRunner(context)

    suspend fun bootstrap(
        distroId: String,
        systemId: String,
        scenePackId: String,
        packageManager: PackageManager,
        onProgress: suspend (SceneBootstrapProgress) -> Unit
    ): Result<Unit> {
        val scenePack = ScenePackCatalog.getById(scenePackId)
            ?: return Result.failure(IllegalArgumentException("Unknown scene pack: $scenePackId"))
        val markerPath = ScenePackCatalog.markerPath(scenePackId)
        val packages = scenePack.packagesByManager[packageManager].orEmpty().joinToString(" ")

        return try {
            onProgress(
                SceneBootstrapProgress(
                    stage = SceneBootstrapStage.PREPARING,
                    progress = 5,
                    message = "正在检查场景环境..."
                )
            )
            val readyExit = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = "test -f $markerPath"
            )
            if (readyExit == 0) {
                onProgress(
                    SceneBootstrapProgress(
                        stage = SceneBootstrapStage.COMPLETE,
                        progress = 100,
                        message = "场景已就绪，跳过初始化"
                    )
                )
                return Result.success(Unit)
            }

            onProgress(
                SceneBootstrapProgress(
                    stage = SceneBootstrapStage.UPDATING,
                    progress = 25,
                    message = "正在更新软件源..."
                )
            )
            val updateExit = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = packageManager.getUpdateCommand()
            )
            if (updateExit != 0) {
                return Result.failure(Exception("更新软件源失败，退出码 $updateExit"))
            }

            onProgress(
                SceneBootstrapProgress(
                    stage = SceneBootstrapStage.INSTALLING,
                    progress = 60,
                    message = "正在安装场景软件包..."
                )
            )
            val installExit = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = packageManager.getInstallCommand(packages)
            )
            if (installExit != 0) {
                return Result.failure(Exception("安装场景软件包失败，退出码 $installExit"))
            }

            onProgress(
                SceneBootstrapProgress(
                    stage = SceneBootstrapStage.FINALIZING,
                    progress = 85,
                    message = "正在写入场景标记..."
                )
            )
            val finalizeExit = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = "mkdir -p /root/.pocketlinux/scenes && touch $markerPath"
            )
            if (finalizeExit != 0) {
                return Result.failure(Exception("写入场景标记失败，退出码 $finalizeExit"))
            }

            val verifyExit = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = "test -f $markerPath"
            )
            if (verifyExit != 0) {
                return Result.failure(Exception("场景标记校验失败"))
            }

            onProgress(
                SceneBootstrapProgress(
                    stage = SceneBootstrapStage.COMPLETE,
                    progress = 100,
                    message = "场景初始化完成"
                )
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            prootRunner.kill()
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun cancel() {
        prootRunner.kill()
    }
}

enum class SceneBootstrapStage {
    PREPARING,
    UPDATING,
    INSTALLING,
    FINALIZING,
    COMPLETE
}

data class SceneBootstrapProgress(
    val stage: SceneBootstrapStage,
    val progress: Int,
    val message: String
)
