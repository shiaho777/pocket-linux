package dev.pocketlinux.core

import java.io.File

/**
 * Guest command line for a PRoot desktop session.
 * The script waits for the X socket and records a log under /tmp.
 * Framebuffer size is sent by the Android client as an X screen-size event.
 */
object DesktopLaunch {

    const val ENV_DESKTOP = "POCKET_LINUX_DESKTOP"
    const val ENV_WIDTH = "POCKET_LINUX_DISPLAY_WIDTH"
    const val ENV_HEIGHT = "POCKET_LINUX_DISPLAY_HEIGHT"
    const val ENV_DPI = "POCKET_LINUX_DISPLAY_DPI"
    const val LOG_NAME = "pocketlinux-session.log"
    const val SCRIPT_NAME = "start-desktop.sh"

    fun desktopName(desktop: String): String = if (desktop == "lxqt") "lxqt" else "xfce"

    fun environment(desktop: String, width: Int, height: Int, dpi: Int): List<String> = listOf(
        "$ENV_DESKTOP=${desktopName(desktop)}",
        "$ENV_WIDTH=$width",
        "$ENV_HEIGHT=$height",
        "$ENV_DPI=$dpi"
    )

    fun launchScript(desktop: String): String {
        val name = desktopName(desktop)
        return """
            #!/bin/sh
            exec >>/tmp/$LOG_NAME 2>&1
            echo "=== pocketlinux session start ==="
            ulimit -n 65536 2>/dev/null || ulimit -n 32768 2>/dev/null || true
            export DISPLAY=${Config.X11_DISPLAY}
            export XDG_RUNTIME_DIR=/run/user/0
            mkdir -p "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true
            chmod 700 "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true
            i=0
            while [ ! -S /tmp/.X11-unix/X0 ] && [ "${'$'}i" -lt 50 ]; do
                i=${'$'}((i + 1))
                sleep 0.1
            done
            if [ ! -S /tmp/.X11-unix/X0 ]; then
                echo "X socket /tmp/.X11-unix/X0 is missing"
                exit 1
            fi
            DESKTOP="${'$'}{$ENV_DESKTOP:-$name}"
            echo "starting desktop=${'$'}DESKTOP"
            case "${'$'}DESKTOP" in
                lxqt) exec dbus-launch --exit-with-session startlxqt ;;
                *) exec dbus-launch --exit-with-session startxfce4 ;;
            esac
            """.trimIndent() + "\n"
    }

    fun installScript(rootfsDir: File, desktop: String) {
        val script = File(rootfsDir, SCRIPT_NAME)
        script.writeText(launchScript(desktop))
        script.setExecutable(true, false)
    }

    fun tail(text: String, maxLines: Int = 12, maxChars: Int = 1800): String {
        val clipped = if (text.length > maxChars) text.takeLast(maxChars) else text
        return clipped
            .lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(maxLines)
            .joinToString("\n")
    }
}
