package dev.pocketlinux.core

import android.content.Context
import android.content.SharedPreferences
import dev.pocketlinux.service.SessionTarget

/**
 * 会话状态持久化
 * 
 * 保存活跃会话的元数据，用于在应用被系统回收后恢复
 */
class SessionPersistence(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 保存当前活跃会话
     */
    fun saveActiveSession(
        distroId: String,
        systemId: String?,
        sessionType: String = SESSION_TYPE_CLI
    ) {
        prefs.edit()
            .putString(KEY_DISTRO_ID, distroId)
            .putString(KEY_SYSTEM_ID, systemId)
            .putString(KEY_SESSION_TYPE, sessionType)
            .putLong(KEY_START_TIME, System.currentTimeMillis())
            .putBoolean(KEY_HAS_SESSION, true)
            .apply()
    }

    /**
     * 清除已保存的会话
     */
    fun clearActiveSession() {
        prefs.edit()
            .putBoolean(KEY_HAS_SESSION, false)
            .remove(KEY_DISTRO_ID)
            .remove(KEY_SYSTEM_ID)
            .remove(KEY_SESSION_TYPE)
            .remove(KEY_START_TIME)
            .apply()
    }

    /**
     * 获取上次活跃的会话目标
     * 如果检测到未正常清除的会话记录，说明上次异常终止
     */
    fun getLastActiveSession(): SessionTarget? {
        if (!prefs.getBoolean(KEY_HAS_SESSION, false)) return null
        val distroId = prefs.getString(KEY_DISTRO_ID, null) ?: return null
        val systemId = prefs.getString(KEY_SYSTEM_ID, null)
        return SessionTarget(distroId, systemId)
    }

    /**
     * 获取上次会话类型
     */
    fun getLastSessionType(): String? {
        if (!prefs.getBoolean(KEY_HAS_SESSION, false)) return null
        return prefs.getString(KEY_SESSION_TYPE, null)
    }

    /**
     * 检查是否有未正常关闭的会话（异常终止）
     */
    fun hasUncleanSession(): Boolean {
        return prefs.getBoolean(KEY_HAS_SESSION, false)
    }

    companion object {
        private const val PREFS_NAME = "session_persistence"
        private const val KEY_HAS_SESSION = "has_session"
        private const val KEY_DISTRO_ID = "distro_id"
        private const val KEY_SYSTEM_ID = "system_id"
        private const val KEY_SESSION_TYPE = "session_type"
        private const val KEY_START_TIME = "start_time"

        const val SESSION_TYPE_CLI = "CLI"
        const val SESSION_TYPE_DESKTOP = "DESKTOP"
    }
}
