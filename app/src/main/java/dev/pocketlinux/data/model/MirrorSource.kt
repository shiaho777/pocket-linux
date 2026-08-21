package dev.pocketlinux.data.model

data class MirrorSource(
    val id: String,
    val name: String,
    val displayName: String,
    val description: String,
    val rootfsBaseUrl: String,
    val fallbackUrls: List<String> = emptyList(),
    val region: MirrorRegion,
    val priority: Int = 0
)

enum class MirrorRegion {
    CHINA,
    GLOBAL
}

object MirrorSources {

    private const val GITHUB_BASE = "https://github.com/termux/proot-distro/releases/download"

    val GITHUB_DIRECT = MirrorSource(
        id = "github",
        name = "GitHub Direct",
        displayName = "国际源 (GitHub 直连)",
        description = "直连 GitHub 官方服务器，海外用户或有代理的用户推荐",
        rootfsBaseUrl = GITHUB_BASE,
        region = MirrorRegion.GLOBAL,
        priority = 50
    )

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

    val all = listOf(
        CHINA_PROXY,
        GITHUB_DIRECT
    ).sortedByDescending { it.priority }

    fun getDefault(): MirrorSource {
        return CHINA_PROXY
    }

    fun getById(id: String): MirrorSource? {

        val normalizedId = if (id == "ghproxy") "china" else id
        return all.find { it.id == normalizedId }
    }

    fun getDownloadUrls(mirror: MirrorSource, distroDownloadUrl: String): List<String> {
        val urls = mutableListOf("${mirror.rootfsBaseUrl}/$distroDownloadUrl")
        mirror.fallbackUrls.forEach { fallbackBase ->
            urls.add("$fallbackBase/$distroDownloadUrl")
        }
        return urls
    }
}
