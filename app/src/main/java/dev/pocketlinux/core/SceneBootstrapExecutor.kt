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
                    message = "正在初始化场景..."
                )
            )

            val combinedScript = buildString {
                appendLine("${packageManager.getUpdateCommand()} || exit 10")
                appendLine("${packageManager.getInstallCommand(packages)} || exit 20")
                appendLine("mkdir -p '/root/.pocketlinux/scenes' && touch '$markerPath' || exit 30")
                appendLine("test -f '$markerPath' || exit 31")
            }
            val combinedExit = prootRunner.execute(
                distroId = distroId,
                systemId = systemId,
                command = combinedScript
            )
            if (combinedExit != 0) {
                return Result.failure(
                    Exception(
                        when (combinedExit) {
                            10 -> "更新软件源失败，退出码 10"
                            20 -> "安装场景软件包失败，退出码 20"
                            else -> "场景初始化失败，退出码 $combinedExit"
                        }
                    )
                )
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
