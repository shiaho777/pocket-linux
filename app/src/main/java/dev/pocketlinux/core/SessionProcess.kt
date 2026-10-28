package dev.pocketlinux.core

import java.io.File

/**
 * Records the PRoot pid, then replaces this shell with PRoot.
 * The pid stays valid across exec. SIGTERM can reach PRoot so --kill-on-exit runs.
 * A process-group signal is also attempted; it does nothing when this pid is not a leader.
 */
internal object SessionProcess {

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun launcherScript(pidFile: File, command: List<String>): String {
        val pid = shellQuote(pidFile.absolutePath)
        val execLine = "exec " + command.joinToString(" ") { shellQuote(it) }
        return """
            |#!/system/bin/sh
            |echo ${'$'}${'$'} > $pid
            |$execLine
            """.trimMargin() + "\n"
    }

    fun readPid(file: File): Int? =
        runCatching { file.readText().trim().toInt() }.getOrNull()?.takeIf { it > 0 }
}
