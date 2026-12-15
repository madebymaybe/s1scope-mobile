package com.s1scope.mobile.data.sync

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.io.IOException

/**
 * Classifies a relay stream failure for the reconnect loop and the UI.
 *
 * Transient failures (network loss, end of stream, our own cancelled or
 * superseded stream) are ordinary reconnect states: the loop retries with
 * backoff and the screen shows a friendly banner, not an error. Terminal
 * failures (the relay rejecting this phone, a broken configuration) will not
 * be fixed by retrying, so they stop the loop and surface [userMessage].
 *
 * [detail] is technical text for the log only; [userMessage] is the only text
 * the UI may ever show.
 */
object SyncErrors {

    enum class Kind { TRANSIENT, TERMINAL }

    enum class Reason {
        END_OF_STREAM,
        NETWORK,
        CANCELLED,
        SUPERSEDED,
        IO,
        RELAY_UNAVAILABLE,
        REJECTED,
        CONFIGURATION,
        UNKNOWN,
    }

    data class Classification(
        val kind: Kind,
        val reason: Reason,
        val userMessage: String?,
        val detail: String,
    )

    /** [error] null means the stream ended without an error. */
    fun classify(error: Throwable?): Classification {
        if (error == null) {
            return Classification(Kind.TRANSIENT, Reason.END_OF_STREAM, null, "end of stream")
        }
        val status = statusOf(error)
        if (status != null) return classifyStatus(status)
        if (error.hasCause(IOException::class.java)) {
            return transient(Reason.IO, detailOf(error))
        }
        if (error is IllegalStateException || error is IllegalArgumentException) {
            return terminal(
                Reason.CONFIGURATION,
                "Relay sync is misconfigured. Check the relay settings.",
                detailOf(error),
            )
        }
        return transient(Reason.UNKNOWN, detailOf(error))
    }

    private fun classifyStatus(status: Status): Classification {
        val detail = "gRPC ${status.code}" +
            (status.description?.let { ": $it" } ?: "")
        return when (status.code) {
            Status.Code.UNAVAILABLE,
            Status.Code.DEADLINE_EXCEEDED,
            -> transient(Reason.NETWORK, detail)

            Status.Code.CANCELLED -> transient(Reason.CANCELLED, detail)

            Status.Code.ABORTED ->
                if (status.description?.contains("superseded", ignoreCase = true) == true) {
                    transient(Reason.SUPERSEDED, detail)
                } else {
                    transient(Reason.RELAY_UNAVAILABLE, detail)
                }

            Status.Code.RESOURCE_EXHAUSTED,
            Status.Code.INTERNAL,
            Status.Code.UNKNOWN,
            -> transient(Reason.RELAY_UNAVAILABLE, detail)

            Status.Code.UNAUTHENTICATED,
            Status.Code.PERMISSION_DENIED,
            -> terminal(
                Reason.REJECTED,
                "The relay rejected this phone. Check the relay settings.",
                detail,
            )

            Status.Code.INVALID_ARGUMENT,
            Status.Code.FAILED_PRECONDITION,
            Status.Code.UNIMPLEMENTED,
            -> terminal(
                Reason.CONFIGURATION,
                "The relay does not accept this configuration.",
                detail,
            )

            else -> transient(Reason.RELAY_UNAVAILABLE, detail)
        }
    }

    private fun transient(reason: Reason, detail: String) =
        Classification(Kind.TRANSIENT, reason, null, detail.take(MAX_DETAIL_LENGTH))

    private fun terminal(reason: Reason, message: String, detail: String) =
        Classification(Kind.TERMINAL, reason, message, detail.take(MAX_DETAIL_LENGTH))

    private fun detailOf(error: Throwable): String =
        (error.message?.let { "${error.javaClass.simpleName}: $it" } ?: error.javaClass.simpleName)
            .take(MAX_DETAIL_LENGTH)

    /** gRPC wraps the status in StatusException/StatusRuntimeException, sometimes nested. */
    private fun statusOf(error: Throwable): Status? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            when (current) {
                is StatusException -> return current.status
                is StatusRuntimeException -> return current.status
            }
            current = current.cause
            depth++
        }
        return null
    }

    private fun Throwable.hasCause(type: Class<out Throwable>): Boolean {
        var current: Throwable? = this
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (type.isInstance(current)) return true
            current = current.cause
            depth++
        }
        return false
    }

    private const val MAX_DETAIL_LENGTH = 200
    private const val MAX_CAUSE_DEPTH = 8
}
