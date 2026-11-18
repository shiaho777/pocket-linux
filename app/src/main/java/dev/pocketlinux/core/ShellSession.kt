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

    // Single writer thread + queue: spawning a thread per keystroke cost
    // ~1MB of stack each and let rapid input (paste, key repeat) race —
    // writes could reach the PTY out of order. One queue preserves order.
    private val writeQueue = java.util.concurrent.LinkedBlockingQueue<String>()
    private var writerThread: Thread? = null
    @Volatile private var closed = false

    // Output publishing is coalesced: a chatty guest (find /, build logs)
    // delivers hundreds of chunks per second; copying the whole 256KB
    // scrollback into the StateFlow per chunk is O(n²) traffic. Publish at
    // most every PUBLISH_INTERVAL_MS, with a trailing flush so the last
    // chunk is never stranded.
    private val publishHandler = runCatching {
        android.os.Handler(android.os.Looper.getMainLooper())
    }.getOrNull()
    @Volatile private var publishPending = false
    private val publishRunnable = Runnable {
        publishPending = false
        publishNow()
    }

    fun start() {
        if (process != null) return
        val cfg = InstanceConfigStore.get(context, system.id)
        val p = vm.spawnShell(system, cfg) ?: run {
            append("[shell] failed to spawn proot\n")
            return
        }
        process = p
        closed = false
        stdin = p.outputStream.bufferedWriter()
        _running.value = true

        writerThread = Thread {
            val w = stdin ?: return@Thread
            try {
                while (!closed) {
                    val chunk = writeQueue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                        ?: continue
                    w.write(chunk)
                    // Drain whatever queued up while writing — one flush per
                    // burst instead of one per keystroke.
                    while (true) {
                        val more = writeQueue.poll() ?: break
                        w.write(more)
                    }
                    w.flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; name = "ShellSession-writer" }.also { it.start() }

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
                publishNow()
            }
        }.apply { isDaemon = true }.start()
    }

    /** Send a line of input (a newline is appended). */
    fun send(line: String) {
        writeRaw("$line\n")
    }

    /** Raw bytes for control characters (e.g. ^C). */
    fun writeRaw(text: String) {
        if (closed || stdin == null) return
        writeQueue.offer(text)
    }

    fun interrupt() = writeRaw("\u0003")
    fun sendEOF() = writeRaw("\u0004")

    fun clear() {
        synchronized(scrollback) {
            scrollback.setLength(0)
        }
        publishHandler?.removeCallbacks(publishRunnable)
        publishPending = false
        _output.value = ""
    }

    fun close() {
        closed = true
        writerThread?.interrupt()
        writerThread = null
        writeQueue.clear()
        publishHandler?.removeCallbacks(publishRunnable)
        runCatching { stdin?.close() }
        // destroyForcibly() is API 26+; on Android 7 a bare call throws
        // NoSuchMethodError (swallowed by runCatching) and the shell survives.
        process?.let { p ->
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    p.destroyForcibly()
                } else {
                    p.destroy()
                }
            }
        }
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
        }
        val h = publishHandler
        if (h == null) {
            publishNow()
        } else if (!publishPending) {
            publishPending = true
            h.postDelayed(publishRunnable, PUBLISH_INTERVAL_MS)
        }
    }

    private fun publishNow() {
        val snapshot = synchronized(scrollback) { scrollback.toString() }
        _output.value = snapshot
    }

    companion object {
        private const val SCROLLBACK_CAP = 256 * 1024
        private const val PUBLISH_INTERVAL_MS = 32L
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
