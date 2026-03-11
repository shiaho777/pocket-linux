package dev.pocketlinux.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import dev.pocketlinux.core.Config
import dev.pocketlinux.data.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "pocketlinux_prefs")

/**
 * Repository for managing distribution data
 */
class DistroRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }

    // Preference keys
    private object PreferenceKeys {
        val INSTALLED_SYSTEMS = stringPreferencesKey("installed_systems") // JSON list of InstalledSystem
        val SELECTED_DESKTOPS = stringPreferencesKey("selected_desktops") // JSON map: distroId -> desktopName
        val SYSTEM_SCENE_CONFIGS = stringPreferencesKey("system_scene_configs") // JSON list of SystemSceneConfig
        val SYSTEM_SCENE_RUNTIME_STATES = stringPreferencesKey("system_scene_runtime_states") // JSON list of SystemSceneRuntimeState
        val SCENE_SCHEDULER_TEMPLATE = stringPreferencesKey("scene_scheduler_template")
        val SCENE_SCHEDULER_ADAPTIVE_ENABLED = booleanPreferencesKey("scene_scheduler_adaptive_enabled")
        val SCENE_SCHEDULER_ADAPTIVE_CONFIG = stringPreferencesKey("scene_scheduler_adaptive_config")
        val SCENE_SCHEDULER_CUSTOM_PRESETS = stringPreferencesKey("scene_scheduler_custom_presets")
        val CHINESE_SUPPORT_ENABLED = booleanPreferencesKey("chinese_support_enabled")
        val GPU_ACCELERATION_ENABLED = booleanPreferencesKey("gpu_acceleration_enabled")
        val BACKGROUND_RUNNING_ENABLED = booleanPreferencesKey("background_running_enabled")
        val FIRST_LAUNCH_COMPLETED = booleanPreferencesKey("first_launch_completed")
        val MIRROR_SOURCE_ID = stringPreferencesKey("mirror_source_id")
    }

    private fun isRootfsReady(rootfsDir: java.io.File): Boolean {
        if (!rootfsDir.exists() || !rootfsDir.isDirectory) return false
        val usrDir = java.io.File(rootfsDir, "usr")
        val binDir = java.io.File(rootfsDir, "bin")
        return usrDir.isDirectory && binDir.isDirectory
    }

    /**
     * Check if a distribution is installed
     */
    fun isInstalled(distroId: String): Boolean {
        val legacyRootfs = Config.getLegacyDistroRootfs(context, distroId)
        if (isRootfsReady(legacyRootfs)) return true

        val systemsDir = Config.getDistroSystemsDir(context, distroId)
        if (!systemsDir.exists() || !systemsDir.isDirectory) return false

        return systemsDir.listFiles()
            ?.asSequence()
            ?.filter { it.isDirectory }
            ?.map { java.io.File(it, "rootfs") }
            ?.any { isRootfsReady(it) }
            ?: false
    }

    // ==================== 已安装系统管理 ====================

    /**
     * 获取所有已安装系统列表
     */
    fun getInstalledSystems(): Flow<List<InstalledSystem>> {
        return context.dataStore.data.map { prefs ->
            val jsonStr = prefs[PreferenceKeys.INSTALLED_SYSTEMS] ?: "[]"
            try {
                json.decodeFromString<List<InstalledSystem>>(jsonStr)
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    /**
     * 保存已安装系统（新增或更新）
     */
    suspend fun saveInstalledSystem(system: InstalledSystem) {
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.INSTALLED_SYSTEMS] ?: "[]"
            val systems = try {
                json.decodeFromString<List<InstalledSystem>>(jsonStr).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            // 更新或添加
            val index = systems.indexOfFirst { it.id == system.id }
            if (index >= 0) {
                systems[index] = system
            } else {
                systems.add(system)
            }
            
            prefs[PreferenceKeys.INSTALLED_SYSTEMS] = json.encodeToString(systems)
        }
    }

    /**
     * 获取单个已安装系统 (Flow 版本)
     */
    fun getInstalledSystem(systemId: String): Flow<InstalledSystem?> {
        return getInstalledSystems().map { systems ->
            systems.find { it.id == systemId }
        }
    }
    
    /**
     * 获取单个已安装系统 (suspend 版本)
     */
    suspend fun getInstalledSystemOnce(systemId: String): InstalledSystem? {
        return getInstalledSystems().first().find { it.id == systemId }
    }

    /**
     * 通过发行版ID获取已安装系统
     */
    suspend fun getInstalledSystemByDistroId(distroId: String): InstalledSystem? {
        return getInstalledSystems()
            .first()
            .filter { it.distroId == distroId }
            .maxByOrNull { it.lastUsedAt ?: it.installedAt }
    }

    /**
     * 更新系统最后使用时间
     */
    suspend fun updateLastUsedTime(systemId: String) {
        val system = getInstalledSystemOnce(systemId) ?: return
        saveInstalledSystem(system.copy(lastUsedAt = System.currentTimeMillis()))
    }

    /**
     * 删除已安装系统
     */
    suspend fun deleteInstalledSystem(systemId: String) {
        context.dataStore.edit { prefs ->
            val systemsJson = prefs[PreferenceKeys.INSTALLED_SYSTEMS] ?: "[]"
            val systems = try {
                json.decodeFromString<List<InstalledSystem>>(systemsJson).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            
            systems.removeAll { it.id == systemId }
            prefs[PreferenceKeys.INSTALLED_SYSTEMS] = json.encodeToString(systems)

            val sceneJson = prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] ?: "[]"
            val sceneConfigs = try {
                json.decodeFromString<List<SystemSceneConfig>>(sceneJson).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            sceneConfigs.removeAll { it.systemId == systemId }
            prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] = json.encodeToString(sceneConfigs)

            val runtimeJson = prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] ?: "[]"
            val runtimeStates = try {
                json.decodeFromString<List<SystemSceneRuntimeState>>(runtimeJson).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            runtimeStates.removeAll { it.systemId == systemId }
            prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] = json.encodeToString(runtimeStates)
        }
    }

    /**
     * 获取最近使用的系统
     */
    fun getRecentSystems(limit: Int = 3): Flow<List<InstalledSystem>> {
        return getInstalledSystems().map { systems ->
            systems.sortedByDescending { it.lastUsedAt ?: it.installedAt }.take(limit)
        }
    }

    fun getSceneSchedulerTemplate(): Flow<SceneSchedulerTemplate> {
        return context.dataStore.data.map { prefs ->
            SceneSchedulerTemplate.fromStorage(prefs[PreferenceKeys.SCENE_SCHEDULER_TEMPLATE])
        }
    }

    suspend fun getSceneSchedulerTemplateOnce(): SceneSchedulerTemplate {
        return getSceneSchedulerTemplate().first()
    }

    suspend fun setSceneSchedulerTemplate(template: SceneSchedulerTemplate) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.SCENE_SCHEDULER_TEMPLATE] = template.name
        }
    }

    fun getSceneSchedulerAdaptiveEnabled(): Flow<Boolean> {
        return context.dataStore.data.map { prefs ->
            prefs[PreferenceKeys.SCENE_SCHEDULER_ADAPTIVE_ENABLED] ?: false
        }
    }

    suspend fun getSceneSchedulerAdaptiveEnabledOnce(): Boolean {
        return getSceneSchedulerAdaptiveEnabled().first()
    }

    suspend fun setSceneSchedulerAdaptiveEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.SCENE_SCHEDULER_ADAPTIVE_ENABLED] = enabled
        }
    }

    fun getSceneSchedulerAdaptiveConfig(): Flow<SceneSchedulerAdaptiveConfig> {
        return context.dataStore.data.map { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_ADAPTIVE_CONFIG]
            try {
                if (raw.isNullOrBlank()) {
                    SceneSchedulerAdaptiveConfig()
                } else {
                    json.decodeFromString<SceneSchedulerAdaptiveConfig>(raw)
                }
            } catch (_: Exception) {
                SceneSchedulerAdaptiveConfig()
            }.normalized()
        }
    }

    suspend fun getSceneSchedulerAdaptiveConfigOnce(): SceneSchedulerAdaptiveConfig {
        return getSceneSchedulerAdaptiveConfig().first()
    }

    suspend fun setSceneSchedulerAdaptiveConfig(config: SceneSchedulerAdaptiveConfig) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.SCENE_SCHEDULER_ADAPTIVE_CONFIG] = json.encodeToString(config.normalized())
        }
    }
    private fun decodeSceneSchedulerCustomPresets(raw: String): MutableList<SceneSchedulerPreset> {
        val parsed = try {
            json.decodeFromString<List<SceneSchedulerPreset>>(raw)
        } catch (_: Exception) {
            emptyList()
        }
        return parsed
            .map { preset ->
                preset.copy(
                    name = preset.name.trim().ifBlank { "自定义预设" },
                    description = preset.description.trim().ifBlank { "用户自定义预设" },
                    adaptiveConfig = preset.adaptiveConfig.normalized()
                )
            }
            .distinctBy { it.id }
            .toMutableList()
    }

    fun getSceneSchedulerCustomPresets(): Flow<List<SceneSchedulerPreset>> {
        return context.dataStore.data.map { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] ?: "[]"
            decodeSceneSchedulerCustomPresets(raw)
        }
    }

    suspend fun getSceneSchedulerCustomPresetsOnce(): List<SceneSchedulerPreset> {
        return getSceneSchedulerCustomPresets().first()
    }

    suspend fun saveSceneSchedulerCustomPreset(preset: SceneSchedulerPreset) {
        val normalizedPreset = preset.copy(
            name = preset.name.trim().ifBlank { "自定义预设" },
            description = preset.description.trim().ifBlank { "用户自定义预设" },
            adaptiveConfig = preset.adaptiveConfig.normalized()
        )
        context.dataStore.edit { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] ?: "[]"
            val presets = decodeSceneSchedulerCustomPresets(raw)
            val index = presets.indexOfFirst { it.id == normalizedPreset.id }
            if (index >= 0) {
                presets[index] = normalizedPreset
            } else {
                presets.add(normalizedPreset)
            }
            prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] = json.encodeToString(presets)
        }
    }

    suspend fun deleteSceneSchedulerCustomPreset(presetId: String): Boolean {
        var removed = false
        context.dataStore.edit { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] ?: "[]"
            val presets = decodeSceneSchedulerCustomPresets(raw)
            removed = presets.removeAll { it.id == presetId }
            if (removed) {
                prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] = json.encodeToString(presets)
            }
        }
        return removed
    }

    suspend fun updateSceneSchedulerCustomPresetMeta(
        presetId: String,
        name: String,
        description: String
    ): Boolean {
        val normalizedName = name.trim()
        if (normalizedName.isBlank()) return false
        var updated = false
        context.dataStore.edit { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] ?: "[]"
            val presets = decodeSceneSchedulerCustomPresets(raw)
            val index = presets.indexOfFirst { it.id == presetId }
            if (index >= 0) {
                val oldPreset = presets[index]
                presets[index] = oldPreset.copy(
                    name = normalizedName,
                    description = description.trim().ifBlank { "用户自定义预设" },
                    adaptiveConfig = oldPreset.adaptiveConfig.normalized()
                )
                prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] = json.encodeToString(presets)
                updated = true
            }
        }
        return updated
    }

    suspend fun setSceneSchedulerCustomPresetPinned(
        presetId: String,
        pinned: Boolean
    ): Boolean {
        var updated = false
        context.dataStore.edit { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] ?: "[]"
            val presets = decodeSceneSchedulerCustomPresets(raw)
            val index = presets.indexOfFirst { it.id == presetId }
            if (index >= 0 && presets[index].isPinned != pinned) {
                presets[index] = presets[index].copy(isPinned = pinned)
                prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] = json.encodeToString(presets)
                updated = true
            }
        }
        return updated
    }

    suspend fun moveSceneSchedulerCustomPreset(
        presetId: String,
        direction: Int
    ): Boolean {
        if (direction == 0) return false
        var moved = false
        context.dataStore.edit { prefs ->
            val raw = prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] ?: "[]"
            val presets = decodeSceneSchedulerCustomPresets(raw)
            val currentIndex = presets.indexOfFirst { it.id == presetId }
            if (currentIndex >= 0) {
                val targetIndex = (currentIndex + direction).coerceIn(0, presets.lastIndex)
                if (targetIndex != currentIndex) {
                    val movedPreset = presets.removeAt(currentIndex)
                    presets.add(targetIndex, movedPreset)
                    prefs[PreferenceKeys.SCENE_SCHEDULER_CUSTOM_PRESETS] = json.encodeToString(presets)
                    moved = true
                }
            }
        }
        return moved
    }

    // ==================== 场景包配置 ====================

    fun getSystemSceneConfigs(): Flow<List<SystemSceneConfig>> {
        return context.dataStore.data.map { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] ?: "[]"
            try {
                json.decodeFromString<List<SystemSceneConfig>>(jsonStr)
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    fun getSystemSceneConfig(systemId: String): Flow<SystemSceneConfig?> {
        return getSystemSceneConfigs().map { configs ->
            configs.find { it.systemId == systemId }
        }
    }

    suspend fun getSystemSceneConfigOnce(systemId: String): SystemSceneConfig? {
        return getSystemSceneConfigs().first().find { it.systemId == systemId }
    }

    suspend fun saveSystemSceneConfig(config: SystemSceneConfig) {
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] ?: "[]"
            val configs = try {
                json.decodeFromString<List<SystemSceneConfig>>(jsonStr).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }

            val index = configs.indexOfFirst { it.systemId == config.systemId }
            if (index >= 0) {
                configs[index] = config
            } else {
                configs.add(config)
            }

            prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] = json.encodeToString(configs)
        }
    }

    suspend fun deleteSystemSceneConfig(systemId: String) {
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] ?: "[]"
            val configs = try {
                json.decodeFromString<List<SystemSceneConfig>>(jsonStr).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            configs.removeAll { it.systemId == systemId }
            prefs[PreferenceKeys.SYSTEM_SCENE_CONFIGS] = json.encodeToString(configs)
        }
    }

    fun getSystemSceneRuntimeStates(): Flow<List<SystemSceneRuntimeState>> {
        return context.dataStore.data.map { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] ?: "[]"
            try {
                json.decodeFromString<List<SystemSceneRuntimeState>>(jsonStr)
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    fun getSystemSceneRuntimeState(systemId: String): Flow<SystemSceneRuntimeState?> {
        return getSystemSceneRuntimeStates().map { states ->
            states.find { it.systemId == systemId }
        }
    }

    suspend fun getSystemSceneRuntimeStateOnce(systemId: String): SystemSceneRuntimeState? {
        return getSystemSceneRuntimeStates().first().find { it.systemId == systemId }
    }

    suspend fun saveSystemSceneRuntimeState(state: SystemSceneRuntimeState) {
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] ?: "[]"
            val states = try {
                json.decodeFromString<List<SystemSceneRuntimeState>>(jsonStr).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            val index = states.indexOfFirst { it.systemId == state.systemId }
            if (index >= 0) {
                states[index] = state
            } else {
                states.add(state)
            }
            prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] = json.encodeToString(states)
        }
    }

    suspend fun deleteSystemSceneRuntimeState(systemId: String) {
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] ?: "[]"
            val states = try {
                json.decodeFromString<List<SystemSceneRuntimeState>>(jsonStr).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }
            states.removeAll { it.systemId == systemId }
            prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] = json.encodeToString(states)
        }
    }

    suspend fun clearSystemSceneRuntimeStatesByStatus(
        statuses: Set<SceneRuntimeStatus>,
        systemIds: Set<String>? = null
    ): Int {
        if (statuses.isEmpty()) return 0
        var removedCount = 0
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] ?: "[]"
            val states = try {
                json.decodeFromString<List<SystemSceneRuntimeState>>(jsonStr)
            } catch (e: Exception) {
                emptyList()
            }
            val filteredStates = states.filterNot { state ->
                val statusMatched = state.status in statuses
                val systemMatched = systemIds?.contains(state.systemId) ?: true
                statusMatched && systemMatched
            }
            removedCount = states.size - filteredStates.size
            if (removedCount > 0) {
                prefs[PreferenceKeys.SYSTEM_SCENE_RUNTIME_STATES] = json.encodeToString(filteredStates)
            }
        }
        return removedCount
    }
    
    // ==================== 桌面环境选择持久化 ====================
    
    /**
     * 获取某个发行版上次选择的桌面环境
     */
    fun getLastSelectedDesktop(distroId: String): Flow<String?> {
        return context.dataStore.data.map { prefs ->
            val jsonStr = prefs[PreferenceKeys.SELECTED_DESKTOPS] ?: "{}"
            try {
                val map = json.decodeFromString<Map<String, String>>(jsonStr)
                map[distroId]
            } catch (e: Exception) {
                null
            }
        }
    }
    
    /**
     * 保存某个发行版选择的桌面环境
     */
    suspend fun setLastSelectedDesktop(distroId: String, desktopName: String) {
        context.dataStore.edit { prefs ->
            val jsonStr = prefs[PreferenceKeys.SELECTED_DESKTOPS] ?: "{}"
            val map = try {
                json.decodeFromString<Map<String, String>>(jsonStr).toMutableMap()
            } catch (e: Exception) {
                mutableMapOf()
            }
            map[distroId] = desktopName
            prefs[PreferenceKeys.SELECTED_DESKTOPS] = json.encodeToString(map)
        }
    }

    /**
     * Get total disk usage for all distros
     */
    fun getTotalDiskUsage(): Long {
        val distrosDir = Config.getDistrosDir(context)
        return if (distrosDir.exists()) {
            distrosDir.walkTopDown().filter { it.isFile }.map { it.length() }.sum()
        } else {
            0L
        }
    }

    // Settings

    /**
     * Get Chinese support setting
     */
    fun getChineseSupportEnabled(): Flow<Boolean> {
        return context.dataStore.data.map { prefs ->
            prefs[PreferenceKeys.CHINESE_SUPPORT_ENABLED] ?: true
        }
    }

    /**
     * Set Chinese support setting
     */
    suspend fun setChineseSupportEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.CHINESE_SUPPORT_ENABLED] = enabled
        }
    }

    /**
     * Get GPU acceleration setting
     */
    fun getGpuAccelerationEnabled(): Flow<Boolean> {
        return context.dataStore.data.map { prefs ->
            prefs[PreferenceKeys.GPU_ACCELERATION_ENABLED] ?: true
        }
    }

    /**
     * Set GPU acceleration setting
     */
    suspend fun setGpuAccelerationEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.GPU_ACCELERATION_ENABLED] = enabled
        }
    }

    /**
     * Get background running setting
     */
    fun getBackgroundRunningEnabled(): Flow<Boolean> {
        return context.dataStore.data.map { prefs ->
            prefs[PreferenceKeys.BACKGROUND_RUNNING_ENABLED] ?: true
        }
    }

    /**
     * Set background running setting
     */
    suspend fun setBackgroundRunningEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.BACKGROUND_RUNNING_ENABLED] = enabled
        }
    }

    /**
     * Check if first launch setup is completed
     */
    fun isFirstLaunchCompleted(): Flow<Boolean> {
        return context.dataStore.data.map { prefs ->
            prefs[PreferenceKeys.FIRST_LAUNCH_COMPLETED] ?: false
        }
    }

    /**
     * Mark first launch as completed
     */
    suspend fun markFirstLaunchCompleted() {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.FIRST_LAUNCH_COMPLETED] = true
        }
    }

    /**
     * Get selected mirror source
     */
    fun getMirrorSourceId(): Flow<String> {
        return context.dataStore.data.map { prefs ->
            prefs[PreferenceKeys.MIRROR_SOURCE_ID] ?: MirrorSources.getDefault().id
        }
    }

    /**
     * Get selected mirror source object
     */
    fun getMirrorSource(): Flow<MirrorSource> {
        return getMirrorSourceId().map { id ->
            MirrorSources.getById(id) ?: MirrorSources.getDefault()
        }
    }

    /**
     * Set mirror source
     */
    suspend fun setMirrorSource(mirrorId: String) {
        context.dataStore.edit { prefs ->
            prefs[PreferenceKeys.MIRROR_SOURCE_ID] = mirrorId
        }
    }
}

/**
 * Installation info
 */
@kotlinx.serialization.Serializable
data class InstallInfo(
    val distro_id: String,
    val distro_name: String,
    val distro_version: String,
    val desktop: String,
    val installed_at: Long,
    val pocketlinux_version: Int
)
