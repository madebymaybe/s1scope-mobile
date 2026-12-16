package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLocationMapHelpersTest {

    // ---- liveLocationFix / accuracy sanitisation ---------------------------

    @Test
    fun `a valid fix is extracted with its accuracy`() {
        val fix = liveLocationFix(
            ScooterState(latitude = 51.5074, longitude = -0.1278, locationAccuracyM = 4.5),
        )
        assertEquals(LiveLocationFix(51.5074, -0.1278, 4.5), fix)
    }

    @Test
    fun `no usable coordinates means no fix to draw`() {
        assertNull(liveLocationFix(ScooterState()))
        assertNull(liveLocationFix(ScooterState(latitude = 51.5074)))
        assertNull(liveLocationFix(ScooterState(longitude = -0.1278)))
        assertNull(liveLocationFix(ScooterState(latitude = 91.0, longitude = 0.0)))
        assertNull(liveLocationFix(ScooterState(latitude = 0.0, longitude = 181.0)))
        assertNull(liveLocationFix(ScooterState(latitude = Double.NaN, longitude = 0.0)))
        assertNull(
            liveLocationFix(ScooterState(latitude = 0.0, longitude = Double.POSITIVE_INFINITY)),
        )
    }

    @Test
    fun `zero coordinates are a real fix`() {
        assertEquals(
            LiveLocationFix(0.0, 0.0, null),
            liveLocationFix(ScooterState(latitude = 0.0, longitude = 0.0)),
        )
    }

    @Test
    fun `unusable accuracy is dropped but the fix survives`() {
        // 0 m accuracy is how "no radius reported" can arrive; a circle of
        // radius 0 (or negative/NaN) must never be drawn.
        for (accuracy in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val fix = liveLocationFix(
                ScooterState(latitude = 51.5074, longitude = -0.1278, locationAccuracyM = accuracy),
            )
            assertEquals(null, fix?.accuracyM)
            assertNull(accuracyCircleRadiusM(fix!!))
        }
        assertNull(liveLocationFix(
            ScooterState(latitude = 51.5074, longitude = -0.1278),
        )?.accuracyM)
    }

    @Test
    fun `a positive accuracy becomes the circle radius`() {
        val fix = LiveLocationFix(51.5074, -0.1278, accuracyM = 12.5)
        assertEquals(12.5, accuracyCircleRadiusM(fix)!!, 0.0)
        assertNull(accuracyCircleRadiusM(LiveLocationFix(51.5074, -0.1278)))
        // Even a hand-built fix is sanitised before it can reach the map.
        assertNull(accuracyCircleRadiusM(LiveLocationFix(51.5074, -0.1278, accuracyM = 0.0)))
        assertNull(accuracyCircleRadiusM(LiveLocationFix(51.5074, -0.1278, accuracyM = -3.0)))
    }

    // ---- distanceMeters -----------------------------------------------------

    @Test
    fun `distance to self is zero and distance is symmetric`() {
        val here = LiveLocationFix(51.5074, -0.1278)
        assertEquals(0.0, distanceMeters(here, here), 0.0)

        val there = LiveLocationFix(48.8566, 2.3522)
        assertEquals(distanceMeters(here, there), distanceMeters(there, here), 0.001)
        // London to Paris is ~343 km; this only guards against gross
        // formula errors (degrees/radians mix-ups, swapped lat/lon).
        assertTrue(distanceMeters(here, there) in 330_000.0..360_000.0)
    }

    @Test
    fun `one degree is about 111 kilometres`() {
        assertEquals(111_195.0, distanceMeters(0.0, 0.0, 1.0, 0.0), 1.0)
        assertEquals(111_195.0, distanceMeters(0.0, 0.0, 0.0, 1.0), 1.0)
        assertEquals(0.0, distanceMeters(51.5074, -0.1278, 51.5074, -0.1278), 0.0)
    }

    @Test
    fun `short distances come out in metres`() {
        val base = LiveLocationFix(51.5074, -0.1278)
        // 0.0006 degrees of latitude is ~67 m.
        assertEquals(66.7, distanceMeters(base, metresNorthOf(base, 66.7)), 0.5)
        assertEquals(10.0, distanceMeters(base, metresNorthOf(base, 10.0)), 0.5)
    }

    @Test
    fun `non finite input yields NaN so thresholds fail safe`() {
        assertTrue(distanceMeters(Double.NaN, 0.0, 0.0, 0.0).isNaN())
        assertTrue(
            distanceMeters(
                LiveLocationFix(0.0, 0.0),
                LiveLocationFix(0.0, Double.POSITIVE_INFINITY),
            ).isNaN(),
        )
    }

    // ---- shouldRecenterCamera ----------------------------------------------

    @Test
    fun `the first valid fix centres the camera`() {
        val fix = LiveLocationFix(51.5074, -0.1278)
        assertTrue(shouldRecenterCamera(null, fix))
    }

    @Test
    fun `no candidate or an unusable candidate never centres`() {
        val fix = LiveLocationFix(51.5074, -0.1278)
        assertFalse(shouldRecenterCamera(fix, null))
        assertFalse(shouldRecenterCamera(null, null))
        assertFalse(shouldRecenterCamera(fix, null, forceRecenter = true))
        assertFalse(shouldRecenterCamera(null, LiveLocationFix(Double.NaN, 0.0)))
        assertFalse(shouldRecenterCamera(null, LiveLocationFix(91.0, 0.0), forceRecenter = true))
    }

    @Test
    fun `stationary and short creeps do not move the camera`() {
        val centred = LiveLocationFix(51.5074, -0.1278)
        assertFalse(shouldRecenterCamera(centred, centred))
        assertFalse(shouldRecenterCamera(centred, metresNorthOf(centred, 10.0)))
        assertFalse(shouldRecenterCamera(centred, metresNorthOf(centred, 24.0)))
    }

    @Test
    fun `a material move past the threshold follows`() {
        val centred = LiveLocationFix(51.5074, -0.1278)
        assertTrue(shouldRecenterCamera(centred, metresNorthOf(centred, 26.0)))
        assertTrue(shouldRecenterCamera(centred, metresNorthOf(centred, 250.0)))
    }

    @Test
    fun `drift is measured from the last centred point, not the last marker`() {
        // The marker creeped 10 m at a time (each redrawn, none centred);
        // once the scooter is 30 m from where the camera was centred the
        // accumulated drift must follow, even though the last step was small.
        val centred = LiveLocationFix(51.5074, -0.1278)
        val afterStep1 = metresNorthOf(centred, 10.0)
        val afterStep2 = metresNorthOf(centred, 20.0)
        val afterStep3 = metresNorthOf(centred, 30.0)
        assertFalse(shouldRecenterCamera(centred, afterStep1))
        assertFalse(shouldRecenterCamera(centred, afterStep2))
        assertTrue(shouldRecenterCamera(centred, afterStep3))
    }

    @Test
    fun `forced recenter centres even without movement`() {
        val centred = LiveLocationFix(51.5074, -0.1278)
        assertTrue(shouldRecenterCamera(centred, centred.copy(), forceRecenter = true))
        assertTrue(shouldRecenterCamera(centred, metresNorthOf(centred, 5.0), forceRecenter = true))
    }

    @Test
    fun `an unusable last centred point recentres on the next valid fix`() {
        val broken = LiveLocationFix(Double.NaN, -0.1278)
        assertTrue(shouldRecenterCamera(broken, LiveLocationFix(51.5074, -0.1278)))
    }

    // ---- rounded memoisation keys ------------------------------------------

    @Test
    fun `identical fixes share a rounded key`() {
        val fix = LiveLocationFix(51.5074, -0.1278, accuracyM = 4.5)
        assertEquals(roundedLiveLocationKey(fix), roundedLiveLocationKey(fix.copy()))
        assertTrue(hasSameRoundedFix(fix, fix.copy()))
        assertEquals(
            RoundedLiveLocationFix(51_507_400L, -127_800L, 45L),
            roundedLiveLocationKey(fix),
        )
    }

    @Test
    fun `sub microdegree jitter inside one bucket does not redraw`() {
        val first = LiveLocationFix(51.5074004, -0.1278004, accuracyM = 4.51)
        val second = LiveLocationFix(51.50740049, -0.12780049, accuracyM = 4.54)
        assertTrue(hasSameRoundedFix(first, second))
    }

    @Test
    fun `crossing a microdegree or a tenth of a metre redraws`() {
        val base = LiveLocationFix(51.5074004, -0.1278, accuracyM = 4.5)
        assertFalse(hasSameRoundedFix(base, base.copy(latitude = 51.5074006)))
        assertFalse(hasSameRoundedFix(base, base.copy(longitude = -0.1278006)))
        assertFalse(hasSameRoundedFix(base, base.copy(accuracyM = 4.55)))
        assertFalse(hasSameRoundedFix(base, base.copy(accuracyM = 9.5)))
    }

    @Test
    fun `missing and unusable accuracy round to the same key`() {
        val noAccuracy = LiveLocationFix(51.5074, -0.1278)
        assertEquals(
            roundedLiveLocationKey(noAccuracy),
            roundedLiveLocationKey(noAccuracy.copy(accuracyM = 0.0)),
        )
        assertEquals(null, roundedLiveLocationKey(noAccuracy).accuracyTenthsOfMetre)
        // ...but gaining a real radius is a redraw.
        assertFalse(hasSameRoundedFix(noAccuracy, noAccuracy.copy(accuracyM = 5.0)))
    }

    // ---- formatting and constants ------------------------------------------

    @Test
    fun `marker label is six decimal comma separated`() {
        assertEquals(
            "51.507400, -0.127800",
            formatLiveLocation(LiveLocationFix(51.5074, -0.1278)),
        )
        assertEquals("0.000000, 0.000000", formatLiveLocation(LiveLocationFix(0.0, 0.0)))
        assertEquals(
            "-33.856800, 151.215300",
            formatLiveLocation(LiveLocationFix(-33.8568, 151.2153)),
        )
    }

    @Test
    fun `map constants stay in their documented bands`() {
        assertTrue(LIVE_MAP_HEIGHT_DP in 220..260)
        assertEquals(17.0, LIVE_MAP_DEFAULT_ZOOM, 0.0)
        assertEquals(25.0, LIVE_MAP_RECENTER_THRESHOLD_M, 0.0)
    }

    /** [fix] moved due north by [metres] (pure-latitude moves: distance == metres). */
    private fun metresNorthOf(fix: LiveLocationFix, metres: Double): LiveLocationFix =
        fix.copy(latitude = fix.latitude + metres / METRES_PER_DEGREE_LATITUDE)

    private companion object {
        /** Earth circumference / 360 for the helpers' radius: 6_371_000 * 2π / 360. */
        const val METRES_PER_DEGREE_LATITUDE: Double = 111_194.92664455874
    }
}
