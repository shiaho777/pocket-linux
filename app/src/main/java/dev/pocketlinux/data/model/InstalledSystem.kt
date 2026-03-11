package dev.pocketlinux.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * 已安装的系统实例
 * 
 * 一个发行版可以安装多个实例，每个实例有自己的名称和配置
 */
@Serializable
data class InstalledSystem(
    val id: String = UUID.randomUUID().toString(),
    val distroId: String,           // 发行版ID (ubuntu, debian, etc.)
    val customName: String,         // 用户自定义名称
    val desktop: String,            // 桌面环境名称 (DesktopEnvironment.name)
    val installedAt: Long,          // 安装时间戳
    val lastUsedAt: Long? = null,   // 最后使用时间戳
    val hasShortcut: Boolean = false, // 是否创建了桌面快捷方式
    val chineseSupportEnabled: Boolean = false, // 是否启用中文支持
    val gpuAccelerationEnabled: Boolean = false  // 是否启用GPU加速
) {
    /**
     * 获取对应的发行版信息
     */
    fun getDistro(): Distro? = DistroCatalog.getById(distroId)
    
    /**
     * 获取桌面环境
     */
    fun getDesktopEnvironment(): DesktopEnvironment {
        return try {
            DesktopEnvironment.valueOf(desktop)
        } catch (e: Exception) {
            DesktopEnvironment.CLI
        }
    }
    
    /**
     * 获取显示名称（优先自定义名称，否则使用发行版名称）
     */
    fun getDisplayName(): String {
        return customName.ifBlank { getDistro()?.name ?: distroId }
    }
}
