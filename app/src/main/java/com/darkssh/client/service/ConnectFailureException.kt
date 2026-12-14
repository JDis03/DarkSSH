package com.darkssh.client.service

import java.io.IOException

/**
 * A connection attempt that failed for a known reason. Transports throw it, or report its
 * [reason] to [TerminalBridge.dispatchDisconnect], so the bridge decides on retries from the
 * reason itself and never from the wording of an error message.
 */
class ConnectFailureException(
    val reason: DisconnectReason,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    companion object {
        /** The reason carried by [error] or by any exception in its cause chain, or null. */
        fun reasonOf(error: Throwable?): DisconnectReason? {
            var current = error
            var depth = 0
            while (current != null && depth < 16) {
                when (current) {
                    is ConnectFailureException -> return current.reason
                    is UnsupportedKeyException -> return DisconnectReason.INCOMPATIBLE
                }
                if (current.cause === current) break
                current = current.cause
                depth++
            }
            return null
        }
    }
}

/** A key this client can no longer use for authentication, such as a DSA key. */
class UnsupportedKeyException(
    message: String,
) : IllegalArgumentException(message)
