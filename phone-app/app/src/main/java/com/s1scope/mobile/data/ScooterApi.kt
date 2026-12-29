package com.s1scope.mobile.data

import com.s1scope.mobile.data.ble.BleUnlockAuth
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
 * Outcome of `GET /api/v1/ble-secret`, mapped purely from the HTTP status
 * code and response body (see [BleSecretResponse]). Transport failures never
 * reach this type: they stay [ApiResult.NetworkError] at the caller.
 *
 * [Success.secretHex] is the scooter's BLE secret as normalised lowercase
 * hex. It is a shared secret: callers must never log or display it, only
 * persist it (via `SettingsStore.saveBleSecretHex`) and wipe parsed copies.
 */
sealed interface BleSecretFetchResult {
    /** 200 with a valid 64-hex `ble_secret_hex` field. */
    data class Success(val secretHex: String) : BleSecretFetchResult

    /** 404: the scooter has no BLE secret provisioned yet. */
    data object NotProvisioned : BleSecretFetchResult

    /** 401: the scooter rejected the API key. */
    data object Unauthorized : BleSecretFetchResult

    /** 200 whose body is not JSON, lacks the field, or fails hex validation. */
    data object InvalidResponse : BleSecretFetchResult

    /** Any other HTTP status. */
    data class HttpError(val status: Int) : BleSecretFetchResult
}

/**
 * Pure mapping for `GET /api/v1/ble-secret` responses, kept free of the HTTP
 * transport so the scooter contract can be pinned in unit tests:
 *
 * - 200 `{"ble_secret_hex":"<64 hex>"}` -> [BleSecretFetchResult.Success]
 *   with the secret validated by [BleUnlockAuth.parseSecretHex] and
 *   normalised to lowercase hex; anything else on a 200 (malformed JSON,
 *   missing/blank field, invalid hex) -> [BleSecretFetchResult.InvalidResponse]
 * - 404 -> [BleSecretFetchResult.NotProvisioned]
 * - 401 -> [BleSecretFetchResult.Unauthorized]
 * - anything else -> [BleSecretFetchResult.HttpError] with the status code
 */
object BleSecretResponse {
    fun map(status: Int, body: String): BleSecretFetchResult {
        if (status == 401) return BleSecretFetchResult.Unauthorized
        if (status == 404) return BleSecretFetchResult.NotProvisioned
        if (status != 200) return BleSecretFetchResult.HttpError(status)
        val raw = try {
            JSONObject(body).optString("ble_secret_hex")
        } catch (_: JSONException) {
            return BleSecretFetchResult.InvalidResponse
        }
        val parsed = BleUnlockAuth.parseSecretHex(raw)
            ?: return BleSecretFetchResult.InvalidResponse
        val secretHex = BleUnlockAuth.formatSecretHex(parsed)
        parsed.fill(0)
        return BleSecretFetchResult.Success(secretHex)
    }
}

/**
 * Outcome of `POST /api/v1/companion/provision`, mapped purely from the
 * HTTP status code and response body (see [CompanionProvisionResponse]).
 * The pushed values are public keys/ids, so outcomes may be logged; the
 * API key never is.
 */
sealed interface CompanionProvisionResult {
    /**
     * 200: the scooter applied the keys at [epoch]. Nodes that support
     * end-to-end encryption also return their routing identity
     * ([scooterIdHex], [scooterIdentityPublicKeyHex]); older nodes omit them.
     */
    data class Success(
        val epoch: Int,
        val scooterIdHex: String? = null,
        val scooterIdentityPublicKeyHex: String? = null,
    ) : CompanionProvisionResult

    /** 409: the scooter already holds a newer relay-key epoch. */
    data object RollbackRejected : CompanionProvisionResult

    /** 401: the scooter rejected the API key. */
    data object Unauthorized : CompanionProvisionResult

    /** 400: the scooter rejected a field; [detail] names it (no values). */
    data class InvalidRequest(val detail: String?) : CompanionProvisionResult

    /** 200 whose body lacks a valid `relay_key_epoch`. */
    data object InvalidResponse : CompanionProvisionResult

    /** Any other HTTP status. */
    data class HttpError(val status: Int) : CompanionProvisionResult
}

/**
 * Pure mapping for `POST /api/v1/companion/provision` responses, kept free
 * of the HTTP transport so the contract can be pinned in unit tests:
 *
 * - 200 `{"ok":true,"relay_key_epoch":<n>}` -> [CompanionProvisionResult.Success]
 * - 409 -> [CompanionProvisionResult.RollbackRejected]
 * - 401 -> [CompanionProvisionResult.Unauthorized]
 * - 400 -> [CompanionProvisionResult.InvalidRequest] with the body's detail
 * - anything else -> [CompanionProvisionResult.HttpError]
 */
object CompanionProvisionResponse {
    fun map(status: Int, body: String): CompanionProvisionResult {
        if (status == 401) return CompanionProvisionResult.Unauthorized
        if (status == 409) return CompanionProvisionResult.RollbackRejected
        if (status == 400) {
            val detail = try {
                JSONObject(body).optString("detail").takeIf { it.isNotBlank() }
            } catch (_: JSONException) {
                null
            }
            return CompanionProvisionResult.InvalidRequest(detail)
        }
        if (status != 200) return CompanionProvisionResult.HttpError(status)
        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            return CompanionProvisionResult.InvalidResponse
        }
        val epoch = if (json.has("relay_key_epoch")) json.optInt("relay_key_epoch", -1) else -1
        if (epoch < 0) return CompanionProvisionResult.InvalidResponse
        return CompanionProvisionResult.Success(
            epoch = epoch,
            scooterIdHex = hexOrNull(json.optString("scooter_id_hex"), 32),
            scooterIdentityPublicKeyHex = hexOrNull(
                json.optString("scooter_identity_public_key_hex"), 64,
            ),
        )
    }

    private fun hexOrNull(raw: String?, expectedLength: Int): String? {
        val value = raw?.trim()?.lowercase() ?: return null
        if (value.length != expectedLength) return null
        return value.takeIf { it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }
}

/** Outcome of `POST /api/v1/ble/setup`, mapped from HTTP status/body. */
sealed interface BleSetupResult {
    data object Success : BleSetupResult
    data object Unauthorized : BleSetupResult
    data class InvalidRequest(val detail: String?) : BleSetupResult
    data class HttpError(val status: Int) : BleSetupResult
    data object InvalidResponse : BleSetupResult
}

/** Pure mapping for `POST /api/v1/ble/setup` responses. */
object BleSetupResponse {
    fun map(status: Int, body: String): BleSetupResult {
        if (status == 401) return BleSetupResult.Unauthorized
        if (status == 400) {
            val detail = try {
                JSONObject(body).optString("detail").takeIf { it.isNotBlank() }
            } catch (_: JSONException) {
                null
            }
            return BleSetupResult.InvalidRequest(detail)
        }
        if (status != 200) return BleSetupResult.HttpError(status)
        val ok = try {
            JSONObject(body).optBoolean("ok", false)
        } catch (_: JSONException) {
            false
        }
        return if (ok) BleSetupResult.Success else BleSetupResult.InvalidResponse
    }
}

/**
 * Client for the scooter's LAN API.
 *
 * GET /health, GET /state, GET /ble-secret and POST /pair are implemented,
 * plus POST /api/v1/companion/provision and POST /api/v1/ble/setup — the
 * authenticated writes used to configure the scooter from the phone so
 * nobody types hex or toggles scooter-side settings by hand.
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

    /**
     * Fetches the scooter's BLE secret over the LAN:
     * `GET /api/v1/ble-secret` with the saved API key as `x-api-key`, exactly
     * like [state]. The response body contains the secret itself, so it is
     * never logged here (only the mapped outcome and status are); [execute]
     * logs only the status and byte count for this request too.
     */
    fun bleSecret(host: String, port: Int, apiKey: String): ApiResult<BleSecretFetchResult> =
        when (val response = execute("GET", host, port, "/api/v1/ble-secret", apiKey = apiKey)) {
            is ApiResult.Success -> {
                val http = response.value
                val mapped = BleSecretResponse.map(http.status, http.body)
                when (mapped) {
                    is BleSecretFetchResult.Success ->
                        AppLog.i(TAG, "ble-secret fetch ok: scooter secret received")
                    BleSecretFetchResult.NotProvisioned ->
                        AppLog.w(TAG, "ble-secret fetch: scooter has no BLE secret (404)")
                    BleSecretFetchResult.Unauthorized ->
                        AppLog.w(TAG, "ble-secret fetch: API key rejected (401)")
                    BleSecretFetchResult.InvalidResponse ->
                        AppLog.w(
                            TAG,
                            "ble-secret fetch: invalid response " +
                                "(status=${http.status}, ${http.body.length} bytes)",
                        )
                    is BleSecretFetchResult.HttpError ->
                        AppLog.w(TAG, "ble-secret fetch failed status=${mapped.status}")
                }
                ApiResult.Success(mapped)
            }
            is ApiResult.HttpError -> response
            is ApiResult.NetworkError -> response
        }

    /**
     * Pushes this phone's relay-sync identity to the scooter over the LAN:
     * `POST /api/v1/companion/provision` with the saved API key as
     * `x-api-key`, exactly like [state]. The body carries only public
     * values (phone id, phone identity public key, pinned relay key and
     * its epoch); only the mapped outcome/epoch is logged.
     */
    fun companionProvision(
        host: String,
        port: Int,
        apiKey: String,
        phoneIdHex: String,
        phoneIdentityPublicKeyHex: String,
        relayPublicKeyHex: String,
        relayKeyEpoch: Int,
        relayHost: String,
        relayPort: Int,
        relayTls: Boolean,
        syncEnabled: Boolean,
        localSyncEnabled: Boolean,
    ): ApiResult<CompanionProvisionResult> {
        val body = JSONObject()
            .put("phone_id_hex", phoneIdHex.trim().lowercase())
            .put("phone_identity_public_key_hex", phoneIdentityPublicKeyHex.trim().lowercase())
            .put("relay_public_key_hex", relayPublicKeyHex.trim().lowercase())
            .put("relay_key_epoch", relayKeyEpoch)
            .put("relay_host", relayHost.trim())
            .put("relay_port", relayPort)
            .put("relay_tls", relayTls)
            .put("sync_enabled", syncEnabled)
            .put("local_sync_enabled", localSyncEnabled)
            // This app understands BatchEnvelope v2 (encrypted batches) and
            // encrypted live frames, and its Android build ships the native
            // libsodium/JNA libraries needed to decrypt them. The node only
            // switches to encrypted payloads when envelope_v2_native is true,
            // so builds up to 0.2.2 keep receiving the legacy envelope.
            .put("envelope_v2", true)
            .put("envelope_v2_native", true)
            .toString()
        return when (
            val response = execute(
                "POST", host, port, "/api/v1/companion/provision",
                apiKey = apiKey, body = body,
            )
        ) {
            is ApiResult.Success -> {
                val http = response.value
                val mapped = CompanionProvisionResponse.map(http.status, http.body)
                when (mapped) {
                    is CompanionProvisionResult.Success ->
                        AppLog.i(TAG, "companion provision ok: scooter applied epoch=${mapped.epoch}")
                    CompanionProvisionResult.RollbackRejected ->
                        AppLog.w(TAG, "companion provision: scooter rejected epoch rollback (409)")
                    CompanionProvisionResult.Unauthorized ->
                        AppLog.w(TAG, "companion provision: API key rejected (401)")
                    is CompanionProvisionResult.InvalidRequest ->
                        AppLog.w(
                            TAG,
                            "companion provision: scooter rejected a field " +
                                "(400, ${LogMasking.detail(mapped.detail)})",
                        )
                    CompanionProvisionResult.InvalidResponse ->
                        AppLog.w(
                            TAG,
                            "companion provision: invalid response " +
                                "(status=${http.status}, ${http.body.length} bytes)",
                        )
                    is CompanionProvisionResult.HttpError ->
                        AppLog.w(TAG, "companion provision failed status=${mapped.status}")
                }
                ApiResult.Success(mapped)
            }
            is ApiResult.HttpError -> response
            is ApiResult.NetworkError -> response
        }
    }

    /**
     * One-tap BLE setup on the scooter: generates a secret if none exists and
     * enables connection unlock (and optionally proximity unlock). The phone
     * fetches the secret afterwards through [bleSecret]; this call logs only
     * the outcome.
     */
    fun bleSetup(
        host: String,
        port: Int,
        apiKey: String,
        connectionUnlockEnabled: Boolean,
        proximityUnlockEnabled: Boolean,
    ): ApiResult<BleSetupResult> {
        val body = JSONObject()
            .put("connection_unlock_enabled", connectionUnlockEnabled)
            .put("proximity_unlock_enabled", proximityUnlockEnabled)
            .toString()
        return when (
            val response = execute(
                "POST", host, port, "/api/v1/ble/setup",
                apiKey = apiKey, body = body,
            )
        ) {
            is ApiResult.Success -> {
                val http = response.value
                val mapped = BleSetupResponse.map(http.status, http.body)
                when (mapped) {
                    BleSetupResult.Success ->
                        AppLog.i(TAG, "BLE setup ok: scooter configured")
                    BleSetupResult.Unauthorized ->
                        AppLog.w(TAG, "BLE setup: API key rejected (401)")
                    is BleSetupResult.InvalidRequest ->
                        AppLog.w(
                            TAG,
                            "BLE setup: invalid request (400, ${LogMasking.detail(mapped.detail)})",
                        )
                    BleSetupResult.InvalidResponse ->
                        AppLog.w(TAG, "BLE setup: invalid response")
                    is BleSetupResult.HttpError ->
                        AppLog.w(TAG, "BLE setup failed status=${mapped.status}")
                }
                ApiResult.Success(mapped)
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
