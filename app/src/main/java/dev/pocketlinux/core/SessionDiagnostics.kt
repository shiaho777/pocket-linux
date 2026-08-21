package dev.pocketlinux.core

import dev.pocketlinux.service.SessionTarget

enum class RecoveryActionId {
    REPAIR_RUNTIME,
    RESTART_X11,
    RESTART_SESSION,
    FORCE_SOFTWARE_GL,
    OPEN_DESKTOP_SETUP,
    REINSTALL_SYSTEM,
    NONE
}

data class RecoverySuggestion(
    val id: RecoveryActionId,
    val title: String,
    val description: String,
    val primary: Boolean = false
)

data class SessionDiagnostics(
    val target: SessionTarget? = null,
    val sessionState: String = Stopped,
    val phase: String = idle,
    val lastError: String? = null,
    val rootfsPath: String? = null,
    val rootfsReady: Boolean = false,
    val setupComplete: Boolean = false,
    val startScriptExists: Boolean = false,
    val launchAppScriptExists: Boolean = false,
    val xinitrcExists: Boolean = false,
    val prootAvailable: Boolean = false,
    val x11ServerState: String = unknown,
    val x11SocketReady: Boolean = false,
    val x11RendererLoaded: Boolean = false,
    val x11FirstFrame: Boolean = false,
    val audioState: String = unknown,
    val gpuState: String = unknown,
    val lastExitCode: Int? = null,
    val logLines: List<String> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastRecoveryMessage: String? = null
) {
    fun toShareText(): String = buildString {
        appendLine(PocketLinux Diagnostics)
        appendLine(time=$updatedAt)
        appendLine(state=$sessionState phase=$phase)
        target?.let {
            appendLine(distro=${it.distroId} system=${it.systemId ?: -} appMode=${it.isAppMode})
            if (it.isAppMode) appendLine(appCommand=${it.appCommand})
        }
        appendLine(error=${lastError ?: -})
        appendLine(rootfs=${rootfsPath ?: -} ready=$rootfsReady setup=$setupComplete)
        appendLine(scripts start=$startScriptExists app=$launchAppScriptExists xinitrc=$xinitrcExists)
        appendLine(proot=$prootAvailable exitCode=${lastExitCode ?: -})
        appendLine(x11 server=$x11ServerState socket=$x11SocketReady renderer=$x11RendererLoaded firstFrame=$x11FirstFrame)
        appendLine(audio=$audioState gpu=$gpuState)
        appendLine(recovery=${lastRecoveryMessage ?: -})
        appendLine(suggestions=${suggestions.joinToString { it.id.name }})
        appendLine(--- logs ---)
        logLines.takeLast(80).forEach { appendLine(it) }
    }

    val checklist: List<Pair<String, Boolean>>
        get() = listOf(
            PRoot 可用 to prootAvailable,
            Rootfs 完整 to rootfsReady,
            桌面配置完成 to (setupComplete || target?.isAppMode == true),
            启动脚本存在 to (if (target?.isAppMode == true) launchAppScriptExists else startScriptExists),
            X11 Socket to x11SocketReady,
            X11 渲染库 to x11RendererLoaded
        )

    val suggestions: List<RecoverySuggestion>
        get() = buildList {
            val err = (lastError ?: ).lowercase()
            val needsScripts = if (target?.isAppMode == true) {
                !launchAppScriptExists
            } else {
                !startScriptExists || !xinitrcExists
            }

            if (!prootAvailable) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.NONE,
                        title = 重新安装应用,
                        description = 未找到 PRoot 运行组件，请从系统设置卸载后重装 PocketLinux,
                        primary = true
                    )
                )
                return@buildList
            }

            if (!rootfsReady) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.REINSTALL_SYSTEM,
                        title = 重新安装系统,
                        description = Rootfs 不完整或已损坏，需要重新下载安装发行版,
                        primary = true
                    )
                )
                return@buildList
            }

            if (needsScripts) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.REPAIR_RUNTIME,
                        title = 修复启动脚本,
                        description = 自动重建 start-desktop / xinitrc / app 启动脚本,
                        primary = true
                    )
                )
            }

            if (!setupComplete && target?.isAppMode != true) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.OPEN_DESKTOP_SETUP,
                        title = 安装桌面环境,
                        description = 首次使用需要安装桌面包，完成后可进入图形界面,
                        primary = !needsScripts
                    )
                )
            }

            val x11Broken =
                !x11SocketReady ||
                    x11ServerState in setOf(ERROR, STOPPED, UNAVAILABLE) ||
                    err.contains(x11) ||
                    phase.contains(x11)

            if (x11Broken && rootfsReady) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.RESTART_X11,
                        title = 重启图形服务,
                        description = 重置 X11 socket 与 Lorie 渲染服务,
                        primary = !needsScripts && setupComplete
                    )
                )
            }

            if (
                sessionState == Error ||
                    lastExitCode != null && lastExitCode != 0 ||
                    err.isNotBlank()
            ) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.RESTART_SESSION,
                        title = 完整重启会话,
                        description = 停止当前会话并重新启动 Linux 桌面/应用,
                        primary = none { it.primary }
                    )
                )
            }

            if (
                rootfsReady &&
                    setupComplete &&
                    sessionState in setOf(Running, Starting) &&
                    !x11FirstFrame
            ) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.FORCE_SOFTWARE_GL,
                        title = 切换软件渲染,
                        description = 黑屏时强制 softpipe 软件渲染重试，兼容性更好但更耗 CPU,
                        primary = !x11Broken
                    )
                )
            }

            if (isEmpty() && (sessionState == Error || !x11FirstFrame)) {
                add(
                    RecoverySuggestion(
                        id = RecoveryActionId.RESTART_SESSION,
                        title = 重试启动,
                        description = 按完整流程重新启动会话,
                        primary = true
                    )
                )
            }

            val seen = linkedSetOf<RecoveryActionId>()
            val unique = filter { seen.add(it.id) }
            clear()
            addAll(unique)
        }

    val primarySuggestion: RecoverySuggestion?
        get() = suggestions.firstOrNull { it.primary } ?: suggestions.firstOrNull()
}

object SessionDiagnosticsStore {
    @Volatile
    private var latest: SessionDiagnostics = SessionDiagnostics()

    fun update(block: (SessionDiagnostics) -> SessionDiagnostics) {
        latest = block(latest)
    }

    fun set(value: SessionDiagnostics) {
        latest = value
    }

    fun get(): SessionDiagnostics = latest

    fun appendLog(line: String, maxLines: Int = 200) {
        update { current ->
            val next = (current.logLines + line).takeLast(maxLines)
            current.copy(logLines = next, updatedAt = System.currentTimeMillis())
        }
    }

    fun clear() {
        latest = SessionDiagnostics()
    }
}
