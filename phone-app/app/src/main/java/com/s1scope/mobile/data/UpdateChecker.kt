package com.s1scope.mobile.data

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val releaseUrl: String,
    val notes: String,
    /** Lowercase hex SHA-256 of the APK, when the manifest publishes one. */
    val sha256: String = "",
)

/**
 * Reads the static release manifest published with the user guide and compares
 * its version code with this build. Network failures are silent and never get
 * in the way of connecting to the scooter.
 */
object UpdateChecker {
    const val MANIFEST_URL = "https://madebymaybe.github.io/ola-ha-companion/releases.json"
    private const val MAX_BODY_CHARS = 64 * 1024

    fun parseManifest(json: String, component: String = "mobile"): UpdateInfo? {
        return try {
            val root = JSONObject(json)
            val obj = root.optJSONObject(component) ?: return null
            val versionCode = obj.optInt("version_code", -1)
            val versionName = obj.optString("version_name").trim()
            val apkUrl = obj.optString("apk_url").trim()
            val releaseUrl = obj.optString("release_url").trim()
            val notes = obj.optString("notes").trim()
            if (
                versionCode <= 0 ||
                versionName.isBlank() ||
                !apkUrl.startsWith("https://") ||
                !releaseUrl.startsWith("https://")
            ) {
                return null
            }
            UpdateInfo(
                versionCode = versionCode,
                versionName = versionName,
                apkUrl = apkUrl,
                releaseUrl = releaseUrl,
                notes = notes,
                sha256 = obj.optString("sha256").trim().lowercase(),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun isNewer(currentVersionCode: Int, info: UpdateInfo): Boolean =
        info.versionCode > currentVersionCode

    fun fetch(url: String = MANIFEST_URL, timeoutMs: Int = 5000, component: String = "mobile"): UpdateInfo? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (connection.responseCode != 200) return null
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = StringBuilder()
                val chunk = CharArray(4096)
                while (buffer.length < MAX_BODY_CHARS) {
                    val read = reader.read(chunk)
                    if (read < 0) break
                    buffer.append(chunk, 0, minOf(read, MAX_BODY_CHARS - buffer.length))
                }
                buffer.toString()
            }
            parseManifest(text, component)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
