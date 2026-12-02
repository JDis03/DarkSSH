package com.darkssh.client.transport.cbssh

import org.connectbot.sshlib.AuthPublicKey
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.DSAPrivateKey
import java.security.interfaces.DSAPublicKey

/**
 * Pure-JCA RFC 4253 §6.6 `ssh-dss` public key encoder and signer for legacy DSA keys.
 *
 * cbssh's `SshSigning` intentionally omits DSA, while DarkSSH still allows users to
 * generate/import DSA keys and Trilead supports them. Keeping this self-contained in JCA
 * preserves compatibility for legacy servers without depending on Trilead.
 */
internal object DsaSshSigner {
    const val ALGORITHM = "ssh-dss"
    private const val COMPONENT_BYTES = 20

    fun isDsaKeyPair(keyPair: KeyPair): Boolean =
        keyPair.public is DSAPublicKey && keyPair.private is DSAPrivateKey

    fun encodePublicKey(keyPair: KeyPair): AuthPublicKey {
        val pub = keyPair.public as? DSAPublicKey
            ?: throw IllegalArgumentException("Expected DSAPublicKey, got ${keyPair.public.algorithm}")
        val params = pub.params
        val blob = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeSshString(ALGORITHM.toByteArray(Charsets.US_ASCII))
                out.writeMpint(params.p)
                out.writeMpint(params.q)
                out.writeMpint(params.g)
                out.writeMpint(pub.y)
            }
        }.toByteArray()
        return AuthPublicKey(ALGORITHM, blob)
    }

    fun sign(keyPair: KeyPair, dataToSign: ByteArray): ByteArray {
        val priv = keyPair.private as? DSAPrivateKey
            ?: throw IllegalArgumentException("Expected DSAPrivateKey, got ${keyPair.private.algorithm}")
        val derSig = Signature.getInstance("SHA1withDSA").apply {
            initSign(priv)
            update(dataToSign)
        }.sign()
        val rawSig = derToRawDsaSignature(derSig)
        return ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeSshString(ALGORITHM.toByteArray(Charsets.US_ASCII))
                out.writeSshString(rawSig)
            }
        }.toByteArray()
    }

    /**
     * Converts an ASN.1 DER encoded DSA signature (`SEQUENCE { INTEGER r, INTEGER s }`)
     * into the 40-byte big-endian `r || s` blob required by RFC 4253 §6.6.
     */
    internal fun derToRawDsaSignature(der: ByteArray): ByteArray {
        var pos = 0
        if (pos >= der.size || der[pos].toInt() != 0x30) {
            throw IllegalArgumentException("Invalid DSA DER signature: missing SEQUENCE tag")
        }
        pos++
        val (seqLen, afterSeqLen) = readDerLength(der, pos)
        pos = afterSeqLen
        val seqEnd = pos + seqLen
        if (seqEnd > der.size) {
            throw IllegalArgumentException("Invalid DSA DER signature: truncated SEQUENCE")
        }

        val (rBytes, afterR) = readDerInteger(der, pos, seqEnd)
        val (sBytes, afterS) = readDerInteger(der, afterR, seqEnd)
        if (afterS != seqEnd) {
            throw IllegalArgumentException("Invalid DSA DER signature: trailing bytes in SEQUENCE")
        }

        val out = ByteArray(COMPONENT_BYTES * 2)
        copyFixedUnsigned(rBytes, out, 0)
        copyFixedUnsigned(sBytes, out, COMPONENT_BYTES)
        return out
    }

    private fun readDerLength(buf: ByteArray, offset: Int): Pair<Int, Int> {
        if (offset >= buf.size) throw IllegalArgumentException("Invalid DER length: EOF")
        val first = buf[offset].toInt() and 0xff
        if (first < 0x80) return first to (offset + 1)
        val numBytes = first and 0x7f
        if (numBytes == 0 || numBytes > 4 || offset + 1 + numBytes > buf.size) {
            throw IllegalArgumentException("Invalid DER length encoding")
        }
        var length = 0
        for (i in 0 until numBytes) {
            length = (length shl 8) or (buf[offset + 1 + i].toInt() and 0xff)
        }
        return length to (offset + 1 + numBytes)
    }

    private fun readDerInteger(buf: ByteArray, offset: Int, limit: Int): Pair<ByteArray, Int> {
        if (offset >= limit || buf[offset].toInt() != 0x02) {
            throw IllegalArgumentException("Invalid DSA DER signature: missing INTEGER tag")
        }
        val (len, start) = readDerLength(buf, offset + 1)
        val end = start + len
        if (len <= 0 || end > limit) {
            throw IllegalArgumentException("Invalid DSA DER signature: invalid INTEGER length")
        }
        return buf.copyOfRange(start, end) to end
    }

    private fun copyFixedUnsigned(src: ByteArray, dst: ByteArray, dstOffset: Int) {
        if (src.isEmpty() || (src[0].toInt() and 0x80) != 0) {
            throw IllegalArgumentException("Invalid DSA signature component: negative or empty")
        }
        var start = 0
        while (start < src.size - 1 && src[start].toInt() == 0) {
            start++
        }
        val len = src.size - start
        if (len > COMPONENT_BYTES) {
            throw IllegalArgumentException("DSA signature component exceeds $COMPONENT_BYTES bytes: $len")
        }
        System.arraycopy(src, start, dst, dstOffset + (COMPONENT_BYTES - len), len)
    }

    private fun DataOutputStream.writeSshString(bytes: ByteArray) {
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataOutputStream.writeMpint(value: BigInteger) {
        val bytes = if (value == BigInteger.ZERO) ByteArray(0) else value.toByteArray()
        writeSshString(bytes)
    }
}
