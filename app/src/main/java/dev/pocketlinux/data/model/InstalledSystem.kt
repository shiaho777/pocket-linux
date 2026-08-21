package dev.pocketlinux.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class InstalledSystem(
    val id: String = UUID.randomUUID().toString(),
    val distroId: String,
    val customName: String,
    val desktop: String,
    val installedAt: Long,
    val lastUsedAt: Long? = null,
    val hasShortcut: Boolean = false,
    val chineseSupportEnabled: Boolean = false,
    val gpuAccelerationEnabled: Boolean = false
) {

    fun getDistro(): Distro? = DistroCatalog.getById(distroId)

    fun getDesktopEnvironment(): DesktopEnvironment {
        return try {
            DesktopEnvironment.valueOf(desktop)
        } catch (e: Exception) {
            DesktopEnvironment.CLI
        }
    }

    fun getDisplayName(): String {
        return customName.ifBlank { getDistro()?.name ?: distroId }
    }
}
