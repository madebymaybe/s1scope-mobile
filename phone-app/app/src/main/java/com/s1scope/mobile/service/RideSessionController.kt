package com.s1scope.mobile.service

import android.content.Context
import com.s1scope.mobile.AppVisibility
import com.s1scope.mobile.data.ApiResult
import com.s1scope.mobile.data.BatteryHealthResolver
import com.s1scope.mobile.data.OpenRide
import com.s1scope.mobile.data.RideDatabase
import com.s1scope.mobile.data.RideInput
import com.s1scope.mobile.data.RideRecorderConfig
import com.s1scope.mobile.data.RideRecovery
import com.s1scope.mobile.data.RideRepository
import com.s1scope.mobile.data.RideSession
import com.s1scope.mobile.data.RideSessionAction
import com.s1scope.mobile.data.ScooterApi
import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.data.SettingsStore
import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.log.LogMasking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Everything the live screen and the notification render.
 *
 * [polling] mirrors whether the poll job is running: true from
 * [RideSessionController.startSession] until the job pauses (backgrounded
 * idle / service stopped idle) or the session disconnects. It is distinct
 * from [connected] — a session can stay connected (and configured) with
 * polling paused — which is what lets the ViewModel tell "resume polling"
 * from "polling already live" on a network return.
 */
data class RideSessionState(
    val connected: Boolean = false,
    val polling: Boolean = false,
    val host: String = "",
    val port: Int = 0,
    val scooterState: ScooterState? = null,
    val lastPollAt: Long? = null,
    val lastPollFailed: Boolean = false,
    val error: String? = null,
    val recording: Boolean = false,
    val rideId: Long? = null,
    val rideStartedAt: Long? = null,
    val rideSampleCount: Int = 0,
    val rideDistanceKm: Double = 0.0,
    val serviceRunning: Boolean = false,
)

/**
 * Process-wide owner of the polling loop and the ride recording session.
 *
 * It is deliberately a singleton independent of any activity or service
 * instance: the controller does the work, and the ViewModel only observes
 * [state]. The pure start / append / end and crash-recovery policy lives in
 * [RideSession], which is what the JVM tests exercise.
 *
 * The foreground service is *not* the owner any more: the scooter caches
 * telemetry itself, so the phone keeps no persistent service merely for
 * being connected. Polling runs in-process while the app is foreground
 * (live telemetry) and during an active local ride; the service is promoted
 * only when a local ride becomes active, and stops when it ends. Idle and
 * backgrounded, polling pauses and rides are recovered from the scooter
 * cache via the separate local/relay sync client. The pure decisions behind
 * this split live in [rideServiceDecision] / [shouldKeepPolling].
 */
class RideSessionController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val settings = SettingsStore(appContext)

    /**
     * Shared battery-health hysteresis, owned here because this controller
     * is the process-wide poll owner: the instance is handed to both this
     * controller's [ScooterApi] (the poll loop) and the ViewModel's
     * connect-probe API, so a held last-valid health reading (see
     * [com.s1scope.mobile.data.BatteryHealthResolver]) is one continuous
     * presentation across polls instead of resetting per client. Reset on
     * disconnect / session-endpoint change so one scooter's held health
     * can never bleed into another session.
     */
    internal val batteryHealthResolver = BatteryHealthResolver()
    private val api = ScooterApi(batteryHealthResolver = batteryHealthResolver)

    /** One SQLite helper for the whole process (rides and relay ledger). */
    val database: RideDatabase = RideDatabase(appContext)
    val repository = RideRepository(database)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(RideSessionState())
    val state: StateFlow<RideSessionState> = _state.asStateFlow()

    private val _ridesChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits after a ride row is opened, updated into history or closed. */
    val ridesChanged: SharedFlow<Unit> = _ridesChanged.asSharedFlow()

    private val sessionLock = Any()
    private val connectionLock = Any()
    private var session = RideSession()

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var recoveryWatchdog: Job? = null
    private var host = ""
    private var port = 0
    private var apiKey = ""

    // Recovery from a previous process runs once, before polling starts, so a
    // restarted service cannot create a second ride next to a stale open one.
    private val recoveryDone = CompletableDeferred<Unit>()
    private val _recoverySettled = MutableStateFlow(false)

    /**
     * True once open-ride recovery has finished (an adopted ride, if any, is
     * already published). The service uses it to tell a genuine idle state —
     * where it must stop rather than show a waiting notification — from a
     * sticky restart that is still waiting for recovery to adopt a ride.
     */
    val recoverySettled: StateFlow<Boolean> = _recoverySettled.asStateFlow()

    init {
        scope.launch {
            try {
                recoverOpenRides()
            } catch (error: Exception) {
                AppLog.w(TAG_RIDE, "open ride recovery failed: ${error.message}")
            } finally {
                _recoverySettled.value = true
                recoveryDone.complete(Unit)
            }
        }
    }

    // --- connection / service lifecycle ----------------------------------

    /** Starts (or keeps) the polling loop for [host]:[port]. */
    fun startSession(
        host: String,
        port: Int,
        apiKey: String,
        initialState: ScooterState? = null,
    ) {
        if (host.isBlank() || port <= 0) return
        val endpointChanged = synchronized(connectionLock) {
            val changed = this.host.isNotBlank() &&
                (this.host != host || this.port != port)
            this.host = host
            this.port = port
            this.apiKey = apiKey
            changed
        }
        // A held battery-health value belongs to the previous scooter
        // session; never carry it across an endpoint change. (Same-host
        // resumes/reconnects keep the hold: it is the same BMS flapping.)
        if (endpointChanged) batteryHealthResolver.reset()
        settings.setRecordingEnabled(true)
        recoveryWatchdog?.cancel()
        recoveryWatchdog = null
        _state.update {
            it.copy(
                connected = true,
                polling = true,
                host = host,
                port = port,
                scooterState = initialState ?: it.scooterState,
                lastPollAt = if (initialState != null) clock() else it.lastPollAt,
                lastPollFailed = false,
                error = null,
            )
        }
        if (pollJob == null) {
            AppLog.i(TAG_POLL, "polling started host=$host port=$port")
            pollJob = scope.launch {
                recoveryDone.await()
                while (isActive && _state.value.connected) {
                    pollOnce()
                    delay(POLL_INTERVAL_MS)
                }
            }
        }
    }

    /** The service is now in the foreground (only ever during an active ride). */
    fun onServiceStarted() {
        _state.update { it.copy(serviceRunning = true) }
    }

    /**
     * The service is going away. Polling is no longer tied to the service:
     * it keeps running in-process while the app is foreground (live
     * telemetry) or a ride is recording, and pauses only when idle in the
     * background ([shouldKeepPolling]). A ride left open here is not closed
     * speculatively — the normal end paths (ride end, Stop ride, disconnect)
     * close it before stopping the service, and anything unexpected is
     * closed or adopted by open-ride recovery on the next process start.
     * If a ride is somehow still active, the lifetime reconciliation below
     * attempts to re-promote a fresh service for it.
     */
    fun onServiceDestroyed() {
        _state.update { it.copy(serviceRunning = false) }
        val keepPolling = shouldKeepPolling(
            connected = _state.value.connected,
            recording = sessionIsRecording(),
            appForeground = AppVisibility.isForeground,
        )
        if (!keepPolling && pollJob != null) {
            pollJob?.cancel()
            pollJob = null
            _state.update { it.copy(polling = false) }
            AppLog.i(TAG_POLL, "polling paused: service stopped, idle and backgrounded")
        }
        reconcileServiceLifetime("service destroyed")
    }

    /**
     * The app came to the foreground: resume in-process polling for a
     * connected session (it may have paused while backgrounded idle) and
     * promote the foreground service if a local ride is active. Called from
     * the activity lifecycle and is idempotent — [startSession] reuses the
     * running poll job. An explicit disconnect leaves `connected` false, so
     * nothing resurrects here.
     */
    fun onAppForegrounded() {
        if (_state.value.connected) {
            val (h, p, k) = synchronized(connectionLock) { Triple(host, port, apiKey) }
            if (h.isNotBlank() && p > 0) {
                // No initial state: the retained sample/lastPollAt stay as
                // they are, so the UI's freshness check keeps meaning "when
                // a poll actually landed" until the resumed poll loop's
                // first poll replaces them (it runs immediately).
                startSession(h, p, k)
            }
        }
        reconcileServiceLifetime("app foreground")
    }

    /**
     * The app went to the background. An active ride keeps polling and is
     * promoted to (or kept in) the foreground service; idle, polling pauses
     * and no service/notification remains — rides driven meanwhile come from
     * the scooter cache via local/relay sync.
     */
    fun onAppBackgrounded() {
        reconcileServiceLifetime("app background")
        val keepPolling = shouldKeepPolling(
            connected = _state.value.connected,
            recording = sessionIsRecording(),
            appForeground = false,
        )
        if (!keepPolling && pollJob != null) {
            pollJob?.cancel()
            pollJob = null
            _state.update { it.copy(polling = false) }
            AppLog.i(
                TAG_POLL,
                "polling paused in background (idle); scooter cache/relay sync continue",
            )
        }
    }

    /**
     * Applies [rideServiceDecision] for the current session/service state:
     * starts the foreground service only for an active local ride, and stops
     * it as soon as no ride is active. Connection alone never starts it.
     */
    private fun reconcileServiceLifetime(reason: String) {
        when (rideServiceDecision(sessionIsRecording(), _state.value.serviceRunning)) {
            RideServiceDecision.START -> {
                try {
                    AppLog.i(TAG_POLL, "starting ride service ($reason): ride active")
                    RideRecordingService.ensure(appContext)
                } catch (error: Exception) {
                    // Android 12+ refuses foreground-service starts from the
                    // background. A ride is normally detected by a poll while
                    // foreground, so this is a narrow race; recording simply
                    // carries on in-process best-effort and the scooter cache
                    // remains the source of truth for the ride.
                    AppLog.w(
                        TAG_POLL,
                        "could not start ride service ($reason): ${error.message}",
                    )
                }
            }

            RideServiceDecision.STOP -> {
                AppLog.i(TAG_POLL, "stopping ride service ($reason): no active ride")
                RideRecordingService.stop(appContext)
            }

            RideServiceDecision.KEEP, RideServiceDecision.NONE -> Unit
        }
    }

    /**
     * User-initiated stop of the current ride; polling continues (in-process
     * while foreground). The foreground service stops via [endRide]'s
     * reconciliation once the ride row is closed.
     */
    fun stopRide(reason: String) {
        val end = synchronized(sessionLock) { session.onStop(clock(), reason) }
        if (end != null) {
            scope.launch { endRide(end) }
        } else {
            _state.update {
                it.copy(
                    recording = false,
                    rideId = null,
                    rideStartedAt = null,
                    rideSampleCount = 0,
                    rideDistanceKm = 0.0,
                )
            }
            reconcileServiceLifetime("stop ride (none active)")
        }
    }

    /** User-initiated disconnect: ends the ride and stops polling. */
    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        batteryHealthResolver.reset()
        recoveryWatchdog?.cancel()
        recoveryWatchdog = null
        val end = synchronized(sessionLock) { session.onStop(clock(), "disconnected") }
        if (end != null) scope.launch { endRide(end) }
        settings.setRecordingEnabled(false)
        _state.update {
            it.copy(
                connected = false,
                polling = false,
                scooterState = null,
                lastPollAt = null,
                lastPollFailed = false,
                error = null,
                recording = false,
                rideId = null,
                rideStartedAt = null,
                rideSampleCount = 0,
                rideDistanceKm = 0.0,
                serviceRunning = false,
            )
        }
        RideRecordingService.stop(appContext)
        AppLog.i(TAG_POLL, "polling stopped (disconnect)")
    }

    fun apiKeyOr(fallback: String): String = synchronized(connectionLock) {
        apiKey.ifEmpty { fallback }
    }

    // --- polling ---------------------------------------------------------

    private suspend fun pollOnce() {
        val (host, port, key) = synchronized(connectionLock) {
            Triple(this.host, this.port, this.apiKey)
        }
        val at = clock()
        val result = withContext(Dispatchers.IO) { api.state(host, port, key) }
        // A stop may have cancelled the loop while the blocking HTTP call ran.
        if (!currentCoroutineContext().isActive) return
        when (result) {
            is ApiResult.Success -> {
                _state.update {
                    it.copy(
                        scooterState = result.value,
                        lastPollAt = clock(),
                        lastPollFailed = false,
                        error = null,
                    )
                }
                AppLog.d(
                    TAG_POLL,
                    "poll ok host=$host speed=${result.value.speedKmh} " +
                        "odometer=${result.value.odometerKm} " +
                        "rideActive=${sessionIsRecording()} rideId=${sessionRideId() ?: "-"}",
                )
                recordSample(result.value, at)
            }

            is ApiResult.HttpError -> {
                _state.update { it.copy(lastPollFailed = true, error = result.userMessage) }
                AppLog.w(
                    TAG_POLL,
                    "poll http ${result.status}: ${LogMasking.detail(result.detail)}",
                )
                tickRide()
                if (result.status == 401) {
                    scope.launch { disconnect() }
                    return
                }
            }

            is ApiResult.NetworkError -> {
                _state.update { it.copy(lastPollFailed = true, error = result.message) }
                AppLog.w(TAG_POLL, "poll network error: ${result.message}")
                tickRide()
            }
        }
    }

    private suspend fun recordSample(state: ScooterState, at: Long) {
        val actions = synchronized(sessionLock) {
            // fromState carries the poll's fix (validated) onto the input;
            // insertSample below re-validates it before writing ride_samples.
            session.onSample(RideInput.fromState(at, state))
        }
        try {
            for (action in actions) {
                when (action) {
                    is RideSessionAction.Start -> {
                        val id = repository.startRide(host, action.at)
                        synchronized(sessionLock) { session.onRideStarted(id) }
                        repository.appendSample(id, state, at)
                        AppLog.i(
                            TAG_RIDE,
                            "start id=$id reason=${action.reason} host=$host " +
                                "speed=${state.speedKmh} odometer=${state.odometerKm}",
                        )
                        publishRideState()
                        _ridesChanged.tryEmit(Unit)
                        // A local ride just became active: this is the one
                        // moment the foreground service (and its notification)
                        // is promoted, so recording survives backgrounding.
                        reconcileServiceLifetime("ride started")
                    }

                    is RideSessionAction.Append -> {
                        repository.appendSample(action.rideId, state, at)
                        publishRideState()
                    }

                    is RideSessionAction.End -> endRide(action)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A locked or full database must not kill the polling loop.
            AppLog.w(TAG_RIDE, "could not persist sample: ${error.message}")
        }
    }

    private suspend fun tickRide() {
        val end = synchronized(sessionLock) { session.onTick(clock()) }
        if (end != null) endRide(end)
    }

    private suspend fun endRide(action: RideSessionAction.End) {
        try {
            repository.finishRide(action.rideId, action.at, action.reason)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The row stays open; the next process start closes it as
            // interrupted once the idle window has passed.
            AppLog.w(TAG_RIDE, "could not close ride ${action.rideId}: ${error.message}")
        }
        val stats = synchronized(sessionLock) { session.stats }
        AppLog.i(
            TAG_RIDE,
            "end id=${action.rideId} reason=${action.reason} samples=${stats.sampleCount} " +
                "first=${stats.firstSampleAt} last=${stats.lastSampleAt} " +
                "maxSpeed=${stats.maxSpeedKmh} " +
                "odometer=${stats.firstOdometerKm}->${stats.lastOdometerKm} " +
                "distance=km(${formatKm(stats.distanceKm)}) " +
                "accepted=${stats.acceptedOdometerSegments} " +
                "rejectedJumps=${stats.rejectedOdometerJumps}",
        )
        _state.update {
            it.copy(
                recording = false,
                rideId = null,
                rideStartedAt = null,
                rideSampleCount = 0,
                rideDistanceKm = 0.0,
            )
        }
        _ridesChanged.tryEmit(Unit)
        // The ride is over, so the foreground service stops now (no idle
        // waiting notification) whatever the visibility: in the foreground
        // polling carries on in-process for live telemetry, in the
        // background the service teardown pauses polling until the app next
        // comes to the foreground. The connection stays configured either
        // way; an explicit disconnect is the only thing that clears it.
        reconcileServiceLifetime("ride ended")
    }

    private fun publishRideState() {
        val (recording, id, stats) = synchronized(sessionLock) {
            Triple(session.isRecording, session.rideId, session.stats)
        }
        _state.update {
            it.copy(
                recording = recording,
                rideId = id,
                rideStartedAt = stats.startedAt,
                rideSampleCount = stats.sampleCount,
                rideDistanceKm = stats.distanceKm,
            )
        }
    }

    private fun sessionIsRecording(): Boolean = synchronized(sessionLock) { session.isRecording }

    private fun sessionRideId(): Long? = synchronized(sessionLock) { session.rideId }

    // --- crash recovery --------------------------------------------------

    /**
     * Rows left open by a previous process. One older than the idle window is
     * certainly finished and is closed as `interrupted`; a newer one is
     * adopted so its samples keep landing in the same ride.
     */
    private suspend fun recoverOpenRides() {
        val open = repository.openRides()
        if (open.isEmpty()) return
        val now = clock()
        var adopted: OpenRide? = null
        for (ride in open) {
            val decision = synchronized(sessionLock) { session.recoveryFor(ride, now) }
            when (decision) {
                is RideRecovery.Close -> {
                    repository.finishRide(decision.rideId, decision.at, decision.reason)
                    AppLog.i(
                        TAG_RIDE,
                        "recovered id=${decision.rideId} closed reason=${decision.reason} " +
                            "at=${decision.at}",
                    )
                }

                is RideRecovery.Resume -> {
                    if (adopted == null && synchronized(sessionLock) { session.resume(ride) }) {
                        adopted = ride
                        AppLog.i(
                            TAG_RIDE,
                            "recovered id=${ride.id} resumed last=${ride.lastActivityAt}",
                        )
                    } else {
                        repository.finishRide(ride.id, now, "interrupted")
                    }
                }
            }
        }
        if (adopted != null) {
            publishRideState()
            scheduleRecoveryWatchdog(adopted)
        }
        // Rows were closed or adopted: history may be showing stale entries.
        _ridesChanged.tryEmit(Unit)
        // Settle the service lifetime too: promote it for an adopted ride,
        // or stop a sticky-restarted service that recovery left idle (its
        // placeholder must not turn into a waiting notification).
        reconcileServiceLifetime("open ride recovery")
    }

    /**
     * If no polling session adopts the recovered ride, close it when its idle
     * window expires instead of leaving the row open until the next launch.
     */
    private fun scheduleRecoveryWatchdog(ride: OpenRide?) {
        if (ride == null) return
        recoveryWatchdog?.cancel()
        val remaining =
            (ride.lastActivityAt + IDLE_TIMEOUT_MS - clock()).coerceAtLeast(0)
        recoveryWatchdog = scope.launch {
            delay(remaining)
            val end = synchronized(sessionLock) { session.onTick(clock()) }
            if (end != null) endRide(end)
        }
    }

    private fun clock(): Long = System.currentTimeMillis()

    private fun formatKm(value: Double): String = String.format(Locale.US, "%.3f", value)

    companion object {
        private const val POLL_INTERVAL_MS = 2_000L
        private val IDLE_TIMEOUT_MS = RideRecorderConfig().idleTimeoutMs
        private const val TAG_POLL = "Poll"
        private const val TAG_RIDE = "RideRecorder"

        @Volatile
        private var instance: RideSessionController? = null

        fun get(context: Context): RideSessionController =
            instance ?: synchronized(this) {
                instance ?: RideSessionController(context).also { instance = it }
            }
    }
}
