package com.sfedu.securenotes.crypto.api

import java.util.UUID

data class NoteCryptoContext(val noteId: UUID)

interface NoteCryptoService {
    /** Возвращает полный бинарный envelope формата SNNB v1. */
    fun encrypt(
        plaintext: ByteArray,
        context: NoteCryptoContext
    ): CryptoResult<ByteArray>

    /** При ошибке целостности не возвращает ни байта plaintext. */
    fun decrypt(
        encryptedEnvelope: ByteArray,
        context: NoteCryptoContext
    ): CryptoResult<ByteArray>
}
