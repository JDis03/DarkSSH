package com.darkssh.client.transport.cbssh

import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SftpClient2.shellQuote] builds the paths passed to remote `cp` and `scp -t`. Each path
 * must reach the remote shell as exactly one literal argument, whatever it contains.
 */
class SftpClient2ShellQuoteTest {
    private fun shellArgs(vararg paths: String): List<String> {
        val cmd = "printf '%s\\n' " + paths.joinToString(" ") { SftpClient2.shellQuote(it) }
        val p = ProcessBuilder("sh", "-c", cmd).start()
        val out = p.inputStream.bufferedReader().readLines()
        p.waitFor()
        return out
    }

    @Test
    fun `plain path is wrapped in single quotes`() {
        assertEquals("'/home/u/file.txt'", SftpClient2.shellQuote("/home/u/file.txt"))
    }

    @Test
    fun `embedded single quote is escaped`() {
        assertEquals("'/home/u/it'\\''s.txt'", SftpClient2.shellQuote("/home/u/it's.txt"))
    }

    @Test
    fun `shell receives names with quotes, spaces and metacharacters literally`() {
        val names = listOf("/tmp/it's a file", "/tmp/x'; touch /tmp/pwned; echo '", "/tmp/\$HOME `id` *")
        assertEquals(names, shellArgs(*names.toTypedArray()))
    }

    @Test
    fun `scp refusal keeps the server's message`() {
        val reply = byteArrayOf(2) + "scp: /root/x: Permission denied\n".toByteArray()
        assertEquals("No ACK: scp: /root/x: Permission denied", SftpClient2.scpRefusal("No ACK", reply))
    }

    @Test
    fun `scp refusal without a reply says the connection closed`() {
        assertEquals("No ACK (connection closed)", SftpClient2.scpRefusal("No ACK", null))
    }
    @Test
    fun `failed upload keeps the SFTP reason in front of the SCP one`() {
        val refused = SftpResult.ServerError(SftpStatusCode.PERMISSION_DENIED, "Permission denied")
        val msg = SftpClient2.uploadRefusal(refused, "No ACK after SCP header (connection closed)")
        assertTrue(msg, msg.startsWith("SFTP error PERMISSION_DENIED: Permission denied"))
        assertTrue(msg, msg.endsWith("(SCP fallback: No ACK after SCP header (connection closed))"))
    }
}
