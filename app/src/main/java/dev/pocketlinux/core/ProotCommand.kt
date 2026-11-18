package dev.pocketlinux.core

import java.io.File

/**
 * Pure argv/env builder for libproot — the single place that maps an
 * InstanceConfig to a proot command line. Takes explicit paths (no Context)
 * so the whole mapping is JVM-testable.
 */
object ProotCommand {

    const val DEFAULT_KERNEL_RELEASE = "6.1.0-pocketlinux"

    /** Everything needed to assemble one proot invocation. */
    data class Spec(
        val prootBin: String,
        val rootfs: String,
        /** Host cache dir — source of the /tmp, /dev/shm, /run binds and the
         *  generated resolv.conf. Must exist. */
        val cacheDir: String,
        /** Host external storage, bound at /sdcard when sharing is on. */
        val extStorage: String?,
        /** App-internal bind args (X11 socket dir etc.) — always applied,
         *  even under "minimal": these are ours, not host leakage. */
        val extraBinds: List<String> = emptyList(),
        val displayEnv: Map<String, String> = emptyMap(),
        val desktop: String,
        val x11Display: String,
        val lang: String,
        val tz: String,
        val dnsServers: List<String> = emptyList(),
        val cfg: InstanceConfig = InstanceConfig(),
        /** What the proot command itself should run. */
        val command: List<String>
    )

    /** Build the argv starting at the proot binary. [extraEnv] entries are
     *  applied after the base env (e.g. GPU accel flags) but before user
     *  overrides so the user can still force software rendering. */
    fun build(s: Spec, extraEnv: Map<String, String> = emptyMap()): List<String> = buildList {
        val cfg = s.cfg
        val minimal = cfg.isolation == InstanceConfig.ISOLATION_MINIMAL

        add(s.prootBin)
        if (cfg.prootVerbose) add("-v").also { add("9") }

        add("--rootfs=${s.rootfs}")

        // Baseline pseudo-filesystems — nothing works without these.
        add("--bind=/dev")
        add("--bind=/proc")
        add("--bind=/sys")
        add("--bind=/dev/pts")

        if (!minimal) {
            add("--bind=/dev/urandom:/dev/random")
            add("--bind=/proc/self/fd:/dev/fd")
            add("--bind=${s.cacheDir}:/tmp")

            val shmDir = File(s.cacheDir, "shm").also { it.mkdirs() }
            add("--bind=${shmDir.absolutePath}:/dev/shm")
            val runDir = File(s.cacheDir, "run").also { it.mkdirs() }
            add("--bind=${runDir.absolutePath}:/run")

            val dnsFile = File(s.cacheDir, "resolv.conf")
            runCatching { dnsFile.writeText(dnsConf(s)) }
                .onSuccess { add("--bind=${dnsFile.absolutePath}:/etc/resolv.conf") }
        }

        // Host storage exposure: normal mode binds /sdcard unless the user
        // turned it off; isolated drops it; minimal drops it plus customs.
        val isolated = cfg.isolation == InstanceConfig.ISOLATION_ISOLATED
        if (!minimal && !isolated && cfg.shareSdcard && s.extStorage != null) {
            add("--bind=${s.extStorage}:/sdcard")
        }
        if (!minimal) {
            cfg.binds.forEach { m ->
                if (m.host.isNotBlank() && m.guest.isNotBlank()) {
                    add("--bind=${m.host}:${m.guest}")
                }
            }
        }
        addAll(s.extraBinds)

        // Fake-identity selection: -0 is the default; a configured user goes
        // through --change-id (numeric uid[:gid] or a /etc/passwd name).
        val (uid, gid) = resolveUser(s.rootfs, cfg.startupUser)
        if (uid == 0) add("-0") else add("--change-id=$uid:$gid")

        // No --link2symlink: the rootfs lives on /data (f2fs/ext4) which
        // supports real hardlinks. The option only added per-syscall
        // string work, .proot.* metadata files, and wrong symlink
        // semantics where dpkg expects hardlinks.
        add("--kill-on-exit")
        if (!minimal) add("--sysvipc")
        add("--kernel-release=${cfg.kernelRelease.ifBlank { DEFAULT_KERNEL_RELEASE }}")
        add("--pwd=${homeDir(s.rootfs, cfg.startupUser)}")

        // Escape hatch for anything not covered by a dedicated field — placed
        // last so its flags can override the defaults above (last wins).
        cfg.extraArgs.trim().takeIf { it.isNotEmpty() }
            ?.split(Regex("\\s+"))?.let { addAll(it) }

        add("/usr/bin/env")
        add("-i")
        // Order: base env (envOf includes user overrides) is rebuilt here so
        // extraEnv (GPU flags) sits between base and user — a user can still
        // force software rendering via startupEnv.
        val env = baseEnvOf(s).toMutableMap()
        env.putAll(extraEnv)
        cfg.startupEnv.forEach { line ->
            val k = line.substringBefore('=').trim()
            val v = line.substringAfter('=', "")
            if (k.isNotEmpty()) env[k] = v
        }
        env.forEach { (k, v) -> add("$k=$v") }
        addAll(s.command)
    }

    /** Effective environment map (base + user overrides, ordered). */
    fun envOf(s: Spec): Map<String, String> = buildMap {
        putAll(baseEnvOf(s))
        // User entries override base: "KEY=VALUE" lines, blanks ignored.
        s.cfg.startupEnv.forEach { line ->
            val k = line.substringBefore('=').trim()
            val v = line.substringAfter('=', "")
            if (k.isNotEmpty()) put(k, v)
        }
    }

    /** Base environment without user overrides — lets [build] insert extra
     *  env (GPU flags) between base and user so user entries still win. */
    private fun baseEnvOf(s: Spec): Map<String, String> = buildMap {
        val cfg = s.cfg
        val (uid, _) = resolveUser(s.rootfs, cfg.startupUser)
        val home = homeDir(s.rootfs, cfg.startupUser)

        put("HOME", home)
        put("USER", if (uid == 0) "root" else cfg.startupUser.substringBefore(':'))
        put("TERM", "xterm-256color")
        put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        put("TMPDIR", "/tmp")
        put("MALLOC_ARENA_MAX", "2")
        put("POCKETLINUX_DESKTOP", s.desktop)
        put("DISPLAY", s.x11Display)
        put("LANG", s.lang)
        put("LC_ALL", s.lang)
        put("TZ", s.tz)
        if (cfg.hostname.isNotBlank()) put("HOSTNAME", cfg.hostname.trim())
        putAll(s.displayEnv)
    }

    /** The shell-mode command chain: `script` allocates a real PTY inside the
     *  guest (readline, job control, ^C all work) and relays over pipes, so
     *  the Android side needs no terminal emulator JNI. Falls back to a plain
     *  login shell when util-linux's script(1) is absent. */
    fun shellCommand(): List<String> = listOf(
        "/bin/sh", "-c",
        "exec script -qec 'exec /bin/bash -l' /dev/null 2>/dev/null || " +
            "exec /bin/bash -il 2>/dev/null || exec /bin/sh -l"
    )

    fun desktopCommand(): List<String> = listOf("/bin/sh", "-c", "/start-desktop.sh")

    fun runCommand(cmd: String): List<String> = listOf("/bin/sh", "-c", cmd)

    /** resolv.conf text: per-instance override wins, then detected DNS. */
    fun dnsConf(s: Spec): String {
        val override = s.cfg.dns.split(Regex("[,\\s]+"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        val servers = (override.ifEmpty { s.dnsServers }).take(3)
        return servers.joinToString("\n") { "nameserver $it" }
    }

    /** "" / "root" → 0:0; "uid[:gid]" verbatim; else look up /etc/passwd. */
    fun resolveUser(rootfs: String, user: String): Pair<Int, Int> {
        val u = user.trim()
        if (u.isEmpty() || u == "root") return 0 to 0
        // Numeric "uid[:gid]" — used as-is without a passwd lookup.
        if (u.substringBefore(':').toIntOrNull() != null) {
            val uid = u.substringBefore(':').toInt()
            val gid = u.substringAfter(':', "").toIntOrNull() ?: uid
            return uid to gid
        }
        val name = u.substringBefore(':')
        val gidOverride = u.substringAfter(':', "").toIntOrNull()
        return passwdEntry(rootfs, name)?.let { (_, uid, gid, _) ->
            uid to (gidOverride ?: gid)
        } ?: (0 to 0)
    }

    private fun homeDir(rootfs: String, user: String): String {
        val u = user.trim()
        return when {
            u.isEmpty() || u == "root" -> "/root"
            else -> passwdEntry(rootfs, u.substringBefore(':'))?.home
                ?.ifBlank { null } ?: "/root"
        }
    }

    /** /etc/passwd line → (name, uid, gid, home). */
    private fun passwdEntry(rootfs: String, name: String): PasswdEnt? {
        val f = File(rootfs, "etc/passwd")
        if (!f.isFile) return null
        return runCatching {
            f.useLines { lines ->
                lines.mapNotNull { line ->
                    val p = line.split(':')
                    if (p.size >= 6 && p[0] == name)
                        PasswdEnt(p[0], p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0, p[5])
                    else null
                }.firstOrNull()
            }
        }.getOrNull()
    }

    private data class PasswdEnt(val name: String, val uid: Int, val gid: Int, val home: String)
}
