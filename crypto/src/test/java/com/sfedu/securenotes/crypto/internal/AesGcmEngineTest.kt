package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import java.security.InvalidKeyException
import java.security.ProviderException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AesGcmEngineTest {

    private val testKey: SecretKey = SecretKeySpec(
        ByteArray(32) { (it + 1).toByte() },
        "AES",
    )

    private val alternateKey: SecretKey = SecretKeySpec(
        ByteArray(32) { (0xFF - it).toByte() },
        "AES",
    )

    @Test
    fun encryptAndDecryptEmptyPlaintextRoundTrip() {
        val engine = AesGcmEngine(testKey)
        val aad = "SN-NOTE-v1-test-aad".toByteArray(Charsets.UTF_8)

        val encrypted = (engine.encryptGcm(ByteArray(0), aad) as CryptoResult.Ok).value
        assertEquals(AesGcmEngine.IV_SIZE_BYTES, encrypted.iv.size)
        assertEquals(AesGcmEngine.GCM_TAG_SIZE_BYTES, encrypted.ciphertextAndTag.size)

        val decrypted = (engine.decryptGcm(encrypted.iv, encrypted.ciphertextAndTag, aad) as CryptoResult.Ok).value
        assertArrayEquals(ByteArray(0), decrypted)
    }

    @Test
    fun encryptAndDecryptUtf8MarkdownRoundTrip() {
        val engine = AesGcmEngine(testKey)
        val plaintext = "# Заголовок\n\nТекст заметки с **Markdown** и emoji \uD83D\uDD12\n- item 1".toByteArray(Charsets.UTF_8)
        val aad = ByteArray(32) { (it * 7).toByte() }

        val encrypted = (engine.encryptGcm(plaintext, aad) as CryptoResult.Ok).value
        assertEquals(AesGcmEngine.IV_SIZE_BYTES, encrypted.iv.size)
        assertEquals(plaintext.size + AesGcmEngine.GCM_TAG_SIZE_BYTES, encrypted.ciphertextAndTag.size)

        val decrypted = (engine.decryptGcm(encrypted.iv, encrypted.ciphertextAndTag, aad) as CryptoResult.Ok).value
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun repeatedEncryptProducesDistinctIvAndCiphertextAndBothDecrypt() {
        val engine = AesGcmEngine(testKey)
        val plaintext = "identical-note-body".toByteArray(Charsets.UTF_8)
        val aad = ByteArray(32) { 0x42 }

        val first = (engine.encryptGcm(plaintext, aad) as CryptoResult.Ok).value
        val second = (engine.encryptGcm(plaintext, aad) as CryptoResult.Ok).value

        assertFalse(first.iv.contentEquals(second.iv))
        assertFalse(first.ciphertextAndTag.contentEquals(second.ciphertextAndTag))

        assertArrayEquals(
            plaintext,
            (engine.decryptGcm(first.iv, first.ciphertextAndTag, aad) as CryptoResult.Ok).value,
        )
        assertArrayEquals(
            plaintext,
            (engine.decryptGcm(second.iv, second.ciphertextAndTag, aad) as CryptoResult.Ok).value,
        )
    }

    @Test
    fun decryptFailsWithIntegrityCheckFailedWhenAadDiffers() {
        val engine = AesGcmEngine(testKey)
        val plaintext = "sensitive note body".toByteArray(Charsets.UTF_8)
        val aad = ByteArray(32) { 0x10 }
        val payload = (engine.encryptGcm(plaintext, aad) as CryptoResult.Ok).value

        val wrongAad = aad.copyOf().apply { this[31] = (this[31].toInt() xor 0x01).toByte() }
        val result = engine.decryptGcm(payload.iv, payload.ciphertextAndTag, wrongAad)

        assertEquals(CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED), result)
    }

    @Test
    fun decryptFailsWithIntegrityCheckFailedWhenTagOrCiphertextOrIvIsCorrupted() {
        val engine = AesGcmEngine(testKey)
        val plaintext = "secret content for integrity verification".toByteArray(Charsets.UTF_8)
        val aad = ByteArray(32) { 0x22 }
        val payload = (engine.encryptGcm(plaintext, aad) as CryptoResult.Ok).value

        val corruptedCiphertext = payload.ciphertextAndTag.copyOf().apply {
            this[0] = (this[0].toInt() xor 0x01).toByte()
        }
        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            engine.decryptGcm(payload.iv, corruptedCiphertext, aad),
        )

        val corruptedTag = payload.ciphertextAndTag.copyOf().apply {
            this[lastIndex] = (this[lastIndex].toInt() xor 0x80).toByte()
        }
        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            engine.decryptGcm(payload.iv, corruptedTag, aad),
        )

        val corruptedIv = payload.iv.copyOf().apply {
            this[0] = (this[0].toInt() xor 0x01).toByte()
        }
        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            engine.decryptGcm(corruptedIv, payload.ciphertextAndTag, aad),
        )
    }

    @Test
    fun decryptFailsWithIntegrityCheckFailedWhenKeyDiffers() {
        val encryptEngine = AesGcmEngine(testKey)
        val decryptEngine = AesGcmEngine(alternateKey)
        val aad = ByteArray(32) { 0x33 }
        val payload = (encryptEngine.encryptGcm("hello".toByteArray(), aad) as CryptoResult.Ok).value

        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            decryptEngine.decryptGcm(payload.iv, payload.ciphertextAndTag, aad),
        )
    }

    @Test
    fun decryptRejectsInvalidIvOrShortCiphertextBeforeCallingKeyProvider() {
        val calls = AtomicInteger(0)
        val engine = AesGcmEngine(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> {
                    calls.incrementAndGet()
                    return CryptoResult.Ok(testKey)
                }
            },
        )
        val aad = ByteArray(32)

        for (badIvSize in listOf(0, 11, 13)) {
            assertEquals(
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                engine.decryptGcm(ByteArray(badIvSize), ByteArray(16), aad),
            )
        }
        for (badCiphertextSize in listOf(0, 1, 15)) {
            assertEquals(
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                engine.decryptGcm(ByteArray(12), ByteArray(badCiphertextSize), aad),
            )
        }
        assertEquals(0, calls.get())
    }

    @Test
    fun keyProviderMissingAndUnavailablePropagateWithoutGeneration() {
        val missingEngine = AesGcmEngine(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> =
                    CryptoResult.Err(CryptoError.KEY_MISSING)
            },
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_MISSING),
            missingEngine.encryptGcm("data".toByteArray(), ByteArray(32)),
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_MISSING),
            missingEngine.decryptGcm(ByteArray(12), ByteArray(16), ByteArray(32)),
        )

        val unavailableEngine = AesGcmEngine(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> =
                    CryptoResult.Err(CryptoError.KEY_UNAVAILABLE)
            },
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            unavailableEngine.encryptGcm("data".toByteArray(), ByteArray(32)),
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            unavailableEngine.decryptGcm(ByteArray(12), ByteArray(16), ByteArray(32)),
        )
    }

    @Test
    fun unsupportedKeyVersionReturnsUnsupportedVersion() {
        val engine = AesGcmEngine(testKey)
        assertEquals(
            CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION),
            engine.encryptGcm("data".toByteArray(), ByteArray(32), keyVersion = 2),
        )
        assertEquals(
            CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION),
            engine.decryptGcm(ByteArray(12), ByteArray(16), ByteArray(32), keyVersion = 0),
        )
    }

    @Test
    fun cipherExceptionsMapToKeyUnavailableOrInternalErrorWithoutLeakingSecrets() {
        val providerFailureEngine = AesGcmEngine.createForTesting(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> =
                    CryptoResult.Ok(testKey)
            },
            cipherFactory = { throw ProviderException("keystore HAL failure SECRET_MARKER") },
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            providerFailureEngine.encryptGcm("abc".toByteArray(), ByteArray(32)),
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            providerFailureEngine.decryptGcm(ByteArray(12), ByteArray(16), ByteArray(32)),
        )

        val invalidKeyEngine = AesGcmEngine.createForTesting(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> =
                    CryptoResult.Ok(SecretKeySpec(ByteArray(5), "AES"))
            },
            cipherFactory = { Cipher.getInstance(AesGcmEngine.TRANSFORMATION) },
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            invalidKeyEngine.encryptGcm("abc".toByteArray(), ByteArray(32)),
        )

        val badKeySizeException = CryptoExceptionMap.mapCipherException(InvalidKeyException("invalidated"))
        assertEquals(CryptoError.KEY_UNAVAILABLE, badKeySizeException)
        assertEquals(CryptoError.INTERNAL_ERROR, CryptoExceptionMap.mapCipherException(IllegalStateException("bad")))
    }

    @Test
    fun inputArraysAreNotMutatedAndPayloadIsDefensivelyCopied() {
        val engine = AesGcmEngine(testKey)
        val plaintext = "do-not-mutate-me".toByteArray(Charsets.UTF_8)
        val plaintextSnapshot = plaintext.copyOf()
        val aad = ByteArray(32) { (it + 0x50).toByte() }
        val aadSnapshot = aad.copyOf()

        val payload = (engine.encryptGcm(plaintext, aad) as CryptoResult.Ok).value
        assertArrayEquals(plaintextSnapshot, plaintext)
        assertArrayEquals(aadSnapshot, aad)

        val iv = payload.iv
        val ciphertext = payload.ciphertextAndTag
        val ivSnapshot = iv.copyOf()
        val ciphertextSnapshot = ciphertext.copyOf()

        // Mutating arrays retrieved from payload must not affect payload internals.
        iv.fill(0)
        ciphertext.fill(0)
        assertArrayEquals(ivSnapshot, payload.iv)
        assertArrayEquals(ciphertextSnapshot, payload.ciphertextAndTag)

        val decrypted = (engine.decryptGcm(ivSnapshot, ciphertextSnapshot, aad) as CryptoResult.Ok).value
        assertArrayEquals(ivSnapshot, payload.iv)
        assertArrayEquals(ciphertextSnapshot, payload.ciphertextAndTag)
        assertArrayEquals(aadSnapshot, aad)
        assertArrayEquals(plaintextSnapshot, decrypted)
    }

    @Test
    fun encryptedGcmPayloadToStringOmitsBinaryBytes() {
        val payload = EncryptedGcmPayload(
            iv = "SECRET_IV_12".encodeToByteArray(),
            ciphertextAndTag = "SECRET_CIPHERTEXT_TAG".encodeToByteArray(),
        )
        val rendered = payload.toString()
        assertTrue(rendered.contains("ivSize=12"))
        assertTrue(rendered.contains("ciphertextAndTagSize=21"))
        assertFalse(rendered.contains("SECRET"))
    }

    @Test
    fun decryptInteroperatesWithStandardJcaAes256GcmVector() {
        val engine = AesGcmEngine(testKey)
        val fixedIv = ByteArray(12) { it.toByte() }
        val aad = ByteArray(32) { (it + 10).toByte() }
        val expectedPlaintext = "standard-jca-aes256-gcm-vector".toByteArray(Charsets.UTF_8)

        val referenceCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, testKey, GCMParameterSpec(128, fixedIv))
            updateAAD(aad)
        }
        val ciphertextAndTag = referenceCipher.doFinal(expectedPlaintext)

        val decrypted = (engine.decryptGcm(fixedIv, ciphertextAndTag, aad) as CryptoResult.Ok).value
        assertArrayEquals(expectedPlaintext, decrypted)
    }
}
