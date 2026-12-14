package com.s1scope.mobile.service

import android.content.Context
import com.s1scope.mobile.AppVisibility
import com.s1scope.mobile.data.ApiResult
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

/** Everything the live screen and the notification render. */
data class RideSessionState(
    val connected: Boolean = false,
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
 * instance: the foreground service keeps the process alive, the controller
 * does the work, and the ViewModel only observes [state]. The pure start /
 * append / end and crash-recovery policy lives in [RideSession], which is what
 * the JVM tests exercise.
 */
class RideSessionController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val settings = SettingsStore(appContext)
    private val api = ScooterApi()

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

    init {
        scope.launch {
            try {
                recoverOpenRides()
            } catch (error: Exception) {
                AppLog.w(TAG_RIDE, "open ride recovery failed: ${error.message}")
            } finally {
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
        synchronized(connectionLock) {
            this.host = host
            this.port = port
            this.apiKey = apiKey
        }
        settings.setRecordingEnabled(true)
        recoveryWatchdog?.cancel()
        recoveryWatchdog = null
        _state.update {
            it.copy(
                connected = true,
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

    /** The service is now in the foreground. */
    fun onServiceStarted() {
        _state.update { it.copy(serviceRunning = true) }
    }

    /**
     * The service is going away without an explicit disconnect (system kill,
     * task removal). The ride is closed, the connection form stays filled.
     */
    fun onServiceDestroyed() {
        pollJob?.cancel()
        pollJob = null
        recoveryWatchdog?.cancel()
        recoveryWatchdog = null
        val end = synchronized(sessionLock) { session.onStop(clock(), "disconnected") }
        if (end != null) scope.launch { endRide(end) }
        _state.update {
            it.copy(
                serviceRunning = false,
                recording = false,
                rideId = null,
                rideStartedAt = null,
                rideSampleCount = 0,
                rideDistanceKm = 0.0,
            )
        }
    }

    /** User-initiated stop of the current ride; polling continues. */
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
        }
    }

    /** User-initiated disconnect: ends the ride and stops polling. */
    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        recoveryWatchdog?.cancel()
        recoveryWatchdog = null
        val end = synchronized(sessionLock) { session.onStop(clock(), "disconnected") }
        if (end != null) scope.launch { endRide(end) }
        settings.setRecordingEnabled(false)
        _state.update {
            it.copy(
                connected = false,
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
            session.onSample(RideInput(at, state.speedKmh, state.odometerKm))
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
        // With nobody looking, the ride-recording session is over: release the
        // foreground service instead of polling forever. The connection stays
        // configured and is re-armed when the app resumes or connects again.
        if (!AppVisibility.isForeground) {
            AppLog.i(TAG_POLL, "ride ended in background; stopping recording service")
            RideRecordingService.stop(appContext)
        }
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
