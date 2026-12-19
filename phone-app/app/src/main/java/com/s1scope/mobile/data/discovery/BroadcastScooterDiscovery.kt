package com.s1scope.mobile.data.discovery

import com.s1scope.mobile.log.AppLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Pure rules for the UDP-broadcast discovery fallback.
 *
 * mDNS is the primary mechanism, but some head units receive no multicast at
 * all (observed: the scooter's mDNS advert is sent, while no multicast frame
 * ever reaches its `wlan0`). Broadcast is forwarded by ordinary access points,
 * so the scooter also answers a broadcast probe on [PORT]:
 * - probe: `S1SCOPE_DISCOVER_V1`
 * - reply: `S1SCOPE_SCOOTER_V1 <apiPort>`
 */
object BroadcastDiscoveryRules {
    const val PORT = 8766
    const val PROBE = "S1SCOPE_DISCOVER_V1"
    const val REPLY_PREFIX = "S1SCOPE_SCOOTER_V1"

    /** Display name for a scooter found over broadcast (mDNS has a real name). */
    const val SERVICE_NAME = "S1Scope Node"

    /**
     * Parses one reply datagram sent from [host]. Returns null for anything
     * that is not a well-formed reply with a usable port.
     */
    fun parseReply(data: ByteArray, offset: Int, length: Int, host: String): DiscoveredScooter? {
        if (length <= 0) return null
        val text = String(data, offset, length, Charsets.US_ASCII).trim()
        if (!text.startsWith(REPLY_PREFIX)) return null
        val port = text.removePrefix(REPLY_PREFIX).trim().toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return ScooterDiscoveryRules.toDiscovered(SERVICE_NAME, host, port)
            ?.copy(viaBroadcast = true)
    }

    /**
     * Where probes are sent: every interface's subnet broadcast address plus
     * the limited broadcast address, deduplicated. The subnet address matters
     * because APs and Android commonly drop 255.255.255.255 on Wi-Fi.
     */
    fun broadcastAddresses(interfaceBroadcasts: List<String>): List<String> =
        (interfaceBroadcasts + LIMITED_BROADCAST)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    const val LIMITED_BROADCAST = "255.255.255.255"
}

/**
 * Thread-based UDP-broadcast prober, the fallback for networks where mDNS is
 * not delivered to the scooter. Sends [BroadcastDiscoveryRules.PROBE] to the
 * broadcast addresses every [RECEIVE_WINDOW_MS] and reports each parsed
 * reply through [onFound] (deduplicated by the caller's upsert).
 *
 * Runs only between [start] and [stop]; the socket is closed by [stop] so the
 * blocking receive returns immediately.
 */
class BroadcastScooterDiscovery(
    private val onFound: (DiscoveredScooter) -> Unit,
    private val port: Int = BroadcastDiscoveryRules.PORT,
    private val receiveWindowMs: Long = RECEIVE_WINDOW_MS,
) {
    @Volatile private var running = false
    @Volatile private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            try {
                val s = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = RECEIVE_TIMEOUT_MS.toInt()
                }
                socket = s
                val probe = BroadcastDiscoveryRules.PROBE.toByteArray(Charsets.US_ASCII)
                val buffer = ByteArray(256)
                while (running) {
                    for (target in BroadcastDiscoveryRules.broadcastAddresses(interfaceBroadcasts())) {
                        try {
                            s.send(
                                DatagramPacket(
                                    probe, probe.size,
                                    InetAddress.getByName(target), port
                                )
                            )
                        } catch (error: Exception) {
                            AppLog.w(TAG, "broadcast probe to $target failed: ${error.message}")
                        }
                    }
                    val end = System.currentTimeMillis() + receiveWindowMs
                    while (running && System.currentTimeMillis() < end) {
                        val reply = DatagramPacket(buffer, buffer.size)
                        try {
                            s.receive(reply)
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (error: Exception) {
                            if (!running) break
                            AppLog.w(TAG, "broadcast receive failed: ${error.message}")
                            continue
                        }
                        val host = reply.address.hostAddress ?: continue
                        val found = BroadcastDiscoveryRules.parseReply(
                            reply.data, reply.offset, reply.length, host
                        ) ?: continue
                        onFound(found)
                    }
                }
            } catch (error: Exception) {
                if (running) AppLog.w(TAG, "broadcast discovery failed: ${error.message}")
            } finally {
                socket?.close()
                socket = null
            }
        }, "ScooterBroadcastDiscovery").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        socket?.close()
        socket = null
        thread = null
    }

    private fun interfaceBroadcasts(): List<String> {
        val out = mutableListOf<String>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in nif.interfaceAddresses) {
                    val broadcast = address.broadcast ?: continue
                    broadcast.hostAddress?.let { out += it }
                }
            }
        } catch (error: Exception) {
            AppLog.w(TAG, "interface broadcast lookup failed: ${error.message}")
        }
        return out
    }

    private companion object {
        const val TAG = "BroadcastDiscovery"
        const val RECEIVE_WINDOW_MS = 2_000L
        const val RECEIVE_TIMEOUT_MS = 500L
    }
}
