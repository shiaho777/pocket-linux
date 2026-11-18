package dev.pocketlinux.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class InstalledSystem(
    val id: String,
    val catalogId: String,
    val name: String,
    val desktop: String,
    val sizeBytes: Long,
    val installedAt: Long,
    val lastUsedAt: Long,
    val backend: String = BACKEND_PROOT
) {
    companion object {
        const val BACKEND_PROOT = "proot"
        const val BACKEND_VM = "vm"
    }
}

class Registry internal constructor(baseDir: File) {

    private val file = File(baseDir, "registry.json")
    private val backupFile = File(baseDir, "registry.json.bak")
    private val systemsDir = File(baseDir, "systems")
    private val json = Json { ignoreUnknownKeys = true }
    private var preserveCorrupt = false

    private val _systems = MutableStateFlow<List<InstalledSystem>>(emptyList())
    val systems: StateFlow<List<InstalledSystem>> = _systems.asStateFlow()

    init {
        // Reconcile once at startup: drop entries whose rootfs is gone (e.g.
        // deleted via file manager or a failed install left half-written).
        // Skip when the systems root itself is absent (fresh app data) — and
        // keeps JVM unit tests independent of the real fs layout.
        val loaded = load()
        _systems.value = if (systemsDir.exists()) {
            loaded.filter { sys ->
                val dir = File(systemsDir, sys.id)
                if (sys.backend == InstalledSystem.BACKEND_VM) {
                    // VM instances have no rootfs dir — checking for one
                    // dropped every macOS entry on restart, and the orphan
                    // sweep then deleted their data as "unregistered".
                    File(dir, MacosImport.KERNELCACHE_NAME).exists()
                } else {
                    File(dir, "rootfs").isDirectory
                }
            }
        } else {
            loaded
        }
    }

    @Synchronized
    fun add(system: InstalledSystem) {
        mutate(_systems.value + system)
    }

    @Synchronized
    fun update(system: InstalledSystem) {
        mutate(_systems.value.map { if (it.id == system.id) system else it })
    }

    @Synchronized
    fun remove(systemId: String) {
        mutate(_systems.value.filter { it.id != systemId })
    }

    /** Apply a new list and persist it; roll the in-memory state back if the
     *  write fails so memory and disk never disagree. Throws on failure. */
    private fun mutate(next: List<InstalledSystem>) {
        val prev = _systems.value
        _systems.value = next
        try {
            persist()
        } catch (e: Exception) {
            _systems.value = prev
            throw e
        }
    }

    @Synchronized
    fun get(systemId: String): InstalledSystem? =
        _systems.value.firstOrNull { it.id == systemId }

    private fun load(): List<InstalledSystem> {
        val decoded = decode(file)
        if (decoded != null) return decoded
        // A torn write (crash mid-persist) leaves corrupt JSON — recover from
        // the backup of the last good state rather than losing every entry.
        val backup = decode(backupFile)
        if (backup != null) return backup
        preserveCorrupt = file.exists() || backupFile.exists()
        return emptyList()
    }

    private fun decode(f: File): List<InstalledSystem>? = try {
        if (f.exists()) json.decodeFromString(f.readText()) else null
    } catch (_: Exception) {
        null
    }

    private fun persist() {
        if (preserveCorrupt) return
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(_systems.value))
            // Only a readable registry is worth keeping as the backup.
            // Copying a torn file here would destroy the last good copy.
            if (decode(file) != null) file.copyTo(backupFile, overwrite = true)
            if (!tmp.renameTo(file)) {
                // Rename can fail across mount points — copy atomically via a
                // second tmp file instead of writing the live file in place.
                val tmp2 = File(file.parentFile, "${file.name}.tmp2")
                tmp.copyTo(tmp2, overwrite = true)
                if (!tmp2.renameTo(file)) {
                    tmp.delete(); tmp2.delete()
                    throw java.io.IOException("cannot replace registry file")
                }
                tmp.delete()
            }
        } catch (e: Exception) {
            // Losing the registry silently means losing every install record.
            // Surface it so callers can roll back and the log shows the cause.
            android.util.Log.e("Registry", "persist failed", e)
            throw e
        }
    }

    companion object {
        @Volatile private var instance: Registry? = null

        fun get(context: Context): Registry =
            instance ?: synchronized(this) {
                instance ?: Registry(context.applicationContext.filesDir).also { instance = it }
            }
    }
}
