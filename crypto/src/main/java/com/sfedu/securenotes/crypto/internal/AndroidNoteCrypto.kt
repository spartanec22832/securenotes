package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService

/**
 * [NoteCryptoService] implementation using `AES/GCM/NoPadding` ([AesGcmEngine])
 * and the `SNNB` v1 envelope/AAD codec ([NoteEnvelopeCodec]).
 */
internal class AndroidNoteCrypto(
    private val engine: AesGcmEngine,
    private val codec: NoteEnvelopeCodec,
) : NoteCryptoService {

    override fun encrypt(
        plaintext: ByteArray,
        context: NoteCryptoContext,
    ): CryptoResult<ByteArray> {
        val formatVersion = NoteEnvelopeCodec.FORMAT_VERSION_V1
        val keyVersion = NoteEnvelopeCodec.KEY_VERSION_V1
        val aad = codec.buildAad(
            context = context,
            formatVersion = formatVersion,
            keyVersion = keyVersion,
        )
        return try {
            val payload = when (
                val encrypted = engine.encryptGcm(
                    plaintext = plaintext,
                    aad = aad,
                    keyVersion = keyVersion,
                )
            ) {
                is CryptoResult.Ok -> encrypted.value
                is CryptoResult.Err -> return encrypted
            }
            codec.encode(
                iv = payload.iv,
                ciphertextAndTag = payload.ciphertextAndTag,
                keyVersion = keyVersion,
                formatVersion = formatVersion,
            )
        } finally {
            aad.fill(0)
        }
    }

    override fun decrypt(
        encryptedEnvelope: ByteArray,
        context: NoteCryptoContext,
    ): CryptoResult<ByteArray> {
        val parsed = when (val decoded = codec.decode(encryptedEnvelope)) {
            is CryptoResult.Ok -> decoded.value
            is CryptoResult.Err -> return decoded
        }
        val aad = codec.buildAad(
            context = context,
            formatVersion = parsed.formatVersion,
            keyVersion = parsed.keyVersion,
        )
        return try {
            engine.decryptGcm(
                iv = parsed.iv,
                ciphertextAndTag = parsed.ciphertextAndTag,
                aad = aad,
                keyVersion = parsed.keyVersion,
            )
        } finally {
            aad.fill(0)
        }
    }
}
