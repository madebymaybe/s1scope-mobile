package com.s1scope.mobile.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Runtime Bluetooth permissions for BLE unlock, by API level.
 *
 * The app targets SDK 35 with min SDK 29:
 *
 * - API 31+ (Android 12+): [Manifest.permission.BLUETOOTH_SCAN],
 *   [Manifest.permission.BLUETOOTH_CONNECT] and
 *   [Manifest.permission.BLUETOOTH_ADVERTISE] are runtime permissions.
 *   The manifest declares `BLUETOOTH_SCAN` with `neverForLocation`, so no
 *   location permission is needed for scanning on these versions.
 * - API 29–30: scanning needs `ACCESS_FINE_LOCATION` at runtime (and the
 *   legacy install-time `BLUETOOTH`/`BLUETOOTH_ADMIN` permissions, declared
 *   with `maxSdkVersion="30"`). Connecting/advertising need no runtime
 *   permission.
 *
 * Permissions are requested at the moment of use (unlock tap / proximity
 * toggle) by the UI, never at app start.
 */
object BlePermissions {

    /** Permissions needed to scan for and connect to the scooter (GATT unlock). */
    fun requiredForUnlock(sdkInt: Int): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** Permissions needed to advertise for proximity unlock. */
    fun requiredForAdvertise(sdkInt: Int): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            emptyList()
        }

    /** The subset of [required] not yet granted for this context. */
    fun missing(context: Context, required: List<String>): List<String> =
        required.filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) !=
                PackageManager.PERMISSION_GRANTED
        }
}
