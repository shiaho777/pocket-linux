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
    val packagesByManager: Map<PackageManager, List<String>>,

    val customBootstrapScript: String? = null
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

    val windows = ScenePack(
        id = "windows",
        iconEmoji = "🪟",
        name = "Windows 兼容",
        summary = "Box86/Box64 + Wine — 在手机上运行 Windows 程序",
        highlights = listOf("Windows EXE 运行", "Box86/64 翻译层", "Wine 兼容层"),
        quickCommands = listOf(
            SceneCommand(
                id = "win-wine-version",
                label = "Wine 版本",
                command = "wine --version",
                description = "检查 Wine 版本"
            ),
            SceneCommand(
                id = "win-notepad",
                label = "记事本",
                command = "wine notepad.exe",
                description = "启动 Windows 记事本",
                requiresGraphicalSession = true
            ),
            SceneCommand(
                id = "win-explorer",
                label = "资源管理器",
                command = "wine explorer",
                description = "启动 Wine 资源管理器",
                requiresGraphicalSession = true
            ),
            SceneCommand(
                id = "win-taskmgr",
                label = "任务管理器",
                command = "wine taskmgr",
                description = "启动 Wine 任务管理器",
                requiresGraphicalSession = true
            )
        ),
        packagesByManager = emptyMap(),
        customBootstrapScript = """
            set -e
            # Add Box86/Box64 repository (official Debian/Ubuntu builds)
            apt-get update -y
            apt-get install -y wget gnupg2 ca-certificates
            # Box86
            wget -qO- https://pi-apps-coders.github.io/box86-debs/KEY.gpg | gpg --dearmor -o /usr/share/keyrings/box86-archive-keyring.gpg
            echo 'deb [signed-by=/usr/share/keyrings/box86-archive-keyring.gpg] https://Pi-Apps-Coders.github.io/box86-debs/debian ./' > /etc/apt/sources.list.d/box86.list
            # Box64
            wget -qO- https://pi-apps-coders.github.io/box64-debs/KEY.gpg | gpg --dearmor -o /usr/share/keyrings/box64-archive-keyring.gpg
            echo 'deb [signed-by=/usr/share/keyrings/box64-archive-keyring.gpg] https://Pi-Apps-Coders.github.io/box64-debs/debian ./' > /etc/apt/sources.list.d/box64.list
            dpkg --add-architecture armhf
            apt-get update -y
            apt-get install -y box86-android box64-android
            # Wine (stable via box86/64)
            wget -O /tmp/wine.tar.xz https://github.com/AleVul/wine-builds-armhf/releases/latest/download/wine-stable-armhf.tar.xz || true
            if [ -f /tmp/wine.tar.xz ]; then
                mkdir -p /opt/wine
                tar -xf /tmp/wine.tar.xz -C /opt/wine --strip-components=1
                ln -sf /opt/wine/bin/wine /usr/local/bin/wine
                rm /tmp/wine.tar.xz
            fi
        """.trimIndent()
    )

    val codeserver = ScenePack(
        id = "codeserver",
        iconEmoji = "📝",
        name = "Code Server",
        summary = "手机上的 VS Code — 浏览器内完整 IDE",
        highlights = listOf("VS Code 完整体验", "浏览器访问", "远程开发"),
        quickCommands = listOf(
            SceneCommand(
                id = "cs-start",
                label = "启动 Code Server",
                command = "code-server --bind-addr 0.0.0.0:8080 --auth none",
                description = "启动 Code Server (浏览器访问 localhost:8080)"
            ),
            SceneCommand(
                id = "cs-version",
                label = "版本",
                command = "code-server --version",
                description = "检查 Code Server 版本"
            ),
            SceneCommand(
                id = "cs-install-ext",
                label = "安装扩展",
                command = "code-server --install-extension ms-python.python",
                description = "安装 Python 扩展"
            )
        ),
        packagesByManager = emptyMap(),
        customBootstrapScript = """
            set -e
            apt-get update -y
            apt-get install -y curl wget
            curl -fsSL https://code-server.dev/install.sh | sh
        """.trimIndent()
    )

    val all = listOf(student, developer, pentest, retro, windows, codeserver)

    fun getById(id: String?): ScenePack? = all.find { it.id == id }

    fun markerPath(scenePackId: String): String = "/root/.pocketlinux/scenes/${scenePackId}.ready"

    fun getQuickCommands(scenePackId: String?, isGraphicalSession: Boolean): List<SceneCommand> {
        val scene = getById(scenePackId) ?: return emptyList()
        return scene.quickCommands.filter { !it.requiresGraphicalSession || isGraphicalSession }
    }

    fun buildBootstrapCommand(scenePackId: String, packageManager: PackageManager): String? {
        val scene = getById(scenePackId) ?: return null
        val markerPath = markerPath(scene.id)

        if (!scene.customBootstrapScript.isNullOrBlank()) {
            return "mkdir -p /root/.pocketlinux/scenes && (${scene.customBootstrapScript}) && touch $markerPath && echo '[PocketLinux] scene ${scene.id} ready'"
        }

        val packages = scene.packagesByManager[packageManager].orEmpty().joinToString(" ")
        val updateCommand = packageManager.getUpdateCommand()
        val installCommand = packageManager.getInstallCommand(packages)
        return "mkdir -p /root/.pocketlinux/scenes && ($updateCommand || true) && ($installCommand || true) && touch $markerPath && echo '[PocketLinux] scene ${scene.id} ready'"
    }
}
