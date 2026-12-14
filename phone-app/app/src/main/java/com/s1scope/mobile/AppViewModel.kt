package com.s1scope.mobile

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.s1scope.mobile.data.ApiResult
import com.s1scope.mobile.data.ConnectionSettings
import com.s1scope.mobile.data.ConnectionSettingsRules
import com.s1scope.mobile.data.RideDatabase
import com.s1scope.mobile.data.RideRepository
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.ScooterApi
import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.data.SettingsStore
import com.s1scope.mobile.data.ValidationResult
import com.s1scope.mobile.data.discovery.AndroidScooterDiscovery
import com.s1scope.mobile.data.discovery.DiscoveredScooter
import com.s1scope.mobile.data.discovery.DiscoveryState
import com.s1scope.mobile.data.discovery.ScooterDiscovery
import com.s1scope.mobile.data.sync.RelaySyncClient
import com.s1scope.mobile.data.sync.RelaySyncConfig
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncRepository
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncedSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the connection form, the polling loop and the ride recorder.
 *
 * Reads are strictly read-only: the only calls made are GET /health,
 * GET /state and POST /pair.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsStore = SettingsStore(application)
    private val api = ScooterApi()
    private val database = RideDatabase(application)
    private val rides = RideRepository(database)

    // Relay sync. Disabled by default; the endpoint and phone id are persisted.
    @Volatile
    private var relayConfig: RelaySyncConfig = RelaySyncConfig()
    private val syncRepository = SyncRepository(database)
    private val relayClient = RelaySyncClient(syncRepository, config = { relayConfig })
    val syncStatus: StateFlow<SyncStatus> get() = relayClient.status

    // LAN discovery of the scooter's `_ola-telemetry._tcp` advert.
    private val discovery: ScooterDiscovery = AndroidScooterDiscovery(application)
    val discoveryState: StateFlow<DiscoveryState> get() = discovery.state

    // Connection form.
    var hostInput by mutableStateOf("")
    var portInput by mutableStateOf(ConnectionSettingsRules.DEFAULT_PORT.toString())
    var apiKeyInput by mutableStateOf("")
    var pairingCodeInput by mutableStateOf("")
    var usePairingCode by mutableStateOf(false)

    // Connection / live state.
    var isConnecting by mutableStateOf(false)
        private set
    var isConnected by mutableStateOf(false)
        private set
    var connectionError by mutableStateOf<String?>(null)
    var healthMessage by mutableStateOf<String?>(null)
        private set
    var isCheckingHealth by mutableStateOf(false)
        private set
    var scooterState by mutableStateOf<ScooterState?>(null)
        private set
    var lastPollAt by mutableStateOf<Long?>(null)
        private set
    var lastPollFailed by mutableStateOf(false)
        private set
    var activeHost by mutableStateOf("")
        private set
    var activePort by mutableIntStateOf(ConnectionSettingsRules.DEFAULT_PORT)
        private set

    // History.
    var rideSummaries by mutableStateOf<List<RideSummary>>(emptyList())
        private set
    var historyLoading by mutableStateOf(false)
        private set
    var selectedRide by mutableStateOf<RideSummary?>(null)
        private set
    var selectedRideSamples by mutableStateOf<List<RideSample>>(emptyList())
        private set
    var rideDetailLoading by mutableStateOf(false)
        private set

    // Relay sync form and history.
    var relayHostInput by mutableStateOf("")
    var relayPortInput by mutableStateOf(RelaySyncConfig.DEFAULT_PORT.toString())
    var relayTls by mutableStateOf(false)
    var relayEnabled by mutableStateOf(false)
    var relayPhoneId by mutableStateOf("")
        private set
    var relaySettingsError by mutableStateOf<String?>(null)
    var syncedSummaries by mutableStateOf<List<SyncedSummary>>(emptyList())
        private set
    var syncGaps by mutableStateOf<List<SyncGap>>(emptyList())
        private set

    private var pollJob: Job? = null
    private var rideId: Long? = null
    private var discoveryRetryJob: Job? = null

    init {
        val saved = settingsStore.load()
        hostInput = saved.host
        portInput = saved.port.toString()
        apiKeyInput = saved.apiKey

        val relay = settingsStore.loadRelay()
        relayConfig = relay
        relayHostInput = relay.host
        relayPortInput = relay.port.toString()
        relayTls = relay.tls
        relayEnabled = relay.enabled
        relayPhoneId = relay.phoneIdHex
        if (relay.enabled) relayClient.start(viewModelScope)
    }

    /** Starts the LAN search; the connection screen calls this while resumed. */
    fun startDiscovery() {
        discoveryRetryJob?.cancel()
        discoveryRetryJob = null
        discovery.start()
    }

    /** Stops the LAN search and releases its multicast lock. */
    fun stopDiscovery() {
        discoveryRetryJob?.cancel()
        discoveryRetryJob = null
        discovery.stop()
    }

    /**
     * Restarts after an NSD failure. NsdManager completes a stop
     * asynchronously, so the restart waits briefly instead of racing
     * FAILURE_ALREADY_ACTIVE.
     */
    fun retryDiscovery() {
        discoveryRetryJob?.cancel()
        discoveryRetryJob = viewModelScope.launch {
            discovery.stop()
            delay(500)
            discovery.start()
        }
    }

    /**
     * Fills the manual form from a discovered scooter. It deliberately does not
     * connect: the API key or pairing code is still needed.
     */
    fun useDiscoveredScooter(scooter: DiscoveredScooter) {
        hostInput = scooter.host
        portInput = scooter.port.toString()
        connectionError = null
        healthMessage = null
    }

    /** Unauthenticated reachability probe against GET /api/v1/health. */
    fun testConnection() {
        val host = ConnectionSettingsRules.normalizeHost(hostInput)
        val port = ConnectionSettingsRules.parsePort(portInput)
        if (host.isEmpty() || port == null) {
            connectionError = "Enter a valid host and port first."
            return
        }
        viewModelScope.launch {
            isCheckingHealth = true
            connectionError = null
            healthMessage = null
            when (val result = withContext(Dispatchers.IO) { api.health(host, port) }) {
                is ApiResult.Success -> healthMessage = if (result.value.connected) {
                    "Scooter API reachable; vehicle link is up."
                } else {
                    "Scooter API reachable; vehicle link is down (scooter may be asleep)."
                }
                is ApiResult.HttpError -> connectionError = result.userMessage
                is ApiResult.NetworkError -> connectionError = result.message
            }
            isCheckingHealth = false
        }
    }

    fun connect() {
        healthMessage = null
        val validation = ConnectionSettingsRules.validate(hostInput, portInput, apiKeyInput)
        if (validation is ValidationResult.Invalid) {
            connectionError = validation.message
            return
        }
        val host = ConnectionSettingsRules.normalizeHost(hostInput)
        val port = ConnectionSettingsRules.parsePort(portInput) ?: return
        val key = ConnectionSettingsRules.normalizeApiKey(apiKeyInput)
        hostInput = host
        portInput = port.toString()
        apiKeyInput = key
        settingsStore.save(ConnectionSettings(host, port, key))
        connectWithKey(host, port, key)
    }

    fun pairAndConnect() {
        healthMessage = null
        val validation =
            ConnectionSettingsRules.validatePairing(hostInput, portInput, pairingCodeInput)
        if (validation is ValidationResult.Invalid) {
            connectionError = validation.message
            return
        }
        val host = ConnectionSettingsRules.normalizeHost(hostInput)
        val port = ConnectionSettingsRules.parsePort(portInput) ?: return
        val code = pairingCodeInput.trim()
        viewModelScope.launch {
            isConnecting = true
            connectionError = null
            val pairResult = withContext(Dispatchers.IO) { api.pair(host, port, code) }
            when (pairResult) {
                is ApiResult.Success -> {
                    val key = pairResult.value
                    apiKeyInput = key
                    hostInput = host
                    portInput = port.toString()
                    pairingCodeInput = ""
                    usePairingCode = false
                    settingsStore.save(ConnectionSettings(host, port, key))
                    val stateResult = withContext(Dispatchers.IO) { api.state(host, port, key) }
                    when (stateResult) {
                        is ApiResult.Success -> applyConnected(host, port, stateResult.value)
                        is ApiResult.HttpError -> connectionError = stateResult.userMessage
                        is ApiResult.NetworkError -> connectionError = stateResult.message
                    }
                }
                is ApiResult.HttpError -> connectionError = pairResult.userMessage
                is ApiResult.NetworkError -> connectionError = pairResult.message
            }
            isConnecting = false
        }
    }

    private fun connectWithKey(host: String, port: Int, key: String) {
        viewModelScope.launch {
            isConnecting = true
            connectionError = null
            when (val result = withContext(Dispatchers.IO) { api.state(host, port, key) }) {
                is ApiResult.Success -> applyConnected(host, port, result.value)
                is ApiResult.HttpError -> connectionError = result.userMessage
                is ApiResult.NetworkError -> connectionError = result.message
            }
            isConnecting = false
        }
    }

    private fun applyConnected(host: String, port: Int, state: ScooterState) {
        activeHost = host
        activePort = port
        scooterState = state
        lastPollAt = System.currentTimeMillis()
        lastPollFailed = false
        isConnected = true
    }

    /** Starts the ~2 s polling loop; safe to call repeatedly. */
    fun startPolling() {
        if (pollJob != null || !isConnected) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                pollOnce()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /** Stops polling and closes the current ride row. */
    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        val ride = rideId
        rideId = null
        if (ride != null) {
            viewModelScope.launch { rides.finishRide(ride) }
        }
    }

    fun disconnect() {
        stopPolling()
        isConnected = false
        scooterState = null
        lastPollAt = null
        lastPollFailed = false
        connectionError = null
    }

    private suspend fun pollOnce() {
        val result =
            withContext(Dispatchers.IO) { api.state(activeHost, activePort, apiKeyInput) }
        when (result) {
            is ApiResult.Success -> {
                scooterState = result.value
                lastPollAt = System.currentTimeMillis()
                lastPollFailed = false
                connectionError = null
                recordSample(result.value)
            }
            is ApiResult.HttpError -> {
                lastPollFailed = true
                connectionError = result.userMessage
                if (result.status == 401) {
                    isConnected = false
                    stopPolling()
                }
            }
            is ApiResult.NetworkError -> {
                lastPollFailed = true
                connectionError = result.message
            }
        }
    }

    private suspend fun recordSample(state: ScooterState) {
        val id = rideId ?: rides.startRide(activeHost).also { rideId = it }
        rides.appendSample(id, state)
    }

    /** Validates, persists and applies the relay form; restarts the client. */
    fun saveRelaySettings() {
        val host = relayHostInput.trim()
        val port = relayPortInput.trim().toIntOrNull()
        if (host.isEmpty()) {
            relaySettingsError = "Relay host is required."
            return
        }
        if (port == null || port !in 1..65535) {
            relaySettingsError = "Port must be a number between 1 and 65535."
            return
        }
        relayHostInput = host
        relayPortInput = port.toString()
        relaySettingsError = null
        val config = RelaySyncConfig(
            host = host,
            port = port,
            tls = relayTls,
            enabled = relayEnabled,
            phoneIdHex = relayPhoneId,
        )
        relayConfig = config
        settingsStore.saveRelay(config)
        relayClient.stop()
        if (config.enabled && !relayClient.start(viewModelScope)) {
            relaySettingsError = "Relay sync is not configured."
        }
    }

    fun loadSyncHistory() {
        viewModelScope.launch {
            syncGaps = syncRepository.gapsOnIo()
            syncedSummaries = syncRepository.summariesOnIo()
        }
    }

    fun loadHistory() {
        viewModelScope.launch {
            historyLoading = true
            rideSummaries = rides.rides()
            syncedSummaries = syncRepository.summariesOnIo()
            syncGaps = syncRepository.gapsOnIo()
            historyLoading = false
        }
    }

    fun openRide(ride: RideSummary) {
        selectedRide = ride
        selectedRideSamples = emptyList()
        viewModelScope.launch {
            rideDetailLoading = true
            selectedRideSamples = rides.samples(ride.id)
            rideDetailLoading = false
        }
    }

    fun closeRideDetail() {
        selectedRide = null
        selectedRideSamples = emptyList()
    }

    override fun onCleared() {
        discovery.stop()
        relayClient.stop()
        pollJob?.cancel()
        val ride = rideId
        if (ride != null) {
            // Best effort: finish the ride row if the ViewModel dies while a
            // ride is still open. This is a single indexed UPDATE.
            runCatching { database.closeRide(ride, System.currentTimeMillis()) }
        }
        database.close()
    }

    private companion object {
        const val POLL_INTERVAL_MS = 2_000L
    }
}
