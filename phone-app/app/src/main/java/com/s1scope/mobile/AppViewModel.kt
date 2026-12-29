package com.s1scope.mobile

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.s1scope.mobile.data.ApiResult
import com.s1scope.mobile.data.CompanionProvisionResult
import com.s1scope.mobile.data.AutoConnectDecision
import com.s1scope.mobile.data.BleSecretFetchResult
import com.s1scope.mobile.data.BleSetupResult
import com.s1scope.mobile.data.BatteryHealthEstimate
import com.s1scope.mobile.data.AutoConnectInputs
import com.s1scope.mobile.data.AutoConnectRules
import com.s1scope.mobile.data.ChargeSession
import com.s1scope.mobile.data.ChargeSessionAnalyzer
import com.s1scope.mobile.data.ConnectionSettings
import com.s1scope.mobile.data.ConnectionSettingsRules
import com.s1scope.mobile.data.LastKnownStateStore
import com.s1scope.mobile.data.NetworkReturnAction
import com.s1scope.mobile.data.NetworkReturnResumeGate
import com.s1scope.mobile.data.NetworkReturnSnapshot
import com.s1scope.mobile.data.PackCapacityResult
import com.s1scope.mobile.data.PackCapacityRules
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.RideSummaryStats
import com.s1scope.mobile.data.ScooterApi
import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.data.SettingsStore
import com.s1scope.mobile.data.NodeInstaller
import com.s1scope.mobile.data.UpdateChecker
import com.s1scope.mobile.data.UpdateInfo
import com.s1scope.mobile.data.ValidationResult
import com.s1scope.mobile.data.backup.BackupException
import com.s1scope.mobile.data.backup.HistoryBackup
import com.s1scope.mobile.data.backup.RestoreSummary
import com.s1scope.mobile.data.discovery.AndroidScooterDiscovery
import com.s1scope.mobile.data.discovery.DiscoveredScooter
import com.s1scope.mobile.data.discovery.DiscoveryState
import com.s1scope.mobile.data.discovery.ScooterDiscovery
import com.s1scope.mobile.data.sync.AndroidNetworkMonitor
import com.s1scope.mobile.data.sync.DefaultNetworkKind
import com.s1scope.mobile.data.sync.DeveloperRelay
import com.s1scope.mobile.data.sync.Hex
import com.s1scope.mobile.data.sync.LiveTelemetryState
import com.s1scope.mobile.data.sync.RelaySyncClient
import com.s1scope.mobile.data.sync.RelaySyncConfig
import com.s1scope.mobile.data.sync.SyncEndpointInputs
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncRepository
import com.s1scope.mobile.ble.BleProximityAdvertisingState
import com.s1scope.mobile.ble.BleProximityService
import com.s1scope.mobile.ble.BleProximityStatus
import com.s1scope.mobile.ble.BleUnlockClient
import com.s1scope.mobile.ble.BleUnlockProgress
import com.s1scope.mobile.data.ble.BleUnlockAuth
import com.s1scope.mobile.data.ble.BleUnlockProtocol
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncedHistoryPaging
import com.s1scope.mobile.data.sync.SyncedRideGroup
import com.s1scope.mobile.data.sync.SyncedRideSegmenter
import com.s1scope.mobile.data.sync.SyncedSummary
import com.s1scope.mobile.data.sync.toScooterState
import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.log.LogMasking
import com.s1scope.mobile.ui.ConnectionSyncInputs
import com.s1scope.mobile.ui.LastSyncedTelemetry
import com.s1scope.mobile.ui.PresentedTransportTracker
import com.s1scope.mobile.ui.connectionSyncInputs
import com.s1scope.mobile.service.RideSessionController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the connection form and mirrors the process-wide
 * [RideSessionController] (polling + ride recording) into Compose state.
 *
 * Reads are strictly read-only: the only calls made are GET /health,
 * GET /state, GET /ble-secret and POST /pair.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsStore = SettingsStore(application)
    private val lastKnownStore = LastKnownStateStore(application)
    private val relayIdentity = settingsStore.relayIdentity()
    private val controller = RideSessionController.get(application)
    private val bleUnlockClient = BleUnlockClient(application)
    private var bleUnlockJob: Job? = null
    private var bleSecretFetchJob: Job? = null
    private var relayProvisionJob: Job? = null
    // Shares the controller's battery-health hysteresis state, so the
    // connect-probe state and the poll-loop state present health as one
    // continuous (non-flapping) series.
    private val api = ScooterApi(batteryHealthResolver = controller.batteryHealthResolver)
    private val rides = controller.repository

    // LAN discovery of the scooter's `_ola-telemetry._tcp` advert. Declared
    // before the sync client because the client's endpoint inputs read it.
    private val discovery: ScooterDiscovery = AndroidScooterDiscovery(application)
    val discoveryState: StateFlow<DiscoveryState> get() = discovery.state

    // Relay sync. Disabled by default; the endpoint and phone id are persisted.
    @Volatile
    private var relayConfig: RelaySyncConfig = RelaySyncConfig()
    private val syncRepository = SyncRepository(controller.database)
    // A default-network change (Wi-Fi <-> mobile data) makes the client close the
    // current stream before reconnecting instead of leaving a stale one open.
    // Endpoint inputs are rebuilt per attempt: the relay settings are the
    // remote fallback, while the saved LAN host/API key (read fresh from the
    // store, so a re-pair takes effect without a restart) and the latest
    // mDNS result describe the preferred local scooter endpoint.
    // One monitor instance feeds both endpoint selection (via the client and
    // the inputs below) and the startup LAN auto-connect decision, so all
    // three agree on whether the default network is cellular-only.
    private val networkMonitor = AndroidNetworkMonitor(application)
    // The missing LAN half of a network return: when the default network
    // comes back to a local kind mid-process, relay sync reselects the local
    // scooter by itself, but live LAN telemetry only resumed on a lifecycle
    // resume (and only when a session already existed). This gate decides,
    // once per regain, whether to auto-connect or just resume polling (see
    // NetworkReturnResumeGate). Seeded with the startup kind so starting on
    // Wi-Fi is not mistaken for a regain.
    private val networkReturnGate = NetworkReturnResumeGate(networkMonitor.currentKind())
    private val relayClient = RelaySyncClient(
        syncRepository,
        config = { relayConfig },
        endpointInputs = {
            val lan = settingsStore.load()
            val discoverySnapshot = discovery.state.value
            SyncEndpointInputs(
                relay = relayConfig,
                // Only a live search is trusted for the discovered host: the
                // retained results of a stopped search can be stale, and the
                // saved LAN host (kept current by connect/pair) is safer.
                discoveredLocalHost = if (discoverySnapshot.searching) {
                    discoverySnapshot.scooters.firstOrNull()?.host
                } else {
                    null
                },
                savedLanHost = lan.host,
                savedApiKey = lan.apiKey,
                networkKind = networkMonitor.currentKind(),
                hasLiveDiscovery = discoverySnapshot.searching &&
                    discoverySnapshot.scooters.isNotEmpty(),
            )
        },
        networkMonitor = networkMonitor,
        // drop(1): the StateFlow's initial snapshot is not a *change* and
        // must not eat the sync loop's first backoff.
        discoveryUpdates = discovery.state
            .map { it.scooters }
            .distinctUntilChanged()
            .drop(1)
            .map { Unit },
        identity = relayIdentity,
    )
    val syncStatus: StateFlow<SyncStatus> get() = relayClient.status

    /**
     * Latest ephemeral live-stream sample from the sync stream (local scooter
     * endpoint or relay), for display only. The home screen layers it under
     * a fresh LAN poll via `selectDisplayedTelemetry`; it is never recorded
     * into ride history and never affects ride recording.
     */
    val latestLiveState: StateFlow<LiveTelemetryState?>
        get() = relayClient.latestLiveState

    /**
     * Home connection-card inputs: the presented slice of [syncStatus]
     * (running/connected/phase/last-error + last *authenticated*
     * transport), distinct-until-changed. The full [syncStatus] changes on
     * every batch counter, retry deadline and attempt-endpoint update;
     * feeding that straight into the home card recomposed it several
     * times a second and let the attempt transport alternate the endpoint
     * label. This flow emits only when something the card presents
     * actually changes, and its transport only switches after a new
     * endpoint authenticates (see `PresentedTransportTracker`).
     */
    private val presentedTransportTracker = PresentedTransportTracker()
    val connectionSyncStatus: StateFlow<ConnectionSyncInputs> =
        relayClient.status
            .map { status ->
                connectionSyncInputs(status, presentedTransportTracker.update(status))
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, ConnectionSyncInputs())

    // Connection form.
    var hostInput by mutableStateOf("")
    var portInput by mutableStateOf(ConnectionSettingsRules.DEFAULT_PORT.toString())
    var apiKeyInput by mutableStateOf("")
    var pairingCodeInput by mutableStateOf("")
    var usePairingCode by mutableStateOf(false)

    /**
     * First-run onboarding option: when checked, a successful pair/connect
     * configures the developer relay as remote fallback (local Wi-Fi remains
     * preferred when reachable). Reset once applied.
     */
    var onboardingUseDeveloperRelay by mutableStateOf(false)

    // Connection / live state (mirrored from the controller).
    var isConnecting by mutableStateOf(false)
        private set
    var isConnected by mutableStateOf(false)
        private set

    /**
     * Mirrors the controller's poll-loop flag: distinct from [isConnected]
     * because a connected session can be paused (backgrounded idle). The
     * network-return gate reads the controller's value directly; this
     * mirror lets the UI/tests tell paused from running too.
     */
    var isPolling by mutableStateOf(false)
        private set

    /**
     * Landing decision taken once at startup from the saved connection, the
     * persisted recording-enabled flag and the controller's live state. The
     * UI maps it to its first screen (see `initialScreen`).
     */
    var startupDecision: AutoConnectDecision = AutoConnectDecision.SHOW_CONNECTION_FORM
        private set

    /**
     * True while the single startup auto-reconnect attempt is in flight.
     * Cleared on failure or when the controller reports connected, never
     * merely when the HTTP call returns. A network failure while away keeps
     * the configured home landing (see [hasConfiguredSession]); only a
     * terminal HTTP rejection or an explicit disconnect returns to the form.
     */
    var isAutoConnecting by mutableStateOf(false)
        private set

    /**
     * True when a usable prior session exists (saved connection left enabled,
     * or a session connected in this process). While true, losing the LAN
     * link — cellular away-from-home above all — keeps the user on the
     * telemetry/home screen in the away/relay state instead of bouncing to
     * the connection form. Cleared by an explicit disconnect (and by a
     * terminal LAN rejection), set again on a successful connect.
     */
    var hasConfiguredSession by mutableStateOf(false)
        private set

    /**
     * The user explicitly disconnected in this process (or the controller
     * terminally disconnected, e.g. a 401): suppresses auto-connect and
     * returns the UI to the connection form. Read by the navigation layer.
     */
    var explicitlyDisconnected by mutableStateOf(false)
        private set

    // One auto-connect attempt per ViewModel/process lifetime: a failure or
    // an explicit disconnect must never turn into a retry loop.
    private var autoConnectAttempted = false
    private var autoConnectJob: Job? = null
    var connectionError by mutableStateOf<String?>(null)
    var healthMessage by mutableStateOf<String?>(null)
        private set

    // In-app update check against the static release manifest.
    var updateInfo by mutableStateOf<UpdateInfo?>(null)
        private set
    var checkingForUpdate by mutableStateOf(false)
        private set
    var updateCheckMessage by mutableStateOf<String?>(null)
        private set
    var updateDialogVisible by mutableStateOf(false)
        private set

    // Installing/updating S1Scope Node on the scooter from this phone (ADB).
    var nodeHostInput by mutableStateOf("")
    var nodeReleaseInfo by mutableStateOf<UpdateInfo?>(null)
        private set
    var nodeInstalled by mutableStateOf<NodeInstaller.InstalledNode?>(null)
        private set
    var nodeStatusChecked by mutableStateOf(false)
        private set
    var nodeBusy by mutableStateOf(false)
        private set
    var nodeProgress by mutableStateOf<Float?>(null)
        private set
    var nodeStage by mutableStateOf<String?>(null)
        private set
    var nodeMessage by mutableStateOf<String?>(null)
        private set
    var nodeIsError by mutableStateOf(false)
        private set
    var nodeAdbPublicKey by mutableStateOf<String?>(null)
        private set
    private var nodeJob: Job? = null
    var isCheckingHealth by mutableStateOf(false)
        private set
    var scooterState by mutableStateOf<ScooterState?>(null)
        private set
    var lastPollAt by mutableStateOf<Long?>(null)
        private set
    var lastPollFailed by mutableStateOf(false)
        private set

    /**
     * Last state observed from the scooter (LAN poll or live frame), persisted
     * across process restarts so the home screen can show values with an
     * honest age while the scooter is unreachable/asleep.
     */
    var lastKnownState by mutableStateOf<ScooterState?>(null)
        private set
    var lastKnownAt by mutableStateOf<Long?>(null)
        private set

    /**
     * Summary of the newest record in the synced ledger, the last-resort home
     * fallback when no live, stream or persisted last-known state exists.
     */
    var lastSyncedTelemetry by mutableStateOf<LastSyncedTelemetry?>(null)
        private set
    var activeHost by mutableStateOf("")
        private set
    var activePort by mutableIntStateOf(ConnectionSettingsRules.DEFAULT_PORT)
        private set

    // Live ride state (mirrored from the controller; a ride keeps recording
    // in the background only while its foreground service is promoted).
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

    /** Charge sessions across all synced scooters, for the charge history screen. */
    var chargeSessions by mutableStateOf<List<ChargeSession>>(emptyList())
        private set
    var chargeSessionsLoading by mutableStateOf(false)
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

    /** Home telemetry display mode; off keeps only the compact core fields. */
    var advancedDetailsEnabled by mutableStateOf(false)
        private set

    /** Fault names the user has permanently dismissed. */
    var ignoredFaults by mutableStateOf<Set<String>>(emptySet())
        private set

    // BLE unlock (experimental). The secret itself is never mirrored into
    // Compose state beyond the transient input field: after a save the field
    // is blanked and only "saved" is shown, so the value is not echoed back.
    var bleSecretInput by mutableStateOf("")
    var bleSecretSaved by mutableStateOf(false)
        private set
    var bleSecretError by mutableStateOf<String?>(null)
        private set
    var bleSecretMessage by mutableStateOf<String?>(null)
        private set

    /**
     * "Fetch secret from scooter (LAN)" feedback, kept separate from the
     * manual-entry [bleSecretError]/[bleSecretMessage] so a fetched-secret
     * confirmation can show alongside the masked "saved" state in the field.
     * Cleared whenever the manual secret changes or is saved/cleared.
     */
    var isFetchingBleSecret by mutableStateOf(false)
        private set
    var isSettingUpBle by mutableStateOf(false)
        private set
    var bleSecretFetchError by mutableStateOf<String?>(null)
        private set
    var bleSecretFetchMessage by mutableStateOf<String?>(null)
        private set

    /** Mirrors [BleUnlockClient.state] for the connection screen. */
    var bleUnlockProgress by mutableStateOf<BleUnlockProgress>(BleUnlockProgress.Idle)
        private set

    /** Persisted user toggle for proximity advertising (service-driven). */
    var bleProximityEnabled by mutableStateOf(false)
        private set
    var bleProximityError by mutableStateOf<String?>(null)
        private set

    /** Live proximity advertising state from [BleProximityService]. */
    val bleProximityStatus: StateFlow<BleProximityAdvertisingState>
        get() = BleProximityStatus.state

    /**
     * Lock state reported by the last confirmed BLE command, or null. Fresher
     * than polling (which only runs on the live screen), so the BLE button
     * can offer "Lock" right after an unlock. Cleared once telemetry agrees.
     */
    var bleLastLockedHint by mutableStateOf<Boolean?>(null)
        private set

    /** Whether the BLE button should offer Lock: latest known state is unlocked. */
    val bleActionIsLock: Boolean
        get() = (bleLastLockedHint ?: scooterState?.locked) == false

    // Relay sync form and history.
    var relayHostInput by mutableStateOf("")
    var relayPortInput by mutableStateOf(RelaySyncConfig.DEFAULT_PORT.toString())
    var relayTls by mutableStateOf(false)
    var relayEnabled by mutableStateOf(false)
    var preferLocalSync by mutableStateOf(true)
    var relayPhoneId by mutableStateOf("")
        private set
    var relayPhoneIdentityPublicKey by mutableStateOf("")
        private set
    var relayPublicKeyInput by mutableStateOf("")
    var relaySettingsError by mutableStateOf<String?>(null)
    /** Epoch of the effective relay pin (bundled/manual), shown in Relay settings. */
    var relayKeyEpoch by mutableStateOf(0)
        private set
    var isPushingRelayKeys by mutableStateOf(false)
        private set
    var relayProvisionMessage by mutableStateOf<String?>(null)
        private set
    var relayProvisionError by mutableStateOf<String?>(null)
        private set
    var syncedSummaries by mutableStateOf<List<SyncedSummary>>(emptyList())
        private set
    var syncGaps by mutableStateOf<List<SyncGap>>(emptyList())
        private set

    // History backup/restore (user-chosen file, optional password).
    var backupBusy by mutableStateOf(false)
        private set
    var backupMessage by mutableStateOf<String?>(null)
        private set
    var backupError by mutableStateOf<String?>(null)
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

    /**
     * Coulomb-counting battery estimates for the primary (most recently
     * synced) scooter, newest first. Rebuilt idempotently from the synced
     * stream on history load and after sync imports; distinct from the
     * BMS-reported battery health shown on the telemetry screen.
     */
    var batteryHealthEstimates by mutableStateOf<List<BatteryHealthEstimate>>(emptyList())
        private set

    private var batteryHealthRefreshJob: Job? = null

    /** Serialises rebuilds: history load and the post-import refresh must not race. */
    private val batteryHealthRefreshMutex = Mutex()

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

        // Restore the persisted last-known state so a cold start while the
        // scooter is asleep still shows values with an honest age instead of
        // the waiting card. Only when the controller has no live state yet.
        if (controller.state.value.scooterState == null) {
            lastKnownStore.load()?.let { snapshot ->
                lastKnownState = snapshot.state
                lastKnownAt = snapshot.savedAtMillis
            }
        }

        // Landing decision for a configured user: reconnect automatically
        // when a previous session was left enabled. An explicit disconnect
        // persists as recordingEnabled == false (see RideSessionController),
        // so it is honoured here on the next cold start too.
        val alreadyConnected = controller.state.value.connected
        // Synchronous mirror so the first composition already sees a live
        // session as connected (the collector below would otherwise flip
        // false -> true a beat later and bounce the telemetry landing).
        isConnected = alreadyConnected
        isPolling = controller.state.value.polling
        startupDecision = AutoConnectRules.decide(
            AutoConnectInputs(
                savedHost = saved.host,
                savedPort = saved.port,
                savedApiKey = saved.apiKey,
                recordingEnabled = settingsStore.isRecordingEnabled(),
                alreadyConnected = alreadyConnected,
                explicitlyDisconnected = false,
                networkKind = networkMonitor.currentKind(),
                hasDiscoveredLocalHost = discovery.state.value.searching &&
                    discovery.state.value.scooters.isNotEmpty(),
            ),
        )
        hasConfiguredSession =
            startupDecision != AutoConnectDecision.SHOW_CONNECTION_FORM

        packCapacityWh = settingsStore.packCapacityWh()
        packCapacityWhInput = packCapacityWh?.let(PackCapacityRules::format) ?: ""
        advancedDetailsEnabled = settingsStore.advancedDetailsEnabled()
        ignoredFaults = settingsStore.ignoredFaults()

        // BLE unlock: only the saved/not-saved fact is loaded (never the
        // secret value into the form), plus the persisted proximity toggle.
        bleSecretSaved = settingsStore.hasBleSecret()
        bleProximityEnabled = settingsStore.isBleProximityEnabled()
        // The toggle is persisted, but the advertising foreground service is
        // not sticky: after a phone reboot or process death it is gone while
        // the toggle still reads "on". Opening the app (a foreground moment)
        // re-arms it, so the UI never claims proximity is on while nothing
        // advertises. Still never started from a receiver or the background.
        rearmProximityAdvertisingIfEnabled()
        viewModelScope.launch {
            bleUnlockClient.state.collect { progress -> bleUnlockProgress = progress }
        }

        val relay = settingsStore.loadRelay()
        relayConfig = relay
        relayHostInput = relay.host
        relayPortInput = relay.port.toString()
        relayTls = relay.tls
        relayEnabled = relay.enabled
        preferLocalSync = relay.preferLocalSync
        relayPhoneId = relay.phoneIdHex
        relayPhoneIdentityPublicKey = Hex.encode(relayIdentity.publicKey)
        relayPublicKeyInput = relay.relayPublicKeyHex
        relayKeyEpoch = relay.relayKeyEpoch
        // The client decides: it starts when either the relay fallback or a
        // local scooter endpoint (saved LAN host + API key) is available, so
        // local sync works even with the relay disabled.
        relayClient.start(viewModelScope)
        // Re-push the relay keys to the paired scooter (best effort): covers
        // a fresh scooter install and an app-update key rotation without
        // any manual entry on either device.
        pushRelayKeysFromSavedSettings()
        // Best-effort startup update check (~every 3 days, throttled);
        // never blocks startup or connection.
        checkForUpdates(silent = true)

        // Mirror the service's state so the live screen, the notification and
        // history all describe the same ride.
        viewModelScope.launch {
            controller.state.collect { state ->
                isConnected = state.connected
                isPolling = state.polling
                // Clear the startup attempt in the same beat as the connected
                // flag flips, so the UI never sees "attempt finished but not
                // connected" after a successful auto-reconnect.
                if (state.connected) {
                    isAutoConnecting = false
                    // A real connection proves the first-run setup is done:
                    // the app opens on the home screen from now on, until the
                    // scooter is explicitly unpaired.
                    if (!settingsStore.isSetupComplete()) {
                        settingsStore.setSetupComplete(true)
                        AppLog.i(TAG_CONNECT, "first-run setup completed")
                    }
                }
                scooterState = state.scooterState
                // Persist the last observed state (throttled) for offline and
                // post-restart display.
                val observedState = state.scooterState
                val observedAt = state.lastPollAt
                if (observedState != null && observedAt != null && !state.lastPollFailed) {
                    lastKnownState = observedState
                    lastKnownAt = observedAt
                    lastKnownStore.saveIfDue(observedState, observedAt)
                }
                // Any fresh lock state supersedes the last confirmed BLE
                // command: drop the hint and follow polling again. (Waiting
                // for it to *match* left the button offering "Lock" after the
                // vehicle had already auto-locked.)
                if (state.scooterState?.locked != null) {
                    bleLastLockedHint = null
                }
                lastPollAt = state.lastPollAt
                lastPollFailed = state.lastPollFailed
                activeHost = state.host
                if (state.port > 0) activePort = state.port
                rideActive = state.recording
                rideId = state.rideId
                rideSampleCount = state.rideSampleCount
                rideDistanceKm = state.rideDistanceKm
                if (!state.connected && !settingsStore.isRecordingEnabled()) {
                    // The controller disconnected terminally (its disconnect()
                    // persists recordingEnabled = false — e.g. a 401 mid-poll),
                    // beyond our own explicit disconnect which already set
                    // these. An away-from-home startup keeps the persisted
                    // flag true, so it is untouched and stays on home.
                    hasConfiguredSession = false
                    explicitlyDisconnected = true
                }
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

        // A sync import can complete a charge session the history card should
        // reflect without waiting for the user to reopen history. Imports
        // arrive in bursts (backlog sync), so the rebuild is debounced: each
        // new batch cancels the pending one and the full idempotent rebuild
        // runs once things go quiet. Distinct from loadHistory (below), which
        // rebuilds on every history load too.
        viewModelScope.launch {
            var lastStored = relayClient.status.value.recordsStored
            relayClient.status.collect { status ->
                if (status.recordsStored > lastStored) {
                    lastStored = status.recordsStored
                    scheduleBatteryHealthRefresh()
                    refreshLastSyncedTelemetry()
                }
            }
        }

        // A fresh live-stream frame is also something we last knew: persist it
        // (throttled) so the home screen has values after the stream drops.
        viewModelScope.launch {
            relayClient.latestLiveState.collect { live ->
                if (live != null && live.isFreshAt(System.currentTimeMillis())) {
                    lastKnownState = live.state
                    lastKnownAt = live.receivedAtMillis
                    lastKnownStore.saveIfDue(live.state, live.receivedAtMillis)
                }
            }
        }

        // The home screen shows the estimated SoH row too, so load the
        // estimate at startup instead of waiting for the History screen.
        viewModelScope.launch { refreshBatteryHealthEstimates() }
        // Last-resort home fallback from the synced ledger.
        viewModelScope.launch { refreshLastSyncedTelemetry() }

        // Network-return resume for live LAN telemetry. Relay sync observes
        // network changes separately (its own Unit stream) and reselects its
        // endpoint; this collector observes the *kind* so a cellular ->
        // local return in the same process also resumes the LAN session the
        // away startup skipped — without waiting for a lifecycle resume
        // that may never come while the user is already on this screen.
        // The gate spends one action per regain, so this cannot loop.
        viewModelScope.launch {
            networkMonitor.kindChanges().collect { kind ->
                handleNetworkKindChanged(kind)
            }
        }

        if (startupDecision == AutoConnectDecision.ATTEMPT_RECONNECT) {
            attemptAutoConnectOnLaunch(saved)
        }
    }

    /**
     * The one startup reconnect attempt for a previously enabled session.
     * Runs at most once per ViewModel lifetime, with no retry loop.
     *
     * Away from home this is skipped entirely: on a cellular-only default
     * network the saved private-LAN host cannot answer, so there is no HTTP
     * attempt to wait out — the user stays on telemetry in the away state
     * and relay sync (started in `init`) carries the session. The startup
     * decision already encodes this ([AutoConnectDecision.AWAY_FROM_SCOOTER]
     * never reaches here); the guard below keeps it true if the network
     * changed between the decision and this call. On a network failure at
     * home the attempt likewise leaves the configured home landing in place
     * (away state, relay syncing); only a terminal HTTP rejection returns
     * to the form with the error. On success the controller state collector
     * flips `isConnected` (and clears `isAutoConnecting`) and the UI is on
     * live telemetry.
     */
    private fun attemptAutoConnectOnLaunch(saved: ConnectionSettings) {
        if (autoConnectAttempted || explicitlyDisconnected) return
        autoConnectAttempted = true
        val host = ConnectionSettingsRules.normalizeHost(saved.host)
        val port = saved.port.takeIf { it in 1..65535 } ?: return
        val key = ConnectionSettingsRules.normalizeApiKey(saved.apiKey)
        if (host.isEmpty() || key.isEmpty()) return
        val hasLiveDiscovery = discovery.state.value.searching &&
            discovery.state.value.scooters.isNotEmpty()
        if (networkMonitor.currentKind().isCellularOnly() && !hasLiveDiscovery) {
            AppLog.i(
                TAG_CONNECT,
                "auto-connect skipped: cellular-only network, away from scooter LAN; " +
                    "relay sync continues",
            )
            return
        }
        // Set synchronously (before any composition reads it) so the
        // optimistic telemetry landing is held while the attempt runs.
        isAutoConnecting = true
        AppLog.i(
            TAG_CONNECT,
            "auto-connect attempt host=$host port=$port api_key=${LogMasking.maskApiKey(key)}",
        )
        autoConnectJob = connectWithKey(host, port, key, auto = true)
    }

    /**
     * Snapshot for the network-return gate, read fresh at decision time:
     * controller connection/polling come straight from its state (not the
     * Compose mirrors, which lag a beat behind a synchronous start/pause),
     * while configured/explicit/in-flight are this ViewModel's own flags.
     * The saved config is re-read so a re-pair takes effect without a
     * restart, exactly as for relay endpoint inputs.
     */
    private fun networkReturnSnapshot(): NetworkReturnSnapshot {
        val saved = settingsStore.load()
        val controllerState = controller.state.value
        return NetworkReturnSnapshot(
            isForeground = AppVisibility.isForeground,
            hasConfiguredSession = hasConfiguredSession,
            explicitlyDisconnected = explicitlyDisconnected,
            hasSavedConfig = AutoConnectRules.hasSavedConfig(
                saved.host,
                saved.port,
                saved.apiKey,
            ),
            isLanConnected = controllerState.connected,
            isPolling = controllerState.polling,
            isAutoConnecting = isAutoConnecting || autoConnectJob?.isActive == true,
        )
    }

    /**
     * One default-network kind change, judged by [networkReturnGate]. Only a
     * regain the gate has not already spent produces work: a single guarded
     * auto-connect (reusing the startup attempt's `connectWithKey(auto =
     * true)` path, including its network-vs-terminal landing semantics) or
     * a poll-loop resume for a connected-but-paused session.
     */
    private fun handleNetworkKindChanged(kind: DefaultNetworkKind) {
        when (networkReturnGate.onKindChanged(kind, networkReturnSnapshot())) {
            NetworkReturnAction.AUTO_CONNECT -> {
                AppLog.i(
                    TAG_CONNECT,
                    "network returned to a local kind ($kind); auto-connecting saved LAN session",
                )
                attemptAutoConnectOnNetworkReturn()
            }

            NetworkReturnAction.RESUME_POLLING -> {
                AppLog.i(
                    TAG_CONNECT,
                    "network returned to a local kind ($kind); resuming live telemetry polling",
                )
                controller.onAppForegrounded()
            }

            NetworkReturnAction.NONE -> Unit
        }
    }

    /**
     * The one network-return auto-connect attempt for this regain, against
     * the saved host/port/API key. Guarded exactly like the startup attempt
     * (explicit disconnect and an attempt already in flight suppress it;
     * a cellular flip since the gate fired also stands it down, unless a
     * live discovery proves the scooter reachable anyway). The gate has
     * already spent this regain, and an explicit [disconnect] cancels
     * [autoConnectJob], so a failure here cannot become a retry loop on
     * this network; the next cellular -> local return re-arms it.
     */
    private fun attemptAutoConnectOnNetworkReturn() {
        if (explicitlyDisconnected || !hasConfiguredSession) return
        if (isAutoConnecting || autoConnectJob?.isActive == true) return
        val saved = settingsStore.load()
        val host = ConnectionSettingsRules.normalizeHost(saved.host)
        val port = saved.port.takeIf { it in 1..65535 } ?: return
        val key = ConnectionSettingsRules.normalizeApiKey(saved.apiKey)
        if (host.isEmpty() || key.isEmpty()) return
        val hasLiveDiscovery = discovery.state.value.searching &&
            discovery.state.value.scooters.isNotEmpty()
        if (networkMonitor.currentKind().isCellularOnly() && !hasLiveDiscovery) {
            AppLog.i(
                TAG_CONNECT,
                "network-return auto-connect stood down: default network is cellular-only again",
            )
            return
        }
        // Set synchronously (before any composition reads it), mirroring the
        // startup attempt, so a duplicate regain cannot double-dial.
        isAutoConnecting = true
        AppLog.i(
            TAG_CONNECT,
            "auto-connect on network return host=$host port=$port " +
                "api_key=${LogMasking.maskApiKey(key)}",
        )
        autoConnectJob = connectWithKey(host, port, key, auto = true)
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
     * Fills the connection form from a discovered scooter. It deliberately
     * does not connect: the API key or pairing code is still needed. When the
     * discovered address matches the last saved session, its API key is
     * filled in too, so a returning user connects with one tap.
     */
    /** The last saved scooter connection, or null when nothing is paired. */
    val pairedScooter: ConnectionSettings?
        get() = settingsStore.load().takeIf { it.host.isNotBlank() && it.apiKey.isNotBlank() }

    /**
     * Connects to the saved/paired scooter directly, without discovery:
     * the connection form is filled from the persisted session first.
     */
    fun connectToPairedScooter() {
        val saved = settingsStore.load()
        if (saved.host.isBlank()) return
        hostInput = saved.host
        portInput = saved.port.toString()
        apiKeyInput = saved.apiKey
        usePairingCode = false
        connect()
    }

    fun useDiscoveredScooter(scooter: DiscoveredScooter) {
        hostInput = scooter.host
        portInput = scooter.port.toString()
        val saved = settingsStore.load()
        if (saved.host == scooter.host && saved.port == scooter.port &&
            saved.apiKey.isNotBlank()
        ) {
            apiKeyInput = saved.apiKey
            usePairingCode = false
        }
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

    /** Applies a scanned node pairing QR payload and immediately pairs/connects. */
    fun pairFromQr(host: String, port: Int, code: String) {
        hostInput = host
        portInput = port.toString()
        pairingCodeInput = code
        usePairingCode = true
        connectionError = null
        pairAndConnect()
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

    private fun connectWithKey(
        host: String,
        port: Int,
        key: String,
        auto: Boolean = false,
    ): Job {
        val job = viewModelScope.launch {
            isConnecting = true
            if (auto) isAutoConnecting = true
            connectionError = null
            var succeeded = false
            when (val result = withContext(Dispatchers.IO) { api.state(host, port, key) }) {
                is ApiResult.Success -> {
                    succeeded = true
                    applyConnected(host, port, key, result.value)
                }
                is ApiResult.HttpError -> {
                    AppLog.w(
                        TAG_CONNECT,
                        "connect http ${result.status}: ${LogMasking.detail(result.detail)}",
                    )
                    connectionError = result.userMessage
                    if (auto) {
                        // The scooter answered and rejected us (bad key /
                        // wrong endpoint): that will not fix itself by
                        // staying away, so drop the configured home landing
                        // and let the form show the error — the historic
                        // behaviour for a reachable-but-rejecting scooter.
                        // A pure network failure (away) keeps the landing.
                        hasConfiguredSession = false
                        explicitlyDisconnected = true
                    }
                }
                is ApiResult.NetworkError -> {
                    AppLog.w(TAG_CONNECT, "connect network error: ${result.message}")
                    // Away/unreachable: keep hasConfiguredSession so the UI
                    // stays on telemetry in the away/relay state rather
                    // than bouncing to the form; the connection card does
                    // not present this as a terminal error while away.
                    connectionError = result.message
                }
            }
            isConnecting = false
            // On success the controller-state collector clears the flag when
            // it mirrors connected=true; clearing it here could bounce the
            // optimistic telemetry landing to the form for a frame.
            if (auto && !succeeded) isAutoConnecting = false
        }
        return job
    }

    private fun applyConnected(host: String, port: Int, key: String, state: ScooterState) {
        AppLog.i(
            TAG_CONNECT,
            "connected host=$host port=$port vehicleState=${state.vehicleState} " +
                "speed=${state.speedKmh} odometer=${state.odometerKm}",
        )
        // The controller polls in-process from now on (live telemetry while
        // the app is open). No foreground service is started for merely
        // being connected: the scooter caches rides driven while away, and
        // the controller promotes the service only if a local ride actually
        // becomes active. startSession re-persists recording-enabled,
        // undoing any earlier explicit disconnect.
        explicitlyDisconnected = false
        hasConfiguredSession = true
        controller.startSession(host, port, key, state)
        // A fresh install/pairing has a new phone id: push it (plus the
        // relay/local sync config) to the scooter immediately so its local
        // sync server stops rejecting this phone. If onboarding asked for the
        // developer relay, configure it first; keep local Wi-Fi preferred.
        if (onboardingUseDeveloperRelay) {
            onboardingUseDeveloperRelay = false
            relayHostInput = DeveloperRelay.HOST
            relayPortInput = DeveloperRelay.PORT.toString()
            relayTls = DeveloperRelay.TLS
            relayPublicKeyInput = DeveloperRelay.PUBLIC_KEY_HEX
            relayEnabled = true
            preferLocalSync = true
            relaySettingsError = null
            saveRelaySettings()
        } else {
            pushRelayKeysFromSavedSettings()
        }
        // A fresh LAN host/API key may make the local sync endpoint usable
        // (or reachable at a new address). The client ignores the call while
        // already running and picks the new inputs up on its next attempt;
        // when it was stopped for lack of a candidate it starts now.
        relayClient.start(viewModelScope)
    }

    /**
     * Re-arms live polling when the live screen resumes: restarts the
     * in-process poll loop (paused while backgrounded idle) and promotes
     * the foreground service only if a local ride is active. Never starts
     * the service for a merely-connected idle session.
     *
     * Also the foreground half of the network-return gate: a regain that
     * happened while backgrounded was remembered by the gate and is acted
     * on here, exactly once — an auto-connect for a configured session
     * that never got one (the away startup), a poll resume otherwise. With
     * nothing pending the historic behaviour above is unchanged.
     */
    fun startPolling() {
        when (networkReturnGate.onForeground(networkReturnSnapshot())) {
            NetworkReturnAction.AUTO_CONNECT -> {
                AppLog.i(
                    TAG_CONNECT,
                    "local network regained while backgrounded; auto-connecting saved LAN session",
                )
                attemptAutoConnectOnNetworkReturn()
            }

            NetworkReturnAction.RESUME_POLLING -> controller.onAppForegrounded()

            NetworkReturnAction.NONE -> {
                if (controller.state.value.connected) {
                    controller.onAppForegrounded()
                }
            }
        }
    }

    fun disconnect() {
        // Explicit disconnect is terminal for auto-connect: cancel any
        // in-flight startup attempt, remember it for this process, and let
        // the controller persist recording-enabled = false so the next cold
        // start lands on the form instead of reconnecting.
        explicitlyDisconnected = true
        hasConfiguredSession = false
        // Suppresses any remembered background regain too: an explicit
        // disconnect must never be auto-undone by a network return.
        networkReturnGate.onExplicitDisconnect()
        autoConnectJob?.cancel()
        autoConnectJob = null
        isAutoConnecting = false
        isConnecting = false
        controller.disconnect()
        healthMessage = null
        connectionError = null
    }

    /** True once a scooter has been paired (the setup menu is not shown again). */
    val setupComplete: Boolean get() = settingsStore.isSetupComplete()

    /**
     * Forgets the paired scooter: stops discovery, disconnects, and clears
     * every credential that belongs to the pairing (LAN host/key and the BLE
     * secret). The setup menu is shown again. With [deleteHistory] the
     * locally recorded rides and synced history are wiped too; otherwise
     * they stay on the phone and reappear after re-pairing.
     */
    fun unpairScooter(deleteHistory: Boolean) {
        AppLog.i(TAG_CONNECT, "unpair scooter (deleteHistory=$deleteHistory)")
        stopDiscovery()
        // Disconnect terminal: the startup auto-connect must not undo this.
        disconnect()
        setBleProximityAdvertising(false)
        clearBleSecret()
        settingsStore.clearPairing()
        if (deleteHistory) {
            viewModelScope.launch {
                withContext(Dispatchers.IO) {
                    controller.database.deleteAllHistory()
                }
                loadHistory()
                loadChargeSessions()
            }
        }
    }

    // --- history backup / restore -----------------------------------------

    /**
     * Writes a history backup to the user-chosen document [uri]. Blank
     * [password] means an unencrypted export; otherwise Argon2id +
     * ChaCha20-Poly1305 encrypts it. Credentials and device identity are
     * never included (see [HistoryBackup]).
     */
    fun exportHistoryBackup(uri: Uri, password: String) {
        if (backupBusy) return
        backupBusy = true
        backupMessage = null
        backupError = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    val output = resolver.openOutputStream(uri, "w")
                        ?: throw BackupException("Could not open the selected file for writing.")
                    output.use {
                        HistoryBackup.export(
                            controller.database,
                            settingsStore.packCapacityWh(),
                            password,
                            it,
                        )
                    }
                }
                backupMessage = if (password.isBlank()) {
                    "History backed up (unencrypted file)."
                } else {
                    "History backed up (encrypted)."
                }
            } catch (error: Exception) {
                backupError = backupErrorText(error)
            } finally {
                backupBusy = false
            }
        }
    }

    /**
     * Merges a backup back in (dedupe by record/ride identity), then reloads
     * history. Encrypted files need their password. A failed or invalid file
     * changes nothing.
     */
    fun importHistoryBackup(uri: Uri, password: String) {
        if (backupBusy) return
        backupBusy = true
        backupMessage = null
        backupError = null
        viewModelScope.launch {
            try {
                val summary: RestoreSummary = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    val input = resolver.openInputStream(uri)
                        ?: throw BackupException("Could not open the selected file.")
                    input.use {
                        HistoryBackup.restore(controller.database, password, it)
                    }
                }
                summary.packCapacityWh?.let(settingsStore::savePackCapacityWh)
                packCapacityWh = settingsStore.packCapacityWh()
                packCapacityWhInput =
                    packCapacityWh?.let(PackCapacityRules::format) ?: ""
                backupMessage = buildString {
                    append("Restored ")
                    append(summary.restoredRides).append(" rides (")
                    append(summary.skippedRides).append(" already present), ")
                    append(summary.restoredSyncedRecords).append(" synced records (")
                    append(summary.duplicateSyncedRecords).append(" duplicates merged), ")
                    append(summary.restoredGaps).append(" gaps.")
                }
                AppLog.i(TAG_CONNECT, "history backup restored: $summary")
                loadHistory()
                loadChargeSessions()
            } catch (error: Exception) {
                backupError = backupErrorText(error)
            } finally {
                backupBusy = false
            }
        }
    }

    private fun backupErrorText(error: Throwable): String = when (error) {
        is BackupException -> error.message ?: "Backup failed."
        else -> "Backup failed: ${error.message ?: error.javaClass.simpleName}"
    }

    /** Ends the current ride but keeps the connection (and foreground polling) alive. */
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

    /** Toggles the full detailed telemetry view on the home screen. */
    fun updateAdvancedDetailsEnabled(enabled: Boolean) {
        if (advancedDetailsEnabled == enabled) return
        advancedDetailsEnabled = enabled
        settingsStore.setAdvancedDetailsEnabled(enabled)
    }

    /**
     * Permanently dismisses the faults currently shown in the alert bar.
     * Each fault name is notified once; a new future fault name is not
     * suppressed by an older dismissal.
     */
    fun ignoreFaults(faults: Collection<String>) {
        if (faults.isEmpty()) return
        ignoredFaults = settingsStore.addIgnoredFaults(faults)
    }

    // --- BLE unlock (experimental) -------------------------------------------

    /** Filters the secret field to hex characters; drops stale feedback. */
    fun onBleSecretInputChange(raw: String) {
        bleSecretInput = raw
            .filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            .take(BleUnlockAuth.SECRET_HEX_LENGTH)
        bleSecretError = null
        bleSecretMessage = null
        bleSecretFetchError = null
        bleSecretFetchMessage = null
    }

    /**
     * Validates and saves the BLE secret. On success the input field is
     * blanked (the UI shows a masked "saved" state instead of echoing the
     * secret back) and only the fact of saving is logged — never the value.
     */
    fun saveBleSecret() {
        val parsed = BleUnlockAuth.parseSecretHex(bleSecretInput)
        if (parsed == null) {
            bleSecretError =
                "Enter exactly 64 hex characters (32 bytes), like the secret on the scooter."
            bleSecretMessage = null
            bleSecretFetchError = null
            bleSecretFetchMessage = null
            return
        }
        settingsStore.saveBleSecretHex(BleUnlockAuth.formatSecretHex(parsed))
        parsed.fill(0)
        bleSecretInput = ""
        bleSecretSaved = true
        bleSecretError = null
        bleSecretMessage = "BLE secret saved on this phone."
        bleSecretFetchError = null
        bleSecretFetchMessage = null
        AppLog.i(TAG_BLE, "BLE secret saved on this phone")
    }

    /**
     * Clears the saved BLE secret and stops proximity advertising (the
     * service also stops itself, but the toggle is turned off here so the
     * persisted state and the service agree). The proximity counter is
     * intentionally kept: resetting it would make ads look stale.
     */
    fun clearBleSecret() {
        settingsStore.clearBleSecretHex()
        bleSecretInput = ""
        bleSecretSaved = false
        bleSecretError = null
        bleSecretFetchError = null
        bleSecretFetchMessage = null
        if (bleProximityEnabled) {
            setBleProximityAdvertising(false)
        }
        bleSecretMessage = "BLE secret cleared."
        AppLog.i(TAG_BLE, "BLE secret cleared on this phone")
    }

    /**
     * Fetches the scooter's BLE secret over the LAN
     * (`GET /api/v1/ble-secret`) so it never has to be retyped by hand.
     *
     * Mirrors [connect]: the host/port/API key come from the connection form
     * (seeded from the saved settings at startup and updated by pair/connect,
     * so at tap time they are the saved LAN settings), are normalised with
     * the same rules, and are written back to the form. Unlike [connect]
     * they are persisted to the store only after the scooter accepts the key
     * (a valid 200), so a failed fetch with a typo cannot clobber the saved
     * connection. The secret itself is never logged or shown: on success the
     * parsed copy is wiped (like [saveBleSecret]), the input field is blanked
     * (the UI shows the masked "saved" state), and only the fetch outcome is
     * logged. Manual paste ([saveBleSecret]) remains the fallback.
     */
    fun fetchBleSecretFromScooter() {
        if (isFetchingBleSecret || isSettingUpBle) return
        val host = ConnectionSettingsRules.normalizeHost(hostInput)
        val key = ConnectionSettingsRules.normalizeApiKey(apiKeyInput)
        if (host.isEmpty() || key.isEmpty()) {
            bleSecretFetchError =
                "Fill the scooter host and API key in the connection settings above " +
                    "(or pair first), then try again."
            bleSecretFetchMessage = null
            return
        }
        val port = ConnectionSettingsRules.parsePort(portInput)
        if (port == null) {
            bleSecretFetchError =
                "Enter a valid port in the connection settings above, then try again."
            bleSecretFetchMessage = null
            return
        }
        hostInput = host
        portInput = port.toString()
        apiKeyInput = key
        bleSecretFetchError = null
        bleSecretFetchMessage = null
        // Set synchronously so the button disables before the IO call starts.
        isFetchingBleSecret = true
        AppLog.i(
            TAG_BLE,
            "BLE secret fetch attempt host=$host port=$port " +
                "api_key=${LogMasking.maskApiKey(key)}",
        )
        bleSecretFetchJob = viewModelScope.launch {
            try {
                when (val result = withContext(Dispatchers.IO) { api.bleSecret(host, port, key) }) {
                    is ApiResult.Success -> when (val fetched = result.value) {
                        is BleSecretFetchResult.Success -> {
                            // The mapper already validated the hex; validate
                            // again before saving, exactly like saveBleSecret.
                            val parsed = BleUnlockAuth.parseSecretHex(fetched.secretHex)
                            if (parsed == null) {
                                bleSecretFetchError =
                                    "Scooter returned an invalid BLE secret — nothing was saved."
                                AppLog.w(TAG_BLE, "BLE secret fetch: invalid secret, not saved")
                            } else {
                                settingsStore.saveBleSecretHex(
                                    BleUnlockAuth.formatSecretHex(parsed),
                                )
                                parsed.fill(0)
                                settingsStore.save(ConnectionSettings(host, port, key))
                                bleSecretInput = ""
                                bleSecretSaved = true
                                bleSecretError = null
                                bleSecretMessage = null
                                bleSecretFetchError = null
                                bleSecretFetchMessage =
                                    "BLE secret fetched from scooter and saved."
                                AppLog.i(TAG_BLE, "BLE secret fetched from scooter and saved")
                            }
                        }
                        BleSecretFetchResult.NotProvisioned -> {
                            bleSecretFetchError =
                                "Scooter has no BLE secret yet — generate one in S1Scope Node " +
                                    "(BLE unlock section), Apply, then try again."
                            AppLog.w(TAG_BLE, "BLE secret fetch: scooter has no BLE secret (404)")
                        }
                        BleSecretFetchResult.Unauthorized -> {
                            bleSecretFetchError =
                                "Scooter rejected the API key — re-pair/update the connection " +
                                    "settings, then try again."
                            AppLog.w(TAG_BLE, "BLE secret fetch: API key rejected (401)")
                        }
                        BleSecretFetchResult.InvalidResponse -> {
                            bleSecretFetchError =
                                "Scooter returned an invalid BLE secret response — nothing " +
                                    "was saved. Check the scooter service version, then try again."
                            AppLog.w(TAG_BLE, "BLE secret fetch: invalid response, not saved")
                        }
                        is BleSecretFetchResult.HttpError -> {
                            bleSecretFetchError =
                                "Scooter returned HTTP ${fetched.status} at $host:$port while " +
                                    "fetching the BLE secret. Nothing was saved; try again."
                            AppLog.w(
                                TAG_BLE,
                                "BLE secret fetch http ${fetched.status} at $host:$port",
                            )
                        }
                    }
                    is ApiResult.HttpError -> {
                        // Unreachable through ScooterApi.execute today (HTTP
                        // statuses arrive as the mapped result above), but
                        // keep the transport-level error honest if that changes.
                        bleSecretFetchError =
                            "Scooter returned HTTP ${result.status} at $host:$port while " +
                                "fetching the BLE secret. Nothing was saved; try again."
                        AppLog.w(TAG_BLE, "BLE secret fetch http ${result.status} at $host:$port")
                    }
                    is ApiResult.NetworkError -> {
                        val detail = LogMasking.redact(result.message, key).removeSuffix(".")
                        bleSecretFetchError =
                            "Could not reach the scooter at $host:$port to fetch the BLE " +
                                "secret. $detail Nothing was saved."
                        AppLog.w(TAG_BLE, "BLE secret fetch network error at $host:$port: $detail")
                    }
                }
            } finally {
                isFetchingBleSecret = false
            }
        }
    }

    /**
     * One-tap BLE provisioning from the phone: asks the paired scooter over
     * its authenticated LAN API to generate a secret when needed and enable
     * connection unlock (optionally proximity too), then fetches and saves
     * the secret so the home Unlock/Lock button appears.
     */
    fun setupBleUnlock(enableProximity: Boolean) {
        if (isSettingUpBle || isFetchingBleSecret) return
        val host = ConnectionSettingsRules.normalizeHost(hostInput)
        val key = ConnectionSettingsRules.normalizeApiKey(apiKeyInput)
        if (host.isEmpty() || key.isEmpty()) {
            bleSecretFetchError =
                "Fill the scooter host and API key in the connection settings above " +
                    "(or pair first), then try again."
            bleSecretFetchMessage = null
            return
        }
        val port = ConnectionSettingsRules.parsePort(portInput)
        if (port == null) {
            bleSecretFetchError =
                "Enter a valid port in the connection settings above, then try again."
            bleSecretFetchMessage = null
            return
        }
        hostInput = host
        portInput = port.toString()
        apiKeyInput = key
        bleSecretFetchError = null
        bleSecretFetchMessage = null
        isSettingUpBle = true
        AppLog.i(
            TAG_BLE,
            "BLE setup attempt host=$host port=$port proximity=$enableProximity " +
                "api_key=${LogMasking.maskApiKey(key)}",
        )
        bleSecretFetchJob = viewModelScope.launch {
            try {
                val setupResult = withContext(Dispatchers.IO) {
                    api.bleSetup(host, port, key, true, enableProximity)
                }
                val setupError = when (setupResult) {
                    is ApiResult.Success -> when (val mapped = setupResult.value) {
                        BleSetupResult.Success -> null
                        BleSetupResult.Unauthorized ->
                            "Scooter rejected the API key — re-pair/update the connection settings."
                        is BleSetupResult.InvalidRequest ->
                            "Scooter rejected BLE setup" +
                                (mapped.detail?.let { " ($it)" } ?: "") + "."
                        BleSetupResult.InvalidResponse ->
                            "Scooter returned an invalid BLE setup response."
                        is BleSetupResult.HttpError ->
                            "Scooter returned HTTP ${mapped.status} during BLE setup."
                    }
                    is ApiResult.HttpError -> setupResult.userMessage
                    is ApiResult.NetworkError -> setupResult.message
                }
                if (setupError != null) {
                    bleSecretFetchError = setupError
                    return@launch
                }
                val fetch = withContext(Dispatchers.IO) { api.bleSecret(host, port, key) }
                when (fetch) {
                    is ApiResult.Success -> when (val fetched = fetch.value) {
                        is BleSecretFetchResult.Success -> {
                            val parsed = BleUnlockAuth.parseSecretHex(fetched.secretHex)
                            if (parsed == null) {
                                bleSecretFetchError =
                                    "Scooter returned an invalid BLE secret — nothing was saved."
                            } else {
                                settingsStore.saveBleSecretHex(
                                    BleUnlockAuth.formatSecretHex(parsed),
                                )
                                parsed.fill(0)
                                settingsStore.save(ConnectionSettings(host, port, key))
                                bleSecretInput = ""
                                bleSecretSaved = true
                                bleSecretError = null
                                bleSecretMessage = null
                                bleSecretFetchError = null
                                bleSecretFetchMessage = buildString {
                                    append("BLE unlock set up on the scooter and saved.")
                                    if (enableProximity) {
                                        append(
                                            " Proximity unlock is enabled on the scooter; " +
                                                "turn on \"Advertise for proximity unlock\" below."
                                        )
                                    }
                                }
                                AppLog.i(TAG_BLE, "BLE setup completed and secret saved")
                            }
                        }
                        BleSecretFetchResult.NotProvisioned -> {
                            bleSecretFetchError =
                                "Scooter enabled BLE but did not return a secret — check the node version."
                        }
                        BleSecretFetchResult.Unauthorized -> {
                            bleSecretFetchError =
                                "Scooter rejected the API key while fetching the BLE secret."
                        }
                        BleSecretFetchResult.InvalidResponse -> {
                            bleSecretFetchError =
                                "Scooter returned an invalid BLE secret response — nothing was saved."
                        }
                        is BleSecretFetchResult.HttpError -> {
                            bleSecretFetchError =
                                "Scooter returned HTTP ${fetched.status} while fetching the BLE secret."
                        }
                    }
                    is ApiResult.HttpError -> bleSecretFetchError = fetch.userMessage
                    is ApiResult.NetworkError -> bleSecretFetchError = fetch.message
                }
            } finally {
                isSettingUpBle = false
            }
        }
    }

    /**
     * Runs one BLE connection command with the saved secret: unlock when the
     * scooter is locked (or its lock state is unknown), lock when the latest
     * telemetry says it is unlocked. The client suspends on GATT callbacks
     * (no thread is blocked), so launching on the ViewModel scope is
     * correct; progress is mirrored from [BleUnlockClient.state]. Permission
     * checks/requests happen in the UI at the moment of the tap, before this
     * is called.
     */
    fun lockOrUnlockViaBle() {
        val progress = bleUnlockProgress
        if (
            progress is BleUnlockProgress.Scanning ||
            progress is BleUnlockProgress.Connecting ||
            progress is BleUnlockProgress.Authenticating
        ) {
            return
        }
        val secret = settingsStore.bleSecretBytes()
        if (secret == null) {
            bleUnlockClient.reportFailure(
                "Save a valid BLE secret first (64 hex characters).",
            )
            return
        }
        // Same source as the button label: the last confirmed BLE state when
        // telemetry has not caught up, otherwise telemetry. Using
        // scooterState alone here sent unlock again after an unlock when
        // polling was stale.
        val locking = bleActionIsLock
        bleUnlockJob = viewModelScope.launch {
            val outcome = bleUnlockClient.unlock(secret, locking)
            secret.fill(0)
            if (outcome is BleUnlockProgress.Done &&
                outcome.resultCode == BleUnlockProtocol.RESULT_ACCEPTED
            ) {
                // Confirmed by the scooter: the button now offers the
                // opposite action.
                bleLastLockedHint = locking
            }
            val message = when (outcome) {
                is BleUnlockProgress.Done -> outcome.message
                is BleUnlockProgress.Failed -> outcome.message
                else -> "cancelled"
            }
            AppLog.i(TAG_BLE, "BLE ${if (locking) "lock" else "unlock"} finished: $message")
        }
    }

    /** Honest denial message when the runtime permission request is refused. */
    fun onBlePermissionsDenied(forProximity: Boolean) {
        if (forProximity) {
            bleProximityError =
                "Bluetooth permission denied — proximity advertising needs the Bluetooth " +
                    "permission (Nearby devices on Android 12+)."
            AppLog.w(TAG_BLE, "BLE proximity permission denied")
        } else {
            bleUnlockClient.reportFailure(
                "Bluetooth permission denied — BLE unlock needs the Bluetooth permission " +
                    "(Nearby devices on Android 12+; Location is also used for BLE scanning " +
                    "on Android 11 and older).",
            )
            AppLog.w(TAG_BLE, "BLE unlock permission denied")
        }
    }

    /**
     * The proximity toggle. Turning it on explicitly starts the foreground
     * advertising service (the only place it is ever started); turning it
     * off persists the choice and stops the service. Requires a valid saved
     * secret; a start failure flips the toggle back off with an explanation.
     */
    fun setBleProximityAdvertising(enabled: Boolean) {
        if (!enabled) {
            bleProximityEnabled = false
            settingsStore.setBleProximityEnabled(false)
            bleProximityError = null
            BleProximityService.stop(getApplication())
            AppLog.i(TAG_BLE, "BLE proximity advertising turned off")
            return
        }
        if (!settingsStore.hasBleSecret()) {
            bleProximityEnabled = false
            bleProximityError =
                "Save a valid BLE secret before advertising for proximity unlock."
            return
        }
        bleProximityEnabled = true
        settingsStore.setBleProximityEnabled(true)
        bleProximityError = null
        try {
            BleProximityService.start(getApplication())
            AppLog.i(TAG_BLE, "BLE proximity advertising turned on")
        } catch (error: Exception) {
            bleProximityEnabled = false
            settingsStore.setBleProximityEnabled(false)
            bleProximityError =
                "Could not start proximity advertising. See the app log for details."
            AppLog.w(TAG_BLE, "BLE proximity start failed: ${error.message}")
        }
    }

    /**
     * Re-arms proximity advertising when the user left the toggle on but the
     * foreground service is not running (phone reboot, process death). The
     * service is not sticky by design, so the persisted toggle alone would
     * otherwise show "on" while nothing advertises. Called from app open (a
     * foreground moment); never from a receiver or the background.
     */
    private fun rearmProximityAdvertisingIfEnabled() {
        if (!bleProximityEnabled || !bleSecretSaved) return
        if (BleProximityStatus.state.value is BleProximityAdvertisingState.Advertising) return
        try {
            BleProximityService.start(getApplication())
            AppLog.i(TAG_BLE, "BLE proximity advertising re-armed on app open")
        } catch (error: Exception) {
            bleProximityError =
                "Could not restart proximity advertising. See the app log for details."
            AppLog.w(TAG_BLE, "BLE proximity re-arm failed: ${error.message}")
        }
    }

    /**
     * Validates, persists and applies the relay form; restarts the client.
     *
     * The relay host/port are only required while the relay fallback is
     * enabled: with it off, sync can still run against the local scooter
     * endpoint from the saved LAN connection.
     */
    fun saveRelaySettings() {
        val host = relayHostInput.trim()
        val port = relayPortInput.trim().toIntOrNull()
        if (relayEnabled && host.isEmpty()) {
            relaySettingsError = "Relay host is required."
            return
        }
        if (relayEnabled && (port == null || port !in 1..65535)) {
            relaySettingsError = "Port must be a number between 1 and 65535."
            return
        }
        val relayPublicKey = relayPublicKeyInput.trim().lowercase()
        if (relayPublicKey.isNotEmpty() && Hex.decode(relayPublicKey)?.size != 32) {
            relaySettingsError = "Relay public key must be exactly 64 hex characters (32 bytes)."
            return
        }
        // Bundled key/epoch wins over an older stored pin (app-update
        // rotation); a typed override at the current epoch is kept. An
        // empty field resolves to the bundled pin.
        val (resolvedRelayPin, resolvedRelayEpoch) =
            settingsStore.resolveRelayPublicKey(relayPublicKey)
        val validPort = port?.takeIf { it in 1..65535 } ?: RelaySyncConfig.DEFAULT_PORT
        relayHostInput = host
        relayPortInput = validPort.toString()
        relayPublicKeyInput = resolvedRelayPin
        relayKeyEpoch = resolvedRelayEpoch
        relaySettingsError = null
        // copy(): keep the pinned scooter identity (learned from
        // provisioning) across relay-form saves.
        val config = relayConfig.copy(
            host = host,
            port = validPort,
            tls = relayTls,
            enabled = relayEnabled,
            phoneIdHex = relayPhoneId,
            preferLocalSync = preferLocalSync,
            relayPublicKeyHex = resolvedRelayPin,
            relayKeyEpoch = resolvedRelayEpoch,
        )
        relayConfig = config
        settingsStore.saveRelay(config)
        relayClient.stop()
        // Starts when either endpoint is usable; only an enabled-but-unusable
        // relay is a form error (a disabled relay with no local endpoint is
        // simply sync off).
        if (!relayClient.start(viewModelScope) && relayEnabled) {
            relaySettingsError =
                "Sync is not configured: enter a relay host, or save a scooter LAN connection."
        }
        // Saving relay settings is also the moment to (re)provision the
        // scooter from here, so a rotation or override lands immediately.
        pushRelayKeysFromSavedSettings()
    }

    /**
     * One-tap setup for the hosted developer relay: fills the endpoint and
     * bundled pinned key, enables relay sync, and prefers it over the local
     * scooter endpoint. The relay uses TLS and authenticated device streams;
     * payload-level end-to-end encryption is not implemented yet.
     */
    fun connectToDeveloperRelay() {
        relayHostInput = DeveloperRelay.HOST
        relayPortInput = DeveloperRelay.PORT.toString()
        relayTls = DeveloperRelay.TLS
        relayPublicKeyInput = DeveloperRelay.PUBLIC_KEY_HEX
        relayEnabled = true
        preferLocalSync = false
        relaySettingsError = null
        saveRelaySettings()
    }

    /**
     * Manual "Send relay keys to scooter": pushes this phone's id, identity
     * public key and the effective relay pin/epoch to the paired scooter
     * over the LAN (`POST /api/v1/companion/provision`), using the
     * connection-form host/port/API key exactly like
     * [fetchBleSecretFromScooter]. The pin sent is resolved from the form
     * field, so an unsaved advanced override also works.
     */
    fun pushRelaySettingsToScooter() {
        if (isPushingRelayKeys) return
        val host = ConnectionSettingsRules.normalizeHost(hostInput)
        val key = ConnectionSettingsRules.normalizeApiKey(apiKeyInput)
        if (host.isEmpty() || key.isEmpty()) {
            relayProvisionError =
                "Save a scooter LAN connection (or pair first), then try again."
            relayProvisionMessage = null
            return
        }
        val port = ConnectionSettingsRules.parsePort(portInput)
        if (port == null) {
            relayProvisionError =
                "Enter a valid scooter port in the connection settings, then try again."
            relayProvisionMessage = null
            return
        }
        val typedPin = relayPublicKeyInput.trim().lowercase()
        if (typedPin.isNotEmpty() && Hex.decode(typedPin)?.size != 32) {
            relayProvisionError =
                "Relay public key must be exactly 64 hex characters (32 bytes)."
            relayProvisionMessage = null
            return
        }
        val (pin, epoch) = settingsStore.resolveRelayPublicKey(typedPin)
        val config = relayConfig
        launchRelayPush(
            host, port, key, pin, epoch,
            relayHost = config.host,
            relayPort = config.port,
            relayTls = config.tls,
            syncEnabled = config.enabled,
            localSyncEnabled = true,
            manual = true,
        )
    }

    /**
     * Best-effort automatic push using the saved LAN connection, run on app
     * start and after saving relay settings. Silent on failure (the scooter
     * is usually off-LAN away from home); the manual button is the retry
     * path. Idempotent on the scooter: re-applying the same epoch is a
     * no-op update and older epochs are rejected there.
     */
    private fun pushRelayKeysFromSavedSettings() {
        val saved = settingsStore.load()
        val host = ConnectionSettingsRules.normalizeHost(saved.host)
        val key = ConnectionSettingsRules.normalizeApiKey(saved.apiKey)
        if (host.isEmpty() || key.isEmpty()) return
        val config = relayConfig
        launchRelayPush(
            host, saved.port, key,
            config.relayPublicKeyHex, config.relayKeyEpoch,
            relayHost = config.host,
            relayPort = config.port,
            relayTls = config.tls,
            syncEnabled = config.enabled,
            localSyncEnabled = true,
            manual = false,
        )
    }

    private fun launchRelayPush(
        host: String,
        port: Int,
        apiKey: String,
        relayPinHex: String,
        relayEpoch: Int,
        relayHost: String,
        relayPort: Int,
        relayTls: Boolean,
        syncEnabled: Boolean,
        localSyncEnabled: Boolean,
        manual: Boolean,
    ) {
        if (isPushingRelayKeys) return
        isPushingRelayKeys = true
        if (manual) {
            relayProvisionError = null
            relayProvisionMessage = null
        }
        AppLog.i(
            TAG_RELAY,
            "relay provision push attempt host=$host port=$port epoch=$relayEpoch " +
                "api_key=${LogMasking.maskApiKey(apiKey)}",
        )
        // Capture the payload synchronously from the store, not from the
        // Compose state vars inside the IO coroutine: the startup auto-push
        // runs from init, where the state vars may not have settled yet.
        val resolvedPhoneIdHex = settingsStore.loadRelay().phoneIdHex
        val resolvedIdentityHex = Hex.encode(relayIdentity.publicKey)
        relayProvisionJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    api.companionProvision(
                        host, port, apiKey,
                        phoneIdHex = resolvedPhoneIdHex,
                        phoneIdentityPublicKeyHex = resolvedIdentityHex,
                        relayPublicKeyHex = relayPinHex,
                        relayKeyEpoch = relayEpoch,
                        relayHost = relayHost,
                        relayPort = relayPort,
                        relayTls = relayTls,
                        syncEnabled = syncEnabled,
                        localSyncEnabled = localSyncEnabled,
                    )
                }
                when (result) {
                    is ApiResult.Success -> when (val provisioned = result.value) {
                        is CompanionProvisionResult.Success -> {
                            relayKeyEpoch = provisioned.epoch
                            // Nodes that support end-to-end encryption return
                            // their routing identity here; pin it so batches
                            // and live frames can be decrypted (and the node
                            // now knows this app understands envelope v2).
                            val scooterId = provisioned.scooterIdHex
                            val scooterKey = provisioned.scooterIdentityPublicKeyHex
                            if (scooterId != null && scooterKey != null) {
                                settingsStore.saveScooterIdentity(scooterId, scooterKey)
                                if (relayConfig.scooterIdHex != scooterId ||
                                    relayConfig.scooterIdentityPublicKeyHex != scooterKey
                                ) {
                                    val updated = relayConfig.copy(
                                        scooterIdHex = scooterId,
                                        scooterIdentityPublicKeyHex = scooterKey,
                                    )
                                    relayConfig = updated
                                    settingsStore.saveRelay(updated)
                                    AppLog.i(
                                        TAG_RELAY,
                                        "scooter identity pinned for end-to-end encryption",
                                    )
                                }
                            }
                            if (manual) {
                                // Like the BLE-secret fetch: persist the LAN
                                // settings only after the scooter accepted them.
                                settingsStore.save(ConnectionSettings(host, port, apiKey))
                                hostInput = host
                                portInput = port.toString()
                                apiKeyInput = apiKey
                                relayProvisionMessage =
                                    "Relay keys sent to scooter (epoch ${provisioned.epoch})."
                            } else {
                                relayProvisionMessage =
                                    "Relay keys re-sent to scooter (epoch ${provisioned.epoch})."
                            }
                            AppLog.i(
                                TAG_RELAY,
                                "relay provision push ok epoch=${provisioned.epoch} manual=$manual",
                            )
                        }
                        CompanionProvisionResult.RollbackRejected -> {
                            if (manual) {
                                relayProvisionError =
                                    "The scooter already holds a newer relay key — " +
                                        "update this phone app, then try again (409)."
                            }
                            AppLog.w(TAG_RELAY, "relay provision push: epoch rollback rejected")
                        }
                        CompanionProvisionResult.Unauthorized -> {
                            if (manual) {
                                relayProvisionError =
                                    "Scooter rejected the API key — re-pair/update the " +
                                        "connection settings, then try again (401)."
                            }
                            AppLog.w(TAG_RELAY, "relay provision push: API key rejected (401)")
                        }
                        is CompanionProvisionResult.InvalidRequest -> {
                            if (manual) {
                                relayProvisionError =
                                    "Scooter rejected the relay keys" +
                                        (provisioned.detail?.let { " ($it)" } ?: "") +
                                        " — check Relay settings and Save again."
                            }
                            AppLog.w(
                                TAG_RELAY,
                                "relay provision push: invalid request " +
                                    "(${LogMasking.detail(provisioned.detail)})",
                            )
                        }
                        CompanionProvisionResult.InvalidResponse -> {
                            if (manual) {
                                relayProvisionError =
                                    "Scooter returned an invalid provisioning response."
                            }
                            AppLog.w(TAG_RELAY, "relay provision push: invalid response")
                        }
                        is CompanionProvisionResult.HttpError -> {
                            if (manual) {
                                relayProvisionError =
                                    "Scooter returned HTTP ${provisioned.status}."
                            }
                            AppLog.w(
                                TAG_RELAY,
                                "relay provision push http ${provisioned.status} at $host:$port",
                            )
                        }
                    }
                    is ApiResult.HttpError ->
                        if (manual) relayProvisionError = result.userMessage
                    is ApiResult.NetworkError ->
                        if (manual) relayProvisionError = result.message
                }
            } finally {
                isPushingRelayKeys = false
            }
        }
    }

    fun loadSyncHistory() {
        viewModelScope.launch {
            syncGaps = syncRepository.gapsOnIo()
            syncedSummaries = syncRepository.summariesOnIo()
            refreshLastSyncedTelemetry()
        }
    }

    /**
     * Loads every synced record and segments it into charge sessions for the
     * charge history menu. Runs off the main thread; the analyzer is pure.
     */
    fun loadChargeSessions() {
        if (chargeSessionsLoading) return
        viewModelScope.launch {
            chargeSessionsLoading = true
            try {
                chargeSessions = withContext(Dispatchers.IO) {
                    ChargeSessionAnalyzer.analyze(controller.database.allSyncedSamples())
                }
            } catch (error: Exception) {
                AppLog.w(TAG_CONNECT, "charge history load failed: ${error.message}")
            } finally {
                chargeSessionsLoading = false
            }
        }
    }

    fun loadHistory() {
        viewModelScope.launch {
            historyLoading = true
            rideSummaries = rides.rides(packCapacityWh)
            syncedSummaries = syncRepository.summariesOnIo()
            syncGaps = syncRepository.gapsOnIo()
            // Estimates are a pure function of the synced stream: rebuild
            // them wholesale here so opening history always presents rows
            // counted from everything synced so far (idempotent, no
            // duplicates — see RideDatabase.rebuildBatteryHealthEstimates).
            refreshBatteryHealthEstimates()
            refreshLastSyncedTelemetry()
            historyLoading = false
        }
    }

    /**
     * Rebuilds battery estimates for every scooter, then loads the primary
     * scooter's (the most recently synced one's, the first summary) rows for
     * the history card. Also refreshes [syncedSummaries] so a post-import
     * refresh cannot leave that list stale.
     */
    /** Refreshes the newest synced record used as the home-screen fallback. */
    private suspend fun refreshLastSyncedTelemetry() {
        val latest = try {
            syncRepository.latestSyncedSampleOnIo()
        } catch (error: Exception) {
            AppLog.w(TAG_CONNECT, "last-synced load failed: ${error.message}")
            return
        }
        lastSyncedTelemetry = latest?.let {
            LastSyncedTelemetry(state = it.toScooterState(), syncedAtMillis = it.receivedAtMillis)
        }
    }

    private suspend fun refreshBatteryHealthEstimates() {
        batteryHealthRefreshMutex.withLock {
            rides.rebuildBatteryHealthEstimates()
            syncedSummaries = syncRepository.summariesOnIo()
            val primary = syncedSummaries.firstOrNull()?.scooterIdHex
            batteryHealthEstimates = primary?.let { rides.batteryHealthEstimates(it) }
                ?: emptyList()
        }
    }

    /** Debounced post-import rebuild; a burst of batches coalesces into one. */
    private fun scheduleBatteryHealthRefresh() {
        batteryHealthRefreshJob?.cancel()
        batteryHealthRefreshJob = viewModelScope.launch {
            delay(BATTERY_HEALTH_REFRESH_DEBOUNCE_MS)
            refreshBatteryHealthEstimates()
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
            // A backlog larger than the detail cap shows the newest window:
            // start at the (total - MAX_RECORDS)-th stored record instead of
            // loading only the oldest 100k (which hid everything newer).
            val skipped = (total - SyncedHistoryPaging.MAX_RECORDS).coerceAtLeast(0)
            val firstNewestSequence = if (skipped > 0) {
                syncRepository.sequenceAtOnIo(summary.scooterIdHex, skipped)
            } else {
                null
            }
            var after = SyncedHistoryPaging.windowStartAfter(
                total = total,
                maxRecords = SyncedHistoryPaging.MAX_RECORDS,
                firstNewestSequence = firstNewestSequence,
            )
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

    /**
     * Fetch the static release manifest and compare its versionCode with this
     * build. [silent] is used at startup so a failed check produces no message;
     * a manual check from Settings reports up-to-date/error.
     *
     * Silent checks are throttled to roughly once every 3 days (persisted in
     * [SettingsStore]) so cold starts do not hit the manifest every launch;
     * a manual check always runs and re-arms the throttle.
     */
    fun checkForUpdates(silent: Boolean = false) {
        if (checkingForUpdate) return
        val now = System.currentTimeMillis()
        if (silent && !UpdateChecker.isSilentCheckDue(settingsStore.lastUpdateCheckAtMillis(), now)) return
        settingsStore.setLastUpdateCheckAtMillis(now)
        viewModelScope.launch {
            checkingForUpdate = true
            if (!silent) updateCheckMessage = null
            if (nodeReleaseInfo == null) {
                nodeReleaseInfo = withContext(Dispatchers.IO) {
                    UpdateChecker.fetch(timeoutMs = 8000, component = "node")
                }
            }
            val info = withContext(Dispatchers.IO) { UpdateChecker.fetch() }
            checkingForUpdate = false
            if (info == null) {
                if (!silent) {
                    updateCheckMessage =
                        "Could not check for updates. Check your internet connection and try again."
                }
                return@launch
            }
            if (UpdateChecker.isNewer(BuildConfig.VERSION_CODE, info)) {
                updateInfo = info
                updateDialogVisible = true
                updateCheckMessage = null
            } else if (!silent) {
                updateCheckMessage =
                    "S1Scope Mobile is up to date (${BuildConfig.VERSION_NAME})."
            }
        }
    }

    fun dismissUpdateDialog() {
        updateDialogVisible = false
    }

    // -- Installing/updating S1Scope Node from this phone -------------------

    private fun resolveNodeHost(): String =
        nodeHostInput.trim()
            .ifBlank { hostInput.trim() }
            .ifBlank { settingsStore.load().host }
            .ifBlank { discovery.state.value.scooters.firstOrNull()?.host.orEmpty() }

    /** Seed the Node-install host field from the saved/discovered scooter once. */
    fun seedNodeHost() {
        if (nodeHostInput.isBlank()) nodeHostInput = resolveNodeHost()
    }

    private fun loadNodeAdbKey() {
        viewModelScope.launch {
            nodeAdbPublicKey = withContext(Dispatchers.IO) {
                runCatching { NodeInstaller.publicKeyLine(getApplication()) }.getOrNull()
            }
        }
    }

    /** Fetch the manifest's Node release (also fetched by [checkForUpdates]). */
    fun refreshNodeRelease() {
        if (nodeReleaseInfo != null) return
        viewModelScope.launch {
            nodeReleaseInfo = withContext(Dispatchers.IO) {
                UpdateChecker.fetch(timeoutMs = 8000, component = "node")
            }
        }
    }

    /** Read the Node version installed on the scooter over ADB, if reachable. */
    fun checkNodeOnScooter() {
        if (nodeBusy) return
        val host = resolveNodeHost()
        if (host.isBlank()) {
            nodeMessage = "Enter the scooter's address first (same Wi-Fi as the scooter), then check again."
            nodeIsError = true
            return
        }
        nodeHostInput = host
        nodeBusy = true
        nodeStage = "Checking the scooter…"
        nodeMessage = null
        nodeIsError = false
        nodeJob = viewModelScope.launch {
            when (val result = NodeInstaller.nodeStatus(getApplication(), host)) {
                is NodeInstaller.StatusResult.Ok -> {
                    nodeInstalled = result.installed
                    nodeStatusChecked = true
                    nodeMessage = if (result.installed == null) {
                        "S1Scope Node is not installed on this scooter yet."
                    } else {
                        "S1Scope Node ${result.installed.versionName} is installed on this scooter."
                    }
                }
                NodeInstaller.StatusResult.Unauthorized -> {
                    nodeStatusChecked = true
                    nodeMessage = "This phone is not authorized for ADB on this scooter yet. " +
                        "Use “Set up scooter access” below."
                    nodeIsError = true
                    loadNodeAdbKey()
                }
                is NodeInstaller.StatusResult.Unreachable -> {
                    nodeMessage = "Could not reach the scooter at $host. Join the same Wi-Fi as the scooter and try again."
                    nodeIsError = true
                }
            }
            nodeBusy = false
            nodeStage = null
        }
    }

    /** Authorize this phone's ADB key on the scooter (preserving other keys). */
    fun setupNodeAdbAccess() {
        if (nodeBusy) return
        val host = resolveNodeHost()
        if (host.isBlank()) {
            nodeMessage = "Enter the scooter's address first (same Wi-Fi as the scooter), then try again."
            nodeIsError = true
            return
        }
        nodeHostInput = host
        nodeBusy = true
        nodeStage = "Setting up scooter access…"
        nodeMessage = null
        nodeIsError = false
        nodeJob = viewModelScope.launch {
            val error = NodeInstaller.setupAdbAccess(getApplication(), host)
            nodeBusy = false
            nodeStage = null
            if (error == null) {
                nodeMessage = "Scooter access is set up. Now check or install S1Scope Node."
                checkNodeOnScooter()
            } else {
                nodeMessage = error
                nodeIsError = true
                loadNodeAdbKey()
            }
        }
    }

    /** Download, verify, install/update and start S1Scope Node on the scooter. */
    fun installOrUpdateNode() {
        if (nodeBusy) return
        val host = resolveNodeHost()
        if (host.isBlank()) {
            nodeMessage = "Enter the scooter's address first (same Wi-Fi as the scooter), then try again."
            nodeIsError = true
            return
        }
        nodeHostInput = host
        nodeBusy = true
        nodeProgress = null
        nodeStage = "Checking for the latest S1Scope Node…"
        nodeMessage = null
        nodeIsError = false
        nodeJob = viewModelScope.launch {
            val info = nodeReleaseInfo ?: withContext(Dispatchers.IO) {
                UpdateChecker.fetch(timeoutMs = 8000, component = "node")
            }
            if (info == null) {
                nodeBusy = false
                nodeStage = null
                nodeMessage = "Could not check for the latest S1Scope Node. Check your internet connection and try again."
                nodeIsError = true
                return@launch
            }
            nodeReleaseInfo = info
            val result = NodeInstaller.install(
                context = getApplication(),
                host = host,
                info = info,
                onStage = { nodeStage = it },
                onProgress = NodeInstaller.Progress { nodeProgress = it },
            )
            nodeBusy = false
            nodeStage = null
            nodeProgress = null
            when (result) {
                is NodeInstaller.InstallResult.Success -> {
                    nodeInstalled = result.installed
                    nodeStatusChecked = true
                    nodeMessage = "S1Scope Node ${result.installed.versionName} is installed and starting on the scooter. " +
                        "Pair with the code on its dash."
                }
                NodeInstaller.InstallResult.Unauthorized -> {
                    nodeMessage = "The scooter still does not accept this phone. " +
                        "Use “Set up scooter access”, or authorize this phone's key below from a computer."
                    nodeIsError = true
                    loadNodeAdbKey()
                }
                is NodeInstaller.InstallResult.Failed -> {
                    nodeMessage = result.message
                    nodeIsError = true
                }
            }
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
        // The BLE proximity service is intentionally left running: it is an
        // explicit user toggle with its own foreground notification, not
        // tied to this ViewModel's lifetime. The connection-unlock client
        // holds no resources between runs. The secret is never logged here.
        // The session controller owns polling and the database now; an
        // activity going away must not stop a ride or close the shared DB.
    }

    private companion object {
        const val TAG_CONNECT = "Connection"
        const val TAG_BLE = "BleUnlock"
        const val TAG_RELAY = "RelaySync"

        /** Enough for five digits and two decimals, e.g. "1170.25". */
        const val MAX_PACK_CAPACITY_INPUT = 8

        /** Quiet window after a sync import before estimates are rebuilt. */
        const val BATTERY_HEALTH_REFRESH_DEBOUNCE_MS: Long = 1_500L
    }
}
