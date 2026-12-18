package com.s1scope.mobile.data.sync

import io.grpc.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SyncErrorsTest {

    @Test
    fun `unavailable end of stream is a transient network state`() {
        val result = SyncErrors.classify(
            Status.UNAVAILABLE.withDescription("End of stream or IOException").asException(),
        )

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.NETWORK, result.reason)
        assertNull("a reconnect state must not surface as an error", result.userMessage)
        assertTrue("technical detail is kept for the log", result.detail.contains("UNAVAILABLE"))
    }

    @Test
    fun `local phone id mismatch is retryable while provisioning the new phone`() {
        val result = SyncErrors.classify(
            Status.UNAVAILABLE
                .withDescription("this scooter serves a different phone; retry after provisioning")
                .asException(),
        )

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.NETWORK, result.reason)
        assertNull(result.userMessage)
    }

    @Test
    fun `raw IOException is transient`() {
        val result = SyncErrors.classify(IOException("broken pipe"))

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.IO, result.reason)
        assertNull(result.userMessage)
    }

    @Test
    fun `cancelled stream is transient`() {
        val result = SyncErrors.classify(Status.CANCELLED.withDescription("call cancelled").asRuntimeException())

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.CANCELLED, result.reason)
        assertNull(result.userMessage)
    }

    @Test
    fun `aborted superseded stream is transient, not an error`() {
        val result = SyncErrors.classify(
            Status.ABORTED
                .withDescription("superseded: a newer stream authenticated for this device")
                .asRuntimeException(),
        )

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.SUPERSEDED, result.reason)
        assertNull(result.userMessage)
    }

    @Test
    fun `clean end of stream is transient`() {
        val result = SyncErrors.classify(null)

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.END_OF_STREAM, result.reason)
    }

    @Test
    fun `unauthenticated relay is terminal with a friendly message`() {
        val result = SyncErrors.classify(Status.UNAUTHENTICATED.withDescription("bad phone").asException())

        assertEquals(SyncErrors.Kind.TERMINAL, result.kind)
        assertEquals(SyncErrors.Reason.REJECTED, result.reason)
        assertNotNull(result.userMessage)
        assertTrue(result.userMessage!!.contains("relay"))
    }

    @Test
    fun `invalid phone id is terminal`() {
        val result = SyncErrors.classify(IllegalStateException("phone id is not a 16-byte hex id"))

        assertEquals(SyncErrors.Kind.TERMINAL, result.kind)
        assertEquals(SyncErrors.Reason.CONFIGURATION, result.reason)
        assertNotNull(result.userMessage)
    }

    @Test
    fun `wrapped status in a cause chain is still recognised`() {
        val wrapped = RuntimeException("send failed", Status.UNAVAILABLE.asException())

        val result = SyncErrors.classify(wrapped)

        assertEquals(SyncErrors.Kind.TRANSIENT, result.kind)
        assertEquals(SyncErrors.Reason.NETWORK, result.reason)
    }
}
