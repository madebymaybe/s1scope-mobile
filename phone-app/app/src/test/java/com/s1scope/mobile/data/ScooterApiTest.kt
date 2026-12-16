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
