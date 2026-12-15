package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import java.util.UUID

/**
 * Immutable representation of a decoded `SNNB` v1 note envelope.
 * Defensive copies are kept internally and returned on property access,
 * and [toString] omits all binary payload bytes.
 */
internal class ParsedNoteEnvelope(
    val formatVersion: Int,
    val keyVersion: Int,
    iv: ByteArray,
    ciphertextAndTag: ByteArray,
) {
    private val _iv: ByteArray = iv.copyOf()
    private val _ciphertextAndTag: ByteArray = ciphertextAndTag.copyOf()

    val iv: ByteArray
        get() = _iv.copyOf()

    val ciphertextAndTag: ByteArray
        get() = _ciphertextAndTag.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedNoteEnvelope) return false
        return formatVersion == other.formatVersion &&
            keyVersion == other.keyVersion &&
            _iv.contentEquals(other._iv) &&
            _ciphertextAndTag.contentEquals(other._ciphertextAndTag)
    }

    override fun hashCode(): Int {
        var result = formatVersion
        result = 31 * result + keyVersion
        result = 31 * result + _iv.contentHashCode()
        result = 31 * result + _ciphertextAndTag.contentHashCode()
        return result
    }

    override fun toString(): String =
        "ParsedNoteEnvelope(formatVersion=$formatVersion, keyVersion=$keyVersion, " +
            "ivSize=${_iv.size}, ciphertextAndTagSize=${_ciphertextAndTag.size})"
}

/**
 * Binary codec for `SNNB` v1 encrypted note envelopes and their 32-byte AES-GCM AAD.
 */
internal class NoteEnvelopeCodec {

    fun encode(
        iv: ByteArray,
        ciphertextAndTag: ByteArray,
        keyVersion: Int = KEY_VERSION_V1,
        formatVersion: Int = FORMAT_VERSION_V1,
    ): CryptoResult<ByteArray> {
        if (formatVersion != FORMAT_VERSION_V1 || keyVersion != KEY_VERSION_V1) {
            return CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)
        }
        val payloadOffset = HEADER_SIZE_BYTES + IV_SIZE_BYTES
        if (iv.size != IV_SIZE_BYTES ||
            ciphertextAndTag.size < GCM_TAG_SIZE_BYTES ||
            ciphertextAndTag.size > Int.MAX_VALUE - payloadOffset
        ) {
            return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
        }

        val envelope = ByteArray(payloadOffset + ciphertextAndTag.size)
        MAGIC_BYTES.copyInto(envelope, destinationOffset = 0)
        envelope[OFFSET_FORMAT_VERSION] = formatVersion.toByte()
        envelope[OFFSET_KEY_VERSION] = keyVersion.toByte()
        iv.copyInto(envelope, destinationOffset = HEADER_SIZE_BYTES)
        ciphertextAndTag.copyInto(envelope, destinationOffset = payloadOffset)
        return CryptoResult.Ok(envelope)
    }

    fun decode(envelope: ByteArray): CryptoResult<ParsedNoteEnvelope> {
        if (envelope.size < HEADER_SIZE_BYTES || !hasValidMagic(envelope)) {
            return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
        }

        val formatVersion = envelope[OFFSET_FORMAT_VERSION].toInt() and 0xFF
        val keyVersion = envelope[OFFSET_KEY_VERSION].toInt() and 0xFF
        if (formatVersion != FORMAT_VERSION_V1 || keyVersion != KEY_VERSION_V1) {
            return CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)
        }

        if (envelope.size < MIN_ENVELOPE_SIZE_BYTES) {
            return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
        }

        val payloadOffset = HEADER_SIZE_BYTES + IV_SIZE_BYTES
        val iv = envelope.copyOfRange(HEADER_SIZE_BYTES, payloadOffset)
        val ciphertextAndTag = envelope.copyOfRange(payloadOffset, envelope.size)
        return CryptoResult.Ok(
            ParsedNoteEnvelope(
                formatVersion = formatVersion,
                keyVersion = keyVersion,
                iv = iv,
                ciphertextAndTag = ciphertextAndTag,
            ),
        )
    }

    fun buildAad(
        noteId: UUID,
        formatVersion: Int = FORMAT_VERSION_V1,
        keyVersion: Int = KEY_VERSION_V1,
    ): ByteArray {
        require(formatVersion in 0..MAX_U8) { "formatVersion must fit in u8: $formatVersion" }
        require(keyVersion in 0..MAX_U8) { "keyVersion must fit in u8: $keyVersion" }

        val aad = ByteArray(AAD_SIZE_BYTES)
        AAD_DOMAIN_BYTES.copyInto(aad, destinationOffset = 0)
        MAGIC_BYTES.copyInto(aad, destinationOffset = AAD_DOMAIN_BYTES.size)
        val versionOffset = AAD_DOMAIN_BYTES.size + MAGIC_BYTES.size
        aad[versionOffset] = formatVersion.toByte()
        aad[versionOffset + 1] = keyVersion.toByte()
        writeUuidBigEndian(noteId, aad, offset = versionOffset + 2)
        return aad
    }

    fun buildAad(
        context: NoteCryptoContext,
        formatVersion: Int = FORMAT_VERSION_V1,
        keyVersion: Int = KEY_VERSION_V1,
    ): ByteArray = buildAad(
        noteId = context.noteId,
        formatVersion = formatVersion,
        keyVersion = keyVersion,
    )

    private fun hasValidMagic(envelope: ByteArray): Boolean {
        for (index in MAGIC_BYTES.indices) {
            if (envelope[index] != MAGIC_BYTES[index]) {
                return false
            }
        }
        return true
    }

    companion object {
        const val MAGIC: String = "SNNB"
        const val FORMAT_VERSION_V1: Int = 1
        const val KEY_VERSION_V1: Int = 1
        const val IV_SIZE_BYTES: Int = 12
        const val GCM_TAG_SIZE_BYTES: Int = 16
        const val HEADER_SIZE_BYTES: Int = 6
        const val MIN_ENVELOPE_SIZE_BYTES: Int = 34
        const val AAD_DOMAIN: String = "SN-NOTE-v1"
        const val AAD_SIZE_BYTES: Int = 32

        private const val OFFSET_FORMAT_VERSION: Int = 4
        private const val OFFSET_KEY_VERSION: Int = 5
        private const val MAX_U8: Int = 0xFF

        private val MAGIC_BYTES: ByteArray = byteArrayOf(0x53, 0x4E, 0x4E, 0x42)
        private val AAD_DOMAIN_BYTES: ByteArray = AAD_DOMAIN.toByteArray(Charsets.US_ASCII)
    }
}
