package dev.pocketlinux.core

import android.content.Context
import android.content.SharedPreferences
import dev.pocketlinux.service.SessionTarget

class SessionPersistence(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    fun clearActiveSession() {
        prefs.edit()
            .putBoolean(KEY_HAS_SESSION, false)
            .remove(KEY_DISTRO_ID)
            .remove(KEY_SYSTEM_ID)
            .remove(KEY_SESSION_TYPE)
            .remove(KEY_START_TIME)
            .apply()
    }

    fun getLastActiveSession(): SessionTarget? {
        if (!prefs.getBoolean(KEY_HAS_SESSION, false)) return null
        val distroId = prefs.getString(KEY_DISTRO_ID, null) ?: return null
        val systemId = prefs.getString(KEY_SYSTEM_ID, null)
        return SessionTarget(distroId, systemId)
    }

    fun getLastSessionType(): String? {
        if (!prefs.getBoolean(KEY_HAS_SESSION, false)) return null
        return prefs.getString(KEY_SESSION_TYPE, null)
    }

    fun hasUncleanSession(): Boolean {
        return prefs.getBoolean(KEY_HAS_SESSION, false)
    }

    fun saveCheckpoint(
        bridgeHealthStates: Map<String, String>,
        sessionUptimeMs: Long
    ) {
        val json = bridgeHealthStates.entries.joinToString(",") { (k, v) ->
            "\"$k\":\"$v\""
        }
        prefs.edit()
            .putString(KEY_BRIDGE_HEALTH, "{$json}")
            .putLong(KEY_SESSION_UPTIME, sessionUptimeMs)
            .putLong(KEY_LAST_CHECKPOINT, System.currentTimeMillis())
            .apply()
    }

    fun getLastCheckpoint(): CheckpointData? {
        val timestamp = prefs.getLong(KEY_LAST_CHECKPOINT, 0)
        if (timestamp == 0L) return null

        val healthJson = prefs.getString(KEY_BRIDGE_HEALTH, null)
        val healthMap = healthJson?.let { parseSimpleJsonMap(it) } ?: emptyMap()
        val uptime = prefs.getLong(KEY_SESSION_UPTIME, 0)

        return CheckpointData(
            bridgeHealthStates = healthMap,
            sessionUptimeMs = uptime,
            timestampMs = timestamp
        )
    }

    private fun parseSimpleJsonMap(json: String): Map<String, String> {
        val inner = json.trim().removePrefix("{").removeSuffix("}")
        if (inner.isBlank()) return emptyMap()
        return inner.split(",").mapNotNull { pair ->
            val parts = pair.split(":", limit = 2)
            if (parts.size == 2) {
                val key = parts[0].trim().removeSurrounding("\"")
                val value = parts[1].trim().removeSurrounding("\"")
                key to value
            } else null
        }.toMap()
    }

    data class CheckpointData(
        val bridgeHealthStates: Map<String, String>,
        val sessionUptimeMs: Long,
        val timestampMs: Long
    )

    companion object {
        private const val PREFS_NAME = "session_persistence"
        private const val KEY_HAS_SESSION = "has_session"
        private const val KEY_DISTRO_ID = "distro_id"
        private const val KEY_SYSTEM_ID = "system_id"
        private const val KEY_SESSION_TYPE = "session_type"
        private const val KEY_START_TIME = "start_time"
        private const val KEY_BRIDGE_HEALTH = "bridge_health"
        private const val KEY_SESSION_UPTIME = "session_uptime"
        private const val KEY_LAST_CHECKPOINT = "last_checkpoint"

        const val SESSION_TYPE_CLI = "CLI"
        const val SESSION_TYPE_DESKTOP = "DESKTOP"
    }
}
