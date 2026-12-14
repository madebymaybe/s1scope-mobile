package com.olaha.relay.grpc

import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusException

/**
 * Stable error codes from CONTRACT_SPEC §7. They are delivered in trailing
 * metadata (`ola-error-code`, optional `retry-after-ms`), never in prose.
 */
object RelayErrorCodes {
    const val PROTOCOL_VERSION_UNSUPPORTED = "protocol_version_unsupported"
    const val INVALID_FRAME_ORDER = "invalid_frame_order"
    const val DUPLICATE_HELLO = "duplicate_hello"
    const val AUTH_REQUIRED = "auth_required"
    const val AUTH_FAILED = "auth_failed"
    const val AUTH_TIMEOUT = "auth_timeout"
    const val IDENTITY_MISMATCH = "identity_mismatch"
    const val UNKNOWN_DEVICE = "unknown_device"
    const val PHONE_NOT_REGISTERED = "phone_not_registered"
    const val PHONE_REVOKED = "phone_revoked"
    const val INVALID_ACK = "invalid_ack"
    const val BATCH_CONFLICT = "batch_conflict"
    const val BATCH_MALFORMED = "batch_malformed"
    const val BATCH_OUT_OF_ORDER = "batch_out_of_order"
    const val BATCH_TOO_LARGE = "batch_too_large"
    const val QUOTA_EXCEEDED = "quota_exceeded"
    const val GLOBAL_CAPACITY_EXCEEDED = "global_capacity_exceeded"
    const val SUPERSEDED = "superseded"
    const val INTERNAL_ERROR = "internal_error"
    const val TEMPORARILY_UNAVAILABLE = "temporarily_unavailable"
}

val ERROR_CODE_KEY: Metadata.Key<String> =
    Metadata.Key.of("ola-error-code", Metadata.ASCII_STRING_MARSHALLER)

val RETRY_AFTER_MS_KEY: Metadata.Key<String> =
    Metadata.Key.of("retry-after-ms", Metadata.ASCII_STRING_MARSHALLER)

fun relayException(
    code: Status.Code,
    errorCode: String,
    message: String,
    retryAfterMs: Long? = null,
): StatusException {
    val trailers = Metadata()
    trailers.put(ERROR_CODE_KEY, errorCode)
    if (retryAfterMs != null) trailers.put(RETRY_AFTER_MS_KEY, retryAfterMs.toString())
    return StatusException(Status.fromCode(code).withDescription("$errorCode: $message"), trailers)
}

fun fail(
    code: Status.Code,
    errorCode: String,
    message: String,
    retryAfterMs: Long? = null,
): Nothing = throw relayException(code, errorCode, message, retryAfterMs)

fun protocolVersionUnsupported(peer: Int): StatusException = relayException(
    Status.Code.FAILED_PRECONDITION,
    RelayErrorCodes.PROTOCOL_VERSION_UNSUPPORTED,
    "no common protocol version (peer sent $peer)",
)

fun invalidFrameOrder(message: String): StatusException =
    relayException(Status.Code.FAILED_PRECONDITION, RelayErrorCodes.INVALID_FRAME_ORDER, message)

fun duplicateHello(): StatusException =
    relayException(Status.Code.INVALID_ARGUMENT, RelayErrorCodes.DUPLICATE_HELLO, "second Hello on the stream")

fun authRequired(): StatusException =
    relayException(Status.Code.FAILED_PRECONDITION, RelayErrorCodes.AUTH_REQUIRED, "operational frame before authentication")

fun authFailed(message: String): StatusException =
    relayException(Status.Code.UNAUTHENTICATED, RelayErrorCodes.AUTH_FAILED, message)

fun authTimeout(): StatusException =
    relayException(Status.Code.DEADLINE_EXCEEDED, RelayErrorCodes.AUTH_TIMEOUT, "authentication deadline exceeded")

fun phoneNotRegistered(message: String): StatusException =
    relayException(Status.Code.PERMISSION_DENIED, RelayErrorCodes.PHONE_NOT_REGISTERED, message)

fun invalidAck(message: String): StatusException =
    relayException(Status.Code.INVALID_ARGUMENT, RelayErrorCodes.INVALID_ACK, message)

fun batchConflict(message: String): StatusException =
    relayException(Status.Code.ABORTED, RelayErrorCodes.BATCH_CONFLICT, message)

fun batchMalformed(message: String): StatusException =
    relayException(Status.Code.INVALID_ARGUMENT, RelayErrorCodes.BATCH_MALFORMED, message)

fun batchOutOfOrder(message: String): StatusException =
    relayException(Status.Code.ABORTED, RelayErrorCodes.BATCH_OUT_OF_ORDER, message)

fun batchTooLarge(size: Int, limit: Int): StatusException =
    relayException(Status.Code.INVALID_ARGUMENT, RelayErrorCodes.BATCH_TOO_LARGE, "batch of $size bytes exceeds $limit")

fun quotaExceeded(scope: String, retryAfterMs: Long = 1000): StatusException = if (scope == "SCOOTER") {
    relayException(Status.Code.RESOURCE_EXHAUSTED, RelayErrorCodes.QUOTA_EXCEEDED, "per-scooter quota exceeded", retryAfterMs)
} else {
    relayException(Status.Code.RESOURCE_EXHAUSTED, RelayErrorCodes.GLOBAL_CAPACITY_EXCEEDED, "global capacity exceeded", retryAfterMs)
}

fun superseded(): StatusException =
    relayException(Status.Code.ABORTED, RelayErrorCodes.SUPERSEDED, "a newer stream authenticated for this device", 1000)

fun internalError(message: String = "unexpected relay error"): StatusException =
    relayException(Status.Code.INTERNAL, RelayErrorCodes.INTERNAL_ERROR, message)
