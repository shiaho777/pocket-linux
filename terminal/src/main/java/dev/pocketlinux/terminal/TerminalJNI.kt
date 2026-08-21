package dev.pocketlinux.terminal

object TerminalJNI {

    private var isLoaded = false

    init {
        try {
            System.loadLibrary("terminal-jni")
            isLoaded = true
        } catch (e: UnsatisfiedLinkError) {

            isLoaded = false
        }
    }

    fun isAvailable(): Boolean = isLoaded

    @JvmStatic
    external fun createPty(
        path: String,
        args: Array<String>,
        env: Array<String>,
        cwd: String,
        columns: Int,
        rows: Int
    ): IntArray?

    @JvmStatic
    external fun setPtySize(fd: Int, columns: Int, rows: Int)

    @JvmStatic
    external fun waitPid(pid: Int): Int

    @JvmStatic
    external fun closeFd(fd: Int)

    fun createSession(
        path: String,
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        cwd: String = "/",
        columns: Int = 80,
        rows: Int = 24
    ): PtySession? {
        if (!isAvailable()) return null

        val envArray = env.map { "${it.key}=${it.value}" }.toTypedArray()
        val result = createPty(path, args.toTypedArray(), envArray, cwd, columns, rows)

        return result?.let {
            PtySession(masterFd = it[0], pid = it[1])
        }
    }

    data class PtySession(
        val masterFd: Int,
        val pid: Int
    )
}
