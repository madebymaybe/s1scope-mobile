package com.s1scope.mobile.data.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The persisted proximity counter must be monotonic across instances: two
 * counters backed by the same store (e.g. a fresh [SettingsStore] in a new
 * process, or the ViewModel and the proximity service at once) must never
 * hand out the same value twice.
 */
class ProximityCounterTest {

    /** Fake persistent backing store shared between counter instances. */
    private class Backing(var value: Long = 0L)

    private fun counterOver(backing: Backing) = MonotonicProximityCounter(
        load = { backing.value },
        save = { backing.value = it },
    )

    @Test
    fun `next is current plus one`() {
        assertEquals(1L, ProximityCounterRules.next(0L))
        assertEquals(43L, ProximityCounterRules.next(42L))
    }

    @Test
    fun `negative and overflowing counters are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            ProximityCounterRules.next(-1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProximityCounterRules.next(Long.MAX_VALUE)
        }
    }

    @Test
    fun `increment persists before returning`() {
        val backing = Backing(41L)
        val counter = counterOver(backing)
        assertEquals(42L, counter.incrementAndPersist())
        assertEquals(42L, backing.value)
        assertEquals(42L, counter.current())
    }

    @Test
    fun `counter stays monotonic across instances sharing one store`() {
        val backing = Backing()
        val first = counterOver(backing)
        assertEquals(1L, first.incrementAndPersist())
        assertEquals(2L, first.incrementAndPersist())

        // A new instance over the same persisted value (new process / a
        // second SettingsStore) continues where the first left off.
        val second = counterOver(backing)
        assertEquals(2L, second.current())
        assertEquals(3L, second.incrementAndPersist())
        assertEquals(4L, first.incrementAndPersist())
        assertEquals(4L, backing.value)
    }

    @Test
    fun `a long run of increments is strictly increasing with no repeats`() {
        val backing = Backing(1_000L)
        val counter = counterOver(backing)
        val seen = mutableSetOf<Long>()
        var previous = 1_000L
        repeat(500) {
            val next = counter.incrementAndPersist()
            assertTrue("counter must increase", next > previous)
            assertTrue("counter must not repeat", seen.add(next))
            previous = next
        }
        assertEquals(1_500L, backing.value)
    }
}
