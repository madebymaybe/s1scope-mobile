package com.s1scope.mobile

/**
 * Process-wide activity visibility, set by [MainActivity].
 *
 * The recording controller uses it to decide whether the foreground service
 * can stop once a ride ends: in the background the recording session is over,
 * in the foreground polling stays on so the next ride is detected instantly.
 */
object AppVisibility {
    @Volatile
    var isForeground: Boolean = false
}
