package com.s1scope.mobile.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Durable side of the sync loop.
 *
 * Implementations must make [recordBatch] atomic: it returns only after every
 * accepted record and the advanced watermark are committed. The client sends a
 * [com.olaha.sync.v1.StoredAck] only after this call returns.
 */
interface SyncStore {
    fun recordBatch(records: List<SyncedRecord>): BatchStoreResult

    /** Records an advisory gap; returns false when it was already known. */
    fun recordGap(gap: SyncGap): Boolean

    fun gaps(limit: Int = MAX_GAPS): List<SyncGap>

    fun gapCount(): Int

    fun watermark(scooterId: ByteArray): Long

    fun syncedSummaries(): List<SyncedSummary>

    companion object {
        const val MAX_GAPS = 100
    }
}

/**
 * App-facing repository over the durable sync ledger. The client consumes it as
 * a [SyncStore] on its own IO dispatcher; the suspend queries are for the UI.
 */
class SyncRepository(private val store: SyncStore) : SyncStore by store {
    suspend fun gapsOnIo(limit: Int = SyncStore.MAX_GAPS): List<SyncGap> =
        withContext(Dispatchers.IO) { store.gaps(limit) }

    suspend fun summariesOnIo(): List<SyncedSummary> =
        withContext(Dispatchers.IO) { store.syncedSummaries() }
}
