package com.s1scope.mobile.ui

import com.s1scope.mobile.data.sync.ReconnectReason
import com.s1scope.mobile.data.sync.SyncPhase
import com.s1scope.mobile.data.sync.SyncStatus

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
