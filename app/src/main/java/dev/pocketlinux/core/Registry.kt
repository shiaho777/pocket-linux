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

    private val _systems = MutableStateFlow<List<InstalledSystem>>(emptyList())
    val systems: StateFlow<List<InstalledSystem>> = _systems.asStateFlow()

    init {
        // Reconcile once at startup: drop entries whose rootfs is gone (e.g.
        // deleted via file manager or a failed install left half-written).
        // Skip when the systems root itself is absent (fresh app data) — and
        // keeps JVM unit tests independent of the real fs layout.
        val loaded = load()
        _systems.value = if (systemsDir.exists()) {
            loaded.filter { File(systemsDir, "${it.id}/rootfs").isDirectory }
        } else {
            loaded
        }
    }

    @Synchronized
    fun add(system: InstalledSystem) {
        _systems.value = _systems.value + system
        persist()
    }

    @Synchronized
    fun update(system: InstalledSystem) {
        _systems.value = _systems.value.map { if (it.id == system.id) system else it }
        persist()
    }

    @Synchronized
    fun remove(systemId: String) {
        _systems.value = _systems.value.filter { it.id != systemId }
        persist()
    }

    @Synchronized
    fun get(systemId: String): InstalledSystem? =
        _systems.value.firstOrNull { it.id == systemId }

    private fun load(): List<InstalledSystem> {
        val decoded = decode(file)
        // A torn write (crash mid-persist) leaves corrupt JSON — recover from
        // the backup of the last good state rather than losing every entry.
        return decoded ?: decode(backupFile) ?: emptyList()
    }

    private fun decode(f: File): List<InstalledSystem>? = try {
        if (f.exists()) json.decodeFromString(f.readText()) else null
    } catch (_: Exception) {
        null
    }

    private fun persist() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(_systems.value))
            // Keep a copy of the previous good registry before replacing it.
            if (file.exists()) file.copyTo(backupFile, overwrite = true)
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Exception) {}
    }

    companion object {
        @Volatile private var instance: Registry? = null

        fun get(context: Context): Registry =
            instance ?: synchronized(this) {
                instance ?: Registry(context.applicationContext.filesDir).also { instance = it }
            }
    }
}
