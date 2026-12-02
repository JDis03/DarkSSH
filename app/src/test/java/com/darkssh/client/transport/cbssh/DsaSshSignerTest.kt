package com.darkssh.client.transport.cbssh

import com.trilead.ssh2.signature.DSASHA1Verify
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.KeyPairGenerator
import java.security.interfaces.DSAPublicKey

class DsaSshSignerTest {
    @Test
    fun `encodePublicKey matches RFC 4253 format and Trilead DSASHA1Verify oracle`() {
        val dsaPair = KeyPairGenerator.getInstance("DSA").apply { initialize(1024) }.generateKeyPair()
        val rsaPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        assertTrue(DsaSshSigner.isDsaKeyPair(dsaPair))
        assertFalse(DsaSshSigner.isDsaKeyPair(rsaPair))

        val encoded = DsaSshSigner.encodePublicKey(dsaPair)
        assertEquals("ssh-dss", encoded.algorithmName)

        val expectedBlob = DSASHA1Verify.get().encodePublicKey(dsaPair.public as DSAPublicKey)
        assertArrayEquals(expectedBlob, encoded.publicKeyBlob)
    }

    @Test
    fun `sign produces RFC 4253 40-byte ssh-dss signature verifiable by Trilead oracle`() {
        val dsaPair = KeyPairGenerator.getInstance("DSA").apply { initialize(1024) }.generateKeyPair()
        val data = "SSH authentication session payload for DSA".toByteArray(Charsets.UTF_8)

        val signatureBlob = DsaSshSigner.sign(dsaPair, data)

        DataInputStream(ByteArrayInputStream(signatureBlob)).use { input ->
            val algoBytes = ByteArray(input.readInt()).also { input.readFully(it) }
            val rawSig = ByteArray(input.readInt()).also { input.readFully(it) }
            assertEquals("ssh-dss", String(algoBytes, Charsets.US_ASCII))
            assertEquals(40, rawSig.size)
            assertEquals(0, input.available())
        }

        val oracle = DSASHA1Verify.get()
        val decodedPub = oracle.decodePublicKey(DsaSshSigner.encodePublicKey(dsaPair).publicKeyBlob)
        assertTrue(
            "Signature must verify against decoded RFC 4253 DSA public key",
            oracle.verifySignature(data, signatureBlob, decodedPub),
        )
    }

    @Test
    fun `derToRawDsaSignature strips positive sign padding and left-pads short components`() {
        // r = 21 bytes with leading 0x00 (high bit set on byte 1); s = 18 bytes (needs 2 leading zeros)
        val rBody = ByteArray(20) { (0x80 + it).toByte() }
        val rDer = byteArrayOf(0x00) + rBody
        val sBody = ByteArray(18) { (0x10 + it).toByte() }

        val seqContent = byteArrayOf(0x02, rDer.size.toByte()) + rDer +
            byteArrayOf(0x02, sBody.size.toByte()) + sBody
        val der = byteArrayOf(0x30, seqContent.size.toByte()) + seqContent

        val raw = DsaSshSigner.derToRawDsaSignature(der)
        assertEquals(40, raw.size)
        assertArrayEquals(rBody, raw.copyOfRange(0, 20))
        assertArrayEquals(byteArrayOf(0x00, 0x00) + sBody, raw.copyOfRange(20, 40))
    }

    @Test
    fun `derToRawDsaSignature rejects malformed inputs`() {
        val malformed = listOf(
            byteArrayOf(),
            byteArrayOf(0x31, 0x00),
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01), // truncated
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x80.toByte(), 0x02, 0x01, 0x01), // negative r
        )
        for (input in malformed) {
            try {
                DsaSshSigner.derToRawDsaSignature(input)
                fail("Expected IllegalArgumentException for malformed DER input")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }
}
