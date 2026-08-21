package dev.pocketlinux.appmode

data class AppLauncher(
    val id: String,
    val name: String,

    val command: String,
    val iconEmoji: String = "📦",
    val distroId: String,
    val systemId: String? = null,
    val category: AppCategory = AppCategory.OTHER,
    val createdAt: Long = System.currentTimeMillis()
)

enum class AppCategory(val label: String) {
    BROWSER("浏览器"),
    OFFICE("办公"),
    DEVELOPMENT("开发"),
    MEDIA("多媒体"),
    GRAPHICS("图形"),
    FILES("文件"),
    TERMINAL("终端"),
    OTHER("其他")
}

object DefaultAppLaunchers {

    fun forSystem(distroId: String, systemId: String?): List<AppLauncher> = listOf(
        AppLauncher(
            id = "browser-firefox",
            name = "Firefox",
            command = "firefox --no-sandbox 2>/dev/null || firefox-esr --no-sandbox 2>/dev/null",
            iconEmoji = "🦊",
            distroId = distroId, systemId = systemId,
            category = AppCategory.BROWSER
        ),
        AppLauncher(
            id = "browser-chromium",
            name = "Chromium",
            command = "chromium --no-sandbox 2>/dev/null || chromium-browser --no-sandbox 2>/dev/null",
            iconEmoji = "🌐",
            distroId = distroId, systemId = systemId,
            category = AppCategory.BROWSER
        ),
        AppLauncher(
            id = "files-manager",
            name = "文件管理器",
            command = "thunar 2>/dev/null || pcmanfm 2>/dev/null || nemo 2>/dev/null || dolphin 2>/dev/null || nautilus 2>/dev/null",
            iconEmoji = "📁",
            distroId = distroId, systemId = systemId,
            category = AppCategory.FILES
        ),
        AppLauncher(
            id = "terminal",
            name = "终端",
            command = "xfce4-terminal 2>/dev/null || lxterminal 2>/dev/null || mate-terminal 2>/dev/null || konsole 2>/dev/null || xterm",
            iconEmoji = "🖥️",
            distroId = distroId, systemId = systemId,
            category = AppCategory.TERMINAL
        ),
        AppLauncher(
            id = "dev-vscode",
            name = "VS Code",
            command = "code --no-sandbox 2>/dev/null || code-oss --no-sandbox 2>/dev/null",
            iconEmoji = "📝",
            distroId = distroId, systemId = systemId,
            category = AppCategory.DEVELOPMENT
        ),
        AppLauncher(
            id = "dev-nvim",
            name = "Neovim",
            command = "xfce4-terminal -e nvim 2>/dev/null || lxterminal -e nvim 2>/dev/null || xterm -e nvim",
            iconEmoji = "✏️",
            distroId = distroId, systemId = systemId,
            category = AppCategory.DEVELOPMENT
        ),
        AppLauncher(
            id = "graphics-gimp",
            name = "GIMP",
            command = "gimp 2>/dev/null",
            iconEmoji = "🎨",
            distroId = distroId, systemId = systemId,
            category = AppCategory.GRAPHICS
        ),
        AppLauncher(
            id = "graphics-inkscape",
            name = "Inkscape",
            command = "inkscape 2>/dev/null",
            iconEmoji = "✒️",
            distroId = distroId, systemId = systemId,
            category = AppCategory.GRAPHICS
        ),
        AppLauncher(
            id = "office-libreoffice",
            name = "LibreOffice",
            command = "libreoffice --nologo 2>/dev/null || soffice --nologo 2>/dev/null",
            iconEmoji = "📄",
            distroId = distroId, systemId = systemId,
            category = AppCategory.OFFICE
        ),
        AppLauncher(
            id = "media-vlc",
            name = "VLC",
            command = "vlc 2>/dev/null",
            iconEmoji = "🎬",
            distroId = distroId, systemId = systemId,
            category = AppCategory.MEDIA
        ),
        AppLauncher(
            id = "media-mpv",
            name = "MPV",
            command = "mpv 2>/dev/null",
            iconEmoji = "▶️",
            distroId = distroId, systemId = systemId,
            category = AppCategory.MEDIA
        ),
        AppLauncher(
            id = "dev-jupyter",
            name = "Jupyter",
            command = "jupyter notebook --ip=0.0.0.0 --port=8888 --no-browser 2>/dev/null",
            iconEmoji = "📊",
            distroId = distroId, systemId = systemId,
            category = AppCategory.DEVELOPMENT
        )
    )
}
