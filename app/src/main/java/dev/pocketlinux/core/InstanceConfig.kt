package dev.pocketlinux.core

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Per-instance tunables, persisted as systems/<id>/config.json. Every field
 * has a working default, so a missing or partial file still describes a
 * usable configuration (older installs simply load all defaults).
 */
@Serializable
data class InstanceConfig(

    // -- display --
    val displayMode: String = DISPLAY_AUTO,
    val displayWidth: Int = 0,
    val displayHeight: Int = 0,
    /** 0 = auto */
    val displayDpi: Int = 0,

    // -- input --
    val pointerSpeed: Float = 1f,
    val scrollSpeed: Float = 1f,
    val invertScroll: Boolean = false,
    val rightClick: String = RIGHT_CLICK_LONG_PRESS,

    // -- storage --
    val shareSdcard: Boolean = true,
    val binds: List<Mount> = emptyList(),

    // -- startup --
    val startupMode: String = STARTUP_DESKTOP,
    val startupCommand: String = "",
    /** "KEY=VALUE" entries applied on top of the base environment. */
    val startupEnv: List<String> = emptyList(),
    /** "" or "root" runs as fake root (-0); a name resolves via the
     *  guest's /etc/passwd, a numeric "uid[:gid]" is used verbatim. */
    val startupUser: String = "root",

    // -- session --
    val backgroundPolicy: String = BG_FREEZE,
    /** Try virgl GPU acceleration (guest OpenGL on the phone's real GPU).
     *  Falls back to llvmpipe software rendering when unavailable. */
    val gpuAccel: Boolean = true,

    // -- advanced (proot) --
    val isolation: String = ISOLATION_NORMAL,
    val hostname: String = "",
    /** "" keeps the built-in default. */
    val kernelRelease: String = "",
    val prootVerbose: Boolean = false,
    /** Comma/space separated nameserver overrides; "" = follow the network. */
    val dns: String = "",
    /** Raw extra proot arguments — the escape hatch for everything not
     *  covered above. Split on whitespace, inserted before the command. */
    val extraArgs: String = ""
) {
    @Serializable
    data class Mount(val host: String, val guest: String)

    companion object {
        const val DISPLAY_AUTO = "auto"
        const val DISPLAY_NATIVE = "native"
        const val DISPLAY_CUSTOM = "custom"

        const val RIGHT_CLICK_LONG_PRESS = "longpress"
        const val RIGHT_CLICK_TWO_FINGER = "twofinger"

        const val STARTUP_DESKTOP = "desktop"
        const val STARTUP_SHELL = "shell"
        const val STARTUP_COMMAND = "command"

        const val BG_FREEZE = "freeze"
        const val BG_KEEP_RUNNING = "keep"

        const val ISOLATION_NORMAL = "normal"
        const val ISOLATION_ISOLATED = "isolated"
        const val ISOLATION_MINIMAL = "minimal"
    }
}

object InstanceConfigStore {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    // get() reads without the save() lock (IO vs main thread) — a plain
    // HashMap can corrupt structurally under that race.
    private val cache = java.util.concurrent.ConcurrentHashMap<String, InstanceConfig>()

    fun fileFor(context: Context, systemId: String): File =
        File(Config.getSystemDir(context, systemId), "config.json")

    fun get(context: Context, systemId: String): InstanceConfig {
        cache[systemId]?.let { return it }
        val cfg = runCatching {
            json.decodeFromString<InstanceConfig>(fileFor(context, systemId).readText())
        }.getOrDefault(InstanceConfig())
        cache[systemId] = cfg
        return cfg
    }

    @Synchronized
    fun save(context: Context, systemId: String, cfg: InstanceConfig) {
        cache[systemId] = cfg
        runCatching {
            val f = fileFor(context, systemId)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(json.encodeToString(InstanceConfig.serializer(), cfg))
            if (!tmp.renameTo(f)) {
                // Writing the live file in place can tear on crash — go
                // through a second tmp + rename, same as Registry.persist.
                val tmp2 = File(f.parentFile, "${f.name}.tmp2")
                tmp.copyTo(tmp2, overwrite = true)
                if (!tmp2.renameTo(f)) {
                    tmp.delete(); tmp2.delete()
                    throw java.io.IOException("cannot replace config file")
                }
                tmp.delete()
            }
        }
    }

    /** Drop the cached copy — next get() reads the file fresh. */
    fun invalidate(systemId: String) {
        cache.remove(systemId)
    }
}
