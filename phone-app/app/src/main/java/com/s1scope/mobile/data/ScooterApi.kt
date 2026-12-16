package com.s1scope.mobile.data

import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.log.LogMasking
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import org.json.JSONException
import org.json.JSONObject

/** Result of a single HTTP call to the scooter. */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>

    data class HttpError(val status: Int, val detail: String?) : ApiResult<Nothing> {
        /** Short message suitable for showing directly in the UI. */
        val userMessage: String
            get() = when {
                status == 401 && detail != null -> "Rejected: $detail (401)"
                status == 401 -> "Rejected: invalid API key or pairing code (401)"
                status == 429 -> "Too many pairing attempts. Wait a minute and try again (429)."
                status == 404 -> "Endpoint not found (404). Is the port correct?"
                status in 500..599 -> "The scooter service reported an error ($status)."
                detail != null -> "$detail ($status)"
                else -> "Request failed with HTTP $status."
            }
    }

    data class NetworkError(val message: String) : ApiResult<Nothing>
}

private data class HttpResponse(val status: Int, val body: String)

/** Extracts the API key from a `POST /api/v1/pair` response body. */
object PairingResponse {
    fun apiKey(body: String): String? = try {
        JSONObject(body).optString("api_key").trim().takeIf { it.isNotEmpty() }
    } catch (_: JSONException) {
        null
    }
}

/**
 * Read-only client for the scooter's LAN API.
 *
 * Only GET /health, GET /state and POST /pair are implemented. There is no
 * command/write endpoint on purpose.
 */
class ScooterApi(
    private val connectTimeoutMs: Int = 4_000,
    private val readTimeoutMs: Int = 5_000,
    /**
     * Battery-health hysteresis for this client. The process-wide poll
     * owner and the ViewModel share one instance (see
     * `RideSessionController.batteryHealthResolver`) so a last-valid health
     * reading held against sentinel flicker survives across poll iterations
     * and connect probes. Callers that construct a bare `ScooterApi()` get a
     * fresh resolver, which behaves exactly like the stateless resolution
     * until it has seen a valid reading.
     */
    private val batteryHealthResolver: BatteryHealthResolver = BatteryHealthResolver(),
) {

    fun health(host: String, port: Int): ApiResult<Health> =
        when (val response = execute("GET", host, port, "/api/v1/health")) {
            is ApiResult.Success -> {
                val http = response.value
                if (http.status in 200..299) {
                    val json = runCatching { JSONObject(http.body) }.getOrNull()
                    if (json == null) {
                        AppLog.w(TAG, "health parse error: response was not JSON")
                        ApiResult.NetworkError("Health response was not valid JSON.")
                    } else {
                        ApiResult.Success(
                            Health(
                                ok = json.optBoolean("ok", false),
                                connected = json.optBoolean("connected", false),
                            )
                        )
                    }
                } else {
                    AppLog.w(TAG, "health failed: ${httpError(http).userMessage}")
                    httpError(http)
                }
            }
            is ApiResult.HttpError -> response
            is ApiResult.NetworkError -> response
        }

    fun state(host: String, port: Int, apiKey: String): ApiResult<ScooterState> =
        when (val response = execute("GET", host, port, "/api/v1/state", apiKey = apiKey)) {
            is ApiResult.Success -> {
                val http = response.value
                if (http.status in 200..299) {
                    try {
                        val parsed = StateParser.parseDetailed(http.body)
                        // Presentation hysteresis: a flickering sentinel (0)
                        // must not flip the shown health between polls, while
                        // the raw values below are still logged every poll.
                        val health = batteryHealthResolver.apply(parsed.batteryHealth)
                        val state = parsed.state.copy(batteryHealthPercent = health.percent)
                        // Raw health values (numbers, no secrets) so a flapping
                        // BMS can be diagnosed from an exported log. When a
                        // value is held, both the direct (this poll) and the
                        // presented (held) outcomes are logged so an export
                        // proves the flicker was suppressed, not absent.
                        if (health.rawValues.isNotEmpty()) {
                            AppLog.d(
                                TAG,
                                if (health.held) {
                                    "battery health raw=${health.rawValues} " +
                                        "-> held ${health.percent} " +
                                        "(direct=${health.directPercent ?: "not reported"}, " +
                                        "${health.reason})"
                                } else {
                                    "battery health raw=${health.rawValues} " +
                                        "-> ${health.percent ?: "not reported"} (${health.reason})"
                                },
                            )
                        }
                        AppLog.d(
                            TAG,
                            "state ok fields=${parsed.presentFieldCount} " +
                                "unknown=${parsed.unknownKeys} " +
                                "can60s=${state.canFrameCounts60s.size} " +
                                "soc=${state.socFrameCounts.size} " +
                                "socLast=${state.socLastValues.size} " +
                                "faults=${state.faults.size} " +
                                "speed=${state.speedKmh} odometer=${state.odometerKm}",
                        )
                        ApiResult.Success(state)
                    } catch (error: StateParseException) {
                        AppLog.w(TAG, "state parse error: ${LogMasking.detail(error.message)}")
                        ApiResult.NetworkError(error.message ?: "Could not parse scooter state.")
                    }
                } else {
                    val failure = httpError(http)
                    AppLog.w(
                        TAG,
                        "state failed status=${http.status} " +
                            "detail=${LogMasking.detail(failure.detail)}",
                    )
                    failure
                }
            }
            is ApiResult.HttpError -> response
            is ApiResult.NetworkError -> response
        }

    fun pair(host: String, port: Int, pairingCode: String): ApiResult<String> {
        val code = pairingCode.trim()
        AppLog.d(
            TAG,
            "pair request host=$host port=$port code=${LogMasking.maskPairingCode(code)}",
        )
        val body = JSONObject().put("code", code).toString()
        return when (val response = execute("POST", host, port, "/api/v1/pair", body = body)) {
            is ApiResult.Success -> {
                val http = response.value
                if (http.status in 200..299) {
                    val apiKey = PairingResponse.apiKey(http.body)
                    if (apiKey == null) {
                        AppLog.w(TAG, "pair failed status=${http.status}: no api_key in response")
                        ApiResult.NetworkError("Pairing response did not contain an API key.")
                    } else {
                        AppLog.i(TAG, "pair ok api_key=${LogMasking.maskApiKey(apiKey)}")
                        ApiResult.Success(apiKey)
                    }
                } else {
                    val failure = httpError(http)
                    AppLog.w(
                        TAG,
                        "pair failed status=${http.status} " +
                            "detail=${LogMasking.redact(LogMasking.detail(failure.detail), code)}",
                    )
                    failure
                }
            }
            is ApiResult.HttpError -> response
            is ApiResult.NetworkError -> response
        }
    }

    private fun httpError(response: HttpResponse): ApiResult.HttpError {
        val detail = runCatching {
            JSONObject(response.body).optString("detail").takeIf { it.isNotBlank() }
        }.getOrNull()
        return ApiResult.HttpError(response.status, detail)
    }

    private fun execute(
        method: String,
        host: String,
        port: Int,
        path: String,
        apiKey: String? = null,
        body: String? = null,
    ): ApiResult<HttpResponse> {
        var connection: HttpURLConnection? = null
        AppLog.d(TAG, "$method $path -> $host:$port")
        return try {
            val url = URL("http", host, port, path)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                useCaches = false
                setRequestProperty("Accept", "application/json")
                if (apiKey != null) setRequestProperty("x-api-key", apiKey)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            AppLog.d(TAG, "$method $path <- $status (${text.length} bytes)")
            ApiResult.Success(HttpResponse(status, text))
        } catch (_: SocketTimeoutException) {
            AppLog.w(TAG, "$method $path timed out after ${readTimeoutMs}ms")
            ApiResult.NetworkError(
                "The scooter did not answer in time. Check the address and that the service is running."
            )
        } catch (_: ConnectException) {
            AppLog.w(TAG, "$method $path refused at $host:$port")
            ApiResult.NetworkError(
                "Connection refused. Is the scooter on the same Wi-Fi and the telemetry service running?"
            )
        } catch (_: UnknownHostException) {
            AppLog.w(TAG, "$method $path unknown host $host")
            ApiResult.NetworkError("Unknown host \"$host\". Check the address.")
        } catch (error: IOException) {
            AppLog.w(
                TAG,
                "$method $path failed: ${error.javaClass.simpleName} ${LogMasking.detail(error.message)}",
            )
            ApiResult.NetworkError(
                "Network error: ${error.message ?: error.javaClass.simpleName}"
            )
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val TAG = "ScooterApi"
    }
}
