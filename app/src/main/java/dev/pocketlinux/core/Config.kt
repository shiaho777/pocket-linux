package dev.pocketlinux.core

import android.content.Context
import java.io.File

object Config {

    fun getAppDir(context: Context): File = context.filesDir

    fun getSystemsDir(context: Context): File = File(getAppDir(context), "systems")

    fun getSystemDir(context: Context, systemId: String): File =
        File(getSystemsDir(context), systemId)

    fun getSystemRootfs(context: Context, systemId: String): File =
        File(getSystemDir(context, systemId), "rootfs")

    fun getDownloadsDir(context: Context): File = File(getAppDir(context), "downloads")

    fun getTmpDir(context: Context): File = File(context.cacheDir, "tmp")

    fun getProotBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    fun getProotLoader(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libloader.so")

    const val DOWNLOAD_BUFFER_SIZE = 65536

    const val X11_DISPLAY = ":0"

    const val MIN_DISPLAY_DPI = 96
    const val MAX_DISPLAY_DPI = 640
}
