package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import java.util.UUID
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

class AndroidNoteCryptoTest {

    private val testKey: SecretKey = SecretKeySpec(
        ByteArray(32) { (0xA0 + it).toByte() },
        "AES",
    )

    private val codec = NoteEnvelopeCodec()
    private val noteId = UUID.fromString("01234567-89ab-cdef-f0e1-d2c3b4a59687")
    private val otherNoteId = UUID.fromString("fedcba98-7654-3210-0f1e-2d3c4b5a6978")

    private fun createService(keyProvider: KeyProvider? = null): AndroidNoteCrypto {
        val engine = if (keyProvider != null) AesGcmEngine(keyProvider) else AesGcmEngine(testKey)
        return AndroidNoteCrypto(engine, codec)
    }

    @Test
    fun u01RoundTripUtf8MarkdownNote() {
        val service = createService()
        val context = NoteCryptoContext(noteId)
        val markdown = """
            # Защищённая заметка
            
            Список:
            - Пункт первый 🔒
            - `inline code` и **жирный текст**
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val encrypted = (service.encrypt(markdown, context) as CryptoResult.Ok).value
        assertEquals(
            NoteEnvelopeCodec.HEADER_SIZE_BYTES +
                NoteEnvelopeCodec.IV_SIZE_BYTES +
                markdown.size +
                NoteEnvelopeCodec.GCM_TAG_SIZE_BYTES,
            encrypted.size,
        )
        assertEquals("SNNB", encrypted.copyOfRange(0, 4).toString(Charsets.US_ASCII))

        val decrypted = (service.decrypt(encrypted, context) as CryptoResult.Ok).value
        assertArrayEquals(markdown, decrypted)
    }

    @Test
    fun u02RoundTripEmptyPlaintextIs34ByteEnvelope() {
        val service = createService()
        val context = NoteCryptoContext(noteId)

        val encrypted = (service.encrypt(ByteArray(0), context) as CryptoResult.Ok).value
        assertEquals(NoteEnvelopeCodec.MIN_ENVELOPE_SIZE_BYTES, encrypted.size)

        val decrypted = (service.decrypt(encrypted, context) as CryptoResult.Ok).value
        assertArrayEquals(ByteArray(0), decrypted)
    }

    @Test
    fun u03RepeatedEncryptionProducesDifferentIvAndEnvelopes() {
        val service = createService()
        val context = NoteCryptoContext(noteId)
        val plaintext = "same note text".toByteArray(Charsets.UTF_8)

        val first = (service.encrypt(plaintext, context) as CryptoResult.Ok).value
        val second = (service.encrypt(plaintext, context) as CryptoResult.Ok).value

        val firstIv = first.copyOfRange(6, 18)
        val secondIv = second.copyOfRange(6, 18)
        assertFalse(firstIv.contentEquals(secondIv))
        assertFalse(first.contentEquals(second))

        assertArrayEquals(plaintext, (service.decrypt(first, context) as CryptoResult.Ok).value)
        assertArrayEquals(plaintext, (service.decrypt(second, context) as CryptoResult.Ok).value)
    }

    @Test
    fun u04WrongNoteIdFailsWithIntegrityCheckFailed() {
        val service = createService()
        val plaintext = "bound to noteId".toByteArray(Charsets.UTF_8)

        val encrypted = (service.encrypt(plaintext, NoteCryptoContext(noteId)) as CryptoResult.Ok).value
        val result = service.decrypt(encrypted, NoteCryptoContext(otherNoteId))

        assertEquals(CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED), result)
    }

    @Test
    fun u05CorruptedTagCiphertextOrIvFailsWithIntegrityCheckFailed() {
        val service = createService()
        val context = NoteCryptoContext(noteId)
        val plaintext = "verify every authenticated byte".toByteArray(Charsets.UTF_8)
        val encrypted = (service.encrypt(plaintext, context) as CryptoResult.Ok).value

        // Corrupt IV byte
        val badIv = encrypted.copyOf().apply { this[6] = (this[6].toInt() xor 0x01).toByte() }
        assertEquals(CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED), service.decrypt(badIv, context))

        // Corrupt ciphertext byte
        val badCiphertext = encrypted.copyOf().apply { this[18] = (this[18].toInt() xor 0x01).toByte() }
        assertEquals(CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED), service.decrypt(badCiphertext, context))

        // Corrupt tag byte
        val badTag = encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
        assertEquals(CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED), service.decrypt(badTag, context))
    }

    @Test
    fun u06CorruptedMagicAndUnsupportedVersionsFailWithoutTouchingKeyProvider() {
        val keyCalls = AtomicInteger(0)
        val service = createService(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> {
                    keyCalls.incrementAndGet()
                    return CryptoResult.Ok(testKey)
                }
            },
        )
        val context = NoteCryptoContext(noteId)
        val valid = (service.encrypt("hello".toByteArray(), context) as CryptoResult.Ok).value
        keyCalls.set(0)

        val badMagic = valid.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertEquals(CryptoResult.Err(CryptoError.INVALID_PAYLOAD), service.decrypt(badMagic, context))

        for (badVersion in listOf(0, 2, 255)) {
            val badFormat = valid.copyOf().apply { this[4] = badVersion.toByte() }
            val badKey = valid.copyOf().apply { this[5] = badVersion.toByte() }
            assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), service.decrypt(badFormat, context))
            assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), service.decrypt(badKey, context))
        }
        assertEquals(0, keyCalls.get())
    }

    @Test
    fun u07TruncatedEnvelopesReturnInvalidPayloadWithoutTouchingKeyProvider() {
        val keyCalls = AtomicInteger(0)
        val service = createService(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> {
                    keyCalls.incrementAndGet()
                    return CryptoResult.Ok(testKey)
                }
            },
        )
        val context = NoteCryptoContext(noteId)
        val valid = (service.encrypt("abc".toByteArray(), context) as CryptoResult.Ok).value
        keyCalls.set(0)

        for (length in listOf(0, 3, 5, 6, 18, 33)) {
            val truncated = valid.copyOf(length)
            assertEquals(
                "Expected INVALID_PAYLOAD for length $length",
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                service.decrypt(truncated, context),
            )
        }
        assertEquals(0, keyCalls.get())
    }

    @Test
    fun missingOrUnavailableKeyReturnsExpectedErrorWithoutGeneration() {
        val context = NoteCryptoContext(noteId)
        val validEnvelope = (createService().encrypt("note".toByteArray(), context) as CryptoResult.Ok).value

        val missingCalls = AtomicInteger(0)
        val missingService = createService(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> {
                    missingCalls.incrementAndGet()
                    return CryptoResult.Err(CryptoError.KEY_MISSING)
                }
            },
        )
        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), missingService.encrypt("note".toByteArray(), context))
        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), missingService.decrypt(validEnvelope, context))
        assertEquals(2, missingCalls.get())

        val unavailableService = createService(
            keyProvider = object : KeyProvider {
                override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> =
                    CryptoResult.Err(CryptoError.KEY_UNAVAILABLE)
            },
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            unavailableService.encrypt("note".toByteArray(), context),
        )
        assertEquals(
            CryptoResult.Err(CryptoError.KEY_UNAVAILABLE),
            unavailableService.decrypt(validEnvelope, context),
        )
    }

    @Test
    fun callerByteArraysAreNeverMutatedByEncryptOrDecrypt() {
        val service = createService()
        val context = NoteCryptoContext(noteId)
        val plaintext = "immutable-caller-input".toByteArray(Charsets.UTF_8)
        val plaintextSnapshot = plaintext.copyOf()

        val encrypted = (service.encrypt(plaintext, context) as CryptoResult.Ok).value
        assertArrayEquals(plaintextSnapshot, plaintext)

        val encryptedSnapshot = encrypted.copyOf()
        val decrypted = (service.decrypt(encrypted, context) as CryptoResult.Ok).value
        assertArrayEquals(encryptedSnapshot, encrypted)
        assertArrayEquals(plaintextSnapshot, decrypted)
        assertTrue(decrypted.isNotEmpty())
    }

    @Test
    fun interoperatesWithSnnbV1EnvelopeAnd32ByteAadFormat() {
        val service = createService()
        val context = NoteCryptoContext(noteId)
        val plaintext = "snnb-v1-interop".toByteArray(Charsets.UTF_8)
        val fixedIv = ByteArray(12) { (it + 1).toByte() }
        val expectedAad = codec.buildAad(context)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, testKey, GCMParameterSpec(128, fixedIv))
            updateAAD(expectedAad)
        }
        val ciphertextAndTag = cipher.doFinal(plaintext)
        val manualEnvelope = (codec.encode(fixedIv, ciphertextAndTag) as CryptoResult.Ok).value

        val decrypted = (service.decrypt(manualEnvelope, context) as CryptoResult.Ok).value
        assertArrayEquals(plaintext, decrypted)
    }
}
