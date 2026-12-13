package com.darkssh.client.service

/**
 * Explicit lifecycle state machine for a [TerminalBridge] SSH session.
 *
 * Owned by [TerminalBridge] (session layer) rather than ViewModels (UI layer), so
 * reconnects work consistently across tab switches, offscreen pages, and background
 * transitions while preserving the same [com.darkssh.client.terminal.DarkTerminalSession].
 */
sealed class SessionState {
    data object Connecting : SessionState()

    data object Connected : SessionState()

    data class WaitingForNetwork(
        val message: String = "Waiting for network...",
    ) : SessionState()

    data class Reconnecting(
        val attempt: Int,
        val maxAttempts: Int,
        val message: String =
            if (attempt <= 1) {
                "Reconnecting..."
            } else {
                "Reconnecting (attempt $attempt/$maxAttempts)..."
            },
    ) : SessionState()

    data class Disconnected(
        val message: String?,
        val reason: DisconnectReason,
    ) : SessionState()
}
