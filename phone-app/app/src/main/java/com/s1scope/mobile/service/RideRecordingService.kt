package com.s1scope.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.s1scope.mobile.MainActivity
import com.s1scope.mobile.R
import com.s1scope.mobile.data.SettingsStore
import com.s1scope.mobile.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps an *active local ride* recording while the
 * app is backgrounded or the screen is off.
 *
 * It is deliberately short-lived: the scooter caches telemetry itself, so
 * the phone no longer needs a persistent service (or a waiting-for-motion
 * notification) merely for being connected. The controller promotes this
 * service only when a local ride becomes active and stops it as soon as the
 * ride ends; idle polling and live telemetry run in-process in
 * [RideSessionController] while the app is foreground, and backgrounded
 * idle rides are recovered from the scooter cache via local/relay sync.
 *
 * The actual work lives in [RideSessionController]; this service only holds
 * the foreground lifetime (so the process is not frozen), the wake locks,
 * and the ongoing notification with the ride actions, for the duration of
 * that one ride. See [rideServiceDecision] / [rideNotificationPresentation].
 */
class RideRecordingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var controller: RideSessionController
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notificationJob: Job? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        // The service can be restarted without the activity, so it owns the
        // log initialization for that path too (idempotent).
        AppLog.init(applicationContext)
        controller = RideSessionController.get(this)
        createChannel()
        acquireLocks()
        controller.onServiceStarted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always go foreground first: a service started with
        // startForegroundService() must do this within five seconds, even if
        // the intent that woke it turns out to be a stop.
        showForeground(NOTIFICATION_ID, buildNotification(presentationFor(controller.state.value)))
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                controller.disconnect()
                stopRecording()
                return START_NOT_STICKY
            }

            ACTION_STOP_RIDE -> {
                controller.stopRide("stopped")
                // The ride is ending: the observer below (and the controller's
                // ride-end reconciliation) stops this service rather than
                // leaving an idle notification behind. NOT_STICKY: a revived
                // idle service would only flash the placeholder.
                ensureObserver()
                return START_NOT_STICKY
            }

            else -> {
                // ACTION_ENSURE (promoted by the controller for an active
                // ride), or a null intent after the system restarted the
                // sticky service following a process death.
                val settings = SettingsStore(this)
                val saved = settings.load()
                val current = controller.state.value
                val reviveSession = current.connected ||
                    (settings.isRecordingEnabled() && saved.host.isNotEmpty())
                // Keep the service only for an active ride. The one grace
                // case is a sticky restart: recovery may still adopt a ride
                // from the previous process, so the session is revived and
                // the post-recovery reconciliation / observer stops the
                // service again if recovery leaves it idle.
                val keepService = current.recording ||
                    (intent == null && reviveSession)
                if (!keepService) {
                    stopRecording()
                    return START_NOT_STICKY
                }
                ensureObserver()
                if (reviveSession) {
                    val host = current.host.ifEmpty { saved.host }
                    val port = if (current.port > 0) current.port else saved.port
                    val key = controller.apiKeyOr(saved.apiKey)
                    if (host.isNotEmpty() && port > 0) {
                        AppLog.i(
                            TAG,
                            "service started host=$host port=$port",
                        )
                        // No initial state: keep the retained sample and its
                        // real poll time (see RideSessionController).
                        controller.startSession(host, port, key)
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        notificationJob?.cancel()
        notificationJob = null
        controller.onServiceDestroyed()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    // --- notification ----------------------------------------------------

    private fun ensureObserver() {
        if (notificationJob != null) return
        notificationJob = scope.launch {
            controller.state.collect { state ->
                val presentation = presentationFor(state)
                if (presentation != null) {
                    if (foregroundStarted) {
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION_ID, buildNotification(presentation))
                    }
                } else if (controller.recoverySettled.value) {
                    // No active ride: this service must not linger showing an
                    // idle/waiting notification. Stopping is also the normal
                    // ride-end path (the entry placeholder shown to satisfy
                    // startForeground is removed with it). Before recovery
                    // settles (sticky restart) the placeholder stays briefly
                    // until recovery publishes or the reconciliation stops us.
                    stopRecording()
                }
            }
        }
    }

    private fun presentationFor(state: RideSessionState): RideNotificationPresentation? =
        rideNotificationPresentation(
            recording = state.recording,
            speedKmh = state.scooterState?.speedKmh,
            distanceKm = state.rideDistanceKm,
            sampleCount = state.rideSampleCount,
            host = state.host,
            port = state.port,
        )

    private fun showForeground(id: Int, notification: Notification) {
        startForeground(id, notification)
        foregroundStarted = true
    }

    /**
     * Builds the notification for [presentation]. A null presentation yields
     * the transient entry placeholder only: `startForeground` needs *some*
     * notification within five seconds of a `startForegroundService` start,
     * and the observer removes it immediately by stopping when idle.
     */
    private fun buildNotification(presentation: RideNotificationPresentation?): Notification {
        val icon = Icon.createWithResource(this, R.drawable.ic_notification)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopRide = PendingIntent.getService(
            this,
            1,
            Intent(this, RideRecordingService::class.java).setAction(ACTION_STOP_RIDE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnect = PendingIntent.getService(
            this,
            2,
            Intent(this, RideRecordingService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(presentation?.title ?: "S1Scope Mobile")
            .setContentText(presentation?.text ?: "")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
        presentation?.subText?.let { builder.setSubText(it) }
        if (presentation?.showStopRideAction == true) {
            builder.addAction(
                Notification.Action.Builder(icon, "Stop ride", stopRide).build(),
            )
        }
        if (presentation?.showDisconnectAction == true) {
            builder.addAction(
                Notification.Action.Builder(icon, "Disconnect", disconnect).build(),
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ride recording",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows controls while a ride is being recorded"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun stopRecording() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // --- keeping the radio and CPU awake ---------------------------------

    /**
     * A foreground service is not frozen, but with the screen off the CPU and
     * Wi-Fi may still sleep between polls. An actively recorded ride must not
     * lose samples, so a partial wake lock and a high-performance Wi-Fi lock
     * are held for the (single-ride) lifetime of the service and released in
     * [onDestroy]. Idle foreground polling needs neither: the screen is on.
     */
    private fun acquireLocks() {
        runCatching {
            val power = getSystemService(PowerManager::class.java)
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WAKE_LOCK_TAG)
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.onFailure { AppLog.w(TAG, "could not acquire wake locks: ${it.message}") }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    companion object {
        private const val TAG = "RideService"
        private const val CHANNEL_ID = "ride_recording"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TAG = "S1Scope:ride-recording"

        const val ACTION_ENSURE = "com.s1scope.mobile.action.ENSURE_RECORDING"
        const val ACTION_STOP_RIDE = "com.s1scope.mobile.action.STOP_RIDE"
        const val ACTION_DISCONNECT = "com.s1scope.mobile.action.DISCONNECT"

        /**
         * Starts (or reuses) the recording service for an active ride.
         * Callers must apply [rideServiceDecision] first — this is never
         * called merely because the app is connected and idle — and must be
         * prepared for a background-start refusal (Android 12+).
         */
        fun ensure(context: Context) {
            val intent = Intent(context, RideRecordingService::class.java)
                .setAction(ACTION_ENSURE)
            context.startForegroundService(intent)
        }

        /** Stops the service without touching the controller state. */
        fun stop(context: Context) {
            context.stopService(Intent(context, RideRecordingService::class.java))
        }
    }
}
