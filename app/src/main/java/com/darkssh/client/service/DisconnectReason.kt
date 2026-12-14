package com.darkssh.client.service

enum class DisconnectReason(
    /**
     * True when trying again on its own cannot help: the user closed the session, the server
     * refused the credentials or the host key, the two sides share no algorithm or key type, or
     * the attempt needs an answer that only the user can give. A final disconnect goes straight
     * to [SessionState.Disconnected] and waits for the user to tap Reconnect.
     */
    val isFinal: Boolean = false,
) {
    USER_REQUESTED(isFinal = true),
    REMOTE_EOF,
    IO_ERROR,
    NETWORK_LOST,

    /** The server rejected every credential offered. */
    AUTH_FAIL(isFinal = true),

    /**
     * The attempt needed a password, a key passphrase, an OTP or a host-key decision, and the
     * user cancelled it, let it time out, or was not asked because the attempt was automatic.
     */
    NEEDS_USER(isFinal = true),

    /** The server's host key changed, or the user declined an unknown one. */
    HOST_KEY_REJECTED(isFinal = true),

    /** No common algorithm, or a key type this client no longer supports (DSA). */
    INCOMPATIBLE(isFinal = true),
    UNKNOWN,
}
