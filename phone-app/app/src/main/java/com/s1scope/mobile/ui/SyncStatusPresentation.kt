package com.s1scope.mobile.ui

import com.s1scope.mobile.data.sync.ReconnectReason
import com.s1scope.mobile.data.sync.SyncPhase
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncTransportKind

/** One label/value row in the relay status list. */
data class SyncStatusItem(val label: String, val value: String)

/**
 * Whole seconds left before the next retry, rounded up, or null when nothing
 * is counting down. Pure so the countdown can be unit tested without Compose.
 */
fun retryCountdownSeconds(retryAtMillis: Long?, nowMillis: Long): Long? {
    if (retryAtMillis == null) return null
    val remaining = retryAtMillis - nowMillis
    if (remaining <= 0) return 0
    return (remaining + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND
}

/**
 * Friendly one-line relay state for the screen header.
 *
 * Transient failures read as reconnect states ("Reconnecting after network
 * change…") with the retry countdown; the technical error detail stays in the
 * log. A terminal problem is the only case that shows [SyncStatus.lastError].
 */
fun syncBanner(status: SyncStatus, nowMillis: Long): String? {
    if (status.phase == SyncPhase.ERROR) {
        return status.lastError ?: "Relay sync stopped on an error."
    }
    if (!status.running) return null
    if (status.connected) {
        return status.transportLabel?.let { "Connected via $it." } ?: "Connected to the relay."
    }

    val state = when (status.reconnectReason) {
        ReconnectReason.NETWORK_CHANGE -> "Reconnecting after network change…"
        ReconnectReason.DISCOVERY_CHANGED -> "Scooter discovery changed; reconnecting…"
        ReconnectReason.STREAM_ENDED -> "Sync stream closed; reconnecting…"
        ReconnectReason.SUPERSEDED -> "A newer stream replaced this one; reconnecting…"
        ReconnectReason.TRANSIENT_ERROR -> "Connection lost; reconnecting…"
        null -> if (status.phase == SyncPhase.BACKOFF) "Reconnecting…" else "Starting…"
    }
    val retry = when (val seconds = retryCountdownSeconds(status.retryAtMillis, nowMillis)) {
        null -> return state
        0L -> "Retrying now…"
        else -> "Retrying in ${seconds}s…"
    }
    return "$state $retry"
}

/**
 * How old the last live poll may be while the card still claims a live,
 * streaming LAN session. Polling runs every ~2s while live, so ~10s allows
 * several missed/failed beats of slack without calling a stale sample
 * "streaming" (the reported bug: local *sync* connectivity was shown as
 * live streaming while no poll had ever landed in this process).
 */
const val LIVE_TELEMETRY_MAX_AGE_MS: Long = 10_000L

/** True only for a present sample whose poll landed within [LIVE_TELEMETRY_MAX_AGE_MS]. */
fun hasFreshLiveSample(
    hasScooterSample: Boolean,
    lastPollAtMillis: Long?,
    nowMillis: Long,
    lastPollFailed: Boolean,
): Boolean {
    if (!hasScooterSample || lastPollFailed) return false
    val polledAt = lastPollAtMillis ?: return false
    return nowMillis - polledAt in 0..LIVE_TELEMETRY_MAX_AGE_MS
}

/** Tone of the telemetry connection pill, mapped to theme colours by the card. */
enum class TelemetryConnectionTone { SUCCESS, WARNING, INFO, ERROR }

/** Friendly home/away state for the telemetry connection card. */
data class TelemetryConnectionPresentation(
    val label: String,
    val detail: String? = null,
    val tone: TelemetryConnectionTone = TelemetryConnectionTone.INFO,
)

/**
 * Connection-card state for the telemetry (home) screen.
 *
 * LAN-live states keep their historic labels ("Connected · streaming" etc.),
 * but only with a *fresh live sample* ([hasFreshLiveSample]): sync-transport
 * connectivity alone (relay sync reselecting the local scooter after a
 * network return, before any LAN poll has landed) must never read as live
 * streaming — it reads "Local sync connected · waiting for live data".
 * When the LAN link is not live — the user is away from the scooter network,
 * typically on cellular — the card follows the relay sync state instead:
 * "Away · relay syncing" while the relay stream is authenticated,
 * "Away · relay reconnecting" while it retries, and "Away from scooter"
 * when sync is stopped. Transient LAN unreachability while away is an INFO
 * state with a last-known-values explanation, never a terminal-looking
 * error; the technical LAN error stays for the genuine at-home poll-failure
 * case ([TelemetryConnectionTone.ERROR]).
 */
fun telemetryConnectionPresentation(
    isLanConnected: Boolean,
    isAutoConnecting: Boolean,
    lastPollFailed: Boolean,
    telemetryStatus: String?,
    syncStatus: SyncStatus,
    hasConfiguredSession: Boolean,
    hasScooterSample: Boolean = false,
    lastPollAtMillis: Long? = null,
    nowMillis: Long = 0L,
): TelemetryConnectionPresentation {
    val freshLiveSample = hasFreshLiveSample(
        hasScooterSample = hasScooterSample,
        lastPollAtMillis = lastPollAtMillis,
        nowMillis = nowMillis,
        lastPollFailed = lastPollFailed,
    )
    val lanLive = isLanConnected && freshLiveSample
    val relaySyncing =
        syncStatus.connected && syncStatus.transportKind == SyncTransportKind.RELAY
    val localSyncing =
        syncStatus.connected && syncStatus.transportKind == SyncTransportKind.LOCAL_SCOOTER

    return when {
        lanLive && telemetryStatus == "active" ->
            TelemetryConnectionPresentation(
                "Connected · streaming",
                tone = TelemetryConnectionTone.SUCCESS,
            )

        lanLive && telemetryStatus == "vehicle_asleep" ->
            TelemetryConnectionPresentation(
                "Connected · vehicle asleep",
                tone = TelemetryConnectionTone.WARNING,
            )

        lanLive ->
            TelemetryConnectionPresentation(
                "Connected · waiting for data",
                tone = TelemetryConnectionTone.INFO,
            )

        localSyncing && freshLiveSample ->
            // A fresh sample still in hand (e.g. the LAN flag lagging the
            // sync transport's reconnect) may honestly read as streaming.
            TelemetryConnectionPresentation(
                "Connected · streaming",
                tone = TelemetryConnectionTone.SUCCESS,
            )

        localSyncing ->
            // Local *sync* is authenticated but no live LAN poll has landed
            // (or the last one is stale/failed): say exactly that, instead
            // of claiming streaming over a "Waiting for scooter data…" body.
            TelemetryConnectionPresentation(
                "Local sync connected · waiting for live data",
                detail = "Local sync is connected, but live telemetry has not " +
                    "arrived yet. Reconnecting live telemetry…",
                tone = TelemetryConnectionTone.INFO,
            )

        isAutoConnecting ->
            TelemetryConnectionPresentation(
                "Connecting…",
                detail = "Connecting to the saved scooter…",
                tone = TelemetryConnectionTone.INFO,
            )

        relaySyncing ->
            TelemetryConnectionPresentation(
                "Away · relay syncing",
                detail = "Away from scooter; relay sync is up to date. " +
                    "Showing last known values.",
                tone = TelemetryConnectionTone.INFO,
            )

        hasConfiguredSession && syncStatus.phase == SyncPhase.ERROR ->
            TelemetryConnectionPresentation(
                "Away · relay sync stopped",
                detail = syncStatus.lastError,
                tone = TelemetryConnectionTone.ERROR,
            )

        hasConfiguredSession && syncStatus.running &&
            (syncStatus.phase == SyncPhase.CONNECTING ||
                syncStatus.phase == SyncPhase.AUTHENTICATING) ->
            if (syncStatus.transportKind == SyncTransportKind.LOCAL_SCOOTER) {
                TelemetryConnectionPresentation(
                    "Connecting…",
                    detail = "Away from scooter; trying the scooter network first, " +
                        "then the relay. Showing last known values.",
                    tone = TelemetryConnectionTone.INFO,
                )
            } else {
                TelemetryConnectionPresentation(
                    "Away · connecting via relay…",
                    detail = "Away from scooter; connecting via relay. " +
                        "Showing last known values.",
                    tone = TelemetryConnectionTone.INFO,
                )
            }

        hasConfiguredSession && syncStatus.running ->
            TelemetryConnectionPresentation(
                "Away · relay reconnecting",
                detail = "Away from scooter; reconnecting via relay. " +
                    "Showing last known values.",
                tone = TelemetryConnectionTone.INFO,
            )

        hasConfiguredSession ->
            TelemetryConnectionPresentation(
                "Away from scooter",
                detail = "Connect to the scooter network for live values.",
                tone = TelemetryConnectionTone.INFO,
            )

        lastPollFailed ->
            TelemetryConnectionPresentation(
                "Reconnecting…",
                tone = TelemetryConnectionTone.ERROR,
            )

        else ->
            TelemetryConnectionPresentation(
                "Not connected",
                tone = TelemetryConnectionTone.INFO,
            )
    }
}

/**
 * Label/value rows for the relay status card. Only user-facing text is
 * produced here: raw gRPC details never reach the screen.
 */
fun syncStatusItems(status: SyncStatus, nowMillis: Long): List<SyncStatusItem> = buildList {
    add(
        SyncStatusItem(
            "Connection",
            when {
                status.connected -> "Connected"
                status.phase == SyncPhase.ERROR -> "Error"
                !status.running -> "Stopped"
                status.reconnectReason != null || status.phase == SyncPhase.BACKOFF -> "Reconnecting"
                else -> "Starting"
            },
        )
    )
    add(SyncStatusItem("Phase", status.phase.name.lowercase().replace('_', ' ')))
    status.transportLabel?.let { add(SyncStatusItem("Transport", it)) }
    add(SyncStatusItem("Last sequence", status.lastThroughSequence.toString()))
    add(SyncStatusItem("Gap count", status.gapCount.toString()))
    add(SyncStatusItem("Records stored", status.recordsStored.toString()))
    add(SyncStatusItem("Duplicates skipped", status.duplicates.toString()))
    add(SyncStatusItem("Acks sent", status.acksSent.toString()))
    add(SyncStatusItem("Decode errors", status.decodeErrors.toString()))
    retryCountdownSeconds(status.retryAtMillis, nowMillis)?.let { seconds ->
        add(SyncStatusItem("Next retry", if (seconds <= 0) "now" else "${seconds}s"))
    }
    status.lastError?.let { add(SyncStatusItem("Last error", it)) }
}

private const val MILLIS_PER_SECOND = 1_000L
