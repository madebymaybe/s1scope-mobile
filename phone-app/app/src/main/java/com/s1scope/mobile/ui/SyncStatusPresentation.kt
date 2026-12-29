package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.data.sync.LiveTelemetryState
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

/**
 * Presentation grace window for the streaming label, measured from the
 * last *successful* poll ([RideSessionState.lastPollAt] only moves on
 * success). A single timed-out poll takes up to ~5s to fail plus the ~2s
 * poll interval, and field logs show such timeouts landing between
 * successes; instantly dropping "Connected · streaming" on the first
 * failure (the old `lastPollFailed` short-circuit) made the pill and the
 * endpoint text blink on every such beat. With a 20s grace the label
 * survives isolated failures and repeated failures transition exactly
 * once, when the last success ages past this window — at which point the
 * freshness tick (see [staleTransitionDelayMillis]) fires a single time.
 */
const val LIVE_TELEMETRY_GRACE_MS: Long = 20_000L

/**
 * True only for a present sample whose last successful poll landed within
 * the grace window ([LIVE_TELEMETRY_GRACE_MS]).
 *
 * [lastPollFailed] is deliberately *not* an instant disqualifier any more:
 * it describes only the most recent beat, and within the grace window one
 * failed beat must not flip the presented state (see
 * [LIVE_TELEMETRY_GRACE_MS]). The parameter is retained so callers/tests
 * keep passing the controller's flag explicitly; age bounds staleness.
 *
 * A negative age is clamped to zero (fresh), never stale: the UI tick
 * ([nowMillis]) is only refreshed by an effect *after* the composition in
 * which a just-landed poll first appears, so for one frame the tick can be
 * slightly *before* [lastPollAtMillis] — the poll landed after the last
 * tick, on the same phone clock. The old `0..GRACE` lower bound read that
 * one frame as stale and flipped the pill to the waiting label and back
 * (~25ms later, when the effect bumped the tick) on every such poll.
 * Genuine staleness is unaffected: ages past the grace window still expire,
 * at the absolute deadline `polledAt + GRACE` (see
 * [staleTransitionDelayMillis], which schedules from absolute times).
 */
fun hasFreshLiveSample(
    hasScooterSample: Boolean,
    lastPollAtMillis: Long?,
    nowMillis: Long,
    lastPollFailed: Boolean,
): Boolean {
    if (!hasScooterSample) return false
    val polledAt = lastPollAtMillis ?: return false
    val ageMillis = (nowMillis - polledAt).coerceAtLeast(0L)
    return ageMillis <= LIVE_TELEMETRY_GRACE_MS
}

/**
 * The freshness "now" a single composition must judge samples against:
 * never older than the newest sample it is about to judge.
 *
 * The tick state is refreshed in a `LaunchedEffect` after composition
 * (see TelemetryScreen), so when a poll or a live frame lands, the first
 * composition carrying it can still hold an older tick. Deriving the
 * effective now as `max(tick, lastPollAt, liveReceivedAt)` removes that
 * one-frame race at the source — in the same composition, with no 1s
 * tick loop. The live sample's `sent_at` is deliberately *not* a
 * candidate: it is the scooter's clock, and its ordinary skew (up to
 * [com.s1scope.mobile.data.sync.LIVE_TELEMETRY_SENT_AT_FUTURE_TOLERANCE_MS]
 * ahead) would push the effective now far enough ahead to falsely age
 * out the receive window; [LiveTelemetryState.isFreshAt] clamps its
 * negative sent age instead. Pure so the derivation is unit-testable.
 */
fun effectiveFreshnessNowMillis(
    nowMillis: Long,
    lastPollAtMillis: Long?,
    liveReceivedAtMillis: Long?,
): Long = maxOf(
    nowMillis,
    lastPollAtMillis ?: Long.MIN_VALUE,
    liveReceivedAtMillis ?: Long.MIN_VALUE,
)

/**
 * Milliseconds to wait from [nowMillis] until the sample polled at
 * [lastPollAtMillis] stops being fresh under [hasFreshLiveSample], or null
 * when no transition is pending (no poll yet, or already stale). The UI
 * sleeps for this long in a single `delay` instead of ticking every
 * second: the +1 ensures the wake lands strictly past the inclusive
 * freshness boundary. Pure so the scheduling is unit-testable.
 *
 * Scheduling is in absolute time, so a poll timestamped slightly ahead
 * of [nowMillis] (landed after the last UI tick; see [hasFreshLiveSample])
 * simply wakes at its absolute `polledAt + grace` deadline — the delay is
 * then longer than the grace window by exactly the tick lag, and the
 * sample still expires at the same instant.
 */
fun staleTransitionDelayMillis(
    lastPollAtMillis: Long?,
    nowMillis: Long,
    graceMs: Long = LIVE_TELEMETRY_GRACE_MS,
): Long? {
    val polledAt = lastPollAtMillis ?: return null
    val remaining = polledAt + graceMs - nowMillis
    return if (remaining < 0L) null else remaining + 1L
}

/** Where the telemetry values on the home screen came from. */
enum class DisplayedTelemetrySource {
    /** A fresh LAN poll — the live sample is seconds old on the local network. */
    LAN_LIVE,

    /**
     * A fresh ephemeral live-stream sample (`LiveTelemetryState`) over the
     * sync stream — the local scooter endpoint or the relay — shown because
     * no fresh LAN poll exists. Display only; never recorded.
     */
    LIVE_STREAM,

    /** The last LAN sample, kept on screen while away even though it is stale. */
    LAN_LAST_KNOWN,

    /**
     * The newest synced record from the phone's ledger, shown when no LAN,
     * live-stream or persisted last-known state exists. Summary values only,
     * labelled "Last synced · …".
     */
    LAST_SYNCED,

    /** Nothing to show yet: no LAN sample and no fresh live-stream sample. */
    NONE,
}

/** The newest synced record presented as a fallback home-screen state. */
data class LastSyncedTelemetry(
    val state: ScooterState,
    val syncedAtMillis: Long,
)

/**
 * The state the home screen should render, with its source.
 *
 * [liveTelemetry] is non-null only when [source] is
 * [DisplayedTelemetrySource.LIVE_STREAM], so the card can name the delivery
 * transport and the receive time without re-deriving them.
 */
data class DisplayedTelemetry(
    val state: ScooterState?,
    val source: DisplayedTelemetrySource,
    val liveTelemetry: LiveTelemetryState? = null,
    /**
     * When the displayed sample was observed: poll time for LAN tiers,
     * receipt time for a live stream, or the record's receipt time for
     * [DisplayedTelemetrySource.LAST_SYNCED]. Null when nothing is shown.
     */
    val observedAtMillis: Long? = null,
)

/**
 * Display precedence for the home screen, in order:
 *
 * 1. a **fresh LAN** sample (within the [LIVE_TELEMETRY_GRACE_MS] poll grace)
 *    always wins — it is the most direct source and drives ride recording;
 * 2. else a **fresh live-stream** sample ([LiveTelemetryState.isFreshAt],
 *    the 15s window over receive time and, when sane, sending time) is
 *    shown, location included;
 * 3. else the **last-known LAN** sample (the controller's, or the persisted
 *    snapshot restored after a restart), however old, exactly as the away
 *    state has always shown it;
 * 4. else the **last synced** record summary from the phone's ledger
 *    ([LastSyncedTelemetry]), so a fresh install or cleared state still shows
 *    SOC/location/odometer with an honest age;
 * 5. else nothing ([DisplayedTelemetrySource.NONE], the waiting card).
 *
 * Pure (no Compose, no clock reads) so the precedence matrix — LAN over
 * live-stream, stale live-stream ignored — is unit-testable on the JVM.
 * A live-stream sample that has aged past its window falls through to
 * tier 3/4/5 here even though [RelaySyncClient.latestLiveState] still holds
 * it until the next frame replaces it.
 */
fun selectDisplayedTelemetry(
    lanState: ScooterState?,
    lanLastPollAtMillis: Long?,
    nowMillis: Long,
    liveTelemetry: LiveTelemetryState?,
    lastPollFailed: Boolean = false,
    lastSynced: LastSyncedTelemetry? = null,
): DisplayedTelemetry {
    val lanFresh = hasFreshLiveSample(
        hasScooterSample = lanState != null,
        lastPollAtMillis = lanLastPollAtMillis,
        nowMillis = nowMillis,
        lastPollFailed = lastPollFailed,
    )
    if (lanFresh) {
        return DisplayedTelemetry(
            lanState,
            DisplayedTelemetrySource.LAN_LIVE,
            observedAtMillis = lanLastPollAtMillis,
        )
    }
    if (liveTelemetry != null && liveTelemetry.isFreshAt(nowMillis)) {
        return DisplayedTelemetry(
            state = liveTelemetry.state,
            source = DisplayedTelemetrySource.LIVE_STREAM,
            liveTelemetry = liveTelemetry,
            observedAtMillis = liveTelemetry.receivedAtMillis,
        )
    }
    if (lanState != null) {
        return DisplayedTelemetry(
            lanState,
            DisplayedTelemetrySource.LAN_LAST_KNOWN,
            observedAtMillis = lanLastPollAtMillis,
        )
    }
    if (lastSynced != null) {
        return DisplayedTelemetry(
            state = lastSynced.state,
            source = DisplayedTelemetrySource.LAST_SYNCED,
            observedAtMillis = lastSynced.syncedAtMillis,
        )
    }
    return DisplayedTelemetry(null, DisplayedTelemetrySource.NONE)
}

/**
 * Milliseconds to wait from [nowMillis] until whichever freshness window
 * expires first — the LAN grace window ([staleTransitionDelayMillis]) or a
 * live-stream sample's [LiveTelemetryState.freshnessDeadlineMillis] — or
 * null when no transition is pending. The UI sleeps for this long in a
 * single `delay` (see [staleTransitionDelayMillis]) instead of ticking, so
 * a live-stream sample dropping back to last-known values happens exactly
 * once, at its deadline. Pure so the scheduling is unit-testable.
 */
fun nextFreshnessTransitionDelayMillis(
    lastPollAtMillis: Long?,
    liveTelemetry: LiveTelemetryState?,
    nowMillis: Long,
): Long? {
    val candidates = listOfNotNull(
        staleTransitionDelayMillis(lastPollAtMillis, nowMillis),
        liveTelemetry?.let { sample ->
            val remaining = sample.freshnessDeadlineMillis() - nowMillis
            if (remaining < 0L) null else remaining + 1L
        },
    )
    return candidates.minOrNull()
}

/**
 * The sync transport the home card is allowed to *name*: the endpoint of
 * the last session that actually authenticated. Attempt endpoints are
 * never presented directly — while the reconnect loop cycles
 * local-scooter pre-auth timeout (5s) -> relay unavailable -> local …,
 * the attempt transport flips every cycle, which is exactly the label
 * flicker seen in the field.
 */
data class PresentedTransport(
    val kind: SyncTransportKind,
    val host: String?,
    val port: Int?,
) {
    /** Same rendering as `SyncStatus.transportLabel` for an authenticated endpoint. */
    val label: String
        get() {
            val validHost = host?.takeIf { it.isNotBlank() }
            return when {
                validHost != null && port != null -> "${kind.label} · $validHost:$port"
                validHost != null -> "${kind.label} · $validHost"
                else -> kind.label
            }
        }
}

/** The status's own transport as a [PresentedTransport], or null when it names none. */
fun SyncStatus.toPresentedTransport(): PresentedTransport? {
    val kind = transportKind ?: return null
    return PresentedTransport(kind, endpointHost, endpointPort)
}

/**
 * Stateful selector for the transport named on the home card.
 *
 * Rules: while a session is authenticated (`connected`) the presented
 * transport follows the status (that endpoint just proved itself); while
 * disconnected/reconnecting the last authenticated transport is kept,
 * however many pre-auth attempts cycle in between; when sync is not
 * running at all the presented transport clears. A phone that has never
 * authenticated in this process presents no transport (generic
 * "Reconnecting…" wording) until its first session authenticates.
 */
class PresentedTransportTracker {
    private var presented: PresentedTransport? = null

    @Synchronized
    fun update(status: SyncStatus): PresentedTransport? {
        if (status.connected) {
            status.toPresentedTransport()?.let { presented = it }
        } else if (!status.running) {
            presented = null
        }
        return presented
    }

    @Synchronized
    fun current(): PresentedTransport? = presented

    @Synchronized
    fun reset() {
        presented = null
    }
}

/**
 * The slice of [SyncStatus] the home connection card actually presents:
 * running/connected/phase/last-error plus the *authenticated* transport.
 * The high-frequency counters (batches, records, acks, sequences, retry
 * deadlines) are deliberately excluded so a ViewModel flow of these
 * inputs, distinct-until-changed, does not recompose the card on every
 * sync batch. [toSyncStatus] rebuilds a counter-free status for the
 * (pure) [telemetryConnectionPresentation] function.
 */
data class ConnectionSyncInputs(
    val running: Boolean = false,
    val connected: Boolean = false,
    val phase: SyncPhase = SyncPhase.DISABLED,
    val lastError: String? = null,
    val presentedTransport: PresentedTransport? = null,
) {
    /** Label of the last authenticated transport, or null when none may be named. */
    val presentedTransportLabel: String? get() = presentedTransport?.label

    /** Counter-free status carrying the presented (authenticated) transport. */
    fun toSyncStatus(): SyncStatus = SyncStatus(
        running = running,
        connected = connected,
        phase = phase,
        lastError = lastError,
        transportKind = presentedTransport?.kind,
        endpointHost = presentedTransport?.host,
        endpointPort = presentedTransport?.port,
    )
}

/** Presentation inputs for [status] given its authenticated [presentedTransport]. */
fun connectionSyncInputs(
    status: SyncStatus,
    presentedTransport: PresentedTransport?,
): ConnectionSyncInputs = ConnectionSyncInputs(
    running = status.running,
    connected = status.connected,
    phase = status.phase,
    lastError = status.lastError,
    presentedTransport = presentedTransport,
)

/** Tone of the telemetry connection pill, mapped to theme colours by the card. */
enum class TelemetryConnectionTone { SUCCESS, WARNING, INFO, ERROR }

/** Friendly home/away state for the telemetry connection card. */
data class TelemetryConnectionPresentation(
    val label: String,
    val detail: String? = null,
    val tone: TelemetryConnectionTone = TelemetryConnectionTone.INFO,
)

/**
 * How long a new connection-pill candidate must persist before it is
 * presented, unless it is terminal ([TelemetryConnectionTone.ERROR]).
 * Belt-and-braces behind the freshness clamps (see [hasFreshLiveSample]
 * and `LiveTelemetryState.isFreshAt`): anything that still produces a
 * one-frame candidate — a transient status string, a transport beat —
 * must not flip the pill (or log a TelemetryUi presentation line) for a
 * single frame and back. ~500ms is far longer than the ~25ms one-frame
 * races in the field logs and far shorter than any state a user needs
 * to react to.
 */
const val CONNECTION_PRESENTATION_HYSTERESIS_MS: Long = 500L

/**
 * Stateful hysteresis for the connection pill: the *presented*
 * presentation only changes to a new candidate once that candidate has
 * persisted for [CONNECTION_PRESENTATION_HYSTERESIS_MS], or immediately
 * when the candidate is terminal (error tone) or the first candidate
 * ever seen. A candidate that reverts to the presented one clears the
 * pending state, so a single-frame flip never reaches the screen or the
 * TelemetryUi change log.
 *
 * Pure and clock-fed ([update] takes `nowMillis`) so the transition
 * sequence is unit-testable on the JVM without Compose or coroutines;
 * the card drives it from a `LaunchedEffect` that re-feeds the candidate
 * after the hysteresis delay. Mirrors [PresentedTransportTracker].
 */
class ConnectionPresentationTracker {
    private var presented: TelemetryConnectionPresentation? = null
    private var pendingCandidate: TelemetryConnectionPresentation? = null
    private var pendingSinceMillis: Long = 0L

    /**
     * Fold [candidate] (judged at [nowMillis]) into the tracker and
     * return what may be presented now.
     */
    @Synchronized
    fun update(
        candidate: TelemetryConnectionPresentation,
        nowMillis: Long,
    ): TelemetryConnectionPresentation {
        val current = presented
        if (current == null || candidate.tone == TelemetryConnectionTone.ERROR) {
            // First ever candidate, or a terminal state: present now.
            presented = candidate
            pendingCandidate = null
            return candidate
        }
        if (candidate == current) {
            pendingCandidate = null
            return current
        }
        if (pendingCandidate != candidate) {
            // New (or changed) pending candidate: its persistence clock
            // starts now; keep presenting the current state meanwhile.
            pendingCandidate = candidate
            pendingSinceMillis = nowMillis
            return current
        }
        val pendingForMillis = nowMillis - pendingSinceMillis
        if (pendingForMillis >= CONNECTION_PRESENTATION_HYSTERESIS_MS) {
            presented = candidate
            pendingCandidate = null
            return candidate
        }
        return current
    }

    /** The candidate currently being held back, or null when none is pending. */
    @Synchronized
    fun pendingCandidate(): TelemetryConnectionPresentation? = pendingCandidate

    /** The presentation currently allowed on screen, or null before the first. */
    @Synchronized
    fun current(): TelemetryConnectionPresentation? = presented

    @Synchronized
    fun reset() {
        presented = null
        pendingCandidate = null
        pendingSinceMillis = 0L
    }
}

/**
 * Connection-card state for the telemetry (home) screen.
 *
 * LAN-live states keep their historic labels ("Connected · streaming" etc.),
 * but only with a *fresh live sample* ([hasFreshLiveSample]): sync-transport
 * connectivity alone (relay sync reselecting the local scooter after a
 * network return, before any LAN poll has landed) must never read as live
 * streaming — it reads "Local sync connected · waiting for live data".
 * With no fresh LAN sample but a fresh ephemeral live-stream sample
 * ([hasFreshLiveStream], already judged by the caller against the 15s
 * freshness window), the card reads "Away · relay live" (or "Connected ·
 * live via local sync" when the sample arrived over the local scooter sync
 * endpoint) — and never while the sample is stale.
 * When the LAN link is not live — the user is away from the scooter network,
 * typically on cellular — the card follows the relay sync state instead:
 * "Away · relay syncing" while the relay stream is authenticated,
 * "Away · relay reconnecting" while it retries, and "Away from scooter"
 * when sync is stopped. Transient LAN unreachability while away is an INFO
 * state with a last-known-values explanation, never a terminal-looking
 * error; the technical LAN error stays for the genuine at-home poll-failure
 * case ([TelemetryConnectionTone.ERROR]).
 *
 * Damping (anti-flicker): [presentedTransport] is the last *authenticated*
 * sync transport (see [PresentedTransportTracker]); the reconnecting
 * branches below are worded from it — or generically when nothing has
 * authenticated yet — never from the endpoint currently being attempted,
 * so a local-pre-auth-timeout -> relay-unavailable -> local cycle cannot
 * alternate the label. Callers that pass none fall back to the status's
 * transport only while it is connected (authenticated), preserving the
 * historic behaviour for stateless callers/tests.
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
    presentedTransport: PresentedTransport? = null,
    hasFreshLiveStream: Boolean = false,
    liveStreamTransportKind: SyncTransportKind? = null,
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
    // Kind the reconnecting wording may rely on: the authenticated one.
    val presentedKind = presentedTransport?.kind
        ?: if (syncStatus.connected) syncStatus.transportKind else null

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

        hasFreshLiveStream && liveStreamTransportKind == SyncTransportKind.LOCAL_SCOOTER ->
            // No fresh LAN poll, but the local sync stream just delivered a
            // live sample: genuinely live values, named for their source.
            TelemetryConnectionPresentation(
                "Connected · live via local sync",
                detail = "Showing live values via local sync.",
                tone = TelemetryConnectionTone.SUCCESS,
            )

        hasFreshLiveStream ->
            // Away from LAN polling with a fresh relay/live-stream sample:
            // the one state that may claim remote live values, and only
            // while the sample is inside its freshness window (the caller
            // has already judged that; a stale sample never reaches here).
            // An unknown transport defaults here: with no fresh LAN sample
            // the context is away-from-LAN-polling by construction.
            TelemetryConnectionPresentation(
                "Away · relay live",
                detail = "Away from scooter; showing live values via relay live.",
                tone = TelemetryConnectionTone.SUCCESS,
            )

        localSyncing ->
            // Local *sync* is authenticated but no live LAN poll has landed
            // (or the last successful one is beyond the grace window): say
            // exactly that, instead of claiming streaming over a
            // "Waiting for scooter data…" body.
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
            // Generic on purpose: the attempt endpoint cycles local -> relay
            // -> local while pre-auth fails, and naming it here alternated
            // the pill every cycle. The last authenticated transport (if
            // any) is named separately, and only changes after a new
            // endpoint authenticates (PresentedTransportTracker).
            TelemetryConnectionPresentation(
                "Reconnecting…",
                detail = "Reconnecting sync; showing last known values.",
                tone = TelemetryConnectionTone.INFO,
            )

        hasConfiguredSession && syncStatus.running ->
            if (presentedKind == SyncTransportKind.LOCAL_SCOOTER) {
                TelemetryConnectionPresentation(
                    "Reconnecting…",
                    detail = "Reconnecting sync; showing last known values.",
                    tone = TelemetryConnectionTone.INFO,
                )
            } else {
                TelemetryConnectionPresentation(
                    "Away · relay reconnecting",
                    detail = "Away from scooter; reconnecting. " +
                        "Showing last known values.",
                    tone = TelemetryConnectionTone.INFO,
                )
            }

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
