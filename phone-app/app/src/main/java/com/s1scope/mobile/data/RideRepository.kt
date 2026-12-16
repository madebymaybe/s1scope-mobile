package com.s1scope.mobile.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Off-main-thread access to the ride log. */
class RideRepository(private val database: RideDatabase) {

    suspend fun startRide(host: String, at: Long = System.currentTimeMillis()): Long =
        withContext(Dispatchers.IO) { database.insertRide(host, at) }

    suspend fun appendSample(rideId: Long, state: ScooterState, at: Long = System.currentTimeMillis()) =
        withContext(Dispatchers.IO) { database.insertSample(rideId, state, at) }

    suspend fun finishRide(
        rideId: Long,
        at: Long = System.currentTimeMillis(),
        reason: String? = null,
    ) = withContext(Dispatchers.IO) { database.closeRide(rideId, at, reason) }

    suspend fun rides(packCapacityWh: Double? = null): List<RideSummary> =
        withContext(Dispatchers.IO) { database.queryRides(packCapacityWh) }

    suspend fun samples(rideId: Long): List<RideSample> =
        withContext(Dispatchers.IO) { database.querySamples(rideId) }

    suspend fun openRides(): List<OpenRide> =
        withContext(Dispatchers.IO) { database.queryOpenRides() }

    /**
     * Full idempotent rebuild of every scooter's battery-health estimates
     * from the synced stream (see `RideDatabase.rebuildBatteryHealthEstimates`).
     */
    suspend fun rebuildBatteryHealthEstimates(): Int =
        withContext(Dispatchers.IO) { database.rebuildAllBatteryHealthEstimates() }

    /** One scooter's stored battery-health estimates, newest first. */
    suspend fun batteryHealthEstimates(scooterIdHex: String): List<BatteryHealthEstimate> =
        withContext(Dispatchers.IO) { database.queryBatteryHealthEstimates(scooterIdHex) }
}
