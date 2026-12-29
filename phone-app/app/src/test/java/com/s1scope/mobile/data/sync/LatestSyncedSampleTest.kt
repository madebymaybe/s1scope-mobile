package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LatestSyncedSampleTest {

    private val scooterId = ByteArray(16) { 5 }
    private val phoneId = ByteArray(16) { 3 }

    private fun record(sequence: Long, battery: Double, lat: Double? = null, lon: Double? = null) =
        SyncedRecord(
            scooterId = scooterId,
            sequence = sequence,
            kind = 1,
            monotonicNanos = sequence * 10,
            wallClockMillis = 1_000 + sequence,
            payload = payload(sequence),
            speedKmh = 0.0,
            batteryPercent = battery,
            packVoltage = 58.0,
            odometerKm = 1000.0 + sequence,
            latitudeDeg = lat,
            longitudeDeg = lon,
            chargingCurrentA = 1.5,
        )

    private fun payload(sequence: Long): ByteArray = ByteArray(0)

    @Test
    fun `latest synced sample is the most recently received record`() {
        var now = 10_000L
        val store = InMemorySyncStore(clock = { now })
        store.recordBatch(listOf(record(1, 80.0)))
        now = 20_000L
        store.recordBatch(listOf(record(2, 75.0, lat = 16.991393, lon = 73.308865)))

        val latest = store.latestSyncedSample()

        assertEquals(Hex.encode(scooterId), latest!!.scooterIdHex)
        assertEquals(2L, latest.sample.sequence)
        assertEquals(20_000L, latest.receivedAtMillis)
        assertEquals(2, store.storedCount())

        // The fallback state carries the ledger fields the home screen shows.
        val state = latest.toScooterState()
        assertEquals(75.0, state.batteryPercent!!, 0.0)
        assertEquals(58.0, state.packVoltage!!, 0.0)
        assertEquals(1002.0, state.odometerKm!!, 0.0)
        assertEquals(1.5, state.chargingCurrentA!!, 0.0)
        assertEquals(16.991393, state.latitude!!, 1e-9)
        assertEquals(73.308865, state.longitude!!, 1e-9)
    }

    @Test
    fun `empty ledger has no latest synced sample`() {
        assertNull(InMemorySyncStore().latestSyncedSample())
    }
}
