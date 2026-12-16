package com.s1scope.mobile.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.s1scope.mobile.MainActivity
import com.s1scope.mobile.R
import com.s1scope.mobile.data.SettingsStore
import com.s1scope.mobile.data.ble.BleUnlockAuth
import com.s1scope.mobile.data.ble.BleUnlockProtocol
import com.s1scope.mobile.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Shared advertising state, collected by the ViewModel/UI. */
sealed interface BleProximityAdvertisingState {
    data object Idle : BleProximityAdvertisingState

    /** Currently advertising with [counter] (the last handed-out value). */
    data class Advertising(val counter: Long) : BleProximityAdvertisingState

    /** Advertising stopped because of [message] (permission, secret, radio). */
    data class Failed(val message: String) : BleProximityAdvertisingState

    /** The user turned it off (or the service was told to stop). */
    data object Stopped : BleProximityAdvertisingState
}

/**
 * Process-wide holder for [BleProximityAdvertisingState] so the UI can show
 * what the foreground service is doing without binding to it.
 */
object BleProximityStatus {
    private val _state = MutableStateFlow<BleProximityAdvertisingState>(
        BleProximityAdvertisingState.Idle,
    )
    val state: StateFlow<BleProximityAdvertisingState> = _state.asStateFlow()

    internal fun update(next: BleProximityAdvertisingState) {
        _state.value = next
    }
}

/**
 * Foreground service (type `connectedDevice`) that advertises this phone's
 * presence for scooter proximity unlock.
 *
 * Started/stopped *explicitly* by the user's toggle in the UI — never
 * autostarted from a receiver, the ViewModel, or a sticky restart
 * ([START_NOT_STICKY] with a null intent stops immediately). Each
 * advertisement carries the proximity service UUID with 20-byte service
 * data (`counter[8] BE || token[12]`, see [BleUnlockAuth]). The counter is
 * incremented and persisted *before* each (re)start, and a fresh
 * advertisement is started every [RESTART_INTERVAL_MS] (15 s): that limits
 * how long any single captured advertisement stays replayable to seconds,
 * while the scooter accepts any strictly increasing counter, so the
 * frequent restarts cost nothing. Low-power / medium-TX settings keep the
 * battery cost modest.
 *
 * The service stops itself cleanly when the toggle is turned off, when no
 * valid secret is saved any more, or when advertising cannot start
 * (updating [BleProximityStatus] first). The secret is never logged.
 */
class BleProximityService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var advertiseJob: Job? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertisingSetCallback? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Go foreground first: a service started with startForegroundService()
        // must post its notification within five seconds, even if this start
        // turns out to be a stop.
        showForeground(buildNotification(null))

        if (intent == null) {
            // Sticky restart after process death: this service is
            // explicit-toggle-only, so never resurrect advertising on its own.
            BleProximityStatus.update(BleProximityAdvertisingState.Stopped)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_STOP) {
            BleProximityStatus.update(BleProximityAdvertisingState.Stopped)
            stopSelf()
            return START_NOT_STICKY
        }

        if (advertiseJob?.isActive != true) {
            advertiseJob = scope.launch { runAdvertisingLoop() }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        advertiseJob?.cancel()
        advertiseJob = null
        stopCurrentAdvertisement()
        // Preserve a Failed state set by the loop; only normalise Advertising.
        if (BleProximityStatus.state.value is BleProximityAdvertisingState.Advertising) {
            BleProximityStatus.update(BleProximityAdvertisingState.Stopped)
        }
        scope.cancel()
        super.onDestroy()
    }

    // --- advertising loop ---------------------------------------------------

    @SuppressLint("MissingPermission")
    private suspend fun runAdvertisingLoop() {
        var stopReason: BleProximityAdvertisingState? = null
        try {
            while (currentCoroutineContext().isActive) {
                val store = SettingsStore(this)
                if (!store.isBleProximityEnabled()) {
                    stopReason = BleProximityAdvertisingState.Stopped
                    break
                }
                val secret = store.bleSecretBytes()
                if (secret == null) {
                    stopReason = BleProximityAdvertisingState.Failed(
                        "No valid BLE secret saved — proximity advertising stopped. " +
                            "Save a secret, then turn advertising on again.",
                    )
                    break
                }
                // Persist-then-advertise: the incremented counter must be
                // durable before any token built from it is sent.
                val counter = store.incrementBleProximityCounter()
                val started = startAdvertisingOnce(secret, counter)
                secret.fill(0)
                if (!started) {
                    // startAdvertisingOnce has already recorded why.
                    break
                }
                BleProximityStatus.update(
                    BleProximityAdvertisingState.Advertising(counter),
                )
                updateNotification(counter)
                AppLog.i(TAG, "BLE proximity: advertising (counter $counter)")

                delay(RESTART_INTERVAL_MS)
                stopCurrentAdvertisement()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: SecurityException) {
            stopReason = BleProximityAdvertisingState.Failed(PERMISSION_MESSAGE)
        } catch (error: Exception) {
            AppLog.w(TAG, "BLE proximity: advertising loop failed: ${error.message}")
            stopReason = BleProximityAdvertisingState.Failed(
                "Proximity advertising failed unexpectedly. See the app log for details.",
            )
        } finally {
            stopCurrentAdvertisement()
        }
        stopReason?.let { BleProximityStatus.update(it) }
        stopSelf()
    }

    /**
     * Starts one advertisement for ([secret], [counter]) and waits for the
     * advertiser's verdict. Returns false (with [BleProximityStatus] already
     * updated) when advertising cannot run.
     */
    @SuppressLint("MissingPermission")
    private suspend fun startAdvertisingOnce(secret: ByteArray, counter: Long): Boolean {
        val adapter = try {
            getSystemService(BluetoothManager::class.java)?.adapter
        } catch (error: SecurityException) {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(PERMISSION_MESSAGE),
            )
            return false
        } ?: run {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(
                    "Bluetooth LE is not available on this phone.",
                ),
            )
            return false
        }
        val adapterEnabled = try {
            adapter.isEnabled
        } catch (error: SecurityException) {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(PERMISSION_MESSAGE),
            )
            return false
        }
        if (!adapterEnabled) {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(
                    "Turn Bluetooth on to advertise for proximity unlock.",
                ),
            )
            return false
        }
        val leAdvertiser = try {
            adapter.bluetoothLeAdvertiser
        } catch (error: SecurityException) {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(PERMISSION_MESSAGE),
            )
            return false
        } ?: run {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(
                    "Bluetooth LE advertising is not available on this phone.",
                ),
            )
            return false
        }
        advertiser = leAdvertiser

        val serviceData = BleUnlockAuth.proximityServiceData(secret, counter)
        // Low-power interval + medium TX (the AdvertisingSetParameters
        // equivalents of AdvertiseSettings' ADVERTISE_MODE_LOW_POWER /
        // ADVERTISE_TX_POWER_MEDIUM). Extended advertising (legacy mode off)
        // is required, not optional: a 128-bit service UUID (16 B) plus the
        // 20-byte service data cannot fit a 31-byte legacy PDU, and
        // AdvertiseSettings (the legacy startAdvertising API) has no
        // extended mode — this is the API that can carry the payload.
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(false)
            .setConnectable(false)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(BleUnlockProtocol.PROXIMITY_SERVICE_UUID))
            .addServiceData(
                ParcelUuid(BleUnlockProtocol.PROXIMITY_SERVICE_UUID),
                serviceData,
            )
            .build()

        val latch = StartLatch()
        val callback = object : AdvertisingSetCallback() {
            // The framework passes a null advertisingSet when the start
            // fails, so both parameters must be nullable: a non-null
            // declaration crashes the process on the failure path.
            override fun onAdvertisingSetStarted(
                advertisingSet: AdvertisingSet?,
                txPower: Int,
                status: Int,
            ) {
                if (status == ADVERTISE_SUCCESS && advertisingSet != null) {
                    latch.onSuccess()
                } else {
                    latch.onFailure(status)
                }
            }

            override fun onAdvertisingEnabled(
                advertisingSet: AdvertisingSet?,
                enable: Boolean,
                status: Int,
            ) {
                // Some stacks report the start here instead of (or as well
                // as) onAdvertisingSetStarted; the latch makes it idempotent.
                // enable=false is the stop path and is ignored.
                if (enable && status == ADVERTISE_SUCCESS && advertisingSet != null) {
                    latch.onSuccess()
                }
            }
        }
        advertiseCallback = callback
        try {
            leAdvertiser.startAdvertisingSet(parameters, data, null, null, null, callback)
        } catch (error: SecurityException) {
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(PERMISSION_MESSAGE),
            )
            advertiseCallback = null
            return false
        } catch (error: Exception) {
            AppLog.w(TAG, "BLE proximity: startAdvertisingSet threw: ${error.message}")
            BleProximityStatus.update(
                BleProximityAdvertisingState.Failed(
                    "Bluetooth advertising could not start on this phone.",
                ),
            )
            advertiseCallback = null
            return false
        }
        val success = withTimeoutOrNull(START_TIMEOUT_MS) { latch.await() }
        serviceData.fill(0)
        if (success == true) return true

        val message = if (latch.errorCode != null) {
            "Bluetooth advertising could not start (error ${latch.errorCode}). " +
                "This phone may not support extended BLE advertising, which the " +
                "20-byte proximity payload requires."
        } else {
            "Bluetooth advertising did not start in time."
        }
        AppLog.w(TAG, "BLE proximity: $message")
        BleProximityStatus.update(BleProximityAdvertisingState.Failed(message))
        stopCurrentAdvertisement()
        return false
    }

    private fun stopCurrentAdvertisement() {
        val callback = advertiseCallback ?: return
        advertiseCallback = null
        try {
            advertiser?.stopAdvertisingSet(callback)
        } catch (error: Exception) {
            // Stopping is best-effort cleanup; never crash the service.
            AppLog.w(TAG, "BLE proximity: stopAdvertisingSet failed: ${error.message}")
        }
    }

    /** Latch for the advertiser start callback (can race continuation setup). */
    private class StartLatch {
        @Volatile var result: Boolean? = null
            private set

        @Volatile var errorCode: Int? = null
            private set

        @Volatile private var continuation: CancellableContinuation<Boolean>? = null

        fun onSuccess() {
            result = true
            val pending = continuation
            if (pending != null && pending.isActive) pending.resume(true)
        }

        fun onFailure(code: Int) {
            errorCode = code
            result = false
            val pending = continuation
            if (pending != null && pending.isActive) pending.resume(false)
        }

        suspend fun await(): Boolean {
            result?.let { return it }
            return suspendCancellableCoroutine { cont ->
                continuation = cont
                cont.invokeOnCancellation {
                    if (continuation == cont) continuation = null
                }
                result?.let { if (cont.isActive) cont.resume(it) }
            }
        }
    }

    // --- notification ---------------------------------------------------------

    private fun showForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(counter: Long) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(counter))
        } catch (error: Exception) {
            AppLog.w(TAG, "BLE proximity: notification update failed: ${error.message}")
        }
    }

    private fun buildNotification(counter: Long?): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = if (counter != null) {
            "Advertising this phone's presence for scooter proximity unlock (counter $counter)"
        } else {
            "Advertising this phone's presence for scooter proximity unlock"
        }
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("S1 Scope proximity unlock")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Proximity unlock advertising",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows while this phone advertises for scooter proximity unlock"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "BleProximity"

        private const val CHANNEL_ID = "ble_proximity_unlock"
        private const val NOTIFICATION_ID = 2

        const val ACTION_START = "com.s1scope.mobile.action.START_BLE_PROXIMITY"
        const val ACTION_STOP = "com.s1scope.mobile.action.STOP_BLE_PROXIMITY"

        /**
         * How long one advertisement lives before it is replaced with a
         * fresh counter+token. Short enough to bound first-seen replay to
         * seconds; the scooter accepts any increasing counter, so the
         * restarts are free.
         */
        const val RESTART_INTERVAL_MS = 15_000L

        private const val START_TIMEOUT_MS = 5_000L

        const val PERMISSION_MESSAGE =
            "Bluetooth permission is missing — grant the Bluetooth permission to advertise."

        /**
         * Starts (or reuses) the proximity advertising service. Callers must
         * be in the foreground (the user's toggle) and must already hold
         * the runtime Bluetooth permissions for this API level.
         */
        fun start(context: Context) {
            val intent = Intent(context, BleProximityService::class.java)
                .setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Stops the proximity advertising service. */
        fun stop(context: Context) {
            context.stopService(Intent(context, BleProximityService::class.java))
        }
    }
}
