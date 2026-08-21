package dev.pocketlinux.core

import android.content.Context
import java.io.File

object Config {

    fun getAppDir(context: Context): File = context.filesDir
    fun getDistrosDir(context: Context): File = File(getAppDir(context), "distros")
    fun getDownloadsDir(context: Context): File = File(getAppDir(context), "downloads")
    fun getBackupsDir(context: Context): File = File(getAppDir(context), "backups")
    fun getTmpDir(context: Context): File = File(context.cacheDir, "tmp")
    fun getBootstrapDir(context: Context): File = File(getAppDir(context), "bootstrap")

    fun getDistroDir(context: Context, distroId: String): File =
        File(getDistrosDir(context), distroId)

    fun getDistroSystemsDir(context: Context, distroId: String): File =
        File(getDistroDir(context, distroId), "systems")

    fun getSystemDir(context: Context, distroId: String, systemId: String): File =
        File(getDistroSystemsDir(context, distroId), systemId)

    fun getSystemRootfs(context: Context, distroId: String, systemId: String): File =
        File(getSystemDir(context, distroId, systemId), "rootfs")

    fun getLegacyDistroRootfs(context: Context, distroId: String): File =
        File(getDistroDir(context, distroId), "rootfs")

    fun resolveRootfsDir(context: Context, distroId: String, systemId: String? = null): File {
        val normalizedSystemId = systemId?.takeIf { it.isNotBlank() }
        if (normalizedSystemId != null) {
            val systemRootfs = getSystemRootfs(context, distroId, normalizedSystemId)
            if (systemRootfs.exists()) {
                return systemRootfs
            }
        }
        return getLegacyDistroRootfs(context, distroId)
    }

    @Deprecated(
        message = "Use getSystemRootfs() for new installs or resolveRootfsDir() for runtime compatibility",
        replaceWith = ReplaceWith("getLegacyDistroRootfs(context, distroId)")
    )
    fun getDistroRootfs(context: Context, distroId: String): File =
        getLegacyDistroRootfs(context, distroId)

    fun getProotBinary(context: Context): File {

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return File(nativeLibDir, "libproot.so")
    }

    fun getProotLoader(context: Context): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return File(nativeLibDir, "libloader.so")
    }

    const val PROOT_LINK2SYMLINK = true

    const val DEFAULT_USERNAME = "root"
    const val DEFAULT_SHELL = "/bin/sh"

    const val DOWNLOAD_BUFFER_SIZE = 65536

    const val X11_DISPLAY = ":0"
    const val X11_SOCKET_PATH = "/tmp/.X11-unix"

    const val PULSE_SERVER = "tcp:127.0.0.1:4713"
    const val PULSE_AUDIO_PORT = 4713

    fun getPulseUnixSocketPath(context: Context): String =
        File(context.cacheDir, "pulse/pulse-socket").absolutePath

    const val VIRGL_SOCKET_NAME = "virgl-socket"
    fun getVirglSocketPath(context: Context): File = File(context.cacheDir, VIRGL_SOCKET_NAME)

    const val DEFAULT_DISPLAY_DPI = 120
    const val MIN_DISPLAY_DPI = 96

    const val MAX_DISPLAY_DPI = 640
}
