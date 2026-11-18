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

        writeLauncher(rootfsDir, entry.desktop)
        ensureBackdrop(rootfsDir)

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

    /**
     * Guest entrypoint. Rewritten on every [Vm.start] as well as at install,
     * because an extracted rootfs otherwise keeps the script from the day it
     * was unpacked.
     *
     * XFCE's failsafe session starts xfwm4, xfsettingsd, xfce4-panel,
     * Thunar --daemon, then xfdesktop, and will not start the next priority
     * until the previous client registers with the session manager. On this
     * runtime that registration does not arrive, so each step sits out a
     * full timeout. xfdesktop is last, which is the black root window with
     * only the X cursor. The piece launcher starts those same clients
     * together. --disable-wm-check skips their wait for a window-manager
     * selection xfwm4 is still acquiring. --compositor=off is the same
     * end state as the xfconf file written above: xfwm4 does not have to
     * bring the llvmpipe compositor up and then turn it off.
     */
    fun writeLauncher(rootfsDir: File, desktop: String) {
        val quoted = "'" + desktop.replace("'", "'\\''") + "'"
        val script = File(rootfsDir, "start-desktop.sh")
        script.writeText(
            """
            #!/bin/sh
            # dbus-run-session re-enters here once the session bus is up.
            if [ "${'$'}1" = "--xfce-pieces" ]; then
                if [ -x /usr/bin/xfdesktop ]; then
                    /usr/bin/xfdesktop --disable-wm-check &
                fi
                if [ -x /usr/bin/xfwm4 ]; then
                    /usr/bin/xfwm4 --compositor=off &
                fi
                if [ -x /usr/bin/xfce4-panel ]; then
                    /usr/bin/xfce4-panel --disable-wm-check &
                fi
                if [ -x /usr/bin/xfsettingsd ]; then
                    /usr/bin/xfsettingsd &
                fi
                if [ -x /usr/bin/thunar ]; then
                    /usr/bin/thunar --daemon &
                fi
                for notifyd in /usr/lib/*/xfce4/notifyd/xfce4-notifyd; do
                    if [ -x "${'$'}notifyd" ]; then
                        "${'$'}notifyd" &
                        break
                    fi
                done
                if [ -x /usr/bin/xdg-user-dirs-update ]; then
                    /usr/bin/xdg-user-dirs-update >/dev/null 2>&1 &
                fi
                wait
                exit 0
            fi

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

            # libICE locks an authority file by linking name-c onto name-l
            # and sleeps the whole retry window when the link already exists.
            # A killed session leaves those names behind, and an empty cookie
            # makes every client fail the session-manager handshake.
            ice_home="${'$'}{HOME:-/root}"
            rm -f "${'$'}XDG_RUNTIME_DIR"/ICEauthority \
                  "${'$'}XDG_RUNTIME_DIR"/ICEauthority-c \
                  "${'$'}XDG_RUNTIME_DIR"/ICEauthority-l \
                  "${'$'}ice_home"/.ICEauthority \
                  "${'$'}ice_home"/.ICEauthority-c \
                  "${'$'}ice_home"/.ICEauthority-l \
                  "${'$'}ice_home"/.Xauthority-c \
                  "${'$'}ice_home"/.Xauthority-l

            export MALLOC_ARENA_MAX=2
            export MALLOC_TRIM_THRESHOLD_=131072
            export MALLOC_MMAP_THRESHOLD_=131072
            export PULSE_LATENCY_MSEC=40

            # GPU path: when the host started a virgl server, route guest
            # OpenGL through the virgl driver onto the phone's real GPU.
            # Otherwise fall back to llvmpipe software rendering.
            if [ "${'$'}{POCKETLINUX_GPU:-0}" = "1" ] && [ -S "${'$'}{VTEST_SOCKET_NAME:-/tmp/.virgl_test}" ]; then
                export GALLIUM_DRIVER=virgl
                export VTEST_SOCKET_NAME="${'$'}{VTEST_SOCKET_NAME:-/tmp/.virgl_test}"
                # virgl needs a real GL context, not the software override.
                unset LIBGL_ALWAYS_SOFTWARE
                export MESA_GLTHREAD=true
                # The no-gl preload blocks GL dlopen for shell probes; it must
                # not interfere with virgl. Keep it only for the software path.
                POCKETLINUX_NOGL=0
            else
                # No GPU: skip Mesa/EGL probing and go straight to llvmpipe
                # instead of failing driver init in every client.
                export LIBGL_ALWAYS_SOFTWARE=1
                export GALLIUM_DRIVER=llvmpipe
                # llvmpipe tile-rasterizes across LP_NUM_THREADS workers; glthread
                # moves Mesa's GL call marshaling off the app thread.
                export LP_NUM_THREADS=${'$'}(nproc 2>/dev/null || echo 4)
                export MESA_GLTHREAD=true
                POCKETLINUX_NOGL=1
            fi
            # at-spi accessibility bus spawns daemons + dbus churn nobody needs.
            export NO_AT_BRIDGE=1
            export GTK_MODULES=""
            # GDK's wayland probe and GTK's portal call are each a missing
            # socket plus a wait. Neither exists under proot.
            export GDK_BACKEND=x11
            export QT_QPA_PLATFORM=xcb
            export SDL_VIDEODRIVER=x11
            export GTK_USE_PORTAL=0

            export XDG_MENU_PREFIX=xfce-
            export DESKTOP_SESSION=xfce
            export XDG_CURRENT_DESKTOP=XFCE
            export XDG_CONFIG_HOME="${'$'}{XDG_CONFIG_HOME:-${'$'}HOME/.config}"
            export XDG_CACHE_HOME="${'$'}{XDG_CACHE_HOME:-${'$'}HOME/.cache}"

            # Shell clients probe GL and GIO probes GnuTLS while starting.
            # The preload fails those dlopens for the shell process names
            # only, so a later program still inherits this environment and
            # can use llvmpipe and TLS. Installed by Vm before this script runs.
            if [ "${'$'}{POCKETLINUX_NOGL:-1}" = "1" ] && [ -f /usr/lib/pocketlinux/libpocket-nogl.so ]; then
                case "${'$'}{LD_PRELOAD:-}" in
                    *libpocket-nogl.so*) ;;
                    "") export LD_PRELOAD=/usr/lib/pocketlinux/libpocket-nogl.so ;;
                    *) export LD_PRELOAD="/usr/lib/pocketlinux/libpocket-nogl.so:${'$'}LD_PRELOAD" ;;
                esac
            fi

            DESKTOP=$quoted
            export DESKTOP
            case "${'$'}DESKTOP" in
                lxqt) exec dbus-launch --exit-with-session startlxqt ;;
            esac
            if [ -x /usr/bin/xfdesktop ] && [ -x /usr/bin/xfwm4 ] && [ -x /usr/bin/xfce4-panel ]; then
                exec dbus-run-session -- /bin/sh /start-desktop.sh --xfce-pieces
            fi
            exec dbus-run-session -- xfce4-session
            """.trimIndent() + "\n"
        )
        script.setExecutable(true, false)
    }

    /**
     * xfdesktop's Ubuntu build opens `/usr/share/xfce4/backdrops/xubuntu-wallpaper.png`
     * when no backdrop is configured. This image does not ship that file, so
     * the root window stays black. Point that path, and the X output named
     * `builtin`, at the XFCE wallpaper that is in the rootfs.
     */
    fun ensureBackdrop(rootfsDir: File) {
        val source = File(rootfsDir, "usr/share/backgrounds/xfce/xfce-blue.jpg")
        if (!source.isFile) return
        val dir = File(rootfsDir, "usr/share/xfce4/backdrops").apply { mkdirs() }
        val link = File(dir, "xubuntu-wallpaper.png")
        val relative = java.nio.file.Paths.get("../../backgrounds/xfce/xfce-blue.jpg")
        val current = runCatching { java.nio.file.Files.readSymbolicLink(link.toPath()) }.getOrNull()
        if (current == null || current != relative) {
            link.delete()
            java.nio.file.Files.createSymbolicLink(link.toPath(), relative)
        }
        val xml = File(
            rootfsDir,
            "root/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
        )
        val existing = if (xml.isFile) xml.readText() else ""
        if (existing.contains("last-image")) return
        xml.parentFile?.mkdirs()
        val image = "/usr/share/backgrounds/xfce/xfce-blue.jpg"
        fun monitor(name: String) = """
              <property name="monitor$name" type="empty">
                <property name="workspace0" type="empty">
                  <property name="color-style" type="int" value="0"/>
                  <property name="image-style" type="int" value="5"/>
                  <property name="last-image" type="string" value="$image"/>
                </property>
              </property>"""
        val monitors = listOf("builtin", "screen", "default", "0")
            .joinToString("\n") { monitor(it).trimEnd() }
        xml.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfce4-desktop" version="1.0">
              <property name="backdrop" type="empty">
                <property name="screen0" type="empty">
            $monitors
                </property>
              </property>
            </channel>
            """.trimIndent() + "\n"
        )
    }

    /** Host-side copy of the guest lock cleanup. Runs before proot so a
     *  fallback through xfce4-session cannot sleep on a leftover link. */
    fun clearStaleSessionLocks(cacheDir: File, rootfsDir: File) {
        val runUser = File(cacheDir, "run/user/0")
        for (name in listOf("ICEauthority", "ICEauthority-c", "ICEauthority-l")) {
            File(runUser, name).delete()
        }
        val home = File(rootfsDir, "root")
        for (name in listOf(
            ".ICEauthority",
            ".ICEauthority-c",
            ".ICEauthority-l",
            ".Xauthority-c",
            ".Xauthority-l"
        )) {
            File(home, name).delete()
        }
    }
}
