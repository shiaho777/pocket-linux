package dev.pocketlinux.data.model

import kotlinx.serialization.Serializable

@Serializable
data class SystemSceneConfig(
    val systemId: String,
    val scenePackId: String,
    val autoBootstrap: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
enum class SceneRuntimeStatus {
    IDLE,
    QUEUED,
    INITIALIZING,
    READY,
    FAILED,
    CANCELLED
}

@Serializable
enum class SceneSchedulerTemplate {
    BALANCED,
    PEAK,
    POWERSAVE;

    companion object {
        fun fromStorage(raw: String?): SceneSchedulerTemplate {
            return try {
                if (raw.isNullOrBlank()) BALANCED else valueOf(raw)
            } catch (_: IllegalArgumentException) {
                BALANCED
            }
        }
    }
}

@Serializable
data class SceneSchedulerAdaptiveConfig(
    val peakLoadThreshold: Int = 4,
    val peakFailureRateThresholdPercent: Int = 40,
    val powersaveFailureRateThresholdPercent: Int = 10,
    val powersaveMinTerminalSamples: Int = 3,
    val cooldownSeconds: Int = 120
) {
    fun normalized(): SceneSchedulerAdaptiveConfig {
        return copy(
            peakLoadThreshold = peakLoadThreshold.coerceIn(1, 24),
            peakFailureRateThresholdPercent = peakFailureRateThresholdPercent.coerceIn(1, 95),
            powersaveFailureRateThresholdPercent = powersaveFailureRateThresholdPercent
                .coerceIn(0, peakFailureRateThresholdPercent),
            powersaveMinTerminalSamples = powersaveMinTerminalSamples.coerceIn(1, 50),
            cooldownSeconds = cooldownSeconds.coerceIn(10, 3600)
        )
    }
}

@Serializable
data class SceneSchedulerPreset(
    val id: String,
    val name: String,
    val description: String,
    val template: SceneSchedulerTemplate,
    val adaptiveEnabled: Boolean,
    val adaptiveConfig: SceneSchedulerAdaptiveConfig,
    val isPinned: Boolean = false
)

object SceneSchedulerPresetCatalog {
    val balanced = SceneSchedulerPreset(
        id = "balanced-default",
        name = "平衡默认",
        description = "推荐默认：吞吐、稳定和资源占用均衡。",
        template = SceneSchedulerTemplate.BALANCED,
        adaptiveEnabled = true,
        adaptiveConfig = SceneSchedulerAdaptiveConfig()
    )

    val peak = SceneSchedulerPreset(
        id = "peak-focused",
        name = "高性能",
        description = "更快进入高峰策略，优先保证交互响应。",
        template = SceneSchedulerTemplate.PEAK,
        adaptiveEnabled = true,
        adaptiveConfig = SceneSchedulerAdaptiveConfig(
            peakLoadThreshold = 2,
            peakFailureRateThresholdPercent = 25,
            powersaveFailureRateThresholdPercent = 5,
            powersaveMinTerminalSamples = 6,
            cooldownSeconds = 60
        )
    )

    val powersave = SceneSchedulerPreset(
        id = "powersave-focused",
        name = "省电优先",
        description = "更慢切到高峰，适合长时后台运行。",
        template = SceneSchedulerTemplate.POWERSAVE,
        adaptiveEnabled = true,
        adaptiveConfig = SceneSchedulerAdaptiveConfig(
            peakLoadThreshold = 6,
            peakFailureRateThresholdPercent = 55,
            powersaveFailureRateThresholdPercent = 15,
            powersaveMinTerminalSamples = 2,
            cooldownSeconds = 240
        )
    )

    val manual = SceneSchedulerPreset(
        id = "manual-lock",
        name = "手动锁定",
        description = "关闭自适应，完全按手动模板执行。",
        template = SceneSchedulerTemplate.BALANCED,
        adaptiveEnabled = false,
        adaptiveConfig = SceneSchedulerAdaptiveConfig()
    )

    val all = listOf(balanced, peak, powersave, manual)

    fun matchingPresetId(
        template: SceneSchedulerTemplate,
        adaptiveEnabled: Boolean,
        adaptiveConfig: SceneSchedulerAdaptiveConfig,
        presets: List<SceneSchedulerPreset> = all
    ): String? {
        val normalized = adaptiveConfig.normalized()
        return presets.firstOrNull { preset ->
            preset.template == template &&
                preset.adaptiveEnabled == adaptiveEnabled &&
                preset.adaptiveConfig.normalized() == normalized
        }?.id
    }
}
@Serializable
data class SystemSceneRuntimeState(
    val systemId: String,
    val scenePackId: String? = null,
    val status: SceneRuntimeStatus = SceneRuntimeStatus.IDLE,
    val progress: Int = 0,
    val message: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
)

data class SceneCommand(
    val id: String,
    val label: String,
    val command: String,
    val description: String,
    val requiresGraphicalSession: Boolean = false
)

data class ScenePack(
    val id: String,
    val iconEmoji: String,
    val name: String,
    val summary: String,
    val highlights: List<String>,
    val quickCommands: List<SceneCommand>,
    val packagesByManager: Map<PackageManager, List<String>>
)

object ScenePackCatalog {

    private fun packages(
        apt: List<String>,
        dnf: List<String>,
        pacman: List<String>,
        apk: List<String>,
        zypper: List<String>
    ): Map<PackageManager, List<String>> = mapOf(
        PackageManager.APT to apt,
        PackageManager.DNF to dnf,
        PackageManager.PACMAN to pacman,
        PackageManager.APK to apk,
        PackageManager.ZYPPER to zypper
    )

    val student = ScenePack(
        id = "student",
        iconEmoji = "🎓",
        name = "学生版",
        summary = "Python + Jupyter + LaTeX 学习环境",
        highlights = listOf("Python 数据科学", "Jupyter Notebook", "LaTeX 文档"),
        quickCommands = listOf(
            SceneCommand(
                id = "student-python-version",
                label = "Python 版本",
                command = "python3 --version",
                description = "检查 Python 版本"
            ),
            SceneCommand(
                id = "student-jupyter",
                label = "启动 Jupyter",
                command = "jupyter notebook --ip=0.0.0.0 --port=8888 --no-browser",
                description = "启动 Jupyter Notebook 服务"
            ),
            SceneCommand(
                id = "student-pip-list",
                label = "已装 Python 包",
                command = "pip3 list | head -n 30",
                description = "查看常用 Python 包"
            )
        ),
        packagesByManager = packages(
            apt = listOf("python3", "python3-pip", "python3-venv", "jupyter-notebook", "texlive-latex-base", "git"),
            dnf = listOf("python3", "python3-pip", "python3-notebook", "texlive-scheme-basic", "git"),
            pacman = listOf("python", "python-pip", "jupyter-notebook", "texlive-core", "git"),
            apk = listOf("python3", "py3-pip", "py3-jupyter", "git"),
            zypper = listOf("python3", "python3-pip", "jupyter-notebook", "texlive", "git-core")
        )
    )

    val developer = ScenePack(
        id = "developer",
        iconEmoji = "💻",
        name = "开发版",
        summary = "Git + Node.js + 编译工具链",
        highlights = listOf("前后端开发", "Git 工作流", "构建工具链"),
        quickCommands = listOf(
            SceneCommand(
                id = "dev-git-version",
                label = "Git 版本",
                command = "git --version",
                description = "检查 Git 是否可用"
            ),
            SceneCommand(
                id = "dev-node-version",
                label = "Node 版本",
                command = "node --version",
                description = "检查 Node.js 版本"
            ),
            SceneCommand(
                id = "dev-npm-version",
                label = "NPM 版本",
                command = "npm --version",
                description = "检查 npm 版本"
            ),
            SceneCommand(
                id = "dev-nvim",
                label = "Neovim",
                command = "nvim",
                description = "打开 Neovim 编辑器"
            )
        ),
        packagesByManager = packages(
            apt = listOf("git", "curl", "wget", "tmux", "neovim", "nodejs", "npm", "build-essential"),
            dnf = listOf("git", "curl", "wget", "tmux", "neovim", "nodejs", "npm", "gcc", "gcc-c++", "make"),
            pacman = listOf("git", "curl", "wget", "tmux", "neovim", "nodejs", "npm", "base-devel"),
            apk = listOf("git", "curl", "wget", "tmux", "neovim", "nodejs", "npm", "build-base"),
            zypper = listOf("git-core", "curl", "wget", "tmux", "neovim", "nodejs", "npm", "gcc", "gcc-c++", "make")
        )
    )

    val pentest = ScenePack(
        id = "pentest",
        iconEmoji = "🔐",
        name = "渗透版",
        summary = "常用网络安全工具链",
        highlights = listOf("网络探测", "漏洞验证", "基础审计"),
        quickCommands = listOf(
            SceneCommand(
                id = "pentest-nmap-local",
                label = "本机端口探测",
                command = "nmap -sV 127.0.0.1",
                description = "扫描本机开放端口"
            ),
            SceneCommand(
                id = "pentest-ip-addr",
                label = "网络接口",
                command = "ip addr",
                description = "查看网络接口信息"
            ),
            SceneCommand(
                id = "pentest-sqlmap-help",
                label = "SQLMap 帮助",
                command = "sqlmap --help | head -n 40",
                description = "查看 SQLMap 用法"
            )
        ),
        packagesByManager = packages(
            apt = listOf("nmap", "netcat-openbsd", "tcpdump", "hydra", "sqlmap"),
            dnf = listOf("nmap", "nc", "tcpdump", "hydra", "sqlmap"),
            pacman = listOf("nmap", "gnu-netcat", "tcpdump", "hydra", "sqlmap"),
            apk = listOf("nmap", "netcat-openbsd", "tcpdump", "hydra", "sqlmap"),
            zypper = listOf("nmap", "netcat-openbsd", "tcpdump", "hydra", "sqlmap")
        )
    )

    val retro = ScenePack(
        id = "retro",
        iconEmoji = "🎮",
        name = "复古游戏",
        summary = "DOSBox / ScummVM 复古游戏环境",
        highlights = listOf("DOS 经典游戏", "复古图形界面", "轻量娱乐"),
        quickCommands = listOf(
            SceneCommand(
                id = "retro-dosbox",
                label = "启动 DOSBox",
                command = "dosbox",
                description = "启动 DOSBox",
                requiresGraphicalSession = true
            ),
            SceneCommand(
                id = "retro-scummvm",
                label = "启动 ScummVM",
                command = "scummvm",
                description = "启动 ScummVM",
                requiresGraphicalSession = true
            ),
            SceneCommand(
                id = "retro-glxinfo",
                label = "图形能力",
                command = "glxinfo | head -n 20",
                description = "查看图形栈信息"
            )
        ),
        packagesByManager = packages(
            apt = listOf("dosbox", "scummvm"),
            dnf = listOf("dosbox", "scummvm"),
            pacman = listOf("dosbox", "scummvm"),
            apk = listOf("dosbox", "scummvm"),
            zypper = listOf("dosbox", "scummvm")
        )
    )

    val all = listOf(student, developer, pentest, retro)

    fun getById(id: String?): ScenePack? = all.find { it.id == id }

    fun markerPath(scenePackId: String): String = "/root/.pocketlinux/scenes/${scenePackId}.ready"

    fun getQuickCommands(scenePackId: String?, isGraphicalSession: Boolean): List<SceneCommand> {
        val scene = getById(scenePackId) ?: return emptyList()
        return scene.quickCommands.filter { !it.requiresGraphicalSession || isGraphicalSession }
    }

    fun buildBootstrapCommand(scenePackId: String, packageManager: PackageManager): String? {
        val scene = getById(scenePackId) ?: return null
        val packages = scene.packagesByManager[packageManager].orEmpty().joinToString(" ")
        val markerPath = markerPath(scene.id)
        val updateCommand = packageManager.getUpdateCommand()
        val installCommand = packageManager.getInstallCommand(packages)
        return "mkdir -p /root/.pocketlinux/scenes && ($updateCommand || true) && ($installCommand || true) && touch $markerPath && echo '[PocketLinux] scene ${scene.id} ready'"
    }
}
