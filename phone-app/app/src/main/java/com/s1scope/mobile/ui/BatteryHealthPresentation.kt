package com.s1scope.mobile.ui

import com.s1scope.mobile.data.BatteryHealthEstimate
import com.s1scope.mobile.data.BatteryHealthQuality
import com.s1scope.mobile.data.BatteryHealthSessionType
import java.util.Locale

/**
 * Presentation logic for the "Estimated battery health" card on the history
 * screen. Pure (no Compose, no clock) so the selection and SOH rules are
 * unit-testable on the JVM, mirroring `SyncStatusPresentation`.
 *
 * This is deliberately a different thing from the live "Battery health" row
 * in the telemetry battery card: that row shows the BMS-reported percentage
 * (see `BatteryHealth`), which is absent/sentinel on some models. These
 * estimates are counted from charge/discharge sessions in the synced stream
 * (`BatteryHealthEstimator`) and are labelled as estimated everywhere they
 * appear, so the two are never confused.
 */

/** What the estimated-battery-health card presents. */
data class EstimatedBatteryHealth(
    /** The estimate to feature, or null when no session has passed the gates. */
    val latest: BatteryHealthEstimate?,
    /** [latest] as a percentage of the user's configured pack capacity, or null. */
    val sohPercent: Double?,
    /** The user's nominal pack capacity the SOH was reckoned against, if set. */
    val nominalPackCapacityWh: Double?,
    /** Next-newest estimates after [latest], newest first, for the short list. */
    val recent: List<BatteryHealthEstimate>,
)

/** How many older estimates the card lists under the featured one. */
const val BATTERY_HEALTH_RECENT_LIMIT: Int = 4

/**
 * Picks the estimate to feature. Preference order, newest first within a tier:
 *
 * 1. GOOD charge sessions — a parked charge with a big SoC swing, steady
 *    charger current and near-complete coverage is the most trustworthy
 *    coulomb-counting evidence there is;
 * 2. GOOD discharge sessions;
 * 3. USABLE charge sessions;
 * 4. USABLE discharge sessions.
 *
 * A discharge ride varies its load (and may regen), so a merely usable
 * discharge never outranks a good charge, however recent it is; a *good*
 * discharge still outranks an older usable charge only via tier 2 vs 3.
 * Ties break deterministically on (ended, started, |ΔSoC|, samples).
 */
fun selectLatestBatteryHealthEstimate(
    estimates: List<BatteryHealthEstimate>,
): BatteryHealthEstimate? {
    if (estimates.isEmpty()) return null
    val tiers = listOf(
        estimates.filter {
            it.quality == BatteryHealthQuality.GOOD &&
                it.sessionType == BatteryHealthSessionType.CHARGE
        },
        estimates.filter { it.quality == BatteryHealthQuality.GOOD },
        estimates.filter {
            it.quality == BatteryHealthQuality.USABLE &&
                it.sessionType == BatteryHealthSessionType.CHARGE
        },
        estimates.filter { it.quality == BatteryHealthQuality.USABLE },
    )
    val ordering = compareBy<BatteryHealthEstimate>(
        { it.endedAtMs },
        { it.startedAtMs },
        { kotlin.math.abs(it.deltaSocPercent) },
        { it.sampleCount },
    )
    return tiers.firstOrNull { it.isNotEmpty() }?.maxWithOrNull(ordering)
}

/**
 * State of health of [estimate] against the user's nominal pack capacity
 * (the same `packCapacityWh` setting ride efficiency uses): estimated Wh /
 * nominal Wh × 100. Null when either side is missing — without a nominal
 * capacity there is no honest SOH percentage, only the capacity itself.
 */
fun batteryHealthSohPercent(
    estimate: BatteryHealthEstimate?,
    nominalPackCapacityWh: Double?,
): Double? {
    val capacityWh = estimate?.estimatedCapacityWh ?: return null
    val nominal = nominalPackCapacityWh?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    if (!capacityWh.isFinite() || capacityWh <= 0.0) return null
    return capacityWh / nominal * 100.0
}

/** Builds the card's presentation from one scooter's estimates. */
fun estimatedBatteryHealth(
    estimates: List<BatteryHealthEstimate>,
    nominalPackCapacityWh: Double?,
    recentLimit: Int = BATTERY_HEALTH_RECENT_LIMIT,
): EstimatedBatteryHealth {
    val latest = selectLatestBatteryHealthEstimate(estimates)
    val recent = estimates
        .sortedWith(
            compareByDescending<BatteryHealthEstimate> { it.endedAtMs }
                .thenByDescending { it.startedAtMs },
        ).let { sorted ->
            // Drop exactly the featured row (by identity of its session key),
            // then keep the newest few for the short list.
            val latestIndex = sorted.indexOfFirst {
                it == latest &&
                    it.firstSequence == latest?.firstSequence &&
                    it.startedAtMs == latest?.startedAtMs
            }
            if (latestIndex >= 0) sorted.filterIndexed { index, _ -> index != latestIndex }
            else sorted
        }
        .take(recentLimit.coerceAtLeast(0))
    return EstimatedBatteryHealth(
        latest = latest,
        sohPercent = batteryHealthSohPercent(latest, nominalPackCapacityWh),
        nominalPackCapacityWh = nominalPackCapacityWh
            ?.takeIf { it.isFinite() && it > 0.0 },
        recent = recent,
    )
}

/** "1 050 Wh" style capacity with a thin-space-free plain grouping. */
internal fun formatEstimatedCapacityWh(estimate: BatteryHealthEstimate): String =
    estimate.estimatedCapacityWh?.let { "%.0f Wh".format(Locale.US, it) }
        ?: "%.1f Ah".format(Locale.US, estimate.estimatedCapacityAh)

/** "19.4 Ah" — always shown next to the Wh figure when both exist. */
internal fun formatEstimatedCapacityAh(estimate: BatteryHealthEstimate): String =
    "%.1f Ah".format(Locale.US, estimate.estimatedCapacityAh)

/** "+62%" for a charge, "−38%" for a discharge (signed SoC swing). */
internal fun formatDeltaSoc(estimate: BatteryHealthEstimate): String =
    "%+.0f%%".format(Locale.US, estimate.deltaSocPercent)

/** "Charge" / "Discharge" — the session kind in words. */
internal fun batterySessionLabel(type: BatteryHealthSessionType): String = when (type) {
    BatteryHealthSessionType.CHARGE -> "Charge"
    BatteryHealthSessionType.DISCHARGE -> "Discharge"
}
