package com.olaha.relay.grpc

/** Protocol/framing negotiation (CONTRACT_SPEC §2.1). Only P is relay-visible. */
object ProtocolVersions {
    const val MIN_SUPPORTED = 1
    const val MAX_SUPPORTED = 1

    /** Returns the effective version, or null when there is no overlap. */
    fun negotiate(peerMax: Int): Int? {
        if (peerMax < 1) return null
        val effective = minOf(peerMax, MAX_SUPPORTED)
        return if (effective >= MIN_SUPPORTED) effective else null
    }
}
