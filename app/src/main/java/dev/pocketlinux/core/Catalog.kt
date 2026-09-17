package dev.pocketlinux.core

import kotlinx.serialization.Serializable

@Serializable
data class CatalogEntry(
    val id: String,
    val name: String,
    val distro: String,
    val desktop: String,
    val archive: String
) {
    val downloadUrl: String get() = "$RELEASE_BASE/$archive"
    val sha256Url: String get() = "$downloadUrl.sha256"

    companion object {
        const val RELEASE_BASE =
            "https://github.com/shiaho777/pocket-linux-images/releases/download/images-v1"
    }
}

object Catalog {
    val ALL = listOf(
        CatalogEntry("ubuntu-xfce", "Ubuntu · XFCE", "ubuntu", "xfce", "ubuntu-xfce-arm64.tar.zst"),
        CatalogEntry("ubuntu-lxqt", "Ubuntu · LXQt", "ubuntu", "lxqt", "ubuntu-lxqt-arm64.tar.zst"),
        CatalogEntry("debian-xfce", "Debian · XFCE", "debian", "xfce", "debian-xfce-arm64.tar.zst"),
        CatalogEntry("debian-lxqt", "Debian · LXQt", "debian", "lxqt", "debian-lxqt-arm64.tar.zst")
    )

    fun byId(id: String): CatalogEntry? = ALL.firstOrNull { it.id == id }
}
