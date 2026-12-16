package com.s1scope.mobile.ui

/**
 * Pure pointer-count state machine behind the live-location map's
 * two-finger-only touch handling (see `LiveLocationMapView.kt` for the
 * Android `FrameLayout` wrapper that consumes these decisions).
 *
 * The problem it solves: the map lives inside the telemetry page's
 * `LazyColumn`, and osmdroid's `MapView` pans on a one-finger drag (its
 * `GestureDetector`). A rider putting one finger on the map to scroll
 * the page therefore panned the map instead. The rule now is:
 *
 * - **One finger**: the map is inert. Nothing is forwarded to it and the
 *   event stream stays available to the page scroller, so a drag that
 *   starts on the map scrolls the page exactly like a drag elsewhere.
 * - **Two (or more) fingers**: the map owns the stream — pan and
 *   pinch-zoom work. Because the wrapper withheld the first finger's
 *   `ACTION_DOWN`, activation synthesises that `ACTION_DOWN` (at the
 *   first finger's current position) before forwarding the real
 *   `ACTION_POINTER_DOWN`.
 * - **Back to one finger**: the real `ACTION_POINTER_UP` is forwarded,
 *   then a synthesised `ACTION_CANCEL` ends the map gesture cleanly
 *   (no fling, no stale drag anchor), and the remaining finger's moves
 *   are swallowed until it lifts — so the next one-finger page scroll
 *   cannot jump the camera.
 *
 * Everything here is free of Android types: the wrapper translates
 * `MotionEvent` to [LiveMapPointerAction] + pointer count, applies the
 * returned [LiveMapTouchDecision], and mirrors
 * [shouldDisallowParentIntercept] into
 * `requestDisallowInterceptTouchEvent(...)` so the page scroller stops
 * competing the moment the map takes over (and resumes being eligible
 * once the gesture ends). The wrapper deliberately claims the stream
 * on the first `ACTION_DOWN` without forwarding it
 * ([LiveMapTouchDecision.CLAIM_WITHOUT_FORWARDING]): Compose's interop
 * layer only keeps routing a stream to an `AndroidView` that handled
 * its `ACTION_DOWN`, while leaving the change *unconsumed* for the
 * page scroller as long as parent interception is not disallowed —
 * which is exactly the one-finger state. The gate also tolerates the
 * events it may legitimately never see (the page scroller can claim
 * the stream and the interop layer then cancels/stops dispatching):
 * activation is possible straight from [State.IDLE], and a `CANCEL`
 * with no map gesture in flight is a harmless pass-through.
 */

/** Hint shown overlaid on the map; wording is part of the UX contract. */
const val LIVE_MAP_TWO_FINGER_HINT: String = "Two fingers to move map"

/** Android-free stand-in for `MotionEvent.actionMasked`. */
enum class LiveMapPointerAction {
    DOWN,
    POINTER_DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL,
    OTHER,
}

/** What the touch wrapper should do with one event reaching it. */
enum class LiveMapTouchDecision {
    /**
     * Do not forward to the map, but report the event handled. Used only
     * for the first `ACTION_DOWN` of a stream: claiming it keeps the
     * interop layer routing the rest of the stream to the wrapper (so a
     * second finger can activate the map mid-stream), while the change
     * stays unconsumed for the page scroller, which owns one-finger
     * drags. The map sees nothing.
     */
    CLAIM_WITHOUT_FORWARDING,

    /** Do not forward to the map and report not handled: the page scroller owns this stream. */
    PASS_TO_PARENT,

    /** Forward the event to the map exactly as received. */
    FORWARD_TO_MAP,

    /**
     * Forward a synthesised `ACTION_DOWN` for the first pointer (which
     * the map never saw), then forward the real event. This is the
     * activation step when the second finger lands.
     */
    SYNTHESIZE_DOWN_AND_FORWARD,

    /**
     * Forward the real event (the `ACTION_POINTER_UP` that leaves one
     * finger), then forward a synthesised `ACTION_CANCEL` carrying the
     * remaining pointer, ending the map gesture with no fling/drag
     * state left behind.
     */
    FORWARD_THEN_CANCEL_MAP_GESTURE,

    /**
     * Forward only a synthesised `ACTION_CANCEL` (for the event's first
     * pointer), not the event itself. Defensive path for streams that
     * reach the wrapper in an unexpected shape (e.g. an `ACTION_MOVE`
     * that suddenly has one pointer while the map is active).
     */
    CANCEL_MAP_GESTURE,

    /** Do not forward; report handled. The rest of a finished map gesture is swallowed. */
    SWALLOW,
}

/**
 * Decides, event by event, whether the embedded map or the surrounding
 * telemetry page owns the touch stream. See the file header for the
 * rules; [State] names the owner:
 *
 * - [State.IDLE] / [State.SINGLE_FINGER]: page owns (map inert).
 * - [State.MAP_ACTIVE]: map owns, at least two fingers down.
 * - [State.SUPPRESSING_REST]: map gesture already ended; the remaining
 *   finger is swallowed (neither map nor page) until it lifts, so it
 *   cannot scroll the page or jump the map mid-stream. Putting a
 *   second finger back down re-activates the map.
 */
class TwoFingerMapGestureGate {

    enum class State {
        IDLE,
        SINGLE_FINGER,
        MAP_ACTIVE,
        SUPPRESSING_REST,
    }

    var state: State = State.IDLE
        private set

    /** True only while the map is receiving the stream. */
    val isMapActive: Boolean
        get() = state == State.MAP_ACTIVE

    /**
     * True while the wrapper must keep the page scroller out of the
     * stream: the map is active, or a finished map gesture's remaining
     * finger is being swallowed. The wrapper mirrors this into
     * `requestDisallowInterceptTouchEvent` on every change.
     */
    val shouldDisallowParentIntercept: Boolean
        get() = state == State.MAP_ACTIVE || state == State.SUPPRESSING_REST

    /** Forget any in-flight stream (e.g. the wrapper was detached mid-gesture). */
    fun reset() {
        state = State.IDLE
    }

    /**
     * Feed one raw touch event ([pointerCount] is the event's pointer
     * count, so an `ACTION_POINTER_UP` leaving one finger reports 2)
     * and get the wrapper's decision for it.
     */
    fun onEvent(action: LiveMapPointerAction, pointerCount: Int): LiveMapTouchDecision =
        when (state) {
            State.IDLE -> onIdleEvent(action, pointerCount)
            State.SINGLE_FINGER -> onSingleFingerEvent(action, pointerCount)
            State.MAP_ACTIVE -> onMapActiveEvent(action, pointerCount)
            State.SUPPRESSING_REST -> onSuppressingRestEvent(action, pointerCount)
        }

    private fun onIdleEvent(
        action: LiveMapPointerAction,
        pointerCount: Int,
    ): LiveMapTouchDecision = when (action) {
        LiveMapPointerAction.DOWN ->
            if (pointerCount >= 2) {
                activateIgnoringMissedDown()
            } else {
                state = State.SINGLE_FINGER
                LiveMapTouchDecision.CLAIM_WITHOUT_FORWARDING
            }
        LiveMapPointerAction.POINTER_DOWN ->
            if (pointerCount >= 2) {
                activateIgnoringMissedDown()
            } else {
                state = State.SINGLE_FINGER
                LiveMapTouchDecision.PASS_TO_PARENT
            }
        LiveMapPointerAction.MOVE ->
            when {
                pointerCount >= 2 -> activateIgnoringMissedDown()
                pointerCount == 1 -> {
                    // The page claimed this stream before the wrapper
                    // saw its DOWN (e.g. an interop cancel); resume
                    // tracking it as a plain one-finger stream.
                    state = State.SINGLE_FINGER
                    LiveMapTouchDecision.PASS_TO_PARENT
                }
                else -> LiveMapTouchDecision.PASS_TO_PARENT
            }
        LiveMapPointerAction.POINTER_UP ->
            if (pointerCount <= 2) {
                // One finger remains (or none): a plain page stream.
                state = if (pointerCount == 2) State.SINGLE_FINGER else State.IDLE
                LiveMapTouchDecision.PASS_TO_PARENT
            } else {
                // Two-plus fingers remain but the map never activated;
                // stay idle — the next 2-pointer MOVE activates cleanly.
                LiveMapTouchDecision.PASS_TO_PARENT
            }
        LiveMapPointerAction.UP,
        LiveMapPointerAction.CANCEL,
        LiveMapPointerAction.OTHER,
        -> {
            state = State.IDLE
            LiveMapTouchDecision.PASS_TO_PARENT
        }
    }

    private fun onSingleFingerEvent(
        action: LiveMapPointerAction,
        pointerCount: Int,
    ): LiveMapTouchDecision = when (action) {
        LiveMapPointerAction.DOWN ->
            if (pointerCount >= 2) {
                activateIgnoringMissedDown()
            } else {
                // A fresh stream without an intervening UP in between.
                LiveMapTouchDecision.CLAIM_WITHOUT_FORWARDING
            }
        LiveMapPointerAction.POINTER_DOWN ->
            if (pointerCount >= 2) {
                activateIgnoringMissedDown()
            } else {
                LiveMapTouchDecision.PASS_TO_PARENT
            }
        LiveMapPointerAction.MOVE ->
            if (pointerCount >= 2) {
                // The POINTER_DOWN was consumed elsewhere; activate now.
                activateIgnoringMissedDown()
            } else {
                LiveMapTouchDecision.PASS_TO_PARENT
            }
        LiveMapPointerAction.POINTER_UP -> {
            if (pointerCount <= 1) state = State.IDLE
            // The map never activated; the remaining finger is the
            // page's stream (when it was ever ours to track).
            LiveMapTouchDecision.PASS_TO_PARENT
        }
        LiveMapPointerAction.UP -> {
            state = State.IDLE
            LiveMapTouchDecision.PASS_TO_PARENT
        }
        LiveMapPointerAction.CANCEL -> {
            // The page took the stream (or the system cancelled it);
            // the map never started, so there is nothing to end.
            state = State.IDLE
            LiveMapTouchDecision.PASS_TO_PARENT
        }
        LiveMapPointerAction.OTHER -> LiveMapTouchDecision.PASS_TO_PARENT
    }

    private fun onMapActiveEvent(
        action: LiveMapPointerAction,
        pointerCount: Int,
    ): LiveMapTouchDecision = when (action) {
        LiveMapPointerAction.DOWN ->
            if (pointerCount >= 2) {
                LiveMapTouchDecision.FORWARD_TO_MAP
            } else {
                // A new one-finger stream reached us while the map
                // still thinks a gesture is running (its UP was
                // missed): cancel the stale map gesture, then treat
                // this as a new inert stream.
                state = State.SINGLE_FINGER
                LiveMapTouchDecision.CANCEL_MAP_GESTURE
            }
        LiveMapPointerAction.POINTER_DOWN -> LiveMapTouchDecision.FORWARD_TO_MAP
        LiveMapPointerAction.MOVE ->
            if (pointerCount >= 2) {
                LiveMapTouchDecision.FORWARD_TO_MAP
            } else {
                // A finger lifted without us seeing its POINTER_UP:
                // do not forward this one-pointer move (it would pan
                // from the stale anchor); cancel and swallow the rest.
                state = if (pointerCount == 1) State.SUPPRESSING_REST else State.IDLE
                LiveMapTouchDecision.CANCEL_MAP_GESTURE
            }
        LiveMapPointerAction.POINTER_UP -> when {
            pointerCount >= 3 -> LiveMapTouchDecision.FORWARD_TO_MAP
            pointerCount == 2 -> {
                // Back to one finger: forward the lift, then cancel
                // the map gesture and swallow the remaining finger.
                state = State.SUPPRESSING_REST
                LiveMapTouchDecision.FORWARD_THEN_CANCEL_MAP_GESTURE
            }
            else -> {
                state = State.IDLE
                LiveMapTouchDecision.CANCEL_MAP_GESTURE
            }
        }
        LiveMapPointerAction.UP,
        LiveMapPointerAction.CANCEL,
        -> {
            state = State.IDLE
            LiveMapTouchDecision.FORWARD_TO_MAP
        }
        LiveMapPointerAction.OTHER -> LiveMapTouchDecision.PASS_TO_PARENT
    }

    private fun onSuppressingRestEvent(
        action: LiveMapPointerAction,
        pointerCount: Int,
    ): LiveMapTouchDecision = when (action) {
        LiveMapPointerAction.DOWN ->
            if (pointerCount >= 2) {
                activateIgnoringMissedDown()
            } else {
                state = State.SINGLE_FINGER
                LiveMapTouchDecision.CLAIM_WITHOUT_FORWARDING
            }
        LiveMapPointerAction.POINTER_DOWN ->
            if (pointerCount >= 2) {
                // A second finger landed again without the first ever
                // lifting: start a fresh map gesture.
                activateIgnoringMissedDown()
            } else {
                LiveMapTouchDecision.SWALLOW
            }
        LiveMapPointerAction.MOVE ->
            if (pointerCount >= 2) {
                activateIgnoringMissedDown()
            } else {
                LiveMapTouchDecision.SWALLOW
            }
        LiveMapPointerAction.POINTER_UP -> {
            if (pointerCount <= 1) state = State.IDLE
            LiveMapTouchDecision.SWALLOW
        }
        LiveMapPointerAction.UP,
        LiveMapPointerAction.CANCEL,
        -> {
            state = State.IDLE
            LiveMapTouchDecision.SWALLOW
        }
        LiveMapPointerAction.OTHER -> LiveMapTouchDecision.SWALLOW
    }

    /**
     * Second finger is down but the map never saw the first finger's
     * `ACTION_DOWN`: the wrapper synthesises it, then forwards.
     */
    private fun activateIgnoringMissedDown(): LiveMapTouchDecision {
        state = State.MAP_ACTIVE
        return LiveMapTouchDecision.SYNTHESIZE_DOWN_AND_FORWARD
    }
}
