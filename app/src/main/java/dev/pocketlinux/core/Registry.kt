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
    private val json = Json { ignoreUnknownKeys = true }
    private var loadFailed = false

    private val _systems = MutableStateFlow<List<InstalledSystem>>(emptyList())
    val systems: StateFlow<List<InstalledSystem>> = _systems.asStateFlow()

    val isLoadFailed: Boolean get() = loadFailed

    init {
        _systems.value = load()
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
        if (!file.exists()) return emptyList()
        return try {
            json.decodeFromString(file.readText())
        } catch (_: Exception) {
            // Leave the file in place. The next write must not replace it with an empty list.
            loadFailed = true
            emptyList()
        }
    }

    private fun persist() {
        if (loadFailed) return
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(_systems.value))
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
