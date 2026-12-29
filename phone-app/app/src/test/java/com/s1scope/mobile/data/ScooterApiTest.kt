package com.s1scope.mobile.data

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exercises the HTTP client against a local JDK HttpServer. This is a plain
 * JVM test: no Android device or emulator is involved.
 */
class ScooterApiTest {

    private lateinit var server: HttpServer
    private var port: Int = 0
    private val api = ScooterApi(connectTimeoutMs = 2_000, readTimeoutMs = 2_000)

    private val lastApiKey = AtomicReference<String?>(null)
    private val lastPairBody = AtomicReference<String?>(null)

    @Volatile private var stateStatus: Int = 200
    @Volatile private var stateBody: String = """{"connected":true,"speed_kmh":21.5}"""

    private val lastBleSecretApiKey = AtomicReference<String?>(null)
    @Volatile private var bleSecretStatus: Int = 200
    @Volatile private var bleSecretBody: String =
        """{"ble_secret_hex":"000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"}"""

    private val lastProvisionApiKey = AtomicReference<String?>(null)
    private val lastProvisionBody = AtomicReference<String?>(null)
    private val lastProvisionMethod = AtomicReference<String?>(null)
    @Volatile private var provisionStatus: Int = 200
    @Volatile private var provisionBody: String = """{"ok":true,"relay_key_epoch":1}"""
    private val lastBleSetupApiKey = AtomicReference<String?>(null)
    private val lastBleSetupBody = AtomicReference<String?>(null)
    @Volatile private var bleSetupStatus: Int = 200
    @Volatile private var bleSetupBody: String = """{"ok":true,"connection_unlock_enabled":true,"proximity_unlock_enabled":false}"""

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/api/v1/health") { exchange ->
            val body = """{"ok":true,"connected":true}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/state") { exchange ->
            lastApiKey.set(exchange.requestHeaders.getFirst("x-api-key"))
            val body = stateBody.toByteArray()
            exchange.sendResponseHeaders(stateStatus, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/ble-secret") { exchange ->
            lastBleSecretApiKey.set(exchange.requestHeaders.getFirst("x-api-key"))
            val body = bleSecretBody.toByteArray()
            exchange.sendResponseHeaders(bleSecretStatus, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/companion/provision") { exchange ->
            lastProvisionApiKey.set(exchange.requestHeaders.getFirst("x-api-key"))
            lastProvisionMethod.set(exchange.requestMethod)
            lastProvisionBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val body = provisionBody.toByteArray()
            exchange.sendResponseHeaders(provisionStatus, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/ble/setup") { exchange ->
            lastBleSetupApiKey.set(exchange.requestHeaders.getFirst("x-api-key"))
            lastBleSetupBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val body = bleSetupBody.toByteArray()
            exchange.sendResponseHeaders(bleSetupStatus, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/pair") { exchange ->
            lastPairBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val body = """{"api_key":"paired-key"}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        port = server.address.port
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `health parses the payload`() {
        val result = api.health("127.0.0.1", port)
        assertTrue(result is ApiResult.Success)
        val health = (result as ApiResult.Success).value
        assertTrue(health.ok)
        assertTrue(health.connected)
    }

    @Test
    fun `state sends the api key header and parses the body`() {
        val result = api.state("127.0.0.1", port, "key-123")
        assertTrue(result is ApiResult.Success)
        assertEquals(21.5, (result as ApiResult.Success).value.speedKmh!!, 0.0001)
        assertEquals("key-123", lastApiKey.get())
    }

    @Test
    fun `state maps 401 to a user facing http error`() {
        stateStatus = 401
        stateBody = """{"detail":"invalid API key"}"""

        val result = api.state("127.0.0.1", port, "wrong-key")

        assertTrue(result is ApiResult.HttpError)
        val error = result as ApiResult.HttpError
        assertEquals(401, error.status)
        assertTrue(error.userMessage.contains("invalid API key"))
    }

    @Test
    fun `state maps malformed json to a network error`() {
        stateBody = "not json"
        val result = api.state("127.0.0.1", port, "key")
        assertTrue(result is ApiResult.NetworkError)
    }

    @Test
    fun `bleSecret sends the api key header and maps the fetched secret`() {
        val result = api.bleSecret("127.0.0.1", port, "key-123")
        assertTrue(result is ApiResult.Success)
        assertEquals(
            BleSecretFetchResult.Success(
                "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
            ),
            (result as ApiResult.Success).value,
        )
        assertEquals("key-123", lastBleSecretApiKey.get())
    }

    @Test
    fun `bleSecret maps 404 to not provisioned`() {
        bleSecretStatus = 404
        bleSecretBody = """{"detail":"no BLE secret provisioned"}"""

        val result = api.bleSecret("127.0.0.1", port, "key-123")

        assertTrue(result is ApiResult.Success)
        assertEquals(
            BleSecretFetchResult.NotProvisioned,
            (result as ApiResult.Success).value,
        )
    }

    @Test
    fun `companionProvision posts the keys with the api key and maps the epoch`() {
        val result = api.companionProvision(
            "127.0.0.1", port, "key-123",
            phoneIdHex = "ffeeddccbbaa99887766554433221100",
            phoneIdentityPublicKeyHex = "11".repeat(32),
            relayPublicKeyHex = "22".repeat(32),
            relayKeyEpoch = 1,
            relayHost = "85743642.xyz",
            relayPort = 443,
            relayTls = true,
            syncEnabled = true,
            localSyncEnabled = true,
        )

        assertTrue(result is ApiResult.Success)
        assertEquals(
            CompanionProvisionResult.Success(1),
            (result as ApiResult.Success).value,
        )
        assertEquals("POST", lastProvisionMethod.get())
        assertEquals("key-123", lastProvisionApiKey.get())
        val sent = JSONObject(lastProvisionBody.get()!!)
        assertEquals("ffeeddccbbaa99887766554433221100", sent.getString("phone_id_hex"))
        assertEquals("11".repeat(32), sent.getString("phone_identity_public_key_hex"))
        assertEquals("22".repeat(32), sent.getString("relay_public_key_hex"))
        assertEquals(1, sent.getInt("relay_key_epoch"))
        assertEquals("85743642.xyz", sent.getString("relay_host"))
        assertEquals(443, sent.getInt("relay_port"))
        assertEquals(true, sent.getBoolean("relay_tls"))
        assertEquals(true, sent.getBoolean("sync_enabled"))
        assertEquals(true, sent.getBoolean("local_sync_enabled"))
        assertEquals(true, sent.getBoolean("envelope_v2"))
        assertEquals(true, sent.getBoolean("envelope_v2_native"))
    }

    @Test
    fun `companionProvisionResponse maps the scooter routing identity when present`() {
        val id = "01".repeat(16)
        val key = "02".repeat(32)
        val mapped = CompanionProvisionResponse.map(
            200,
            """{"ok":true,"relay_key_epoch":1,"scooter_id_hex":"$id","scooter_identity_public_key_hex":"$key"}""",
        )
        assertEquals(CompanionProvisionResult.Success(1, id, key), mapped)

        // An older node omits the fields; malformed values are ignored.
        assertEquals(
            CompanionProvisionResult.Success(1, null, null),
            CompanionProvisionResponse.map(200, """{"ok":true,"relay_key_epoch":1}"""),
        )
        assertEquals(
            CompanionProvisionResult.Success(1, null, null),
            CompanionProvisionResponse.map(
                200,
                """{"ok":true,"relay_key_epoch":1,"scooter_id_hex":"zz","scooter_identity_public_key_hex":"00"}""",
            ),
        )
    }

    @Test
    fun `bleSetup posts flags and maps success`() {
        val result = api.bleSetup("127.0.0.1", port, "key-123", true, false)

        assertTrue(result is ApiResult.Success)
        assertEquals(BleSetupResult.Success, (result as ApiResult.Success).value)
        assertEquals("key-123", lastBleSetupApiKey.get())
        val sent = JSONObject(lastBleSetupBody.get()!!)
        assertEquals(true, sent.getBoolean("connection_unlock_enabled"))
        assertEquals(false, sent.getBoolean("proximity_unlock_enabled"))
    }

    @Test
    fun `bleSetup maps auth, invalid and server errors`() {
        bleSetupStatus = 401
        bleSetupBody = """{"detail":"invalid API key"}"""
        assertEquals(
            BleSetupResult.Unauthorized,
            (api.bleSetup("127.0.0.1", port, "bad", true, false) as ApiResult.Success).value,
        )
        bleSetupStatus = 400
        bleSetupBody = """{"detail":"malformed request"}"""
        assertEquals(
            BleSetupResult.InvalidRequest("malformed request"),
            (api.bleSetup("127.0.0.1", port, "key", true, false) as ApiResult.Success).value,
        )
        bleSetupStatus = 500
        bleSetupBody = """{"detail":"BLE setup failed"}"""
        assertEquals(
            BleSetupResult.HttpError(500),
            (api.bleSetup("127.0.0.1", port, "key", true, false) as ApiResult.Success).value,
        )
    }

    @Test
    fun `companionProvision maps 409 to rollback rejected`() {
        provisionStatus = 409
        provisionBody = """{"detail":"relay key epoch rollback rejected"}"""

        val result = api.companionProvision(
            "127.0.0.1", port, "key-123",
            phoneIdHex = "ffeeddccbbaa99887766554433221100",
            phoneIdentityPublicKeyHex = "11".repeat(32),
            relayPublicKeyHex = "22".repeat(32),
            relayKeyEpoch = 1,
            relayHost = "relay.example.com",
            relayPort = 443,
            relayTls = true,
            syncEnabled = true,
            localSyncEnabled = true,
        )

        assertEquals(
            CompanionProvisionResult.RollbackRejected,
            (result as ApiResult.Success).value,
        )
    }

    @Test
    fun `companionProvision maps 401 to unauthorized`() {
        provisionStatus = 401
        provisionBody = """{"detail":"invalid API key"}"""

        val result = api.companionProvision(
            "127.0.0.1", port, "wrong-key",
            phoneIdHex = "ffeeddccbbaa99887766554433221100",
            phoneIdentityPublicKeyHex = "11".repeat(32),
            relayPublicKeyHex = "22".repeat(32),
            relayKeyEpoch = 1,
            relayHost = "relay.example.com",
            relayPort = 443,
            relayTls = true,
            syncEnabled = true,
            localSyncEnabled = true,
        )

        assertEquals(
            CompanionProvisionResult.Unauthorized,
            (result as ApiResult.Success).value,
        )
    }

    @Test
    fun `companionProvision maps a 200 without epoch to invalid response`() {
        provisionBody = """{"ok":true}"""

        val result = api.companionProvision(
            "127.0.0.1", port, "key-123",
            phoneIdHex = "ffeeddccbbaa99887766554433221100",
            phoneIdentityPublicKeyHex = "11".repeat(32),
            relayPublicKeyHex = "22".repeat(32),
            relayKeyEpoch = 1,
            relayHost = "relay.example.com",
            relayPort = 443,
            relayTls = true,
            syncEnabled = true,
            localSyncEnabled = true,
        )

        assertEquals(
            CompanionProvisionResult.InvalidResponse,
            (result as ApiResult.Success).value,
        )
    }

    @Test
    fun `pair posts the code and returns the api key`() {
        val result = api.pair("127.0.0.1", port, "123456")
        assertTrue(result is ApiResult.Success)
        assertEquals("paired-key", (result as ApiResult.Success).value)

        val sent = lastPairBody.get()
        assertNotNull(sent)
        assertEquals("123456", JSONObject(sent!!).getString("code"))
    }

    @Test
    fun `battery health sentinel flicker is held across polls at the api layer`() {
        // The filed pattern: 100 -> 0 -> (sustained 0 past the hold window).
        val now = AtomicLong(0L)
        val flickerApi = ScooterApi(
            connectTimeoutMs = 2_000,
            readTimeoutMs = 2_000,
            batteryHealthResolver = BatteryHealthResolver(clock = { now.get() }),
        )

        stateBody = """{"connected":true,"battery_health_percent":100}"""
        var result = flickerApi.state("127.0.0.1", port, "key")
        assertEquals(100.0, (result as ApiResult.Success).value.batteryHealthPercent!!, 0.0)

        now.addAndGet(2_000L)
        stateBody = """{"connected":true,"battery_health_percent":0}"""
        result = flickerApi.state("127.0.0.1", port, "key")
        assertEquals(100.0, (result as ApiResult.Success).value.batteryHealthPercent!!, 0.0)

        now.addAndGet(BatteryHealthResolver.DEFAULT_HOLD_DURATION_MS)
        result = flickerApi.state("127.0.0.1", port, "key")
        org.junit.Assert.assertNull((result as ApiResult.Success).value.batteryHealthPercent)
    }

    @Test
    fun `connection refused becomes a network error`() {
        val socket = ServerSocket(0)
        val closedPort = socket.localPort
        socket.close()

        val result = api.state("127.0.0.1", closedPort, "key")

        assertTrue(result is ApiResult.NetworkError)
        assertTrue((result as ApiResult.NetworkError).message.contains("refused", ignoreCase = true))
    }
}
