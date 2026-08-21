package dev.pocketlinux.core

import java.io.File

object RootfsSetup {

    fun configure(rootfsDir: File, entry: CatalogEntry) {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        File(etcDir, "resolv.conf").writeText(
            """
            nameserver 223.5.5.5
            nameserver 119.29.29.29
            nameserver 8.8.8.8
            nameserver 1.1.1.1
            options timeout:2 attempts:2 rotate
            """.trimIndent()
        )
        File(etcDir, "hosts").writeText(
            """
            127.0.0.1   localhost
            ::1         localhost
            """.trimIndent()
        )

        val script = File(rootfsDir, "start-desktop.sh")
        script.writeText(
            """
            #!/bin/sh
            ulimit -n 65536 2>/dev/null || ulimit -n 32768 2>/dev/null || true

            export DISPLAY=${Config.X11_DISPLAY}
            export XDG_RUNTIME_DIR=/run/user/0
            mkdir -p "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true
            chmod 700 "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true

            export MALLOC_ARENA_MAX=2
            export MALLOC_TRIM_THRESHOLD_=131072
            export MALLOC_MMAP_THRESHOLD_=131072
            export PULSE_LATENCY_MSEC=40

            DESKTOP="${'$'}{POCKETLINUX_DESKTOP:-${entry.desktop}}"
            export DESKTOP
            case "${'$'}DESKTOP" in
                lxqt) exec dbus-launch --exit-with-session startlxqt ;;
                *)    exec dbus-launch --exit-with-session startxfce4 ;;
            esac
            """.trimIndent()
        )
        script.setExecutable(true, false)

        File(rootfsDir, "root").mkdirs()
    }
}
