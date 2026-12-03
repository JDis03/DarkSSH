package com.darkssh.client.util

import android.util.Base64
import com.darkssh.client.data.entity.Pubkey
import com.darkssh.client.transport.HostKeyPolicy
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSigning
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.NoSuchAlgorithmException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

object PubkeyUtils {
    object KeyType {
        const val RSA = "RSA"
        const val DSA = "DSA"
        const val EC = "EC"
        const val ED25519 = "Ed25519"
        const val IMPORTED = "IMPORTED"
    }

    // RFC 8410 DER prefix for a raw 32-byte Ed25519 PKCS#8 private key seed.
    private val ED25519_PKCS8_PREFIX =
        byteArrayOf(
            0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06,
            0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
        )

    fun generateKeyPair(
        keyType: String,
        bits: Int,
        random: SecureRandom = SecureRandom(),
    ): KeyPair {
        if (keyType == KeyType.DSA) {
            throw IllegalArgumentException("DSA keys are deprecated and no longer supported")
        }
        if (keyType == KeyType.ED25519) {
            return try {
                KeyPairGenerator.getInstance(KeyType.ED25519).generateKeyPair()
            } catch (_: NoSuchAlgorithmException) {
                generateEd25519Fallback(random)
            }
        }
        val keyPairGen = KeyPairGenerator.getInstance(keyType)
        keyPairGen.initialize(bits, random)
        return keyPairGen.generateKeyPair()
    }

    /**
     * Generates an Ed25519 [KeyPair] on platforms without a built-in JCA `Ed25519` provider
     * (Android API 24–32): any uniform 32-byte value is a valid RFC 8032 Ed25519 seed, and
     * cbssh's [SshKeys.decodePemPrivateKey] derives the matching public key via its internal
     * fallback provider without modifying global JCE providers.
     */
    internal fun generateEd25519Fallback(random: SecureRandom = SecureRandom()): KeyPair {
        val seed = ByteArray(32).also { random.nextBytes(it) }
        return decodeEd25519ViaSshKeys(ED25519_PKCS8_PREFIX + seed)
    }

    fun getEncodedPrivate(
        pk: PrivateKey,
        secret: String?,
    ): ByteArray {
        val raw = pk.encoded
        return if (secret.isNullOrBlank()) {
            raw
        } else {
            Encryptor.encrypt(raw, secret)
        }
    }

    fun decodePrivate(
        encoded: ByteArray,
        keyType: String,
        secret: String?,
    ): PrivateKey {
        val data = decryptPrivateBytes(encoded, secret)
        val spec = PKCS8EncodedKeySpec(data)
        val factory = KeyFactory.getInstance(keyType)
        return factory.generatePrivate(spec)
    }

    fun decodePublic(
        encoded: ByteArray,
        keyType: String,
    ): PublicKey {
        val spec = X509EncodedKeySpec(encoded)
        val factory = KeyFactory.getInstance(keyType)
        return factory.generatePublic(spec)
    }

    fun convertToKeyPair(
        pubkey: Pubkey,
        password: String?,
    ): KeyPair? {
        return try {
            val privateKeyBytes = pubkey.privateKey ?: return null
            when (pubkey.type) {
                KeyType.IMPORTED -> {
                    val pemData = String(privateKeyBytes, Charsets.UTF_8)
                    parsePEMKeyPair(pemData, password)
                }

                KeyType.ED25519 -> {
                    val pkcs8 = decryptPrivateBytes(privateKeyBytes, password)
                    try {
                        val factory = KeyFactory.getInstance(KeyType.ED25519)
                        KeyPair(
                            factory.generatePublic(X509EncodedKeySpec(pubkey.publicKey)),
                            factory.generatePrivate(PKCS8EncodedKeySpec(pkcs8)),
                        )
                    } catch (_: Exception) {
                        decodeEd25519ViaSshKeys(pkcs8)
                    }
                }

                else -> {
                    val priv = decodePrivate(privateKeyBytes, pubkey.type, password)
                    val pub = decodePublic(pubkey.publicKey, pubkey.type)
                    KeyPair(pub, priv)
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Formats a stored [Pubkey]'s public key as an OpenSSH `authorized_keys` line
     * (e.g. `"ssh-ed25519 AAAA... nickname"`), using cbssh's [SshSigning].
     */
    fun toAuthorizedKeysFormat(pubkey: Pubkey): String {
        val blob =
            if (pubkey.type == KeyType.ED25519) {
                try {
                    SshSigning.encodePublicKeyBlob(decodePublic(pubkey.publicKey, pubkey.type))
                } catch (_: Exception) {
                    encodeEd25519X509ToSshBlob(pubkey.publicKey)
                }
            } else {
                SshSigning.encodePublicKeyBlob(decodePublic(pubkey.publicKey, pubkey.type))
            }
        val algorithm =
            HostKeyPolicy.keyTypeFromBlob(blob)
                ?: throw IllegalArgumentException("Unable to determine SSH key type for ${pubkey.type}")
        val base64 = Base64.encodeToString(blob, Base64.NO_WRAP)
        return if (pubkey.nickname.isNotBlank()) {
            "$algorithm $base64 ${pubkey.nickname}"
        } else {
            "$algorithm $base64"
        }
    }

    internal fun decodeEd25519ViaSshKeys(pkcs8: ByteArray): KeyPair {
        val pem =
            buildString {
                appendLine("-----BEGIN PRIVATE KEY-----")
                appendLine(Base64.encodeToString(pkcs8, Base64.NO_WRAP))
                appendLine("-----END PRIVATE KEY-----")
            }
        return SshKeys.decodePemPrivateKey(pem)
    }

    internal fun encodeEd25519X509ToSshBlob(x509: ByteArray): ByteArray {
        require(x509.size >= 32) { "Invalid Ed25519 X.509 public key length: ${x509.size}" }
        val rawPublicKey = x509.copyOfRange(x509.size - 32, x509.size)
        val algo = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
        return ByteArrayOutputStream().apply {
            DataOutputStream(this).use { out ->
                out.writeInt(algo.size)
                out.write(algo)
                out.writeInt(rawPublicKey.size)
                out.write(rawPublicKey)
            }
        }.toByteArray()
    }

    private fun decryptPrivateBytes(
        encoded: ByteArray,
        secret: String?,
    ): ByteArray =
        if (!secret.isNullOrBlank()) {
            Encryptor.decrypt(encoded, secret)
        } else {
            encoded
        }

    private fun parsePEMKeyPair(
        pemData: String,
        password: String?,
    ): KeyPair? =
        try {
            SshKeys.decodePemPrivateKey(pemData, password.takeUnless { it.isNullOrEmpty() })
        } catch (e: Exception) {
            null
        }

    data class KeyTypeInfo(
        val name: String,
        val minBits: Int,
        val maxBits: Int,
        val defaultBits: Int,
    )

    val KEY_TYPES =
        listOf(
            KeyTypeInfo(KeyType.RSA, 1024, 16384, 2048),
            KeyTypeInfo(KeyType.EC, 256, 521, 256),
            KeyTypeInfo(KeyType.ED25519, 255, 255, 255),
        )

    fun getDefaultBits(keyType: String): Int = KEY_TYPES.find { it.name == keyType }?.defaultBits ?: 2048

    fun getMinBits(keyType: String): Int = KEY_TYPES.find { it.name == keyType }?.minBits ?: 1024

    fun getMaxBits(keyType: String): Int = KEY_TYPES.find { it.name == keyType }?.maxBits ?: 16384

    fun isFixedBits(keyType: String): Boolean = keyType == KeyType.DSA || keyType == KeyType.ED25519
}
