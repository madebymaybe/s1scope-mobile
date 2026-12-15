package com.s1scope.mobile

/**
 * Process-wide activity visibility, set by [MainActivity].
 *
 * The recording controller uses it for the polling lifetime: foreground
 * keeps live polling on in-process so the next ride is detected instantly,
 * while backgrounded-and-idle polling pauses (the foreground service only
 * ever runs for an active ride; see `shouldKeepPolling`).
 */
object AppVisibility {
    @Volatile
    var isForeground: Boolean = false
}
