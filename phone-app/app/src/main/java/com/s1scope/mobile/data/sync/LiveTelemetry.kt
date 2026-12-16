package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.ScooterState

/**
 * How long a live-stream sample may be displayed while it is still the
 * freshest thing known about the scooter.
 *
 * A live frame is published every few seconds while the scooter is streaming,
 * so 15s allows several missed frames (relay jitter, a reconnect beat)
 * without calling a dead stream live — the same reasoning as the LAN grace
 * window, only a little tighter because the relay path adds no poll slack of
 * its own. This is the *display* freshness window from CONTRACT_SPEC §3.6:
 * stale frames are harmless because the phone checks freshness before
 * displaying them.
 */
const val LIVE_TELEMETRY_FRESHNESS_WINDOW_MS: Long = 15_000L

/**
 * How far ahead of the phone's receive clock a scooter timestamp may be and
 * still be believed.
 *
 * The scooter and the phone have independent wall clocks. A `sent_at` a few
 * seconds in the future is ordinary clock skew and must not make a just-sent
 * frame look stale (its age would be negative); one minutes in the future is
 * garbage (or a badly wrong clock) and is ignored in favour of the receive
 * time. See [LiveTelemetryState.isSentAtSane].
 */
const val LIVE_TELEMETRY_SENT_AT_FUTURE_TOLERANCE_MS: Long = 60_000L

/**
 * How far behind the receive time a scooter timestamp may be and still be
 * believed as a sending time at all, as opposed to garbage from a clock that
 * is wildly wrong.
 *
 * Inside this bound a `sent_at` older than the freshness window is a
 * genuinely stale frame (delayed, replayed, or superseded) and is ignored.
 * Beyond it the sender's clock cannot be trusted to say anything about
 * freshness, so the receive time alone governs — a scooter whose clock is
 * hours out should not lose its live display forever.
 */
const val LIVE_TELEMETRY_SENT_AT_PAST_SANITY_MS: Long = 3_600_000L

/**
 * The latest ephemeral live-telemetry sample received over the sync stream
 * (`PhoneDelivery.live_telemetry`, CONTRACT_SPEC §3.6).
 *
 * This is a display hint only, never history: it is held in memory by
 * [RelaySyncClient] (`latestLiveState`), is never written to the sync store
 * or the ride database, is never ride-recorded, advances no cursor or
 * watermark, and is never acknowledged. `latest_sequence` from the frame is
 * deliberately not carried here: it is informational only and must not be
 * used as a watermark or ack.
 *
 * @property state decoded `payload_version == 1` payload (UTF-8 JSON shaped
 *   like `GET /api/v1/state`), parsed with the same parser as a LAN poll.
 * @property sentAtMillis the frame's `sent_at_unix_ms` (0 when the sender did
 *   not set it). Interpreted only when [isSentAtSane] says it is sane.
 * @property receivedAtMillis phone wall-clock time the frame was received.
 * @property scooterIdHex lower-case hex of the frame's `scooter_id`.
 * @property transportKind which sync endpoint delivered the frame (local
 *   scooter or relay), or null when the session named none.
 */
data class LiveTelemetryState(
    val state: ScooterState,
    val sentAtMillis: Long,
    val receivedAtMillis: Long,
    val scooterIdHex: String,
    val transportKind: SyncTransportKind? = null,
) {
    /**
     * Whether [sentAtMillis] is a believable sending time relative to when
     * the frame was received: non-zero, no more than
     * [LIVE_TELEMETRY_SENT_AT_FUTURE_TOLERANCE_MS] ahead of the receive time,
     * and no more than [LIVE_TELEMETRY_SENT_AT_PAST_SANITY_MS] behind it.
     * Outside that window the scooter's clock is not trusted for freshness
     * and only [receivedAtMillis] governs (see [isFreshAt]).
     */
    fun isSentAtSane(): Boolean = isSentAtSane(sentAtMillis, receivedAtMillis)

    /**
     * Whether this sample may still be shown as live at [nowMillis].
     *
     * The receive age must be inside the freshness window. When [sentAtMillis]
     * is sane (see [isSentAtSane]) the sending age must be inside the window
     * too — a frame that was already old when it arrived (or that has aged
     * out since) is stale however recently it was received. A sane sending
     * time slightly in the future (ordinary clock skew) has a negative age
     * and is fresh, never stale. An insane sending time is ignored and the
     * receive age alone governs.
     */
    fun isFreshAt(nowMillis: Long): Boolean {
        val receivedAgeMillis = nowMillis - receivedAtMillis
        if (receivedAgeMillis !in 0..LIVE_TELEMETRY_FRESHNESS_WINDOW_MS) return false
        if (!isSentAtSane()) return true
        val sentAgeMillis = nowMillis - sentAtMillis
        return sentAgeMillis <= LIVE_TELEMETRY_FRESHNESS_WINDOW_MS &&
            sentAgeMillis >= -LIVE_TELEMETRY_SENT_AT_FUTURE_TOLERANCE_MS
    }

    /**
     * The wall-clock instant at which this sample stops being fresh
     * ([isFreshAt] is inclusive, so this is the last fresh millisecond):
     * the earlier of the receive-time and — when sane — sending-time
     * deadlines. Used to schedule the single wake at which the UI drops a
     * live-stream sample back to last-known LAN values.
     */
    fun freshnessDeadlineMillis(): Long {
        val receivedDeadline = receivedAtMillis + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS
        if (!isSentAtSane()) return receivedDeadline
        return minOf(receivedDeadline, sentAtMillis + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS)
    }

    companion object {
        /** [LiveTelemetryState.isSentAtSane] for a bare (sent, received) pair. */
        fun isSentAtSane(sentAtMillis: Long, receivedAtMillis: Long): Boolean =
            sentAtMillis > 0L &&
                sentAtMillis <= receivedAtMillis + LIVE_TELEMETRY_SENT_AT_FUTURE_TOLERANCE_MS &&
                sentAtMillis >= receivedAtMillis - LIVE_TELEMETRY_SENT_AT_PAST_SANITY_MS
    }
}
