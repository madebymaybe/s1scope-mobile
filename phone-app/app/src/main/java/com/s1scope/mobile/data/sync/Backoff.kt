package com.s1scope.mobile.data.sync

/**
 * Exponential backoff with full jitter:
 * `delay = random(0, min(cap, base * 2^attempt))`.
 *
 * The random source is injectable so the behaviour can be unit tested.
 */
class Backoff(
    private val baseMillis: Long = DEFAULT_BASE_MILLIS,
    private val capMillis: Long = DEFAULT_CAP_MILLIS,
    private val random: () -> Double = {
        java.util.concurrent.ThreadLocalRandom.current().nextDouble()
    },
) {
    init {
        require(baseMillis > 0) { "base must be positive" }
        require(capMillis >= baseMillis) { "cap must be >= base" }
    }

    fun delayMillis(attempt: Int): Long {
        val exponent = attempt.coerceIn(0, MAX_EXPONENT)
        val ceiling = minOf(capMillis, baseMillis shl exponent)
        return (random().coerceIn(0.0, 1.0) * ceiling).toLong()
    }

    companion object {
        const val DEFAULT_BASE_MILLIS = 1_000L
        const val DEFAULT_CAP_MILLIS = 300_000L
        private const val MAX_EXPONENT = 30
    }
}
