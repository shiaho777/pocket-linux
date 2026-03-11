package dev.pocketlinux.terminal

/**
 * JNI wrapper for native terminal PTY operations
 */
object TerminalJNI {
    
    private var isLoaded = false
    
    init {
        try {
            System.loadLibrary("terminal-jni")
            isLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            // Library not available, will use fallback
            isLoaded = false
        }
    }
    
    /**
     * Check if native library is loaded
     */
    fun isAvailable(): Boolean = isLoaded
    
    /**
     * Create a PTY and fork a child process
     * 
     * @param path Path to the executable
     * @param args Arguments for the executable
     * @param env Environment variables (KEY=VALUE format)
     * @param cwd Working directory
     * @param columns Terminal columns
     * @param rows Terminal rows
     * @return IntArray [masterFd, pid] or null on failure
     */
    @JvmStatic
    external fun createPty(
        path: String,
        args: Array<String>,
        env: Array<String>,
        cwd: String,
        columns: Int,
        rows: Int
    ): IntArray?
    
    /**
     * Set PTY window size
     * 
     * @param fd Master file descriptor
     * @param columns New columns
     * @param rows New rows
     */
    @JvmStatic
    external fun setPtySize(fd: Int, columns: Int, rows: Int)
    
    /**
     * Wait for child process (non-blocking)
     * 
     * @param pid Process ID
     * @return Exit status, -1 if still running, -2 on error
     */
    @JvmStatic
    external fun waitPid(pid: Int): Int
    
    /**
     * Close file descriptor
     * 
     * @param fd File descriptor to close
     */
    @JvmStatic
    external fun closeFd(fd: Int)
    
    /**
     * Create PTY with Kotlin-friendly API
     */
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
    
    /**
     * PTY session info
     */
    data class PtySession(
        val masterFd: Int,
        val pid: Int
    )
}
