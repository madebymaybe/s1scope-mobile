package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.DefaultNetworkKind

/**
 * What a return to a local network should do about live LAN telemetry.
 * [NONE] covers every "nothing to do" case (not a regain, already handled
 * this regain, suppressed, or nothing configured).
 */
enum class NetworkReturnAction {
    /** Dial the saved scooter LAN host once, via the auto connect-with-key path. */
    AUTO_CONNECT,

    /** LAN session exists but its poll loop is paused: resume polling only. */
    RESUME_POLLING,
    NONE,
}

/**
 * Everything the network-return decision depends on, gathered by the caller
 * (`AppViewModel`) at the moment a kind change is handled. Plain values so
 * the decision is JVM-testable with a fake network monitor.
 *
 * [isLanConnected]/[isPolling] describe the ride-session controller (its
 * `polling` flag is what distinguishes "connected but paused in the
 * background" from "polling live"); [isAutoConnecting] is the ViewModel's
 * in-flight auto-connect attempt, including a network-return attempt.
 */
data class NetworkReturnSnapshot(
    val isForeground: Boolean,
    val hasConfiguredSession: Boolean,
    val explicitlyDisconnected: Boolean,
    val hasSavedConfig: Boolean = true,
    val isLanConnected: Boolean,
    val isPolling: Boolean,
    val isAutoConnecting: Boolean = false,
)

/**
 * Pure gate for resuming live LAN telemetry when the default network comes
 * back to a local kind (Wi-Fi/Ethernet/VPN — see
 * [DefaultNetworkKind.isLocalLikely]).
 *
 * Why this exists: a cold start on cellular lands in the away state and
 * deliberately skips the LAN HTTP auto-connect. Relay sync notices a later
 * cellular -> Wi-Fi switch itself and reselects the local scooter, but
 * nothing else resumed live telemetry: the lifecycle-driven resume
 * (`ON_RESUME`/`startPolling`) never fires mid-session, and it only resumes
 * *polling* for an already-connected controller anyway. This gate is the
 * missing trigger, kept free of Android types.
 *
 * Rules, per *regain* (a transition into a local-likely kind from outside a
 * local episode):
 * - foreground + configured prior session + not explicitly disconnected
 *   (+ a usable saved host/port/API key): one [NetworkReturnAction.AUTO_CONNECT]
 *   when the controller is not LAN-connected, one
 *   [NetworkReturnAction.RESUME_POLLING] when it is connected but paused,
 *   and [NetworkReturnAction.NONE] when it is already polling.
 * - a regain while backgrounded is remembered ([onForeground]) and acted on
 *   once, the next time the app is foregrounded — never *while* backgrounded.
 * - at most one action per regain: duplicate emissions on the same local
 *   network (Wi-Fi -> Wi-Fi roam, capabilities flapping), an attempt
 *   already in flight, and a failed attempt are all [NONE] until the
 *   network genuinely leaves to cellular/none, which re-arms the gate for
 *   the next regain. [UNKNOWN] neither triggers nor re-arms: it proves
 *   nothing about LAN reachability.
 * - an explicit disconnect suppresses every action, as at cold start.
 *
 * Seeded with the kind at construction ([initialKind]) so the first
 * emission after startup is judged as a transition *from* that kind: an
 * app that starts on Wi-Fi does not spuriously "regain" Wi-Fi.
 */
class NetworkReturnResumeGate(initialKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN) {

    private var lastKind: DefaultNetworkKind = initialKind

    /** True between entering a local-likely kind and a known departure (cellular/none). */
    private var inLocalEpisode: Boolean = initialKind.isLocalLikely()

    /** The one action for the current local episode has been spent (or an attempt is in flight). */
    private var actedInLocalEpisode: Boolean = false

    /** A regain happened while backgrounded and has not been acted on yet. */
    private var pendingForegroundResume: Boolean = false

    /** Kind most recently observed (for logging/tests); never decides on its own. */
    val currentKind: DefaultNetworkKind
        get() = lastKind

    @Synchronized
    fun onKindChanged(
        newKind: DefaultNetworkKind,
        snapshot: NetworkReturnSnapshot,
    ): NetworkReturnAction {
        lastKind = newKind
        return when {
            newKind.isLocalLikely() -> {
                val entering = !inLocalEpisode
                inLocalEpisode = true
                if (!entering) {
                    // Still the same local episode (duplicate/roam): the
                    // regain's one action is already spent or accounted for.
                    NetworkReturnAction.NONE
                } else if (!snapshot.isForeground) {
                    pendingForegroundResume = true
                    NetworkReturnAction.NONE
                } else {
                    actLocked(snapshot)
                }
            }

            newKind == DefaultNetworkKind.CELLULAR || newKind == DefaultNetworkKind.NONE -> {
                // A known departure re-arms the gate for the next regain.
                inLocalEpisode = false
                actedInLocalEpisode = false
                pendingForegroundResume = false
                NetworkReturnAction.NONE
            }

            else -> {
                // UNKNOWN: neither a proven regain nor a proven departure.
                NetworkReturnAction.NONE
            }
        }
    }

    /**
     * The app came to the foreground (the ViewModel's `startPolling` path):
     * act on a regain remembered while backgrounded, exactly once. With
     * nothing pending this is [NetworkReturnAction.NONE] and the caller's
     * historic resume behaviour applies unchanged.
     */
    @Synchronized
    fun onForeground(snapshot: NetworkReturnSnapshot): NetworkReturnAction {
        if (!pendingForegroundResume || !inLocalEpisode) return NetworkReturnAction.NONE
        if (!snapshot.isForeground) return NetworkReturnAction.NONE
        return actLocked(snapshot)
    }

    /**
     * An explicit disconnect has just happened: forget any remembered
     * regain and spend this episode's action, so no code path in this
     * process can resurrect an auto-connect the user turned off. (A later
     * manual reconnect re-enables sessions via the controller snapshot;
     * leaving the local network re-arms the gate as usual.)
     */
    @Synchronized
    fun onExplicitDisconnect() {
        pendingForegroundResume = false
        if (inLocalEpisode) actedInLocalEpisode = true
    }

    /**
     * Spends this local episode's one action. Conditions that cannot be
     * acted on (no configured session, explicit disconnect, unusable saved
     * config, an attempt already in flight, already polling) resolve to
     * [NetworkReturnAction.NONE] — and still spend the episode, so a failed
     * or impossible attempt cannot turn into a retry loop on this network.
     */
    private fun actLocked(snapshot: NetworkReturnSnapshot): NetworkReturnAction {
        if (actedInLocalEpisode) return NetworkReturnAction.NONE
        actedInLocalEpisode = true
        pendingForegroundResume = false
        if (!snapshot.hasConfiguredSession || snapshot.explicitlyDisconnected ||
            !snapshot.hasSavedConfig || snapshot.isAutoConnecting
        ) {
            return NetworkReturnAction.NONE
        }
        return when {
            !snapshot.isLanConnected -> NetworkReturnAction.AUTO_CONNECT
            !snapshot.isPolling -> NetworkReturnAction.RESUME_POLLING
            else -> NetworkReturnAction.NONE
        }
    }
}
