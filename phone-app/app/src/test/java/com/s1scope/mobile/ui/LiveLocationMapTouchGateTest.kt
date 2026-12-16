package com.s1scope.mobile.ui

import com.s1scope.mobile.ui.LiveMapPointerAction.CANCEL
import com.s1scope.mobile.ui.LiveMapPointerAction.DOWN
import com.s1scope.mobile.ui.LiveMapPointerAction.MOVE
import com.s1scope.mobile.ui.LiveMapPointerAction.OTHER
import com.s1scope.mobile.ui.LiveMapPointerAction.POINTER_DOWN
import com.s1scope.mobile.ui.LiveMapPointerAction.POINTER_UP
import com.s1scope.mobile.ui.LiveMapPointerAction.UP
import com.s1scope.mobile.ui.LiveMapTouchDecision.CANCEL_MAP_GESTURE
import com.s1scope.mobile.ui.LiveMapTouchDecision.CLAIM_WITHOUT_FORWARDING
import com.s1scope.mobile.ui.LiveMapTouchDecision.FORWARD_THEN_CANCEL_MAP_GESTURE
import com.s1scope.mobile.ui.LiveMapTouchDecision.FORWARD_TO_MAP
import com.s1scope.mobile.ui.LiveMapTouchDecision.PASS_TO_PARENT
import com.s1scope.mobile.ui.LiveMapTouchDecision.SWALLOW
import com.s1scope.mobile.ui.LiveMapTouchDecision.SYNTHESIZE_DOWN_AND_FORWARD
import com.s1scope.mobile.ui.TwoFingerMapGestureGate.State.IDLE
import com.s1scope.mobile.ui.TwoFingerMapGestureGate.State.MAP_ACTIVE
import com.s1scope.mobile.ui.TwoFingerMapGestureGate.State.SINGLE_FINGER
import com.s1scope.mobile.ui.TwoFingerMapGestureGate.State.SUPPRESSING_REST
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLocationMapTouchGateTest {

    // ---- one finger: inert map, page owns the stream ------------------------

    @Test
    fun `one finger down is claimed without forwarding and moves pass to the page`() {
        val gate = TwoFingerMapGestureGate()
        // Claimed (so the stream keeps being routed to the wrapper and a
        // later second finger can activate the map) but never forwarded
        // to the MapView, and parent interception stays allowed so the
        // LazyColumn scroller receives the drag unconsumed.
        assertEquals(CLAIM_WITHOUT_FORWARDING, gate.onEvent(DOWN, 1))
        assertEquals(SINGLE_FINGER, gate.state)
        assertFalse(gate.isMapActive)
        assertFalse(gate.shouldDisallowParentIntercept)

        assertEquals(PASS_TO_PARENT, gate.onEvent(MOVE, 1))
        assertEquals(PASS_TO_PARENT, gate.onEvent(MOVE, 1))
        assertEquals(SINGLE_FINGER, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)

        assertEquals(PASS_TO_PARENT, gate.onEvent(UP, 1))
        assertEquals(IDLE, gate.state)
    }

    @Test
    fun `a plain one finger stream never reaches the map and never blocks the parent`() {
        val gate = TwoFingerMapGestureGate()
        val decisions = listOf(
            gate.onEvent(DOWN, 1),
            gate.onEvent(MOVE, 1),
            gate.onEvent(MOVE, 1),
            gate.onEvent(UP, 1),
        )
        assertTrue(decisions.none { it in FORWARDING_DECISIONS })
        assertFalse(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `a cancel while single finger tracking passes through and resets`() {
        // This is the page scroller/compose interop taking the stream
        // (it cancels dispatch to the view once scrolling wins): the
        // map never started, so there is nothing to cancel on it.
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(MOVE, 1)
        assertEquals(PASS_TO_PARENT, gate.onEvent(CANCEL, 1))
        assertEquals(IDLE, gate.state)
    }

    @Test
    fun `moves seen after an upstream cancel resume one finger tracking without forwarding`() {
        // After the cancel above the finger is physically still down
        // and further moves may still be offered to the wrapper; they
        // remain the page's, and a later second finger must still be
        // able to activate the map from there.
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(CANCEL, 1)
        assertEquals(PASS_TO_PARENT, gate.onEvent(MOVE, 1))
        assertEquals(SINGLE_FINGER, gate.state)
        assertEquals(SYNTHESIZE_DOWN_AND_FORWARD, gate.onEvent(POINTER_DOWN, 2))
        assertEquals(MAP_ACTIVE, gate.state)
    }

    // ---- second finger activates --------------------------------------------

    @Test
    fun `second finger activates with a synthesised down and blocks the parent`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(MOVE, 1)
        assertEquals(SYNTHESIZE_DOWN_AND_FORWARD, gate.onEvent(POINTER_DOWN, 2))
        assertEquals(MAP_ACTIVE, gate.state)
        assertTrue(gate.isMapActive)
        assertTrue(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `activation works even if the first finger down was never seen`() {
        // The page/interop layer claimed the first finger before the
        // wrapper saw its DOWN: the gate must still activate (the
        // wrapper synthesises the missed DOWN) rather than dead-end.
        val gate = TwoFingerMapGestureGate()
        assertEquals(SYNTHESIZE_DOWN_AND_FORWARD, gate.onEvent(POINTER_DOWN, 2))
        assertEquals(MAP_ACTIVE, gate.state)
        assertTrue(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `a two pointer move activates when the pointer down was missed`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        assertEquals(SYNTHESIZE_DOWN_AND_FORWARD, gate.onEvent(MOVE, 2))
        assertEquals(MAP_ACTIVE, gate.state)
    }

    @Test
    fun `while active every event is forwarded to the map`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        assertEquals(FORWARD_TO_MAP, gate.onEvent(MOVE, 2))
        assertEquals(FORWARD_TO_MAP, gate.onEvent(MOVE, 2))
        // A third finger joins and leaves again without ending the
        // two-finger gesture.
        assertEquals(FORWARD_TO_MAP, gate.onEvent(POINTER_DOWN, 3))
        assertEquals(MAP_ACTIVE, gate.state)
        assertEquals(FORWARD_TO_MAP, gate.onEvent(MOVE, 3))
        assertEquals(FORWARD_TO_MAP, gate.onEvent(POINTER_UP, 3))
        assertEquals(MAP_ACTIVE, gate.state)
        assertEquals(FORWARD_TO_MAP, gate.onEvent(MOVE, 2))
    }

    // ---- lifting back to one finger ------------------------------------------

    @Test
    fun `lifting to one finger forwards the lift then cancels the map gesture`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        gate.onEvent(MOVE, 2)
        assertEquals(FORWARD_THEN_CANCEL_MAP_GESTURE, gate.onEvent(POINTER_UP, 2))
        assertEquals(SUPPRESSING_REST, gate.state)
        assertFalse(gate.isMapActive)
        // Parent stays blocked while the remaining finger is swallowed.
        assertTrue(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `the remaining finger after lift to one is swallowed not forwarded not passed`() {
        // The remaining finger must not pan the map (no jump from a
        // stale anchor) and must not resurrect page scrolling
        // mid-stream (the page never saw its DOWN).
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        gate.onEvent(POINTER_UP, 2)
        assertEquals(SWALLOW, gate.onEvent(MOVE, 1))
        assertEquals(SWALLOW, gate.onEvent(MOVE, 1))
        assertEquals(SUPPRESSING_REST, gate.state)
        assertEquals(SWALLOW, gate.onEvent(UP, 1))
        assertEquals(IDLE, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `the next one finger scroll after a pinch is a clean inert stream`() {
        val gate = TwoFingerMapGestureGate()
        // Full pinch, lift to one, lift all, then a fresh page scroll.
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        gate.onEvent(MOVE, 2)
        gate.onEvent(POINTER_UP, 2)
        gate.onEvent(MOVE, 1)
        gate.onEvent(UP, 1)
        assertEquals(CLAIM_WITHOUT_FORWARDING, gate.onEvent(DOWN, 1))
        assertEquals(PASS_TO_PARENT, gate.onEvent(MOVE, 1))
        assertEquals(PASS_TO_PARENT, gate.onEvent(UP, 1))
        assertEquals(IDLE, gate.state)
    }

    @Test
    fun `putting a second finger down again during suppression starts a fresh map gesture`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        gate.onEvent(POINTER_UP, 2)
        assertEquals(SUPPRESSING_REST, gate.state)
        assertEquals(SYNTHESIZE_DOWN_AND_FORWARD, gate.onEvent(POINTER_DOWN, 2))
        assertEquals(MAP_ACTIVE, gate.state)
        assertEquals(FORWARD_TO_MAP, gate.onEvent(MOVE, 2))
    }

    // ---- cancel / up resets ---------------------------------------------------

    @Test
    fun `cancel while active forwards to the map and resets`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        assertEquals(FORWARD_TO_MAP, gate.onEvent(CANCEL, 2))
        assertEquals(IDLE, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `last finger up while active forwards and resets`() {
        // Defensive: normally a POINTER_UP precedes the final UP, but
        // an UP reaching an active gate must still end the gesture on
        // the map instead of leaving it in pinch mode.
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        assertEquals(FORWARD_TO_MAP, gate.onEvent(UP, 1))
        assertEquals(IDLE, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `cancel while suppressing the rest swallows and resets`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        gate.onEvent(POINTER_UP, 2)
        assertEquals(SWALLOW, gate.onEvent(CANCEL, 1))
        assertEquals(IDLE, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
    }

    @Test
    fun `up and cancel in idle are harmless pass throughs`() {
        val gate = TwoFingerMapGestureGate()
        assertEquals(PASS_TO_PARENT, gate.onEvent(UP, 1))
        assertEquals(PASS_TO_PARENT, gate.onEvent(CANCEL, 1))
        assertEquals(IDLE, gate.state)
    }

    @Test
    fun `reset forgets an in flight gesture`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        assertTrue(gate.isMapActive)
        gate.reset()
        assertEquals(IDLE, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
        assertEquals(CLAIM_WITHOUT_FORWARDING, gate.onEvent(DOWN, 1))
    }

    // ---- defensive shapes ------------------------------------------------------

    @Test
    fun `a one pointer move while active cancels the map without forwarding the move`() {
        // A lift reached us without its POINTER_UP: forwarding this
        // move would pan from the stale pinch anchor (a jump), so the
        // gate cancels the map gesture and suppresses the rest.
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        assertEquals(CANCEL_MAP_GESTURE, gate.onEvent(MOVE, 1))
        assertEquals(SUPPRESSING_REST, gate.state)
        assertEquals(SWALLOW, gate.onEvent(MOVE, 1))
        assertEquals(SWALLOW, gate.onEvent(UP, 1))
        assertEquals(IDLE, gate.state)
    }

    @Test
    fun `a fresh down while active cancels the stale map gesture and reclaims as single`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        gate.onEvent(POINTER_DOWN, 2)
        assertEquals(CANCEL_MAP_GESTURE, gate.onEvent(DOWN, 1))
        assertEquals(SINGLE_FINGER, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
        assertEquals(PASS_TO_PARENT, gate.onEvent(MOVE, 1))
    }

    @Test
    fun `unrecognised actions do not disturb the current owner`() {
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        assertEquals(PASS_TO_PARENT, gate.onEvent(OTHER, 1))
        assertEquals(SINGLE_FINGER, gate.state)
        gate.onEvent(POINTER_DOWN, 2)
        assertEquals(PASS_TO_PARENT, gate.onEvent(OTHER, 2))
        assertEquals(MAP_ACTIVE, gate.state)
    }

    @Test
    fun `pointer up while single finger tracking is the page stream left alone`() {
        // Second finger went down and up without the wrapper ever
        // activating (e.g. consumed by the page): still inert.
        val gate = TwoFingerMapGestureGate()
        gate.onEvent(DOWN, 1)
        assertEquals(PASS_TO_PARENT, gate.onEvent(POINTER_UP, 2))
        assertEquals(SINGLE_FINGER, gate.state)
        assertFalse(gate.shouldDisallowParentIntercept)
        assertEquals(PASS_TO_PARENT, gate.onEvent(UP, 1))
        assertEquals(IDLE, gate.state)
    }

    // ---- hint wording -----------------------------------------------------------

    @Test
    fun `hint wording is the required two finger instruction`() {
        assertEquals("Two fingers to move map", LIVE_MAP_TWO_FINGER_HINT)
    }

    private companion object {
        /** Decisions that would deliver (part of) an event to the MapView. */
        val FORWARDING_DECISIONS = setOf(
            FORWARD_TO_MAP,
            SYNTHESIZE_DOWN_AND_FORWARD,
            FORWARD_THEN_CANCEL_MAP_GESTURE,
            CANCEL_MAP_GESTURE,
        )
    }
}
