package com.sfedu.securenotes.crypto.api

import java.io.File
import java.io.InputStream
import java.util.UUID

data class AttachmentCryptoContext(
    val noteId: UUID,
    val attachmentId: UUID
)

data class FileCryptoReceipt(val originalSizeBytes: Long)

interface AttachmentCryptoService {
    /**
     * Шифрует поток в новый приватный staging-файл. Поток закрывает вызывающая сторона.
     * Перенос в постоянное хранилище выполняет приложение. При ошибке staging удаляется.
     */
    fun encrypt(
        input: InputStream,
        encryptedStaging: File,
        context: AttachmentCryptoContext
    ): CryptoResult<FileCryptoReceipt>

    /**
     * Создаёт приватный plaintext staging только для санкционированного снятия защиты.
     * Возвращает успех после проверки всех DATA, FINAL и EOF. При ошибке staging удаляется.
     */
    fun decryptForUnprotect(
        encryptedFile: File,
        plaintextStaging: File,
        context: AttachmentCryptoContext
    ): CryptoResult<FileCryptoReceipt>
}
