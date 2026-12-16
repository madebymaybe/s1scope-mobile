package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the `GET /api/v1/ble-secret` contract mapping
 * ([BleSecretResponse.map]): 200 `{"ble_secret_hex":"<64 hex>"}` is the only
 * success; 404 means the scooter has no BLE secret provisioned yet and 401
 * means the API key was rejected.
 */
class BleSecretResponseTest {

    // Bytes 0x00..0x1F as hex, the same fixture as BleUnlockAuthTest.
    private val validHex =
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"

    @Test
    fun `200 with a valid ble_secret_hex maps to Success`() {
        assertEquals(
            BleSecretFetchResult.Success(validHex),
            BleSecretResponse.map(200, """{"ble_secret_hex":"$validHex"}"""),
        )
    }

    @Test
    fun `200 with uppercase or padded hex is normalised to lowercase`() {
        assertEquals(
            BleSecretFetchResult.Success(validHex),
            BleSecretResponse.map(
                200,
                """{"ble_secret_hex":"  ${validHex.uppercase()}  "}""",
            ),
        )
    }

    @Test
    fun `200 with a missing ble_secret_hex field is an invalid response`() {
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(200, """{"detail":"ok"}"""),
        )
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(200, """{"ble_secret_hex":""}"""),
        )
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(200, """{"ble_secret_hex":"   "}"""),
        )
    }

    @Test
    fun `200 with malformed json is an invalid response`() {
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(200, "not json"),
        )
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(200, ""),
        )
    }

    @Test
    fun `200 with invalid hex is an invalid response`() {
        // 64 chars but not hex.
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(
                200,
                """{"ble_secret_hex":"${"z".repeat(64)}"}""",
            ),
        )
        // Hex characters but the wrong length (31 bytes).
        assertEquals(
            BleSecretFetchResult.InvalidResponse,
            BleSecretResponse.map(
                200,
                """{"ble_secret_hex":"${validHex.dropLast(2)}"}""",
            ),
        )
    }

    @Test
    fun `404 maps to NotProvisioned regardless of body`() {
        assertEquals(
            BleSecretFetchResult.NotProvisioned,
            BleSecretResponse.map(404, """{"detail":"no BLE secret provisioned"}"""),
        )
        assertEquals(
            BleSecretFetchResult.NotProvisioned,
            BleSecretResponse.map(404, ""),
        )
    }

    @Test
    fun `401 maps to Unauthorized regardless of body`() {
        assertEquals(
            BleSecretFetchResult.Unauthorized,
            BleSecretResponse.map(401, """{"detail":"invalid API key"}"""),
        )
    }

    @Test
    fun `500 maps to HttpError with the status`() {
        assertEquals(
            BleSecretFetchResult.HttpError(500),
            BleSecretResponse.map(500, """{"detail":"internal error"}"""),
        )
    }
}
