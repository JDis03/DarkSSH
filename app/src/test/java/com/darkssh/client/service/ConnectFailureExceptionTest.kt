package com.darkssh.client.service

import com.darkssh.client.transport.CbsshTerminalTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConnectFailureExceptionTest {
    @Test
    fun `reasonOf finds the reason anywhere in the cause chain`() {
        val failure = ConnectFailureException(DisconnectReason.HOST_KEY_REJECTED, "Host key rejected")
        assertEquals(DisconnectReason.HOST_KEY_REJECTED, ConnectFailureException.reasonOf(failure))
        assertEquals(
            DisconnectReason.HOST_KEY_REJECTED,
            ConnectFailureException.reasonOf(IOException("wrapped", RuntimeException("again", failure))),
        )
    }

    @Test
    fun `reasonOf maps unsupported keys to INCOMPATIBLE and plain errors to null`() {
        assertEquals(
            DisconnectReason.INCOMPATIBLE,
            ConnectFailureException.reasonOf(IOException("x", UnsupportedKeyException("DSA"))),
        )
        assertNull(ConnectFailureException.reasonOf(IOException("Connection reset")))
        assertNull(ConnectFailureException.reasonOf(null))
    }

    @Test
    fun `final reasons stop reconnecting and transient ones do not`() {
        listOf(
            DisconnectReason.USER_REQUESTED,
            DisconnectReason.AUTH_FAIL,
            DisconnectReason.NEEDS_USER,
            DisconnectReason.HOST_KEY_REJECTED,
            DisconnectReason.INCOMPATIBLE,
        ).forEach { assertTrue(it.name, it.isFinal) }
        listOf(
            DisconnectReason.REMOTE_EOF,
            DisconnectReason.IO_ERROR,
            DisconnectReason.NETWORK_LOST,
            DisconnectReason.UNKNOWN,
        ).forEach { assertFalse(it.name, it.isFinal) }
    }

    @Test
    fun `a login error from cbssh is a lost connection unless it carries a reason`() {
        val dropped = CbsshTerminalTransport.authErrorFailure(false, "Packet writer stopped", IOException("Packet writer stopped"))
        assertNull(ConnectFailureException.reasonOf(dropped))
        assertEquals("Connection lost during login: Packet writer stopped", dropped.message)

        val cancelled = CbsshTerminalTransport.authErrorFailure(true, "cancelled", null)
        assertEquals(DisconnectReason.NEEDS_USER, ConnectFailureException.reasonOf(cancelled))

        val dsa = CbsshTerminalTransport.authErrorFailure(false, "bad key", UnsupportedKeyException("DSA keys are not supported"))
        assertEquals(DisconnectReason.INCOMPATIBLE, ConnectFailureException.reasonOf(dsa))
        assertEquals("DSA keys are not supported", dsa.message)
    }
}
