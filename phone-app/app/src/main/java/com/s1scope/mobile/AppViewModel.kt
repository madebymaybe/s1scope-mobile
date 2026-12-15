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
import com.s1scope.mobile.data.PackCapacityResult
import com.s1scope.mobile.data.PackCapacityRules
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.RideSummaryStats
import com.s1scope.mobile.data.ScooterApi
import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.data.SettingsStore
import com.s1scope.mobile.data.ValidationResult
import com.s1scope.mobile.data.discovery.AndroidScooterDiscovery
import com.s1scope.mobile.data.discovery.DiscoveredScooter
import com.s1scope.mobile.data.discovery.DiscoveryState
import com.s1scope.mobile.data.discovery.ScooterDiscovery
import com.s1scope.mobile.data.sync.AndroidNetworkMonitor
import com.s1scope.mobile.data.sync.RelaySyncClient
import com.s1scope.mobile.data.sync.RelaySyncConfig
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncRepository
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncedHistoryPaging
import com.s1scope.mobile.data.sync.SyncedRideGroup
import com.s1scope.mobile.data.sync.SyncedRideSegmenter
import com.s1scope.mobile.data.sync.SyncedSummary
import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.log.LogMasking
import com.s1scope.mobile.service.RideRecordingService
import com.s1scope.mobile.service.RideSessionController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the connection form and mirrors the process-wide
 * [RideSessionController] (polling + ride recording) into Compose state.
 *
 * Reads are strictly read-only: the only calls made are GET /health,
 * GET /state and POST /pair.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsStore = SettingsStore(application)
    private val api = ScooterApi()
    private val controller = RideSessionController.get(application)
    private val rides = controller.repository

    // Relay sync. Disabled by default; the endpoint and phone id are persisted.
    @Volatile
    private var relayConfig: RelaySyncConfig = RelaySyncConfig()
    private val syncRepository = SyncRepository(controller.database)
    // A default-network change (Wi-Fi <-> mobile data) makes the client close the
    // current stream before reconnecting instead of leaving a stale one open.
    private val relayClient = RelaySyncClient(
        syncRepository,
        config = { relayConfig },
        networkMonitor = AndroidNetworkMonitor(application),
    )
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

    // Connection / live state (mirrored from the controller).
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

    // Live ride state (the service records it even while this screen is gone).
    var rideActive by mutableStateOf(false)
        private set
    var rideId by mutableStateOf<Long?>(null)
        private set
    var rideSampleCount by mutableStateOf(0)
        private set
    var rideDistanceKm by mutableStateOf(0.0)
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
    var selectedRideStats by mutableStateOf<RideSummaryStats?>(null)
        private set
    var rideDetailLoading by mutableStateOf(false)
        private set

    // Ride efficiency. The pack capacity is a user setting because the BMS
    // does not report a reliable one; without it only %/km is shown.
    var packCapacityWh by mutableStateOf<Double?>(null)
        private set
    var packCapacityWhInput by mutableStateOf("")
        private set
    var packCapacityError by mutableStateOf<String?>(null)
        private set

    /** Inline confirmation after a save/clear; cleared as soon as the field changes. */
    var packCapacityMessage by mutableStateOf<String?>(null)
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

    // Synced history detail (one scooter, segmented into ride-like groups).
    var selectedSyncedSummary by mutableStateOf<SyncedSummary?>(null)
        private set
    var syncedGroups by mutableStateOf<List<SyncedRideGroup>>(emptyList())
        private set
    var syncedTrailingGaps by mutableStateOf<List<SyncGap>>(emptyList())
        private set
    var syncedDetailLoading by mutableStateOf(false)
        private set
    var syncedDetailLoadedRecords by mutableIntStateOf(0)
        private set
    var syncedDetailTotalRecords by mutableIntStateOf(0)
        private set

    /** True when the record ceiling was reached before the whole backlog was read. */
    val syncedDetailTruncated: Boolean
        get() = syncedDetailLoadedRecords < syncedDetailTotalRecords

    private var discoveryRetryJob: Job? = null
    private var syncedDetailJob: Job? = null

    init {
        val saved = settingsStore.load()
        hostInput = saved.host
        portInput = saved.port.toString()
        apiKeyInput = saved.apiKey

        packCapacityWh = settingsStore.packCapacityWh()
        packCapacityWhInput = packCapacityWh?.let(PackCapacityRules::format) ?: ""

        val relay = settingsStore.loadRelay()
        relayConfig = relay
        relayHostInput = relay.host
        relayPortInput = relay.port.toString()
        relayTls = relay.tls
        relayEnabled = relay.enabled
        relayPhoneId = relay.phoneIdHex
        if (relay.enabled) relayClient.start(viewModelScope)

        // Mirror the service's state so the live screen, the notification and
        // history all describe the same ride.
        viewModelScope.launch {
            controller.state.collect { state ->
                isConnected = state.connected
                scooterState = state.scooterState
                lastPollAt = state.lastPollAt
                lastPollFailed = state.lastPollFailed
                activeHost = state.host
                if (state.port > 0) activePort = state.port
                rideActive = state.recording
                rideId = state.rideId
                rideSampleCount = state.rideSampleCount
                rideDistanceKm = state.rideDistanceKm
                when {
                    state.error != null -> connectionError = state.error
                    state.connected -> connectionError = null
                }
            }
        }

        // A ride can end while the app is in the background; refresh history
        // as soon as the row is closed.
        viewModelScope.launch {
            controller.ridesChanged.collect { loadHistory() }
        }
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
            AppLog.i(TAG_CONNECT, "health probe host=$host port=$port")
            when (val result = withContext(Dispatchers.IO) { api.health(host, port) }) {
                is ApiResult.Success -> healthMessage = if (result.value.connected) {
                    "Scooter API reachable; vehicle link is up."
                } else {
                    "Scooter API reachable; vehicle link is down (scooter may be asleep)."
                }
                is ApiResult.HttpError -> connectionError = result.userMessage
                is ApiResult.NetworkError -> connectionError = result.message
            }
            AppLog.i(
                TAG_CONNECT,
                "health probe result: ${healthMessage ?: connectionError ?: "unknown"}",
            )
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
        AppLog.i(
            TAG_CONNECT,
            "connect attempt host=$host port=$port api_key=${LogMasking.maskApiKey(key)}",
        )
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
        AppLog.i(
            TAG_CONNECT,
            "pair attempt host=$host port=$port code=${LogMasking.maskPairingCode(code)}",
        )
        viewModelScope.launch {
            isConnecting = true
            connectionError = null
            val pairResult = withContext(Dispatchers.IO) { api.pair(host, port, code) }
            when (pairResult) {
                is ApiResult.Success -> {
                    val key = pairResult.value
                    AppLog.i(
                        TAG_CONNECT,
                        "pair success api_key=${LogMasking.maskApiKey(key)}",
                    )
                    apiKeyInput = key
                    hostInput = host
                    portInput = port.toString()
                    pairingCodeInput = ""
                    usePairingCode = false
                    settingsStore.save(ConnectionSettings(host, port, key))
                    val stateResult = withContext(Dispatchers.IO) { api.state(host, port, key) }
                    when (stateResult) {
                        is ApiResult.Success -> applyConnected(host, port, key, stateResult.value)
                        is ApiResult.HttpError -> connectionError = stateResult.userMessage
                        is ApiResult.NetworkError -> connectionError = stateResult.message
                    }
                }
                is ApiResult.HttpError -> {
                    AppLog.w(
                        TAG_CONNECT,
                        "pair http ${pairResult.status}: " +
                            LogMasking.redact(
                                LogMasking.detail(pairResult.detail),
                                code,
                            ),
                    )
                    connectionError = pairResult.userMessage
                }
                is ApiResult.NetworkError -> {
                    AppLog.w(TAG_CONNECT, "pair network error: ${pairResult.message}")
                    connectionError = pairResult.message
                }
            }
            AppLog.i(
                TAG_CONNECT,
                "pair finished: " +
                    LogMasking.redact(connectionError ?: "connected", code),
            )
            isConnecting = false
        }
    }

    private fun connectWithKey(host: String, port: Int, key: String) {
        viewModelScope.launch {
            isConnecting = true
            connectionError = null
            when (val result = withContext(Dispatchers.IO) { api.state(host, port, key) }) {
                is ApiResult.Success -> applyConnected(host, port, key, result.value)
                is ApiResult.HttpError -> {
                    AppLog.w(
                        TAG_CONNECT,
                        "connect http ${result.status}: ${LogMasking.detail(result.detail)}",
                    )
                    connectionError = result.userMessage
                }
                is ApiResult.NetworkError -> {
                    AppLog.w(TAG_CONNECT, "connect network error: ${result.message}")
                    connectionError = result.message
                }
            }
            isConnecting = false
        }
    }

    private fun applyConnected(host: String, port: Int, key: String, state: ScooterState) {
        AppLog.i(
            TAG_CONNECT,
            "connected host=$host port=$port vehicleState=${state.vehicleState} " +
                "speed=${state.speedKmh} odometer=${state.odometerKm}",
        )
        // The controller polls from now on; the foreground service keeps the
        // process alive when this screen goes away.
        controller.startSession(host, port, key, state)
        RideRecordingService.ensure(getApplication())
    }

    /** Re-arms the recording service when the live screen resumes. */
    fun startPolling() {
        if (!controller.state.value.connected) return
        RideRecordingService.ensure(getApplication())
    }

    fun disconnect() {
        controller.disconnect()
        healthMessage = null
        connectionError = null
    }

    /** Ends the current ride but keeps the connection (and polling) alive. */
    fun stopRide() {
        controller.stopRide("stopped by user")
    }

    /** Filters the capacity field and drops stale feedback as soon as it changes. */
    fun onPackCapacityInputChange(raw: String) {
        packCapacityWhInput = raw
            .filter { it.isDigit() || it == '.' || it == ',' }
            .take(MAX_PACK_CAPACITY_INPUT)
        packCapacityError = null
        packCapacityMessage = null
    }

    /**
     * Validates and persists the pack capacity used for Wh/km. An empty field
     * clears it (only %/km is shown then); anything that is not a positive
     * number is rejected inline. The stored value is reflected back into the
     * field in normalised form and a confirmation is shown, so a save always
     * has visible feedback.
     */
    fun savePackCapacityWh() {
        val value = when (val parsed = PackCapacityRules.parse(packCapacityWhInput)) {
            is PackCapacityResult.Invalid -> {
                packCapacityError = parsed.message
                packCapacityMessage = null
                return
            }
            PackCapacityResult.Cleared -> null
            is PackCapacityResult.Saved -> parsed.wh
        }
        packCapacityError = null
        packCapacityWh = value
        // Reflect exactly what was stored: "540,5 " becomes "540.5".
        packCapacityWhInput = value?.let(PackCapacityRules::format) ?: ""
        settingsStore.savePackCapacityWh(value)
        packCapacityMessage = if (value == null) {
            "Capacity cleared; summaries show %/km only."
        } else {
            "Saved ${PackCapacityRules.format(value)} Wh."
        }
        // Efficiency figures change with the capacity: refresh both views.
        selectedRideStats = selectedRideStats?.let {
            RideSummaryStats.compute(selectedRideSamples, value)
        }
        loadHistory()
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
            rideSummaries = rides.rides(packCapacityWh)
            syncedSummaries = syncRepository.summariesOnIo()
            syncGaps = syncRepository.gapsOnIo()
            historyLoading = false
        }
    }

    /**
     * Opens one scooter's synced backlog. Records are streamed in ascending
     * pages into [SyncedRideSegmenter], so a large history costs bounded
     * memory: one group accumulator plus a capped sample preview per group.
     */
    fun openSyncedHistory(summary: SyncedSummary) {
        syncedDetailJob?.cancel()
        selectedSyncedSummary = summary
        syncedGroups = emptyList()
        syncedTrailingGaps = emptyList()
        syncedDetailLoadedRecords = 0
        syncedDetailTotalRecords = 0
        syncedDetailLoading = true
        syncedDetailJob = viewModelScope.launch {
            val total = syncRepository.recordCountOnIo(summary.scooterIdHex)
            val gaps = syncRepository.gapsOnIo()
                .filter { it.scooterIdHex.equals(summary.scooterIdHex, ignoreCase = true) }
            val segmenter = SyncedRideSegmenter(
                packCapacityWh = packCapacityWh,
                gaps = gaps,
            )
            var after = Long.MIN_VALUE
            var loaded = 0
            while (loaded < SyncedHistoryPaging.MAX_RECORDS) {
                val limit = minOf(
                    SyncedHistoryPaging.PAGE_SIZE,
                    SyncedHistoryPaging.MAX_RECORDS - loaded,
                )
                val page = syncRepository.recordsOnIo(summary.scooterIdHex, after, limit)
                if (page.isEmpty()) break
                page.forEach(segmenter::offer)
                loaded += page.size
                after = SyncedHistoryPaging.nextAfter(page) ?: break
                if (!SyncedHistoryPaging.hasMore(page.size, loaded)) break
            }
            // A newer open (or Back) may have replaced this load meanwhile.
            if (selectedSyncedSummary != summary) return@launch
            val segments = segmenter.finish()
            syncedGroups = segments.groups
            syncedTrailingGaps = segments.trailingGaps
            syncedDetailLoadedRecords = loaded
            syncedDetailTotalRecords = total
            syncedDetailLoading = false
        }
    }

    fun closeSyncedDetail() {
        syncedDetailJob?.cancel()
        syncedDetailJob = null
        selectedSyncedSummary = null
        syncedGroups = emptyList()
        syncedTrailingGaps = emptyList()
        syncedDetailLoadedRecords = 0
        syncedDetailTotalRecords = 0
        syncedDetailLoading = false
    }

    fun openRide(ride: RideSummary) {
        selectedRide = ride
        selectedRideSamples = emptyList()
        selectedRideStats = null
        viewModelScope.launch {
            rideDetailLoading = true
            val samples = rides.samples(ride.id)
            selectedRideSamples = samples
            // Same accumulator the history query uses, so both views agree.
            selectedRideStats = RideSummaryStats.compute(samples, packCapacityWh)
            rideDetailLoading = false
        }
    }

    fun closeRideDetail() {
        selectedRide = null
        selectedRideSamples = emptyList()
        selectedRideStats = null
    }

    override fun onCleared() {
        discovery.stop()
        relayClient.stop()
        // The ride-recording service owns polling and the database now; an
        // activity going away must not stop a ride or close the shared DB.
    }

    private companion object {
        const val TAG_CONNECT = "Connection"

        /** Enough for five digits and two decimals, e.g. "1170.25". */
        const val MAX_PACK_CAPACITY_INPUT = 8
    }
}
