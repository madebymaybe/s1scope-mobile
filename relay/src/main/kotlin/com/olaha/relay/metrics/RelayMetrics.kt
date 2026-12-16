package com.olaha.relay.metrics

import com.olaha.relay.storage.StoreMetrics
import org.slf4j.Logger
import java.util.concurrent.atomic.AtomicLong

/** Aggregate counters only. No payload, key, or plaintext is ever recorded. */
class RelayMetrics {
    val batchesStored = AtomicLong()
    val ciphertextBytesStored = AtomicLong()
    val duplicateBatches = AtomicLong()
    val conflictingBatches = AtomicLong()
    val quotaRejections = AtomicLong()
    val batchesDelivered = AtomicLong()
    val gapsDelivered = AtomicLong()
    val acksAccepted = AtomicLong()
    val acksStale = AtomicLong()
    val acksRejected = AtomicLong()
    val acksForwarded = AtomicLong()
    val acksNotForwarded = AtomicLong()
    val phoneRegistrations = AtomicLong()
    val phoneRevocations = AtomicLong()
    val expiredBatches = AtomicLong()
    val expiredBytes = AtomicLong()
    val streamErrors = AtomicLong()

    // Live telemetry (CONTRACT_SPEC §3.6): aggregate counts only, never payload
    // data. received / droppedNoPhone / invalid are per-frame counters;
    // forwarded / droppedBackpressure are per-phone delivery attempts (a
    // broadcast delivered to two phones counts two forwardings).
    val liveReceived = AtomicLong()
    val liveForwarded = AtomicLong()
    val liveDroppedNoPhone = AtomicLong()
    val liveDroppedBackpressure = AtomicLong()
    val liveInvalid = AtomicLong()

    fun logSummary(log: Logger, storage: StoreMetrics) {
        log.info(
            "relay metrics: active_batches={} active_bytes={} registered_phones={} pending_gaps={} " +
                "stored={} duplicates={} conflicts={} quota_rejections={} delivered={} gaps_delivered={} " +
                "acks_accepted={} acks_stale={} acks_rejected={} acks_forwarded={} acks_not_forwarded={} " +
                "expired={} expired_bytes={} stream_errors={} " +
                "live_received={} live_forwarded={} live_dropped_no_phone={} " +
                "live_dropped_backpressure={} live_invalid={}",
            storage.batchCount, storage.ciphertextBytes, storage.registeredPhones, storage.pendingGaps,
            batchesStored.get(), duplicateBatches.get(), conflictingBatches.get(), quotaRejections.get(),
            batchesDelivered.get(), gapsDelivered.get(), acksAccepted.get(), acksStale.get(),
            acksRejected.get(), acksForwarded.get(), acksNotForwarded.get(), expiredBatches.get(),
            expiredBytes.get(), streamErrors.get(),
            liveReceived.get(), liveForwarded.get(), liveDroppedNoPhone.get(),
            liveDroppedBackpressure.get(), liveInvalid.get(),
        )
    }
}
