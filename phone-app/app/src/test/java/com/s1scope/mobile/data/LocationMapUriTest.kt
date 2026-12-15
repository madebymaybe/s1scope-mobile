package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationMapUriTest {

    @Test
    fun `a valid fix is recognised`() {
        assertTrue(ScooterLocationUri.hasFix(51.5074, -0.1278))
        assertTrue(ScooterLocationUri.hasFix(0.0, 0.0))
        assertTrue(ScooterLocationUri.hasFix(-90.0, 180.0))
        assertTrue(ScooterLocationUri.hasFix(90.0, -180.0))
    }

    @Test
    fun `missing or partial coordinates are not a fix`() {
        assertFalse(ScooterLocationUri.hasFix(null, null))
        assertFalse(ScooterLocationUri.hasFix(51.5074, null))
        assertFalse(ScooterLocationUri.hasFix(null, -0.1278))
    }

    @Test
    fun `out of range or non finite coordinates are not a fix`() {
        assertFalse(ScooterLocationUri.hasFix(90.000001, 0.0))
        assertFalse(ScooterLocationUri.hasFix(-91.0, 0.0))
        assertFalse(ScooterLocationUri.hasFix(0.0, 180.5))
        assertFalse(ScooterLocationUri.hasFix(0.0, -181.0))
        assertFalse(ScooterLocationUri.hasFix(Double.NaN, 0.0))
        assertFalse(ScooterLocationUri.hasFix(0.0, Double.POSITIVE_INFINITY))
    }

    @Test
    fun `geo uri carries the coordinates and a label`() {
        assertEquals(
            "geo:0,0?q=51.507400,-0.127800(S1Scope%20Scooter)",
            ScooterLocationUri.geoUri(51.5074, -0.1278),
        )
        assertEquals(
            "geo:0,0?q=-33.856800,151.215300(S1Scope%20Scooter)",
            ScooterLocationUri.geoUri(-33.8568, 151.2153),
        )
    }

    @Test
    fun `osm uri carries the coordinates at street zoom`() {
        assertEquals(
            "https://www.openstreetmap.org/?mlat=51.507400&mlon=-0.127800" +
                "#map=18/51.507400/-0.127800",
            ScooterLocationUri.openStreetMapUri(51.5074, -0.1278),
        )
    }

    @Test
    fun `uris are null without a usable fix`() {
        assertNull(ScooterLocationUri.geoUri(null, null))
        assertNull(ScooterLocationUri.geoUri(51.5074, null))
        assertNull(ScooterLocationUri.geoUri(999.0, 0.0))
        assertNull(ScooterLocationUri.openStreetMapUri(null, -0.1278))
        assertNull(ScooterLocationUri.openStreetMapUri(Double.NaN, Double.NaN))
    }

    @Test
    fun `coordinate formatting is six decimals with a dot separator`() {
        assertEquals("51.507400", ScooterLocationUri.formatCoordinate(51.5074))
        assertEquals("-0.127800", ScooterLocationUri.formatCoordinate(-0.1278))
        assertEquals("0.000000", ScooterLocationUri.formatCoordinate(0.0))
    }
}
