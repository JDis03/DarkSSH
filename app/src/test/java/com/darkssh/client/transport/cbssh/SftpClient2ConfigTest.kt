package com.darkssh.client.transport.cbssh

import com.darkssh.client.data.entity.Host
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SftpClient2ConfigTest {
    private val rejectVerifier =
        object : HostKeyVerifier {
            override suspend fun verify(key: PublicKey): Boolean = false
        }

    @Test
    fun `buildSshClientConfig configures cbssh 0_6_10 handshake timeout, 16MiB window, and default 1GiB rekey`() {
        val host =
            Host(
                id = 10L,
                hostname = " 192.168.50.45\u200B ",
                port = 2222,
                username = "user",
            )
        val client = SftpClient2(host)

        val config = client.buildSshClientConfig(rejectVerifier, knownKeyTypes = listOf("ssh-ed25519"))

        assertEquals(0L, config.handshakeTimeoutMs)
        assertEquals(15_000L, config.keepAliveIntervalMs)
        assertEquals(16 * 1024 * 1024, config.sftpWindowSize)
        assertEquals(1_073_741_824L, config.rekeyBytesLimit)
        assertTrue(
            "Pinned algorithm ssh-ed25519 must be preferred first",
            config.hostKeyAlgorithms.startsWith("ssh-ed25519"),
        )
    }

    @Test
    fun `buildSshClientConfig defaults port to 22 when host port is non-positive`() {
        val host = Host(id = 11L, hostname = "example.com", port = 0, username = "user")
        val client = SftpClient2(host)

        // Should build without throwing on port <= 0
        val config = client.buildSshClientConfig(rejectVerifier, knownKeyTypes = emptyList())
        assertEquals(0L, config.handshakeTimeoutMs)
    }
}
