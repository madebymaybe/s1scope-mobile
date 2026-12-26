package com.s1scope.mobile.data

import android.content.Context
import com.olaha.protocol.RelayAuth
import com.s1scope.mobile.data.ble.BleUnlockAuth
import com.s1scope.mobile.data.ble.ProximityCounterRules
import com.s1scope.mobile.data.sync.BundledRelayKey
import com.s1scope.mobile.data.sync.Hex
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

    /**
     * True once a scooter has been paired at least once: the first-run setup
     * menu is shown only while this is false. Unpairing resets it.
     */
    fun isSetupComplete(): Boolean = prefs.getBoolean(KEY_SETUP_COMPLETE, false)

    fun setSetupComplete(complete: Boolean) {
        prefs.edit().putBoolean(KEY_SETUP_COMPLETE, complete).apply()
    }

    /**
     * Drops every credential that belongs to the scooter pairing: the LAN
     * host/key and the BLE secret (its counter is deliberately kept, so a
     * re-pair cannot look like a replay). History and the phone id stay.
     */
    fun clearPairing() {
        prefs.edit()
            .remove(KEY_HOST)
            .remove(KEY_API_KEY)
            .remove(KEY_BLE_SECRET_HEX)
            .putBoolean(KEY_SETUP_COMPLETE, false)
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

    /** Whether the home screen shows the full advanced telemetry details. */
    fun advancedDetailsEnabled(): Boolean =
        prefs.getBoolean(KEY_ADVANCED_DETAILS_ENABLED, false)

    fun setAdvancedDetailsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ADVANCED_DETAILS_ENABLED, enabled).apply()
    }

    /**
     * Epoch ms of the last phone-app update check (0 = never). The silent
     * startup check is throttled against this so launches do not hit the
     * release manifest on every cold start; a manual check always runs.
     */
    fun lastUpdateCheckAtMillis(): Long = prefs.getLong(KEY_LAST_UPDATE_CHECK_AT, 0L)

    fun setLastUpdateCheckAtMillis(atMillis: Long) {
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_AT, atMillis).apply()
    }

    /**
     * Fault names the user has permanently dismissed. Each fault is notified
     * once; a later new fault name is not covered by an earlier dismissal.
     */
    fun ignoredFaults(): Set<String> =
        prefs.getStringSet(KEY_IGNORED_FAULTS, emptySet())?.toSet() ?: emptySet()

    fun addIgnoredFaults(faults: Collection<String>): Set<String> {
        val additions = faults.map(String::trim).filter(String::isNotEmpty).toSet()
        if (additions.isEmpty()) return ignoredFaults()
        val updated = ignoredFaults() + additions
        prefs.edit().putStringSet(KEY_IGNORED_FAULTS, updated).apply()
        return updated
    }

    // --- BLE unlock (experimental) -------------------------------------------
    //
    // The 32-byte shared secret is stored as normalised lowercase hex, like
    // the scooter's `ble_secret_hex`. It is never logged anywhere (callers
    // log only provisioned/not-provisioned). The proximity counter is a
    // persisted Long that only ever increases: the scooter rejects any
    // counter <= the last one it accepted, so it must survive restarts and
    // must NOT be reset when the secret changes/clears (a reset would make
    // advertisements look stale until the counter passes the scooter again).

    /** The saved BLE secret as normalised lowercase hex, or "" when unset. */
    fun bleSecretHex(): String =
        (prefs.getString(KEY_BLE_SECRET_HEX, "") ?: "").trim().lowercase()

    /** The saved secret bytes, or null when unset/invalid (never logged). */
    fun bleSecretBytes(): ByteArray? = BleUnlockAuth.parseSecretHex(bleSecretHex())

    /** True when a valid 32-byte secret is saved. */
    fun hasBleSecret(): Boolean = bleSecretBytes() != null

    /**
     * Persists an already-validated secret. Normalises to trimmed lowercase
     * hex; an invalid value is stored as-is only if it parses — validation
     * is the caller's job ([BleUnlockAuth.parseSecretHex]) and this refuses
     * anything that does not parse, storing "" instead.
     */
    fun saveBleSecretHex(rawHex: String) {
        val parsed = BleUnlockAuth.parseSecretHex(rawHex)
        val stored = parsed?.let(BleUnlockAuth::formatSecretHex) ?: ""
        prefs.edit().putString(KEY_BLE_SECRET_HEX, stored).apply()
    }

    /** Removes the saved secret. The proximity counter is deliberately kept. */
    fun clearBleSecretHex() {
        prefs.edit().remove(KEY_BLE_SECRET_HEX).apply()
    }

    /** Last handed-out proximity counter (0 when none has been issued). */
    fun bleProximityCounter(): Long =
        prefs.getLong(KEY_BLE_PROXIMITY_COUNTER, 0L).coerceAtLeast(0L)

    /**
     * Atomically increments and persists the proximity counter, returning
     * the new value. Synchronized on a process-wide lock so concurrent
     * callers (ViewModel, service, multiple store instances) can never be
     * handed the same value; a synchronous `commit()` persists it before
     * the value is used in an advertisement, so a crash right after cannot
     * reuse it.
     */
    fun incrementBleProximityCounter(): Long = synchronized(COUNTER_LOCK) {
        val next = ProximityCounterRules.next(bleProximityCounter())
        prefs.edit().putLong(KEY_BLE_PROXIMITY_COUNTER, next).commit()
        next
    }

    /** Whether the user left "advertise for proximity unlock" on. */
    fun isBleProximityEnabled(): Boolean =
        prefs.getBoolean(KEY_BLE_PROXIMITY_ENABLED, false)

    fun setBleProximityEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BLE_PROXIMITY_ENABLED, enabled).apply()
    }

    // --- relay sync -------------------------------------------------------

    /**
     * Loads relay settings. The phone id is generated once (16 random bytes)
     * and persisted the first time this is called, so it survives restarts
     * even while sync stays disabled.
     */
    fun loadRelay(): RelaySyncConfig {
        // Resolve the bundled relay key/epoch (see BundledRelayKey) and
        // persist the resolution so a key rotation delivered by an app
        // update replaces an older stored pin exactly once.
        val storedPin = prefs.getString(KEY_RELAY_PUBLIC_KEY, "") ?: ""
        val storedEpoch = prefs.getInt(KEY_RELAY_KEY_EPOCH, 0)
        val (effectivePin, effectiveEpoch) = BundledRelayKey.effective(storedPin, storedEpoch)
        if (effectivePin != storedPin || effectiveEpoch != storedEpoch) {
            prefs.edit()
                .putString(KEY_RELAY_PUBLIC_KEY, effectivePin)
                .putInt(KEY_RELAY_KEY_EPOCH, effectiveEpoch)
                .apply()
        }
        return RelaySyncConfig(
            host = prefs.getString(KEY_RELAY_HOST, "") ?: "",
            port = prefs.getInt(KEY_RELAY_PORT, RelaySyncConfig.DEFAULT_PORT),
            tls = prefs.getBoolean(KEY_RELAY_TLS, false),
            enabled = prefs.getBoolean(KEY_RELAY_ENABLED, false),
            phoneIdHex = ensurePhoneId(),
            // Prefer-local defaults to true, including for installs that predate
            // the setting: the scooter's local sync server is the fast path and
            // the relay remains the fallback.
            preferLocalSync = prefs.getBoolean(KEY_PREFER_LOCAL_SYNC, true),
            relayPublicKeyHex = effectivePin,
            relayKeyEpoch = effectiveEpoch,
            scooterIdHex = prefs.getString(KEY_SCOOTER_ID_HEX, "") ?: "",
            scooterIdentityPublicKeyHex = prefs.getString(KEY_SCOOTER_IDENTITY_PUBLIC_KEY, "") ?: "",
        )
    }

    /**
     * Resolves a relay pin typed into the settings form against the bundled
     * key: an older stored epoch lets the bundled pin win (app-update
     * rotation); otherwise a valid typed override is kept at the stored
     * epoch. Returns the pin/epoch to persist and push to the scooter.
     */
    fun resolveRelayPublicKey(inputPinHex: String): Pair<String, Int> =
        BundledRelayKey.effective(
            inputPinHex,
            prefs.getInt(KEY_RELAY_KEY_EPOCH, 0),
        )

    fun saveRelay(config: RelaySyncConfig) {
        prefs.edit()
            .putString(KEY_RELAY_HOST, config.host)
            .putInt(KEY_RELAY_PORT, config.port)
            .putBoolean(KEY_RELAY_TLS, config.tls)
            .putBoolean(KEY_RELAY_ENABLED, config.enabled)
            .putString(KEY_PHONE_ID, config.phoneIdHex)
            .putBoolean(KEY_PREFER_LOCAL_SYNC, config.preferLocalSync)
            .putString(KEY_RELAY_PUBLIC_KEY, config.relayPublicKeyHex.trim().lowercase())
            .putInt(KEY_RELAY_KEY_EPOCH, config.relayKeyEpoch.coerceAtLeast(0))
            .putString(KEY_SCOOTER_ID_HEX, config.scooterIdHex.trim().lowercase())
            .putString(
                KEY_SCOOTER_IDENTITY_PUBLIC_KEY,
                config.scooterIdentityPublicKeyHex.trim().lowercase(),
            )
            .apply()
    }

    /**
     * Persists the scooter's routing identity learned from provisioning,
     * leaving the rest of the relay config untouched. No-op when either
     * value is missing/malformed (an older node does not return them).
     */
    fun saveScooterIdentity(scooterIdHex: String, publicKeyHex: String) {
        val id = scooterIdHex.trim().lowercase()
        val key = publicKeyHex.trim().lowercase()
        if (Hex.decode(id)?.size != 16 || Hex.decode(key)?.size != 32) return
        prefs.edit()
            .putString(KEY_SCOOTER_ID_HEX, id)
            .putString(KEY_SCOOTER_IDENTITY_PUBLIC_KEY, key)
            .apply()
    }

    /**
     * Persistent phone identity for relay stream proofs. Only the public key
     * is shown to users; this private key is never logged or copied to the UI.
     * Corrupt stored material fails closed instead of silently rebinding a new
     * identity at the relay (which uses bind-once registration).
     */
    fun relayIdentity(): RelayAuth.KeyPair = synchronized(RELAY_IDENTITY_LOCK) {
        val stored = prefs.getString(KEY_RELAY_IDENTITY_PRIVATE_KEY, null)
        if (stored != null) {
            val privateKey = if (KeystoreIdentityCipher.isWrapped(stored)) {
                try {
                    KeystoreIdentityCipher.unwrap(stored)
                } catch (error: Exception) {
                    throw IllegalStateException("Stored relay identity cannot be unwrapped", error)
                }
            } else {
                // Legacy plain-hex storage (pre-Keystore update): read once
                // and migrate to the wrapped form below.
                Hex.decode(stored)
                    ?: throw IllegalStateException("Stored relay identity is corrupt")
            }
            if (privateKey.size != RelayAuth.KEY_BYTES) {
                throw IllegalStateException("Stored relay identity has an invalid size")
            }
            if (!KeystoreIdentityCipher.isWrapped(stored)) {
                wrapAndPersistIdentity(privateKey)
            }
            return@synchronized RelayAuth.KeyPair(
                privateKey,
                RelayAuth.publicKeyOf(privateKey),
            )
        }
        val created = RelayAuth.generateKeyPair()
        wrapAndPersistIdentity(created.privateKey)
        created
    }

    /** Stores the identity private key wrapped by the Keystore (commit = durable). */
    private fun wrapAndPersistIdentity(privateKey: ByteArray) {
        val wrapped = KeystoreIdentityCipher.wrap(privateKey)
        check(
            prefs.edit()
                .putString(KEY_RELAY_IDENTITY_PRIVATE_KEY, wrapped)
                .commit(),
        ) { "Could not persist relay identity" }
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
        const val KEY_SETUP_COMPLETE = "setup_complete"

        const val KEY_RELAY_HOST = "relay_host"
        const val KEY_RELAY_PORT = "relay_port"
        const val KEY_RELAY_TLS = "relay_tls"
        const val KEY_RELAY_ENABLED = "relay_enabled"
        const val KEY_PREFER_LOCAL_SYNC = "prefer_local_sync"
        const val KEY_RELAY_PUBLIC_KEY = "relay_public_key_hex"
        const val KEY_RELAY_KEY_EPOCH = "relay_key_epoch"
        const val KEY_RELAY_IDENTITY_PRIVATE_KEY = "relay_identity_private_key_hex"
        const val KEY_SCOOTER_ID_HEX = "scooter_id_hex"
        const val KEY_SCOOTER_IDENTITY_PUBLIC_KEY = "scooter_identity_public_key_hex"
        const val KEY_PHONE_ID = "phone_id"
        const val KEY_RECORDING_ENABLED = "recording_enabled"
        const val KEY_PACK_CAPACITY_WH = "pack_capacity_wh"
        const val KEY_ADVANCED_DETAILS_ENABLED = "advanced_details_enabled"
        const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at_ms"
        const val KEY_IGNORED_FAULTS = "ignored_faults"
        const val KEY_BLE_SECRET_HEX = "ble_secret_hex"
        const val KEY_BLE_PROXIMITY_COUNTER = "ble_proximity_counter"
        const val KEY_BLE_PROXIMITY_ENABLED = "ble_proximity_enabled"

        /** Process-wide lock for the proximity counter read-modify-write. */
        val COUNTER_LOCK = Any()
        val RELAY_IDENTITY_LOCK = Any()
    }
}
