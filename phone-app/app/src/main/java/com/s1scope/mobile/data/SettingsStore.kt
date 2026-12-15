package com.s1scope.mobile.data

import android.content.Context
import com.s1scope.mobile.data.sync.PhoneId
import com.s1scope.mobile.data.sync.RelaySyncConfig

/** Small SharedPreferences wrapper for the connection form and relay sync. */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("s1scope_connection", Context.MODE_PRIVATE)

    fun load(): ConnectionSettings = ConnectionSettings(
        host = prefs.getString(KEY_HOST, "") ?: "",
        port = prefs.getInt(KEY_PORT, ConnectionSettingsRules.DEFAULT_PORT),
        apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
    )

    fun save(settings: ConnectionSettings) {
        prefs.edit()
            .putString(KEY_HOST, settings.host)
            .putInt(KEY_PORT, settings.port)
            .putString(KEY_API_KEY, settings.apiKey)
            .apply()
    }

    // --- session-left-enabled flag ----------------------------------------

    /**
     * True when the previous LAN session was left enabled (set whenever a
     * polling session starts, cleared only by an explicit disconnect).
     * Persisted so auto-connect on the next cold start — and a service
     * restarted by the system after a process death — can rebuild the
     * session from the saved connection. It does *not* keep a foreground
     * service running: that service exists only during an active local
     * ride, and idle rides come from the scooter cache via sync.
     */
    fun isRecordingEnabled(): Boolean = prefs.getBoolean(KEY_RECORDING_ENABLED, false)

    fun setRecordingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RECORDING_ENABLED, enabled).apply()
    }

    // --- scooter -----------------------------------------------------------

    /**
     * Pack capacity in Wh, used only to convert ride efficiency from %/km to
     * Wh/km. Null (unset) by default: the BMS does not report a reliable
     * capacity, so the user must supply it.
     */
    fun packCapacityWh(): Double? =
        prefs.getString(KEY_PACK_CAPACITY_WH, null)?.toDoubleOrNull()?.takeIf { it > 0.0 }

    fun savePackCapacityWh(value: Double?) {
        prefs.edit().apply {
            if (value == null) remove(KEY_PACK_CAPACITY_WH)
            else putString(KEY_PACK_CAPACITY_WH, value.toString())
        }.apply()
    }

    // --- relay sync -------------------------------------------------------

    /**
     * Loads relay settings. The phone id is generated once (16 random bytes)
     * and persisted the first time this is called, so it survives restarts
     * even while sync stays disabled.
     */
    fun loadRelay(): RelaySyncConfig = RelaySyncConfig(
        host = prefs.getString(KEY_RELAY_HOST, "") ?: "",
        port = prefs.getInt(KEY_RELAY_PORT, RelaySyncConfig.DEFAULT_PORT),
        tls = prefs.getBoolean(KEY_RELAY_TLS, false),
        enabled = prefs.getBoolean(KEY_RELAY_ENABLED, false),
        phoneIdHex = ensurePhoneId(),
        // Prefer-local defaults to true, including for installs that predate
        // the setting: the scooter's local sync server is the fast path and
        // the relay remains the fallback.
        preferLocalSync = prefs.getBoolean(KEY_PREFER_LOCAL_SYNC, true),
    )

    fun saveRelay(config: RelaySyncConfig) {
        prefs.edit()
            .putString(KEY_RELAY_HOST, config.host)
            .putInt(KEY_RELAY_PORT, config.port)
            .putBoolean(KEY_RELAY_TLS, config.tls)
            .putBoolean(KEY_RELAY_ENABLED, config.enabled)
            .putString(KEY_PHONE_ID, config.phoneIdHex)
            .putBoolean(KEY_PREFER_LOCAL_SYNC, config.preferLocalSync)
            .apply()
    }

    private fun ensurePhoneId(): String {
        val existing = prefs.getString(KEY_PHONE_ID, null)
        if (existing != null && PhoneId.fromHex(existing) != null) return existing
        val generated = PhoneId.newRandomHex()
        prefs.edit().putString(KEY_PHONE_ID, generated).apply()
        return generated
    }

    private companion object {
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val KEY_API_KEY = "api_key"

        const val KEY_RELAY_HOST = "relay_host"
        const val KEY_RELAY_PORT = "relay_port"
        const val KEY_RELAY_TLS = "relay_tls"
        const val KEY_RELAY_ENABLED = "relay_enabled"
        const val KEY_PREFER_LOCAL_SYNC = "prefer_local_sync"
        const val KEY_PHONE_ID = "phone_id"
        const val KEY_RECORDING_ENABLED = "recording_enabled"
        const val KEY_PACK_CAPACITY_WH = "pack_capacity_wh"
    }
}
