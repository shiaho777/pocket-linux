package dev.pocketlinux.core

/**
 * Path and mode decisions for a rootfs archive.
 * Hard links must be recreated as links. Writing their empty tar body
 * produces an empty file where a binary should be.
 */
internal object ArchivePlan {

    private val rootDirectories = setOf(
        "bin", "sbin", "usr", "etc", "lib", "lib64", "var", "root", "opt",
        "boot", "home", "tmp", "dev", "proc", "sys", "run", "mnt"
    )

    fun topLevelPrefix(firstName: String): String? {
        val name = firstName.removePrefix("./")
        val slash = name.indexOf('/')
        if (slash <= 0) return null
        val first = name.substring(0, slash)
        if (first in rootDirectories) return null
        return "$first/"
    }

    fun relativePath(entryName: String, top: String?): String? {
        var name = entryName.removePrefix("./")
        if (top != null && name.startsWith(top)) {
            name = name.substring(top.length)
        }
        if (name.isEmpty()) return null
        return name
    }

    /** Permission bits, or null when the archive did not record any. */
    fun permissionBits(mode: Int): Int? {
        val bits = mode and 511
        return bits.takeIf { it != 0 }
    }

    fun contained(destPath: String, outputPath: String, separator: String): Boolean {
        return outputPath == destPath || outputPath.startsWith(destPath + separator)
    }
}
