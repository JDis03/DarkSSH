package com.darkssh.client.util

import android.app.Application
import com.darkssh.client.data.entity.Pubkey
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSigning
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PubkeyUtilsTest {
    @Test
    fun `generateKeyPair supports RSA, ECDSA, and Ed25519 and round-trips through Pubkey entity`() {
        val cases =
            listOf(
                Triple(PubkeyUtils.KeyType.RSA, 2048, "ssh-rsa"),
                Triple(PubkeyUtils.KeyType.EC, 256, "ecdsa-sha2-nistp256"),
                Triple(PubkeyUtils.KeyType.EC, 384, "ecdsa-sha2-nistp384"),
                Triple(PubkeyUtils.KeyType.EC, 521, "ecdsa-sha2-nistp521"),
                Triple(PubkeyUtils.KeyType.ED25519, 255, "ssh-ed25519"),
            )

        for ((keyType, bits, expectedAlgo) in cases) {
            val pair = PubkeyUtils.generateKeyPair(keyType, bits)
            val entity =
                Pubkey(
                    id = 1L,
                    nickname = "test-$keyType-$bits",
                    type = keyType,
                    privateKey = PubkeyUtils.getEncodedPrivate(pair.private, null),
                    publicKey = pair.public.encoded,
                    encrypted = false,
                )

            val restored = requireNotNull(PubkeyUtils.convertToKeyPair(entity, null))
            val encoded = SshSigning.encodePublicKey(restored)
            assertEquals(expectedAlgo, encoded.algorithmName)
            assertArrayEquals(SshSigning.encodePublicKey(pair).publicKeyBlob, encoded.publicKeyBlob)

            val sigAlgo = if (expectedAlgo == "ssh-rsa") "rsa-sha2-256" else expectedAlgo
            val sig = SshSigning.signWithKeyPair(sigAlgo, restored, "test payload".toByteArray())
            assertTrue("Signature must be non-empty for $keyType/$bits", sig.isNotEmpty())
        }
    }

    @Test
    fun `generateKeyPair rejects deprecated DSA`() {
        try {
            PubkeyUtils.generateKeyPair(PubkeyUtils.KeyType.DSA, 1024)
            fail("Expected IllegalArgumentException for deprecated DSA key generation")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("DSA"))
        }
    }

    @Test
    fun `encrypted stored key round-trips with correct password and fails with wrong password`() {
        val pair = PubkeyUtils.generateKeyPair(PubkeyUtils.KeyType.ED25519, 255)
        val encryptedBytes = PubkeyUtils.getEncodedPrivate(pair.private, "s3cr3t!")
        val entity =
            Pubkey(
                id = 2L,
                nickname = "enc-ed25519",
                type = PubkeyUtils.KeyType.ED25519,
                privateKey = encryptedBytes,
                publicKey = pair.public.encoded,
                encrypted = true,
            )

        val restored = PubkeyUtils.convertToKeyPair(entity, "s3cr3t!")
        assertNotNull(restored)
        assertArrayEquals(
            SshSigning.encodePublicKey(pair).publicKeyBlob,
            SshSigning.encodePublicKey(restored!!).publicKeyBlob,
        )
        assertNull(PubkeyUtils.convertToKeyPair(entity, "wrong-password"))
    }

    @Test
    fun `toAuthorizedKeysFormat matches Trilead PublicKeyUtils oracle for RSA, ECDSA, and Ed25519`() {
        val cases =
            listOf(
                PubkeyUtils.KeyType.RSA to 2048,
                PubkeyUtils.KeyType.EC to 256,
                PubkeyUtils.KeyType.EC to 384,
                PubkeyUtils.KeyType.EC to 521,
                PubkeyUtils.KeyType.ED25519 to 255,
            )

        for ((keyType, bits) in cases) {
            val pair = PubkeyUtils.generateKeyPair(keyType, bits)
            val entity =
                Pubkey(
                    id = 3L,
                    nickname = "my-device",
                    type = keyType,
                    privateKey = pair.private.encoded,
                    publicKey = pair.public.encoded,
                )

            val actual = PubkeyUtils.toAuthorizedKeysFormat(entity)
            val expected =
                com.trilead.ssh2.crypto.PublicKeyUtils
                    .toAuthorizedKeysFormat(pair.public, "my-device")
            assertEquals("authorized_keys format mismatch for $keyType/$bits", expected, actual)
        }
    }

    @Test
    fun `imported OpenSSH and PEM keys decode via cbssh SshKeys both unencrypted and encrypted`() {
        val pairs =
            listOf(
                PubkeyUtils.generateKeyPair(PubkeyUtils.KeyType.RSA, 2048),
                PubkeyUtils.generateKeyPair(PubkeyUtils.KeyType.EC, 256),
                PubkeyUtils.generateKeyPair(PubkeyUtils.KeyType.ED25519, 255),
            )

        for (pair in pairs) {
            val expectedBlob = SshSigning.encodePublicKey(pair).publicKeyBlob

            // 1. OpenSSH format unencrypted
            val openSshPlain = SshKeys.encodeOpenSshPrivateKey(pair, null)
            val plainEntity = importedEntity(openSshPlain, encrypted = false)
            val decodedPlain = requireNotNull(PubkeyUtils.convertToKeyPair(plainEntity, null))
            assertArrayEquals(expectedBlob, SshSigning.encodePublicKey(decodedPlain).publicKeyBlob)

            // 2. OpenSSH format encrypted
            val openSshEnc = SshKeys.encodeOpenSshPrivateKey(pair, "pass123")
            val encEntity = importedEntity(openSshEnc, encrypted = true)
            val decodedEnc = requireNotNull(PubkeyUtils.convertToKeyPair(encEntity, "pass123"))
            assertArrayEquals(expectedBlob, SshSigning.encodePublicKey(decodedEnc).publicKeyBlob)
            assertNull(PubkeyUtils.convertToKeyPair(encEntity, "wrong"))

            // 3. Legacy PEM format (PKCS#1 RSA / SEC1 EC / PKCS#8 Ed25519)
            val pemPlain = SshKeys.encodePemPrivateKey(pair, null)
            val pemEntity = importedEntity(pemPlain, encrypted = false)
            val decodedPem = requireNotNull(PubkeyUtils.convertToKeyPair(pemEntity, null))
            assertArrayEquals(expectedBlob, SshSigning.encodePublicKey(decodedPem).publicKeyBlob)
        }
    }

    @Test
    fun `Ed25519 fallback generation, SshKeys decoding, and X509 blob encoding match standard Ed25519`() {
        val fallbackPair = PubkeyUtils.generateEd25519Fallback()
        val expectedAuthKey = SshSigning.encodePublicKey(fallbackPair)
        assertEquals("ssh-ed25519", expectedAuthKey.algorithmName)

        // Decode through SshKeys fallback path
        val decoded = PubkeyUtils.decodeEd25519ViaSshKeys(fallbackPair.private.encoded)
        assertArrayEquals(expectedAuthKey.publicKeyBlob, SshSigning.encodePublicKey(decoded).publicKeyBlob)

        // Encode X.509 SPKI directly without JCA KeyFactory
        val directBlob = PubkeyUtils.encodeEd25519X509ToSshBlob(fallbackPair.public.encoded)
        assertArrayEquals(expectedAuthKey.publicKeyBlob, directBlob)

        // Ensure fallback key actually signs
        val sig = SshSigning.signWithKeyPair("ssh-ed25519", decoded, "ed25519 fallback payload".toByteArray())
        assertTrue(sig.isNotEmpty())
    }

    private fun importedEntity(
        pem: String,
        encrypted: Boolean,
    ): Pubkey =
        Pubkey(
            id = 99L,
            nickname = "imported",
            type = PubkeyUtils.KeyType.IMPORTED,
            privateKey = pem.toByteArray(Charsets.UTF_8),
            publicKey = ByteArray(0),
            encrypted = encrypted,
        )
}
