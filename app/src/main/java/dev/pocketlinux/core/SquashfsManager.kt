package dev.pocketlinux.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "SquashfsManager"

class SquashfsManager(private val context: Context) {

    fun isSquashfuseAvailable(): Boolean = findSquashfuse() != null

    private fun findSquashfuse(): String? {
        val candidates = mutableListOf<String>()

        val bootstrapBin = File(Config.getBootstrapDir(context), "usr/bin/squashfuse")
        candidates.add(bootstrapBin.absolutePath)

        candidates += listOf("/system/bin/squashfuse", "/system/xbin/squashfuse")

        return candidates.firstOrNull { path ->
            File(path).let { it.exists() && it.canExecute() }
        }
    }

    suspend fun mount(sqfsFile: File, mountPoint: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            val squashfuse = findSquashfuse()
                ?: return@withContext Result.failure(
                    IllegalStateException(
                        "squashfuse binary not found. " +
                        "Expected at: ${Config.getBootstrapDir(context)}/usr/bin/squashfuse"
                    )
                )

            mountPoint.mkdirs()

            Log.i(TAG, "Mounting ${sqfsFile.name} -> ${mountPoint.absolutePath}")

            try {
                val process = ProcessBuilder(
                    squashfuse,
                    sqfsFile.absolutePath,
                    mountPoint.absolutePath
                )
                    .redirectErrorStream(true)
                    .start()

                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    val stderr = process.inputStream.bufferedReader().readText().take(400)
                    Log.e(TAG, "squashfuse failed (exit=$exitCode): $stderr")
                    return@withContext Result.failure(
                        RuntimeException("squashfuse mount failed (exit=$exitCode): $stderr")
                    )
                }

                val usrDir = File(mountPoint, "usr")
                val binDir = File(mountPoint, "bin")
                if (!usrDir.isDirectory && !binDir.isDirectory) {
                    Log.w(TAG, "squashfuse mount succeeded but rootfs looks empty")
                }

                Log.i(TAG, "squashfuse mount successful: ${mountPoint.absolutePath}")
                Result.success(Unit)

            } catch (e: Exception) {
                Log.e(TAG, "squashfuse mount exception", e)
                Result.failure(e)
            }
        }

    suspend fun unmount(mountPoint: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            Log.i(TAG, "Unmounting ${mountPoint.absolutePath}")
            try {

                val cmd = when {
                    File("/system/bin/fusermount").canExecute() ->
                        listOf("fusermount", "-u", mountPoint.absolutePath)
                    File("/system/bin/umount").canExecute() ->
                        listOf("umount", mountPoint.absolutePath)
                    else ->
                        return@withContext Result.failure(
                            IllegalStateException("No fusermount or umount found on this device")
                        )
                }

                val process = ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start()

                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    val stderr = process.inputStream.bufferedReader().readText().take(200)
                    Log.w(TAG, "unmount failed (exit=$exitCode): $stderr")
                    return@withContext Result.failure(
                        RuntimeException("unmount failed (exit=$exitCode): $stderr")
                    )
                }

                Log.i(TAG, "Unmount successful: ${mountPoint.absolutePath}")
                Result.success(Unit)

            } catch (e: Exception) {
                Log.e(TAG, "unmount exception", e)
                Result.failure(e)
            }
        }
}
