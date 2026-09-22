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

            # The X server starts in parallel with proot — wait for its
            # socket node so clients never hit a missing DISPLAY.
            i=0
            while [ ! -S /tmp/.X11-unix/X0 ] && [ "${'$'}i" -lt 200 ]; do
                sleep 0.1
                i=${'$'}((i + 1))
            done

            export MALLOC_ARENA_MAX=2
            export MALLOC_TRIM_THRESHOLD_=131072
            export MALLOC_MMAP_THRESHOLD_=131072
            export PULSE_LATENCY_MSEC=40

            # No GPU exists under proot: skip Mesa/EGL probing and go straight
            # to llvmpipe instead of failing driver init in every client.
            export LIBGL_ALWAYS_SOFTWARE=1
            export GALLIUM_DRIVER=llvmpipe
            # llvmpipe tile-rasterizes across LP_NUM_THREADS workers (defaults
            # to online cores, but nproc under proot can under-report); glthread
            # moves Mesa's GL call marshaling off the app thread — real
            # throughput for guest GL apps at high frame rates.
            export LP_NUM_THREADS=${'$'}(nproc 2>/dev/null || echo 4)
            export MESA_GLTHREAD=true
            # at-spi accessibility bus spawns daemons + dbus churn nobody needs.
            export NO_AT_BRIDGE=1
            export GTK_MODULES=""

            # startxfce4's xinitrc exists to feed a real X server: xrdb
            # merges, xmodmap, VT switching — all dead work under Lorie, and
            # every spawn pays ptrace overhead. Feed xfce4-session the env
            # it needs and exec it directly; dbus-run-session also avoids
            # dbus-launch's X-dependent bus discovery.
            export XDG_MENU_PREFIX=xfce-
            export DESKTOP_SESSION=xfce
            export XDG_CURRENT_DESKTOP=XFCE
            export XDG_CONFIG_HOME="${'$'}{XDG_CONFIG_HOME:-${'$'}HOME/.config}"
            export XDG_CACHE_HOME="${'$'}{XDG_CACHE_HOME:-${'$'}HOME/.cache}"

            DESKTOP="${'$'}{POCKETLINUX_DESKTOP:-${entry.desktop}}"
            export DESKTOP
            case "${'$'}DESKTOP" in
                lxqt) exec dbus-launch --exit-with-session startlxqt ;;
                *)    exec dbus-run-session -- xfce4-session ;;
            esac
            """.trimIndent()
        )
        script.setExecutable(true, false)

        File(rootfsDir, "root").mkdirs()

        // xfwm4's GL compositor runs on llvmpipe inside proot and is the main
        // source of UI stutter; disable it via xfconf's per-channel XML
        // (xfconfd merges the file; properties absent keep their defaults).
        val xfconfDir = File(rootfsDir, "root/.config/xfce4/xfconf/xfce-perchannel-xml")
            .apply { mkdirs() }
        File(xfconfDir, "xfwm4.xml").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfwm4" version="1.0">
              <property name="general" type="empty">
                <property name="use_compositing" type="bool" value="false"/>
                <property name="sync_to_vblank" type="bool" value="false"/>
                <property name="frame_opacity" type="int" value="100"/>
              </property>
            </channel>
            """.trimIndent()
        )

        // GTK animations + cursor blink generate a steady stream of damage
        // frames that cost real CPU under software rendering.
        File(xfconfDir, "xsettings.xml").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xsettings" version="1.0">
              <property name="Gtk" type="empty">
                <property name="EnableAnimations" type="bool" value="false"/>
                <property name="CursorBlink" type="bool" value="false"/>
              </property>
              <property name="Net" type="empty">
                <property name="EnableEventSounds" type="bool" value="false"/>
                <property name="EnableInputFeedbackSounds" type="bool" value="false"/>
              </property>
              <property name="Xft" type="empty">
                <property name="Antialias" type="int" value="1"/>
                <!-- Subpixel AA on a framebuffer that gets bilinear-upscaled
                     produces rainbow fringing AND costs the lcd filter —
                     grayscale AA is both faster and more correct here. -->
                <property name="RGBA" type="string" value="none"/>
                <property name="HintStyle" type="string" value="hintslight"/>
              </property>
            </channel>
            """.trimIndent()
        )

        // xfce4-session probes pm-is-supported 3x at startup; the binary is
        // absent in this rootfs so every probe is a failed spawn. A stub
        // exiting 1 means "not supported" — the session skips PM probing.
        File(rootfsDir, "usr/bin").mkdirs()
        File(rootfsDir, "usr/bin/pm-is-supported").apply {
            writeText("#!/bin/sh\nexit 1\n")
            setExecutable(true, false)
        }

        // Point exo's "Terminal Emulator" helper straight at the binary —
        // the default wrapper is a perl script whose spawn fails under proot.
        File(rootfsDir, "root/.config/xfce4").mkdirs()
        File(rootfsDir, "root/.config/xfce4/helpers.rc").writeText(
            "TerminalEmulator=xfce4-terminal\n"
        )

        // Autostart entries that are meaningless (or just burn ptrace'd CPU)
        // inside a proot guest. Hidden=true masks the system-wide files.
        val autostartDir = File(rootfsDir, "root/.config/autostart").apply { mkdirs() }
        for (name in listOf(
            "xfce4-power-manager.desktop",
            "xfce4-screensaver.desktop",
            "light-locker.desktop",
            "nm-applet.desktop",
            "blueman.desktop",
            "geoclue-demo-agent.desktop",
            "polkit-gnome-authentication-agent-1.desktop",
            "xfce-polkit.desktop",
            "xfce4-clipman-plugin-autostart.desktop",
            "pulseaudio.desktop"
        )) {
            File(autostartDir, name).writeText("[Desktop Entry]\nHidden=true\n")
        }
    }
}
