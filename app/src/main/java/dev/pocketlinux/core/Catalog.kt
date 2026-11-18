package dev.pocketlinux.core

import kotlinx.serialization.Serializable

@Serializable
enum class ImageSupport {
    /** The image Plan A accepts on a physical ARM64 device. */
    REFERENCE,
    /** Installable, but not yet held to the reference acceptance. */
    UNVERIFIED
}

@Serializable
data class CatalogEntry(
    val id: String,
    val name: String,
    val distro: String,
    val desktop: String,
    val archive: String,
    val support: ImageSupport = ImageSupport.UNVERIFIED
) {
    val downloadUrl: String get() = "$RELEASE_BASE/$archive"
    val sha256Url: String get() = "$downloadUrl.sha256"

    /** Candidate download URLs in priority order: the canonical GitHub
     *  release first, then any user-configured mirrors. The downloader tries
     *  each in turn so a blocked/slow primary doesn't strand the install. */
    fun downloadUrls(mirrors: List<String> = emptyList()): List<String> =
        (listOf(downloadUrl) + mirrors.map { "${it.trimEnd('/')}/$archive" }).distinct()

    fun sha256Urls(mirrors: List<String> = emptyList()): List<String> =
        downloadUrls(mirrors).map { "$it.sha256" }

    companion object {
        const val RELEASE_BASE =
            "https://github.com/shiaho777/pocket-linux-images/releases/download/images-v1"
    }
}

object Catalog {
    val ALL = listOf(
        CatalogEntry("ubuntu-xfce", "Ubuntu · XFCE", "ubuntu", "xfce", "ubuntu-xfce-arm64.tar.zst", ImageSupport.REFERENCE),
        CatalogEntry("ubuntu-lxqt", "Ubuntu · LXQt", "ubuntu", "lxqt", "ubuntu-lxqt-arm64.tar.zst", ImageSupport.UNVERIFIED),
        CatalogEntry("debian-xfce", "Debian · XFCE", "debian", "xfce", "debian-xfce-arm64.tar.zst", ImageSupport.UNVERIFIED),
        CatalogEntry("debian-lxqt", "Debian · LXQt", "debian", "lxqt", "debian-lxqt-arm64.tar.zst", ImageSupport.UNVERIFIED)
    )

    fun byId(id: String): CatalogEntry? = ALL.firstOrNull { it.id == id }
}
