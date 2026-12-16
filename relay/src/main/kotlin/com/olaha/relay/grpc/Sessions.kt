package com.olaha.relay.grpc

import com.google.protobuf.ByteString
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.ScooterCommand
import io.grpc.StatusException
import kotlinx.coroutines.channels.Channel

/**
 * Outbound side of one bidirectional stream. Frames are buffered; termination
 * is recorded so the flow can end with the right gRPC status.
 *
 * [capacity] defaults to [Channel.UNLIMITED], preserving the durable
 * batch/ack buffering behavior. A bounded instance makes [send] return
 * `false` (rather than suspending the producing coroutine) when the buffer
 * is full or the channel is closed; live-telemetry forwarding treats that
 * as a drop for that phone instead of blocking the scooter stream.
 */
class Outgoing<T>(capacity: Int = Channel.UNLIMITED) {
    private val channel = Channel<T>(capacity)

    @Volatile
    private var terminal: StatusException? = null

    fun send(value: T): Boolean = channel.trySend(value).isSuccess

    fun close() {
        channel.close()
    }

    fun terminate(error: StatusException) {
        terminal = error
        channel.close()
    }

    suspend fun consume(emit: suspend (T) -> Unit) {
        for (value in channel) emit(value)
        terminal?.let { throw it }
    }
}

class ScooterSession(
    val scooterId: ByteString,
    val outgoing: Outgoing<ScooterCommand>,
)

class PhoneSession(
    val phoneId: ByteString,
    val outgoing: Outgoing<PhoneDelivery>,
) {
    /** Conflated wake-up signal for the per-session delivery loop. */
    val trigger = Channel<Unit>(Channel.CONFLATED)

    /** Highest sequence already queued on this stream; touched only by its delivery loop. */
    val sentThrough = HashMap<String, Long>()

    fun wake() {
        trigger.trySend(Unit)
    }
}

/**
 * At most one active authenticated stream per device identity (CONTRACT_SPEC
 * §3.4). Registering a newer session terminates the previous one with
 * `superseded`.
 */
class SessionRegistry<S>(
    private val terminatePrevious: (S) -> Unit = {},
) {
    private val sessions = HashMap<String, S>()

    @Synchronized
    fun register(key: String, session: S): S? {
        val previous = sessions.put(key, session)
        if (previous != null && previous !== session) terminatePrevious(previous)
        return previous
    }

    @Synchronized
    fun remove(key: String, session: S) {
        if (sessions[key] === session) sessions.remove(key)
    }

    @Synchronized
    fun get(key: String): S? = sessions[key]

    @Synchronized
    fun all(): List<S> = sessions.values.toList()
}
