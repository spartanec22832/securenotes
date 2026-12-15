package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteEnvelopeCodecTest {

    private val codec = NoteEnvelopeCodec()

    @Test
    fun roundTripEmptyPlaintextEnvelopeIsExact34Bytes() {
        val iv = ByteArray(12) { (it + 0x10).toByte() }
        val tagOnly = ByteArray(16) { (it + 0x80).toByte() }

        val encoded = (codec.encode(iv, tagOnly) as CryptoResult.Ok).value
        assertEquals(NoteEnvelopeCodec.MIN_ENVELOPE_SIZE_BYTES, encoded.size)

        val decoded = (codec.decode(encoded) as CryptoResult.Ok).value
        assertEquals(NoteEnvelopeCodec.FORMAT_VERSION_V1, decoded.formatVersion)
        assertEquals(NoteEnvelopeCodec.KEY_VERSION_V1, decoded.keyVersion)
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(tagOnly, decoded.ciphertextAndTag)
    }

    @Test
    fun roundTripNonEmptyCiphertextAndTag() {
        val iv = ByteArray(12) { (0xA0 + it).toByte() }
        val ciphertextAndTag = ByteArray(64) { (it * 3 + 7).toByte() }

        val encoded = (codec.encode(iv, ciphertextAndTag) as CryptoResult.Ok).value
        assertEquals(NoteEnvelopeCodec.HEADER_SIZE_BYTES + 12 + 64, encoded.size)

        val decoded = (codec.decode(encoded) as CryptoResult.Ok).value
        assertEquals(1, decoded.formatVersion)
        assertEquals(1, decoded.keyVersion)
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(ciphertextAndTag, decoded.ciphertextAndTag)
    }

    @Test
    fun goldenVectorFullSnnbV1EnvelopeMatchesExactBytes() {
        val iv = hexToBytes("000102030405060708090a0b")
        val ciphertextAndTag = hexToBytes("101112131415161718191a1b1c1d1e1f20212223")
        val expectedGoldenHex =
            "534e4e42" + // magic "SNNB"
                "01" + // formatVersion = 1
                "01" + // keyVersion = 1
                "000102030405060708090a0b" + // iv[12]
                "101112131415161718191a1b1c1d1e1f20212223" // ciphertextAndTag[20]

        val encoded = (codec.encode(iv, ciphertextAndTag) as CryptoResult.Ok).value
        assertEquals(expectedGoldenHex, bytesToHex(encoded))

        val decoded = (codec.decode(hexToBytes(expectedGoldenHex)) as CryptoResult.Ok).value
        assertEquals(1, decoded.formatVersion)
        assertEquals(1, decoded.keyVersion)
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(ciphertextAndTag, decoded.ciphertextAndTag)
    }

    @Test
    fun goldenVectorMinimal34ByteSnnbV1EnvelopeMatchesExactBytes() {
        val iv = hexToBytes("000102030405060708090a0b")
        val tagOnly = hexToBytes("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf")
        val expectedGoldenHex =
            "534e4e420101" +
                "000102030405060708090a0b" +
                "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf"

        val encoded = (codec.encode(iv, tagOnly) as CryptoResult.Ok).value
        assertEquals(34, encoded.size)
        assertEquals(expectedGoldenHex, bytesToHex(encoded))

        val decoded = (codec.decode(hexToBytes(expectedGoldenHex)) as CryptoResult.Ok).value
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(tagOnly, decoded.ciphertextAndTag)
    }

    @Test
    fun goldenVectorAad32BytesAndBigEndianUuid() {
        val noteId = UUID.fromString("01234567-89ab-cdef-f0e1-d2c3b4a59687")
        val expectedAadHex =
            "534e2d4e4f54452d7631" + // ASCII("SN-NOTE-v1") (10 bytes)
                "534e4e42" + // "SNNB" (4 bytes)
                "01" + // formatVersion = 1 (1 byte)
                "01" + // keyVersion = 1 (1 byte)
                "0123456789abcdeff0e1d2c3b4a59687" // noteId big-endian (16 bytes)

        val aadFromUuid = codec.buildAad(noteId)
        val aadFromContext = codec.buildAad(NoteCryptoContext(noteId))

        assertEquals(32, aadFromUuid.size)
        assertEquals(expectedAadHex, bytesToHex(aadFromUuid))
        assertArrayEquals(aadFromUuid, aadFromContext)
    }

    @Test
    fun uuidBigEndianEncodingPreservesUnsignedBytesAndSupportsOffset() {
        val uuid = UUID.fromString("ffeeddcc-bbaa-9988-8001-020304050607")
        assertEquals("ffeeddccbbaa99888001020304050607", bytesToHex(uuidToBigEndianBytes(uuid)))

        val target = ByteArray(20) { 0x55 }
        writeUuidBigEndian(uuid, target, offset = 2)
        assertEquals(
            "5555ffeeddccbbaa998880010203040506075555",
            bytesToHex(target),
        )

        assertThrows(IllegalArgumentException::class.java) {
            writeUuidBigEndian(uuid, ByteArray(15), offset = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            writeUuidBigEndian(uuid, ByteArray(16), offset = 1)
        }
    }

    @Test
    fun decodeRejectsEmptyAndTruncatedHeadersWithInvalidPayload() {
        for (size in 0..5) {
            val bytes = ByteArray(size) {
                when (it) {
                    0 -> 'S'.code.toByte()
                    1 -> 'N'.code.toByte()
                    2 -> 'N'.code.toByte()
                    3 -> 'B'.code.toByte()
                    4 -> 0x01
                    else -> 0x01
                }
            }
            assertEquals(
                "Expected INVALID_PAYLOAD for size $size",
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                codec.decode(bytes),
            )
        }
    }

    @Test
    fun decodeRejectsEnvelopeShorterThan34BytesWithValidV1Header() {
        val lengths = listOf(6, 7, 17, 18, 33)
        for (size in lengths) {
            val bytes = validHeaderOfLength(size)
            assertEquals(
                "Expected INVALID_PAYLOAD for size $size",
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                codec.decode(bytes),
            )
        }
    }

    @Test
    fun decodeRejectsCorruptedMagicAtEveryBytePosition() {
        val valid = validHeaderOfLength(34)
        for (magicIndex in 0 until 4) {
            val corrupted = valid.copyOf()
            corrupted[magicIndex] = (corrupted[magicIndex].toInt() xor 0x01).toByte()
            assertEquals(
                "Expected INVALID_PAYLOAD when magic byte $magicIndex is corrupted",
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                codec.decode(corrupted),
            )
        }

        // Magic check precedes version check even on a 6-byte header with bad version.
        val badMagicAndVersion = validHeaderOfLength(6).apply {
            this[0] = 'X'.code.toByte()
            this[4] = 2
            this[5] = 2
        }
        assertEquals(
            CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
            codec.decode(badMagicAndVersion),
        )
    }

    @Test
    fun decodeRejectsUnsupportedFormatAndKeyVersions() {
        val unsupportedVersions = listOf(0, 2, 255)
        for (version in unsupportedVersions) {
            val fullFormatBad = validHeaderOfLength(34).apply { this[4] = version.toByte() }
            val fullKeyBad = validHeaderOfLength(34).apply { this[5] = version.toByte() }
            val shortFormatBad = validHeaderOfLength(6).apply { this[4] = version.toByte() }
            val shortKeyBad = validHeaderOfLength(6).apply { this[5] = version.toByte() }

            assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), codec.decode(fullFormatBad))
            assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), codec.decode(fullKeyBad))
            assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), codec.decode(shortFormatBad))
            assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), codec.decode(shortKeyBad))
        }
    }

    @Test
    fun encodeRejectsInvalidIvSizesAndShortCiphertext() {
        val validTag = ByteArray(16) { 0x11 }
        for (badIvSize in listOf(0, 11, 13)) {
            assertEquals(
                "Expected INVALID_PAYLOAD for iv.size=$badIvSize",
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                codec.encode(ByteArray(badIvSize), validTag),
            )
        }

        val validIv = ByteArray(12) { 0x22 }
        for (badCiphertextSize in listOf(0, 1, 15)) {
            assertEquals(
                "Expected INVALID_PAYLOAD for ciphertextAndTag.size=$badCiphertextSize",
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
                codec.encode(validIv, ByteArray(badCiphertextSize)),
            )
        }
    }

    @Test
    fun encodeRejectsUnsupportedVersions() {
        val validIv = ByteArray(12)
        val validTag = ByteArray(16)
        for (version in listOf(0, 2, 255)) {
            assertEquals(
                CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION),
                codec.encode(validIv, validTag, keyVersion = version),
            )
            assertEquals(
                CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION),
                codec.encode(validIv, validTag, formatVersion = version),
            )
        }
    }

    @Test
    fun defensiveCopyingIsolatesEncodedAndDecodedBuffers() {
        val iv = ByteArray(12) { 0x33 }
        val ciphertextAndTag = ByteArray(20) { 0x44 }
        val originalIv = iv.copyOf()
        val originalCiphertext = ciphertextAndTag.copyOf()

        val encoded = (codec.encode(iv, ciphertextAndTag) as CryptoResult.Ok).value
        iv.fill(0x00)
        ciphertextAndTag.fill(0x00)

        val encodedSnapshot = encoded.copyOf()
        val decoded = (codec.decode(encoded) as CryptoResult.Ok).value
        encoded.fill(0x7F)

        assertArrayEquals(originalIv, decoded.iv)
        assertArrayEquals(originalCiphertext, decoded.ciphertextAndTag)

        // Mutating arrays returned by ParsedNoteEnvelope must not mutate internal state.
        decoded.iv.fill(0x01)
        decoded.ciphertextAndTag.fill(0x02)
        assertArrayEquals(originalIv, decoded.iv)
        assertArrayEquals(originalCiphertext, decoded.ciphertextAndTag)

        // Re-encoding decoded parts still reproduces the original envelope bytes.
        val reEncoded = (codec.encode(decoded.iv, decoded.ciphertextAndTag) as CryptoResult.Ok).value
        assertArrayEquals(encodedSnapshot, reEncoded)
    }

    @Test
    fun parsedEnvelopeToStringDoesNotLeakPayloadOrIvBytes() {
        val iv = "SECRET_IV_12".encodeToByteArray()
        val ciphertextAndTag = hexToBytes("deadbeefcafebabe0123456789abcdef534543524554")
        val envelope = (codec.encode(iv, ciphertextAndTag) as CryptoResult.Ok).value
        val parsed = (codec.decode(envelope) as CryptoResult.Ok).value

        val rendered = parsed.toString()
        assertTrue(rendered.contains("formatVersion=1"))
        assertTrue(rendered.contains("keyVersion=1"))
        assertTrue(rendered.contains("ivSize=12"))
        assertTrue(rendered.contains("ciphertextAndTagSize=${ciphertextAndTag.size}"))
        assertFalse(rendered.contains("SECRET"))
        assertFalse(rendered.contains("deadbeef", ignoreCase = true))
        assertFalse(rendered.contains("cafebabe", ignoreCase = true))
    }

    @Test
    fun buildAadValidatesU8VersionBounds() {
        val noteId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        assertThrows(IllegalArgumentException::class.java) {
            codec.buildAad(noteId, formatVersion = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            codec.buildAad(noteId, formatVersion = 256)
        }
        assertThrows(IllegalArgumentException::class.java) {
            codec.buildAad(noteId, keyVersion = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            codec.buildAad(noteId, keyVersion = 256)
        }
    }

    private fun validHeaderOfLength(length: Int): ByteArray =
        ByteArray(length).apply {
            this[0] = 0x53 // 'S'
            this[1] = 0x4E // 'N'
            this[2] = 0x4E // 'N'
            this[3] = 0x42 // 'B'
            this[4] = 0x01 // formatVersion = 1
            this[5] = 0x01 // keyVersion = 1
        }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }
}
