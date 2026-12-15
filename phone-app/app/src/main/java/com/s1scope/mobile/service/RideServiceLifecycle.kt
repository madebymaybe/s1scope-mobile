package com.s1scope.mobile.service

import java.util.Locale

/**
 * Pure lifecycle/presentation decisions for the ride foreground service.
 *
 * The scooter itself caches telemetry, so the phone does not need to stay
 * connected (or keep a foreground service alive) merely to record rides
 * while away. The foreground service therefore runs only for an *active
 * local ride* — one detected by in-process polling while the app was open —
 * and stops as soon as that ride ends. Live LAN polling is separate: it runs
 * in the controller while the app is in the foreground (and, during an
 * active ride, while the service keeps the process alive in the background).
 *
 * Kept free of Android types so the matrix below is JVM-testable; the
 * controller and the service only apply these decisions.
 */

/** What the controller should do about the foreground service right now. */
enum class RideServiceDecision {
    /** A ride is active but no service is running: promote to foreground. */

    START,

    /** No ride is active but a service is running: stop it (no idle notification). */
    STOP,

    /** A ride is active and the service is already running: leave it alone. */
    KEEP,

    /** No ride is active and no service is running: nothing to do. */
    NONE,
}

/**
 * Service start/stop decision from the two facts that matter: whether a
 * local ride is actively recording, and whether the service is already up.
 *
 * Connection state and app visibility deliberately do *not* keep the
 * service alive: being connected-but-idle is exactly the old
 * "waiting for motion" case that must no longer show a notification.
 * Foreground promotion for an active ride is attempted even when the app
 * has just backgrounded (a ride can only start from a poll, which normally
 * happens while foreground); if the platform refuses a background start the
 * caller logs it and recording continues best-effort in-process, with the
 * scooter cache remaining the source of truth.
 */
fun rideServiceDecision(recording: Boolean, serviceRunning: Boolean): RideServiceDecision = when {
    recording && !serviceRunning -> RideServiceDecision.START
    recording && serviceRunning -> RideServiceDecision.KEEP
    !recording && serviceRunning -> RideServiceDecision.STOP
    else -> RideServiceDecision.NONE
}

/**
 * Whether the LAN polling loop should be running.
 *
 * Polling runs while the app is open (live telemetry) and while a local
 * ride is recording (including in the background, kept alive by the
 * foreground service). Backgrounded and idle, polling stops: rides driven
 * while away are recovered from the scooter cache via local/relay sync,
 * and polling resumes the next time the app comes to the foreground.
 * An explicit disconnect clears `connected` first, so it suppresses
 * polling under every combination here.
 */
fun shouldKeepPolling(
    connected: Boolean,
    recording: Boolean,
    appForeground: Boolean,
): Boolean = connected && (appForeground || recording)

/**
 * Everything the ride notification renders. A `null` presentation (see
 * [rideNotificationPresentation]) means "no notification": the service must
 * not be showing one, and stops instead.
 */
data class RideNotificationPresentation(
    val title: String,
    val text: String,
    /** `host:port` sub-text, or null when no usable endpoint is known. */
    val subText: String?,
    val showStopRideAction: Boolean,
    val showDisconnectAction: Boolean,
)

/**
 * Notification content for the current session state.
 *
 * Only an active recording yields a presentation ("Recording ride" with
 * speed/distance/samples and Stop ride + Disconnect actions). Connected but
 * idle yields `null` — there is no waiting-for-motion notification any
 * more — and so does disconnected. The service may still need a transient
 * placeholder token to satisfy `startForeground` on entry; it removes it
 * immediately by stopping, so it never becomes a persistent notification.
 */
fun rideNotificationPresentation(
    recording: Boolean,
    speedKmh: Double?,
    distanceKm: Double,
    sampleCount: Int,
    host: String,
    port: Int,
): RideNotificationPresentation? {
    if (!recording) return null
    val speed = speedKmh?.let { "%.0f km/h".format(Locale.US, it) } ?: "– km/h"
    val text = "$speed · %.2f km · %d samples".format(Locale.US, distanceKm, sampleCount)
    return RideNotificationPresentation(
        title = "Recording ride",
        text = text,
        subText = if (host.isNotBlank() && port > 0) "$host:$port" else null,
        showStopRideAction = true,
        // Disconnect is always available while recording so the user can
        // tear everything down from the shade; explicit disconnect still
        // suppresses auto-connect exactly as before.
        showDisconnectAction = true,
    )
}
