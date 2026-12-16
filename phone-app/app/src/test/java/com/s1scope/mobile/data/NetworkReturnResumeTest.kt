package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.DefaultNetworkKind
import com.s1scope.mobile.data.sync.NetworkMonitor
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Collections

/**
 * The Wi-Fi-return live-telemetry resume: a cold start on cellular skips
 * the LAN auto-connect (away), relay sync reselects the local scooter on
 * the switch back — and this gate must resume the LAN session exactly
 * once per regain, in the foreground, for a configured session that was
 * not explicitly disconnected.
 */
class NetworkReturnResumeTest {

    private fun snapshot(
        isForeground: Boolean = true,
        hasConfiguredSession: Boolean = true,
        explicitlyDisconnected: Boolean = false,
        hasSavedConfig: Boolean = true,
        isLanConnected: Boolean = false,
        isPolling: Boolean = false,
        isAutoConnecting: Boolean = false,
    ) = NetworkReturnSnapshot(
        isForeground = isForeground,
        hasConfiguredSession = hasConfiguredSession,
        explicitlyDisconnected = explicitlyDisconnected,
        hasSavedConfig = hasSavedConfig,
        isLanConnected = isLanConnected,
        isPolling = isPolling,
        isAutoConnecting = isAutoConnecting,
    )

    private fun gateAt(kind: DefaultNetworkKind) = NetworkReturnResumeGate(kind)

    @Test
    fun `cellular to wifi triggers exactly one auto-connect for a configured session`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.AUTO_CONNECT,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
        // Duplicate emissions and a same-episode roam on this network: the
        // one attempt is spent (whether still in flight or already failed),
        // so nothing may dial again until the network leaves and returns.
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.ETHERNET, snapshot()),
        )
    }

    @Test
    fun `a later cellular to wifi transition may retry after a failure`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.AUTO_CONNECT,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
        // Away again (re-arms), then back: a fresh regain gets a fresh attempt.
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.CELLULAR, snapshot()),
        )
        assertEquals(
            NetworkReturnAction.AUTO_CONNECT,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
    }

    @Test
    fun `wifi to cellular never attempts a LAN connection`() {
        val gate = gateAt(DefaultNetworkKind.WIFI)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.CELLULAR, snapshot()),
        )
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.NONE, snapshot()),
        )
    }

    @Test
    fun `unknown neither triggers nor re-arms, but a proven local kind after it does`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.UNKNOWN, snapshot()),
        )
        assertEquals(
            NetworkReturnAction.AUTO_CONNECT,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
    }

    @Test
    fun `every local-likely kind is a regain`() {
        listOf(
            DefaultNetworkKind.WIFI,
            DefaultNetworkKind.ETHERNET,
            DefaultNetworkKind.VPN,
        ).forEach { kind ->
            val gate = gateAt(DefaultNetworkKind.CELLULAR)
            assertEquals(
                "kind=$kind",
                NetworkReturnAction.AUTO_CONNECT,
                gate.onKindChanged(kind, snapshot()),
            )
        }
    }

    @Test
    fun `starting on wifi is not a regain`() {
        val gate = gateAt(DefaultNetworkKind.WIFI)

        // The startup kind re-emitted must not spend a spurious attempt…
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
        // …but leaving and returning is a real regain.
        gate.onKindChanged(DefaultNetworkKind.CELLULAR, snapshot())
        assertEquals(
            NetworkReturnAction.AUTO_CONNECT,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
    }

    @Test
    fun `explicit disconnect suppresses every network-return attempt`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)
        val disconnected = snapshot(explicitlyDisconnected = true, hasConfiguredSession = false)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.WIFI, disconnected),
        )
        gate.onKindChanged(DefaultNetworkKind.CELLULAR, disconnected)
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.WIFI, disconnected),
        )
    }

    @Test
    fun `no configured session or no saved config never dials`() {
        val noSession = gateAt(DefaultNetworkKind.CELLULAR)
        assertEquals(
            NetworkReturnAction.NONE,
            noSession.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(hasConfiguredSession = false),
            ),
        )

        val noConfig = gateAt(DefaultNetworkKind.CELLULAR)
        assertEquals(
            NetworkReturnAction.NONE,
            noConfig.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(hasSavedConfig = false),
            ),
        )
    }

    @Test
    fun `an attempt already in flight is not duplicated`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(isAutoConnecting = true),
            ),
        )
        // And once that attempt is over, this same regain stays spent.
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot()),
        )
    }

    @Test
    fun `connected but polling paused resumes polling instead of dialling`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)
        val paused = snapshot(isLanConnected = true, isPolling = false)

        assertEquals(
            NetworkReturnAction.RESUME_POLLING,
            gate.onKindChanged(DefaultNetworkKind.WIFI, paused),
        )
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(DefaultNetworkKind.WIFI, paused),
        )
    }

    @Test
    fun `already polling is never duplicated`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(isLanConnected = true, isPolling = true),
            ),
        )
    }

    @Test
    fun `polling transition paused to running resumes once, then running is left alone`() {
        // Mirrors the controller flag's life: paused in the background
        // (polling=false), the resume spends the regain and the session
        // reports polling=true; a later regain while it is still running
        // (e.g. a ride kept polling alive over cellular) must not re-fire.
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.RESUME_POLLING,
            gate.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(isLanConnected = true, isPolling = false),
            ),
        )
        gate.onKindChanged(DefaultNetworkKind.CELLULAR, snapshot())
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(isLanConnected = true, isPolling = true),
            ),
        )
    }

    @Test
    fun `a regain while backgrounded is remembered and acted on once when foregrounded`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onKindChanged(
                DefaultNetworkKind.WIFI,
                snapshot(isForeground = false),
            ),
        )
        // Still backgrounded: nothing happens, and the memory is kept.
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onForeground(snapshot(isForeground = false)),
        )
        assertEquals(
            NetworkReturnAction.AUTO_CONNECT,
            gate.onForeground(snapshot(isForeground = true)),
        )
        // Spent: a second foreground must not dial again.
        assertEquals(
            NetworkReturnAction.NONE,
            gate.onForeground(snapshot(isForeground = true)),
        )
    }

    @Test
    fun `a backgrounded regain forgotten when the network leaves again before foreground`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot(isForeground = false))
        gate.onKindChanged(DefaultNetworkKind.CELLULAR, snapshot(isForeground = false))

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onForeground(snapshot(isForeground = true)),
        )
    }

    @Test
    fun `foregrounding with nothing pending does nothing`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onForeground(snapshot(isForeground = true)),
        )
    }

    @Test
    fun `an explicit disconnect forgets a remembered background regain`() {
        val gate = gateAt(DefaultNetworkKind.CELLULAR)

        gate.onKindChanged(DefaultNetworkKind.WIFI, snapshot(isForeground = false))
        gate.onExplicitDisconnect()

        assertEquals(
            NetworkReturnAction.NONE,
            gate.onForeground(snapshot(isForeground = true)),
        )
    }

    // --- fake-monitor plumbing -------------------------------------------

    @Test(timeout = 10_000)
    fun `fake monitor kind changes drive the gate exactly once per regain`() = runBlocking {
        val monitor = FakeKindNetworkMonitor(DefaultNetworkKind.CELLULAR)
        val gate = NetworkReturnResumeGate(monitor.currentKind())
        val actions = Collections.synchronizedList(mutableListOf<NetworkReturnAction>())
        val collector = launch {
            monitor.kindChanges().collect { kind ->
                actions += gate.onKindChanged(kind, snapshot())
            }
        }
        try {
            monitor.emit(DefaultNetworkKind.CELLULAR)
            awaitActionCount(actions, 1)
            monitor.emit(DefaultNetworkKind.WIFI)
            awaitActionCount(actions, 2)
            // Same network again: collected, but the regain is spent.
            monitor.emit(DefaultNetworkKind.WIFI)
            awaitActionCount(actions, 3)
            monitor.emit(DefaultNetworkKind.CELLULAR)
            awaitActionCount(actions, 4)
            monitor.emit(DefaultNetworkKind.WIFI)
            awaitActionCount(actions, 5)

            assertEquals(
                listOf(
                    NetworkReturnAction.NONE,
                    NetworkReturnAction.AUTO_CONNECT,
                    NetworkReturnAction.NONE,
                    NetworkReturnAction.NONE,
                    NetworkReturnAction.AUTO_CONNECT,
                ),
                actions.toList(),
            )
            assertEquals(
                "exactly one auto-connect per regain",
                2,
                actions.count { it == NetworkReturnAction.AUTO_CONNECT },
            )
        } finally {
            collector.cancel()
            collector.join()
        }
    }

    @Test(timeout = 10_000)
    fun `the default kindChanges derives the kind from changes and currentKind`() = runBlocking {
        // A monitor that only implements the original Unit stream (like the
        // relay fakes) still serves kind consumers via the default method.
        val monitor = object : NetworkMonitor {
            val changes = Channel<Unit>(Channel.UNLIMITED)

            @Volatile
            var kind: DefaultNetworkKind = DefaultNetworkKind.CELLULAR

            override fun changes(): Flow<Unit> = changes.receiveAsFlow()
            override fun currentKind(): DefaultNetworkKind = kind
        }
        val seen = Collections.synchronizedList(mutableListOf<DefaultNetworkKind>())
        val collector: Job = launch {
            monitor.kindChanges().collect { seen += it }
        }
        try {
            monitor.kind = DefaultNetworkKind.WIFI
            monitor.changes.send(Unit)
            withTimeout(5_000) {
                while (seen.isEmpty()) delay(5)
            }
            assertEquals(listOf(DefaultNetworkKind.WIFI), seen.toList())
        } finally {
            collector.cancel()
            collector.join()
        }
    }

    private suspend fun awaitActionCount(
        actions: MutableList<NetworkReturnAction>,
        count: Int,
    ) {
        withTimeout(5_000) {
            while (actions.size < count) delay(5)
        }
    }
}

/** Fake monitor whose kind changes the test emits on demand (buffered, like a platform callback). */
private class FakeKindNetworkMonitor(initialKind: DefaultNetworkKind) : NetworkMonitor {
    private val kinds = Channel<DefaultNetworkKind>(Channel.UNLIMITED)

    @Volatile
    private var kind: DefaultNetworkKind = initialKind

    override fun changes(): Flow<Unit> = emptyFlow()

    override fun kindChanges(): Flow<DefaultNetworkKind> = kinds.receiveAsFlow()

    override fun currentKind(): DefaultNetworkKind = kind

    fun emit(newKind: DefaultNetworkKind) {
        kind = newKind
        kinds.trySend(newKind)
    }
}
