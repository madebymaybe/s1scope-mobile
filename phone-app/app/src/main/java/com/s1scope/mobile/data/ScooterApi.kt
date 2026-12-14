package com.s1scope.mobile.data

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
) {

    fun health(host: String, port: Int): ApiResult<Health> =
        when (val response = execute("GET", host, port, "/api/v1/health")) {
            is ApiResult.Success -> {
                val http = response.value
                if (http.status in 200..299) {
                    val json = runCatching { JSONObject(http.body) }.getOrNull()
                    if (json == null) {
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
                        ApiResult.Success(StateParser.parse(http.body))
                    } catch (error: StateParseException) {
                        ApiResult.NetworkError(error.message ?: "Could not parse scooter state.")
                    }
                } else {
                    httpError(http)
                }
            }
            is ApiResult.HttpError -> response
            is ApiResult.NetworkError -> response
        }

    fun pair(host: String, port: Int, pairingCode: String): ApiResult<String> {
        val body = JSONObject().put("code", pairingCode.trim()).toString()
        return when (val response = execute("POST", host, port, "/api/v1/pair", body = body)) {
            is ApiResult.Success -> {
                val http = response.value
                if (http.status in 200..299) {
                    val apiKey = PairingResponse.apiKey(http.body)
                    if (apiKey == null) {
                        ApiResult.NetworkError("Pairing response did not contain an API key.")
                    } else {
                        ApiResult.Success(apiKey)
                    }
                } else {
                    httpError(http)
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
            ApiResult.Success(HttpResponse(status, text))
        } catch (_: SocketTimeoutException) {
            ApiResult.NetworkError(
                "The scooter did not answer in time. Check the address and that the service is running."
            )
        } catch (_: ConnectException) {
            ApiResult.NetworkError(
                "Connection refused. Is the scooter on the same Wi-Fi and the telemetry service running?"
            )
        } catch (_: UnknownHostException) {
            ApiResult.NetworkError("Unknown host \"$host\". Check the address.")
        } catch (error: IOException) {
            ApiResult.NetworkError(
                "Network error: ${error.message ?: error.javaClass.simpleName}"
            )
        } finally {
            connection?.disconnect()
        }
    }
}
