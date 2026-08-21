package dev.pocketlinux.data.model

import androidx.annotation.DrawableRes
import dev.pocketlinux.R

enum class InstallMode {

    PREBUILT_DESKTOP,

    MINIMAL
}

data class PrebuiltImage(
    val desktop: DesktopEnvironment,
    val downloadUrl: String,
    val downloadSize: Long,
    val installedSize: Long,
    val sha256: String = ""
)

data class Distro(
    val id: String,
    val name: String,
    val version: String,
    val codename: String? = null,
    val description: String,
    val longDescription: String,
    @DrawableRes val iconRes: Int,
    val brandColor: Long,
    val architecture: Architecture,
    val downloadUrl: String,
    val downloadSize: Long,
    val installedSize: Long,
    val sha256: String,
    val desktopEnvironments: List<DesktopEnvironment>,
    val defaultDesktop: DesktopEnvironment = DesktopEnvironment.XFCE,
    val tags: List<String> = emptyList(),
    val features: List<String> = emptyList(),
    val packageManager: PackageManager,
    val website: String,

    val prebuiltImages: List<PrebuiltImage> = emptyList()
) {

    fun getPrebuiltImage(desktop: DesktopEnvironment): PrebuiltImage? =
        prebuiltImages.find { it.desktop == desktop }

    fun hasPrebuiltImage(desktop: DesktopEnvironment): Boolean =
        prebuiltImages.any { it.desktop == desktop }
}

enum class Architecture(val abiName: String, val prootName: String) {
    ARM64("arm64-v8a", "aarch64"),
    ARM("armeabi-v7a", "arm"),
    X86_64("x86_64", "x86_64"),
    X86("x86", "i686");

    companion object {
        fun fromAbi(abi: String): Architecture? = entries.find { it.abiName == abi }

        fun getCurrent(): Architecture {
            val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            return fromAbi(abi) ?: ARM64
        }
    }
}

enum class PackageManager {
    APT,
    DNF,
    PACMAN,
    APK,
    ZYPPER;

    fun getUpdateCommand(): String = when (this) {
        APT -> "apt-get update"
        DNF -> "dnf check-update || true"
        PACMAN -> "pacman -Sy"
        APK -> "apk update"
        ZYPPER -> "zypper refresh"
    }

    fun getInstallCommand(packages: String): String = when (this) {
        APT -> if (packages.isBlank()) "true" else "DEBIAN_FRONTEND=noninteractive apt-get install -y $packages"
        DNF -> if (packages.isBlank()) "true" else "dnf install -y $packages"
        PACMAN -> if (packages.isBlank()) "true" else "pacman -S --noconfirm $packages"
        APK -> if (packages.isBlank()) "true" else "apk add --no-cache $packages"
        ZYPPER -> if (packages.isBlank()) "true" else "zypper install -y $packages"
    }
}

enum class DesktopEnvironment(
    val displayName: String,
    val description: String,
    val packageName: String,
    val startCommand: String,
    val estimatedSize: Long,
    val minRam: Int,
    val brandColor: Long,
    @DrawableRes val iconRes: Int,
    val features: List<String>
) {
    XFCE(
        displayName = "Xfce",
        description = "轻量级桌面环境，快速且低资源占用，同时保持美观和用户友好",
        packageName = "xfce4",
        startCommand = "startxfce4",
        estimatedSize = 300,
        minRam = 512,
        brandColor = 0xFF2EB8E6,
        iconRes = R.drawable.ic_xfce,
        features = listOf(
            "Thunar 文件管理器",
            "Xfce 面板 - 可定制的任务栏",
            "Xfwm4 窗口管理器",
            "支持 Wayland (实验性)",
            "低内存占用 (~400MB)"
        )
    ),
    LXQT(
        displayName = "LXQt",
        description = "基于 Qt 的超轻量级桌面，是 LXDE 的继任者，专为低配设备优化",
        packageName = "lxqt",
        startCommand = "startlxqt",
        estimatedSize = 250,
        minRam = 384,
        brandColor = 0xFF0078D4,
        iconRes = R.drawable.ic_lxqt,
        features = listOf(
            "PCManFM-Qt 文件管理器",
            "Openbox 窗口管理器",
            "极低内存占用 (~250MB)",
            "Qt 5/6 应用兼容",
            "模块化设计"
        )
    ),
    KDE(
        displayName = "KDE Plasma",
        description = "现代化、功能丰富的桌面环境，提供高度可定制的用户体验",
        packageName = "plasma-desktop",
        startCommand = "startplasma-x11",
        estimatedSize = 800,
        minRam = 1024,
        brandColor = 0xFF1D99F3,
        iconRes = R.drawable.ic_kde,
        features = listOf(
            "Dolphin 文件管理器",
            "KDE Connect 手机同步",
            "丰富的窗口特效",
            "高度可定制的界面",
            "完整的应用套件 (Kate, Konsole等)"
        )
    ),
    MATE(
        displayName = "MATE",
        description = "GNOME 2 的延续，提供经典的桌面体验，稳定且直观",
        packageName = "mate-desktop-environment",
        startCommand = "mate-session",
        estimatedSize = 400,
        minRam = 512,
        brandColor = 0xFF87A752,
        iconRes = R.drawable.ic_mate,
        features = listOf(
            "Caja 文件管理器",
            "Pluma 文本编辑器",
            "经典 GNOME 2 风格界面",
            "传统菜单和面板布局",
            "稳定可靠的体验"
        )
    ),
    CLI(
        displayName = "命令行",
        description = "仅命令行界面，最小化安装，适合开发者和服务器用途",
        packageName = "",
        startCommand = "/bin/sh",
        estimatedSize = 0,
        minRam = 128,
        brandColor = 0xFF333333,
        iconRes = R.drawable.ic_terminal,
        features = listOf(
            "最小化系统占用",
            "完整的包管理器",
            "SSH 远程访问",
            "适合开发和服务器",
            "可随时安装桌面环境"
        )
    );

    fun getPackages(pm: PackageManager): String {
        return Companion.getPackages(this, pm).joinToString(" ")
    }

    companion object {

        fun getPackages(desktop: DesktopEnvironment, pm: PackageManager): List<String> {
            if (desktop == CLI) return emptyList()

            return when (pm) {

                PackageManager.APT -> when (desktop) {
                    XFCE -> listOf("xfce4", "xfce4-terminal", "xfce4-goodies", "dbus-x11", "at-spi2-core", "libgl1-mesa-dri", "mesa-utils", "mesa-vulkan-drivers", "xkb-data", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    LXQT -> listOf("lxqt", "openbox", "qterminal", "dbus-x11", "at-spi2-core", "libgl1-mesa-dri", "mesa-utils", "mesa-vulkan-drivers", "xkb-data", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    KDE -> listOf("kde-plasma-desktop", "konsole", "dolphin", "dbus-x11", "at-spi2-core", "libgl1-mesa-dri", "mesa-utils", "mesa-vulkan-drivers", "xkb-data", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    MATE -> listOf("mate-desktop-environment-core", "mate-terminal", "dbus-x11", "at-spi2-core", "libgl1-mesa-dri", "mesa-utils", "mesa-vulkan-drivers", "xkb-data", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    CLI -> emptyList()
                }
                PackageManager.DNF -> when (desktop) {
                    XFCE -> listOf("@xfce-desktop-environment", "xfce4-terminal", "dbus-x11", "at-spi2-core", "mesa-dri-drivers", "mesa-demos", "mesa-vulkan-drivers", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    LXQT -> listOf("@lxqt-desktop-environment", "qterminal", "dbus-x11", "at-spi2-core", "mesa-dri-drivers", "mesa-demos", "mesa-vulkan-drivers", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    KDE -> listOf("@kde-desktop-environment", "konsole", "dolphin", "dbus-x11", "at-spi2-core", "mesa-dri-drivers", "mesa-demos", "mesa-vulkan-drivers", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    MATE -> listOf("@mate-desktop-environment", "mate-terminal", "dbus-x11", "at-spi2-core", "mesa-dri-drivers", "mesa-demos", "mesa-vulkan-drivers", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh-server", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    CLI -> emptyList()
                }
                PackageManager.PACMAN -> when (desktop) {
                    XFCE -> listOf("xfce4", "xfce4-goodies", "xfce4-terminal", "dbus", "at-spi2-core", "mesa", "mesa-utils", "vulkan-swrast", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    LXQT -> listOf("lxqt", "openbox", "qterminal", "dbus", "at-spi2-core", "mesa", "mesa-utils", "vulkan-swrast", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    KDE -> listOf("plasma-desktop", "konsole", "dolphin", "dbus", "at-spi2-core", "mesa", "mesa-utils", "vulkan-swrast", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    MATE -> listOf("mate", "mate-extra", "mate-terminal", "dbus", "at-spi2-core", "mesa", "mesa-utils", "vulkan-swrast", "xkeyboard-config", "xclip", "pulseaudio", "qemu-user-static", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    CLI -> emptyList()
                }
                PackageManager.APK -> when (desktop) {
                    XFCE -> listOf("xfce4", "xfce4-terminal", "dbus-x11", "mesa-dri-gallium", "mesa-demos", "mesa-vulkan-gallium", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    LXQT -> listOf("lxqt-desktop", "qterminal", "dbus-x11", "mesa-dri-gallium", "mesa-demos", "mesa-vulkan-gallium", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    KDE -> listOf("plasma-desktop", "konsole", "dolphin", "dbus-x11", "mesa-dri-gallium", "mesa-demos", "mesa-vulkan-gallium", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    MATE -> listOf("mate-desktop", "mate-terminal", "dbus-x11", "mesa-dri-gallium", "mesa-demos", "mesa-vulkan-gallium", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cronie", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    CLI -> emptyList()
                }
                PackageManager.ZYPPER -> when (desktop) {
                    XFCE -> listOf("patterns-xfce-xfce", "xfce4-terminal", "dbus-1-x11", "Mesa-dri", "Mesa-demo-x", "Mesa-vulkan", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    LXQT -> listOf("patterns-lxqt-lxqt", "qterminal", "dbus-1-x11", "Mesa-dri", "Mesa-demo-x", "Mesa-vulkan", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    KDE -> listOf("patterns-kde-kde_plasma", "konsole", "dolphin", "dbus-1-x11", "Mesa-dri", "Mesa-demo-x", "Mesa-vulkan", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    MATE -> listOf("patterns-mate-mate", "mate-terminal", "dbus-1-x11", "Mesa-dri", "Mesa-demo-x", "Mesa-vulkan", "xkeyboard-config", "xclip", "pulseaudio", "openssh", "cron", "podman", "fuse-overlayfs", "slirp4netns", "socat", "autossh")
                    CLI -> emptyList()
                }
            }
        }
    }
}

object DistroCatalog {

    private const val PROOT_VERSION = "v4.29.0"

    private const val PREBUILT_BASE = "https://github.com/pocketlinux/pocket-linux/releases/download/rootfs-v1"

    val ubuntu = Distro(
        id = "ubuntu",
        name = "Ubuntu",
        version = "Plucky Puffin",
        codename = "25.04",
        description = "世界上最流行的 Linux 发行版，适合初学者",
        longDescription = "Ubuntu 是由 Canonical 公司开发的基于 Debian 的 Linux 发行版。" +
                "以其用户友好的界面和广泛的社区支持而闻名，是学习 Linux 的最佳起点。" +
                "每 6 个月发布新版本，每 2 年发布一个 LTS (长期支持) 版本。",
        iconRes = R.drawable.ic_ubuntu,
        brandColor = 0xFFE95420,
        architecture = Architecture.ARM64,
        downloadUrl = "$PROOT_VERSION/ubuntu-plucky-aarch64-pd-$PROOT_VERSION.tar.xz",
        downloadSize = 56_752_204L,
        installedSize = 450_000_000L,
        sha256 = "",
        desktopEnvironments = listOf(
            DesktopEnvironment.XFCE,
            DesktopEnvironment.LXQT,
            DesktopEnvironment.KDE,
            DesktopEnvironment.MATE,
            DesktopEnvironment.CLI
        ),
        defaultDesktop = DesktopEnvironment.XFCE,
        tags = listOf("初学者首选", "稳定", "流行"),
        features = listOf(
            "APT 包管理器 - 超过 60,000 个软件包",
            "Snap 应用支持",
            "广泛的硬件兼容性",
            "大量中文文档和社区",
            "长期支持 (LTS) 版本可用"
        ),
        packageManager = PackageManager.APT,
        website = "https://ubuntu.com",
        prebuiltImages = listOf(
            PrebuiltImage(
                desktop = DesktopEnvironment.XFCE,
                downloadUrl = "$PREBUILT_BASE/ubuntu-xfce-arm64.tar.zst",
                downloadSize = 850_000_000L,
                installedSize = 2_200_000_000L
            ),
            PrebuiltImage(
                desktop = DesktopEnvironment.LXQT,
                downloadUrl = "$PREBUILT_BASE/ubuntu-lxqt-arm64.tar.zst",
                downloadSize = 750_000_000L,
                installedSize = 1_900_000_000L
            )
        )
    )

    val debian = Distro(
        id = "debian",
        name = "Debian",
        version = "Trixie",
        codename = "Testing",
        description = "通用操作系统，稳定性和安全性的代名词",
        longDescription = "Debian 是最古老和最具影响力的 Linux 发行版之一，是 Ubuntu 等许多发行版的基础。" +
                "以其严格的自由软件政策和卓越的稳定性著称。" +
                "Debian 有三个分支：Stable（稳定）、Testing（测试）和 Unstable（不稳定）。",
        iconRes = R.drawable.ic_debian,
        brandColor = 0xFFD70A53,
        architecture = Architecture.ARM64,
        downloadUrl = "$PROOT_VERSION/debian-trixie-aarch64-pd-$PROOT_VERSION.tar.xz",
        downloadSize = 35_409_704L,
        installedSize = 400_000_000L,
        sha256 = "",
        desktopEnvironments = listOf(
            DesktopEnvironment.XFCE,
            DesktopEnvironment.LXQT,
            DesktopEnvironment.KDE,
            DesktopEnvironment.MATE,
            DesktopEnvironment.CLI
        ),
        defaultDesktop = DesktopEnvironment.XFCE,
        tags = listOf("稳定", "服务器", "自由软件"),
        features = listOf(
            "APT 包管理器",
            "严格的软件包质量控制",
            "支持多种 CPU 架构",
            "超长支持周期",
            "庞大的软件仓库"
        ),
        packageManager = PackageManager.APT,
        website = "https://www.debian.org",
        prebuiltImages = listOf(
            PrebuiltImage(
                desktop = DesktopEnvironment.XFCE,
                downloadUrl = "$PREBUILT_BASE/debian-xfce-arm64.tar.zst",
                downloadSize = 800_000_000L,
                installedSize = 2_000_000_000L
            )
        )
    )

    val arch = Distro(
        id = "archlinux",
        name = "Arch Linux",
        version = "Rolling",
        codename = null,
        description = "简洁、轻量的滚动更新发行版，DIY 精神",
        longDescription = "Arch Linux 是一个独立开发的 x86-64 通用 GNU/Linux 发行版，" +
                "致力于通过滚动发布模式提供最新的稳定版本软件。" +
                "采用 KISS（Keep It Simple, Stupid）原则，让用户完全掌控系统。" +
                "Arch Wiki 是 Linux 世界中最完善的文档资源之一。",
        iconRes = R.drawable.ic_arch,
        brandColor = 0xFF1793D1,
        architecture = Architecture.ARM64,
        downloadUrl = "$PROOT_VERSION/archlinux-aarch64-pd-$PROOT_VERSION.tar.xz",
        downloadSize = 151_744_988L,
        installedSize = 550_000_000L,
        sha256 = "",
        desktopEnvironments = listOf(
            DesktopEnvironment.XFCE,
            DesktopEnvironment.LXQT,
            DesktopEnvironment.KDE,
            DesktopEnvironment.MATE,
            DesktopEnvironment.CLI
        ),
        defaultDesktop = DesktopEnvironment.XFCE,
        tags = listOf("进阶用户", "滚动更新", "可定制"),
        features = listOf(
            "Pacman 包管理器 - 快速高效",
            "AUR (Arch User Repository) - 海量用户软件",
            "滚动更新 - 始终最新",
            "Arch Wiki - 最佳文档",
            "最小化基础安装"
        ),
        packageManager = PackageManager.PACMAN,
        website = "https://archlinux.org"
    )

    val alpine = Distro(
        id = "alpine",
        name = "Alpine Linux",
        version = "Edge",
        codename = null,
        description = "安全、轻量、简洁的 Linux 发行版",
        longDescription = "Alpine Linux 是一个基于 musl libc 和 busybox 的独立、非商业的通用 Linux 发行版，" +
                "专为安全、简单和资源效率而设计。" +
                "广泛用于 Docker 容器和嵌入式系统，基础安装仅需约 8MB 空间。",
        iconRes = R.drawable.ic_alpine,
        brandColor = 0xFF0D597F,
        architecture = Architecture.ARM64,
        downloadUrl = "$PROOT_VERSION/alpine-aarch64-pd-$PROOT_VERSION.tar.xz",
        downloadSize = 3_435_056L,
        installedSize = 60_000_000L,
        sha256 = "",
        desktopEnvironments = listOf(
            DesktopEnvironment.XFCE,
            DesktopEnvironment.LXQT,
            DesktopEnvironment.CLI
        ),
        defaultDesktop = DesktopEnvironment.XFCE,
        tags = listOf("超轻量", "安全", "容器优化"),
        features = listOf(
            "APK 包管理器 - 极速安装",
            "musl libc - 轻量 C 库",
            "基础镜像仅 ~8MB",
            "面向安全的设计",
            "非常适合学习 Linux 基础"
        ),
        packageManager = PackageManager.APK,
        website = "https://alpinelinux.org"
    )

    val fedora = Distro(
        id = "fedora",
        name = "Fedora",
        version = "41",
        codename = null,
        description = "创新的 Linux 发行版，Red Hat 赞助",
        longDescription = "Fedora 是一个由社区驱动、由 Red Hat 赞助的 Linux 发行版。" +
                "它是最新技术的试验田，许多创新最终会进入 Red Hat Enterprise Linux。" +
                "Fedora 以其现代化的软件栈和对新技术的快速采用而闻名。",
        iconRes = R.drawable.ic_fedora,
        brandColor = 0xFF51A2DA,
        architecture = Architecture.ARM64,
        downloadUrl = "$PROOT_VERSION/fedora-aarch64-pd-$PROOT_VERSION.tar.xz",
        downloadSize = 33_788_404L,
        installedSize = 650_000_000L,
        sha256 = "",
        desktopEnvironments = listOf(
            DesktopEnvironment.XFCE,
            DesktopEnvironment.LXQT,
            DesktopEnvironment.KDE,
            DesktopEnvironment.MATE,
            DesktopEnvironment.CLI
        ),
        defaultDesktop = DesktopEnvironment.XFCE,
        tags = listOf("创新", "开发者友好", "企业级"),
        features = listOf(
            "DNF 包管理器",
            "最新的软件版本",
            "SELinux 安全增强",
            "GNOME 最新版支持",
            "Flatpak 原生支持"
        ),
        packageManager = PackageManager.DNF,
        website = "https://fedoraproject.org"
    )

    val manjaro = Distro(
        id = "manjaro",
        name = "Manjaro",
        version = "Rolling",
        codename = null,
        description = "基于 Arch 的用户友好型发行版",
        longDescription = "Manjaro 是基于 Arch Linux 的发行版，旨在让 Arch 的强大功能更易于使用。" +
                "它提供了自动硬件检测、图形化安装程序和预配置的桌面环境。" +
                "享受 Arch 的滚动更新和 AUR，同时获得更友好的使用体验。",
        iconRes = R.drawable.ic_manjaro,
        brandColor = 0xFF35BF5C,
        architecture = Architecture.ARM64,
        downloadUrl = "$PROOT_VERSION/manjaro-aarch64-pd-$PROOT_VERSION.tar.xz",
        downloadSize = 140_638_400L,
        installedSize = 600_000_000L,
        sha256 = "",
        desktopEnvironments = listOf(
            DesktopEnvironment.XFCE,
            DesktopEnvironment.KDE,
            DesktopEnvironment.CLI
        ),
        defaultDesktop = DesktopEnvironment.XFCE,
        tags = listOf("用户友好", "滚动更新", "Arch 系"),
        features = listOf(
            "Pamac 图形化包管理器",
            "访问 AUR (Arch User Repository)",
            "稳定的滚动更新",
            "硬件检测工具",
            "多种官方桌面版本"
        ),
        packageManager = PackageManager.PACMAN,
        website = "https://manjaro.org"
    )

    val all = listOf(ubuntu, debian, arch, alpine, fedora, manjaro)

    fun getById(id: String): Distro? = all.find { it.id == id }

}
