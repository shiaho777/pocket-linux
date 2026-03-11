package dev.pocketlinux.data.model

/**
 * Mirror source configuration
 */
data class MirrorSource(
    val id: String,
    val name: String,
    val displayName: String,
    val description: String,
    val rootfsBaseUrl: String,
    val fallbackUrls: List<String> = emptyList(),
    val region: MirrorRegion,
    val priority: Int = 0 // Higher is better
)

enum class MirrorRegion {
    CHINA,      // 中国大陆
    GLOBAL      // 全球
}

/**
 * Available mirror sources
 *
 * proot-distro rootfs tarballs are only published on GitHub Releases.
 * For Chinese users, multiple GitHub proxy acceleration services are provided
 * with automatic fallback.
 */
object MirrorSources {

    private const val GITHUB_BASE = "https://github.com/termux/proot-distro/releases/download"
    
    // 国际源 - GitHub 直连
    val GITHUB_DIRECT = MirrorSource(
        id = "github",
        name = "GitHub Direct",
        displayName = "国际源 (GitHub 直连)",
        description = "直连 GitHub 官方服务器，海外用户或有代理的用户推荐",
        rootfsBaseUrl = GITHUB_BASE,
        region = MirrorRegion.GLOBAL,
        priority = 50
    )
    
    // 中国加速源 - 多个 GitHub 代理加速服务，自动故障转移
    val CHINA_PROXY = MirrorSource(
        id = "china",
        name = "China Accelerated",
        displayName = "中国加速源",
        description = "通过国内加速节点下载，大陆用户推荐，自动切换备用线路",
        rootfsBaseUrl = "https://ghproxy.net/$GITHUB_BASE",
        fallbackUrls = listOf(
            "https://ghfast.top/$GITHUB_BASE",
            "https://gh-proxy.com/$GITHUB_BASE"
        ),
        region = MirrorRegion.CHINA,
        priority = 100
    )
    
    /**
     * All available mirrors
     */
    val all = listOf(
        CHINA_PROXY,
        GITHUB_DIRECT
    ).sortedByDescending { it.priority }
    
    /**
     * Get default mirror - China proxy for better speed in China
     */
    fun getDefault(): MirrorSource {
        return CHINA_PROXY
    }
    
    /**
     * Get mirror by ID
     */
    fun getById(id: String): MirrorSource? {
        // Backward compatibility: old "ghproxy" ID maps to new "china" mirror
        val normalizedId = if (id == "ghproxy") "china" else id
        return all.find { it.id == normalizedId }
    }
    
    /**
     * Get all download URLs for a mirror (primary + fallbacks)
     */
    fun getDownloadUrls(mirror: MirrorSource, distroDownloadUrl: String): List<String> {
        val urls = mutableListOf("${mirror.rootfsBaseUrl}/$distroDownloadUrl")
        mirror.fallbackUrls.forEach { fallbackBase ->
            urls.add("$fallbackBase/$distroDownloadUrl")
        }
        return urls
    }
}
