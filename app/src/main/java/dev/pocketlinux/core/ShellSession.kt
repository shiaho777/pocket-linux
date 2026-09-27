package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.OutputStreamWriter

/**
 * Interactive guest shell for the console screen: a proot process whose
 * stdin/stdout are owned here instead of the service's log pump. The guest
 * side runs under util-linux `script` (see ProotCommand.shellCommand), which
 * hands bash a real PTY — readline, job control and ^C behave normally
 * without any terminal-emulator native code on our side.
 *
 * Lifecycle is deliberately screen-scoped: no foreground service, the
 * process dies with close() (which also happens automatically if the app
 * process exits, since proot's --kill-on-exit sees the pipe die).
 */
class ShellSession(private val context: Context, private val system: InstalledSystem) {

    private val vm = Vm(context)
    private var process: Process? = null
    private var stdin: java.io.BufferedWriter? = null

    private val _output = MutableStateFlow("")
    val output: StateFlow<String> = _output.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val scrollback = StringBuilder()

    fun start() {
        if (process != null) return
        val cfg = InstanceConfigStore.get(context, system.id)
        val p = vm.spawnShell(system, cfg) ?: run {
            append("[shell] failed to spawn proot\n")
            return
        }
        process = p
        stdin = p.outputStream.bufferedWriter()
        _running.value = true

        Thread {
            try {
                val buf = CharArray(8192)
                val reader = p.inputStream.bufferedReader()
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    append(String(buf, 0, n))
                }
            } catch (_: Exception) {
            } finally {
                _running.value = false
                append("\n[session ended]\n")
            }
        }.apply { isDaemon = true }.start()
    }

    /** Send a line of input (a newline is appended). */
    fun send(line: String) {
        writeRaw("$line\n")
    }

    /** Raw bytes for control characters (e.g. ^C). */
    fun writeRaw(text: String) {
        val w = stdin ?: return
        Thread {
            runCatching {
                w.write(text)
                w.flush()
            }
        }.apply { isDaemon = true }.start()
    }

    fun interrupt() = writeRaw("\u0003")
    fun sendEOF() = writeRaw("\u0004")

    fun clear() {
        scrollback.setLength(0)
        _output.value = ""
    }

    fun close() {
        runCatching { stdin?.close() }
        runCatching { process?.destroyForcibly() }
        process = null
        stdin = null
        _running.value = false
    }

    private fun append(s: String) {
        synchronized(scrollback) {
            scrollback.appendAnsiStripped(s)
            if (scrollback.length > SCROLLBACK_CAP) {
                scrollback.delete(0, scrollback.length - SCROLLBACK_CAP)
            }
            _output.value = scrollback.toString()
        }
    }

    companion object {
        private const val SCROLLBACK_CAP = 256 * 1024
    }
}

private const val ESC = '\u001B'
private const val BEL = '\u0007'
private const val BS = '\u0008'

/** Strip ANSI escape sequences (colors, cursor moves, alt-screen, OSC) and
 *  process \r/\b so piped PTY output renders as plain text. Full-screen apps
 *  (htop, vim) will look mangled — documented console limitation. */
internal fun StringBuilder.appendAnsiStripped(s: String) {
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == ESC && i + 1 < s.length && s[i + 1] == '[' -> {
                // CSI: ESC [ params final-byte
                var j = i + 2
                while (j < s.length && s[j] !in '@'..'~') j++
                i = j + 1
            }
            c == ESC && i + 1 < s.length && s[i + 1] == ']' -> {
                // OSC: ESC ] ... (BEL | ESC \)
                var j = i + 2
                while (j < s.length && s[j] != BEL &&
                    !(s[j] == ESC && j + 1 < s.length && s[j + 1] == '\\')
                ) j++
                i = if (s.getOrNull(j) == ESC) j + 2 else j + 1
            }
            c == ESC -> i += 2 // ESC + single-byte sequence
            c == '\r' || c == BEL -> i++
            c == BS -> {
                if (isNotEmpty() && this[length - 1] != '\n') deleteCharAt(length - 1)
                i++
            }
            else -> {
                append(c)
                i++
            }
        }
    }
}
