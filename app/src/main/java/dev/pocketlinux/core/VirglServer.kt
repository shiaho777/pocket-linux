package dev.pocketlinux.core

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File

/**
 * Manages the virglrenderer test server (libvirgl-server.so) that lets the
 * guest's OpenGL run on the phone's real GPU instead of llvmpipe.
 *
 * The server listens on a unix socket; the guest's Mesa virgl driver connects
 * to it via VTEST_SOCKET_NAME. We bind the socket's directory into the guest
 * at /tmp so the path matches on both sides.
 *
 * Lifecycle is tied to a Linux session: start before proot, stop after. If the
 * binary is missing or fails to start, [start] returns false and the caller
 * falls back to software rendering — GPU accel is an optimization, never a
 * hard dependency.
 */
class VirglServer(private val context: Context) {

    private var process: Process? = null
    private var logPump: Thread? = null

    /** Socket path on the host. The guest sees it under /tmp via a bind. */
    val socketFile: File = File(context.cacheDir, ".virgl_test")

    /** Guest-side path the Mesa virgl driver will connect to. */
    val guestSocketPath: String = "/tmp/.virgl_test"

    fun isAvailable(): Boolean {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libvirgl-server.so")
        return bin.exists() && bin.canExecute()
    }

    /**
     * Start the virgl server. Returns true if it's listening, false otherwise
     * (caller should fall back to llvmpipe).
     */
    fun start(): Boolean {
        if (process != null) return true
        if (!isAvailable()) {
            Log.i(TAG, "virgl server binary not packaged — GPU accel unavailable")
            return false
        }

        val bin = File(context.applicationInfo.nativeLibraryDir, "libvirgl-server.so")
        // Clean any stale socket from a previous session.
        socketFile.delete()

        return try {
            // --no-fork: run in-process so we own the pid and can stop it.
            // --use-egl-surfaceless --use-gles: Android has no GLX/GBM; render
            //   into a surfaceless GLES context on the default EGL display.
            // --socket-path: where the guest's virgl driver connects.
            val argv = listOf(
                bin.absolutePath,
                "--no-fork",
                "--use-egl-surfaceless",
                "--use-gles",
                "--socket-path", socketFile.absolutePath
            )
            val pb = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .directory(context.filesDir)
            // The server needs the app's native lib dir for libEGL/libGLESv2
            // resolution via epoxy's dlopen; those are system libs on Android.
            pb.environment()["LD_LIBRARY_PATH"] =
                context.applicationInfo.nativeLibraryDir
            val p = pb.start()
            process = p

            // Pump server output to logcat + a capped log for diagnostics.
            logPump = Thread {
                try {
                    p.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { Log.i(TAG, it) }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; name = "virgl-log" }.also { it.start() }

            // Wait for the socket to appear (server binds it on startup).
            var ready = false
            for (i in 1..40) {
                if (socketFile.exists()) { ready = true; break }
                if (!p.isAliveCompat()) break
                Thread.sleep(50)
            }
            if (!ready) {
                Log.w(TAG, "virgl server did not create socket — falling back")
                stop()
                return false
            }
            Log.i(TAG, "virgl GPU server listening on ${socketFile.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "virgl server start failed", e)
            stop()
            false
        }
    }

    fun stop() {
        process?.let { p ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) p.destroyForcibly()
                else p.destroy()
            }
        }
        process = null
        logPump?.interrupt()
        logPump = null
        socketFile.delete()
    }

    fun isRunning(): Boolean = process?.isAliveCompat() == true

    private fun Process.isAliveCompat(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) isAlive
        else try { exitValue(); false } catch (_: IllegalThreadStateException) { true }

    companion object {
        private const val TAG = "VirglServer"
    }
}