package com.s1scope.mobile.data.sync

/** Which door a sync session talks through. */
enum class SyncTransportKind(val label: String) {
    LOCAL_SCOOTER("Local scooter"),
    RELAY("Relay"),
}

/**
 * One concrete `PhoneRelay.Connect` endpoint the phone can dial.
 *
 * The scooter node serves the same sync service locally as the VPS relay, but
 * the local endpoint requires the HA API key in `x-api-key` gRPC metadata.
 * [apiKey] is therefore set only for [SyncTransportKind.LOCAL_SCOOTER]; relay
 * endpoints always carry no key. The key is never part of [displayLabel] and
 * [toString] redacts it, so an endpoint can be logged safely.
 *
 * Equality includes the API key on purpose: a rotated key produces a different
 * endpoint, so a previously demoted endpoint is retried with the new key.
 */
data class SyncEndpoint(
    val kind: SyncTransportKind,
    val host: String,
    val port: Int,
    val tls: Boolean,
    val apiKey: String? = null,
) {
    val label: String get() = kind.label

    /** User-facing endpoint, e.g. `Local scooter · 192.168.29.93:50052`. Never contains the API key. */
    fun displayLabel(): String = "$label · $host:$port"

    fun hasApiKey(): Boolean = !apiKey.isNullOrBlank()

    override fun toString(): String =
        "SyncEndpoint(kind=$kind, host=$host, port=$port, tls=$tls, " +
            "apiKey=${if (hasApiKey()) "<redacted>" else "<none>"})"

    companion object {
        /** Port the scooter node serves its local sync server on. */
        const val LOCAL_SYNC_PORT = 50052

        /** gRPC metadata key the local scooter endpoint requires. */
        const val API_KEY_HEADER = "x-api-key"

        /** Relay candidate, or null while the relay settings are disabled/unconfigured. */
        fun relay(config: RelaySyncConfig): SyncEndpoint? {
            if (!config.isConfigured()) return null
            val host = config.host.trim()
            if (host.isEmpty() || config.port !in 1..65535) return null
            // The relay endpoint never carries the scooter API key.
            return SyncEndpoint(SyncTransportKind.RELAY, host, config.port, config.tls, apiKey = null)
        }

        /**
         * Local scooter candidate, or null when no host or no API key is saved.
         *
         * [discoveredHost] (mDNS) wins over [savedLanHost]: a DHCP lease change
         * is picked up without waiting for the user to re-save the LAN settings.
         * The port is the scooter's local sync port, not the HTTP API port.
         */
        fun local(
            discoveredHost: String?,
            savedLanHost: String?,
            apiKey: String?,
            port: Int = LOCAL_SYNC_PORT,
            tls: Boolean = false,
        ): SyncEndpoint? {
            val host = normalizeHost(discoveredHost) ?: normalizeHost(savedLanHost) ?: return null
            val key = apiKey?.trim().orEmpty()
            if (key.isEmpty()) return null
            val localPort = port.takeIf { it in 1..65535 } ?: LOCAL_SYNC_PORT
            return SyncEndpoint(SyncTransportKind.LOCAL_SCOOTER, host, localPort, tls, apiKey = key)
        }

        /**
         * Trimming plus the connection form's host rules (the port lives in its
         * own field, so a colon means malformed input). Kept local so this file
         * stays free of Android types and unit-testable on the JVM.
         */
        private fun normalizeHost(raw: String?): String? {
            val host = raw?.trim()?.trimEnd('.') ?: return null
            return host.takeIf {
                it.isNotEmpty() && it.none(Char::isWhitespace) && !it.contains(':')
            }
        }
    }
}

/**
 * Everything endpoint selection needs for one attempt: the persisted relay
 * settings (which also carry the prefer-local flag) plus the saved LAN
 * connection and the latest mDNS discovery result.
 *
 * Built fresh by the app layer for every attempt, so a re-saved LAN host/key
 * or a discovery update is visible to the next selection without restarting
 * the sync client.
 */
data class SyncEndpointInputs(
    val relay: RelaySyncConfig,
    val discoveredLocalHost: String? = null,
    val savedLanHost: String? = null,
    val savedApiKey: String? = null,
    val localPort: Int = SyncEndpoint.LOCAL_SYNC_PORT,
    val localTls: Boolean = false,
) {
    /** The persisted "prefer local sync" setting (defaults to true). */
    val preferLocalSync: Boolean get() = relay.preferLocalSync

    fun localCandidate(): SyncEndpoint? = SyncEndpoint.local(
        discoveredHost = discoveredLocalHost,
        savedLanHost = savedLanHost,
        apiKey = savedApiKey,
        port = localPort,
        tls = localTls,
    )

    fun relayCandidate(): SyncEndpoint? = SyncEndpoint.relay(relay)
}

/**
 * Pure endpoint selection policy: candidate ordering and stickiness, with no
 * Android or coroutine dependencies so the whole matrix is JVM-testable.
 *
 * Preference order is local scooter first (when enabled and a candidate
 * exists), then the configured relay. The node pauses its relay uploads while
 * a local phone is connected, so preferring local is both faster and safe.
 * A [sticky] endpoint that is still a candidate and not [excluded] wins over
 * the preference order until its session disconnects.
 */
object SyncEndpointPolicy {

    /** Ordered candidates for [inputs]: local first when preferred, then relay. */
    fun candidates(inputs: SyncEndpointInputs): List<SyncEndpoint> {
        val local = if (inputs.preferLocalSync) inputs.localCandidate() else null
        val relay = inputs.relayCandidate()
        return listOfNotNull(local, relay)
    }

    /**
     * Picks the next endpoint: the sticky one while it remains a candidate,
     * otherwise the first candidate that has not been excluded this round.
     */
    fun select(
        inputs: SyncEndpointInputs,
        sticky: SyncEndpoint?,
        excluded: Set<SyncEndpoint>,
    ): SyncEndpoint? {
        val available = candidates(inputs)
        if (sticky != null && sticky in available && sticky !in excluded) return sticky
        return available.firstOrNull { it !in excluded }
    }
}

/**
 * Stateful wrapper the reconnect loop drives across attempts.
 *
 * Stickiness: once a session authenticates on an endpoint, that endpoint is
 * sticky. Selection keeps returning it (even if discovery or preference
 * inputs change) until the session disconnects, so transports cannot
 * oscillate mid-session.
 *
 * Fallback memory: an endpoint that fails before authenticating (unreachable,
 * local sync disabled on the scooter, or an auth/config rejection by that
 * endpoint) is demoted into the unavailable set, and selection falls through
 * to the next candidate. Demotions last until a re-evaluation trigger
 * (network change or discovery update, via [onReevaluation]) or until every
 * candidate has been demoted and the loop resets the round ([resetUnavailable])
 * after a backoff. An authenticated session that later fails transiently is
 * not demoted: it was proven to work, so it is retried first.
 *
 * All methods are synchronized because the loop and the discovery-update
 * collector touch the selector from different coroutines.
 */
class SyncEndpointSelector {

    private var sticky: SyncEndpoint? = null
    private val unavailable = mutableSetOf<SyncEndpoint>()

    /** Next endpoint to try, or null when every candidate is demoted/unavailable. */
    @Synchronized
    fun select(inputs: SyncEndpointInputs): SyncEndpoint? =
        SyncEndpointPolicy.select(inputs, sticky, unavailable.toSet())

    /** The session authenticated on [endpoint]: stick to it and un-demote it. */
    @Synchronized
    fun onAuthenticated(endpoint: SyncEndpoint) {
        sticky = endpoint
        unavailable.remove(endpoint)
    }

    /** The session on [endpoint] ended: stickiness expires, demotions are kept. */
    @Synchronized
    fun onDisconnected(endpoint: SyncEndpoint) {
        if (sticky == endpoint) sticky = null
    }

    /**
     * [endpoint] failed before authenticating (or was terminally rejected by
     * that endpoint): demote it so the next selection falls back, and drop
     * any stickiness pointing at it.
     */
    @Synchronized
    fun onPreAuthFailure(endpoint: SyncEndpoint) {
        if (sticky == endpoint) sticky = null
        unavailable += endpoint
    }

    /**
     * Network change or discovery update: forget demotions so the preference
     * order is re-evaluated. An authenticated sticky session is unaffected
     * (selection is only re-run after it disconnects).
     */
    @Synchronized
    fun onReevaluation() {
        unavailable.clear()
    }

    /** Every candidate was demoted this round; start a fresh round after backoff. */
    @Synchronized
    fun resetUnavailable() {
        unavailable.clear()
    }

    @Synchronized
    fun isSticky(endpoint: SyncEndpoint): Boolean = sticky == endpoint

    @Synchronized
    fun unavailableEndpoints(): Set<SyncEndpoint> = unavailable.toSet()
}
