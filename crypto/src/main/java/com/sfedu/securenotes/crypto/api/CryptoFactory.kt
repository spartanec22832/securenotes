package com.sfedu.securenotes.crypto.api

import android.content.Context
import com.sfedu.securenotes.crypto.internal.AesGcmEngine
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager
import com.sfedu.securenotes.crypto.internal.AndroidNoteCrypto
import com.sfedu.securenotes.crypto.internal.NoteEnvelopeCodec
import java.io.File
import java.io.InputStream

object CryptoFactory {
    fun create(context: Context): CryptoComponents {
        val appContext = context.applicationContext ?: context
        val keys = AndroidKeyManager(appContext)
        return createFromKeyManager(keys)
    }

    internal fun createForInstrumentedTest(
        context: Context,
        testAlias: String,
    ): CryptoComponents {
        val appContext = context.applicationContext ?: context
        val keys = AndroidKeyManager.createForInstrumentedTest(
            context = appContext,
            testAlias = testAlias,
        )
        return createFromKeyManager(keys)
    }

    private fun createFromKeyManager(keys: AndroidKeyManager): CryptoComponents {
        val engine = AesGcmEngine(keys)
        return CryptoComponents(
            notes = AndroidNoteCrypto(engine, NoteEnvelopeCodec()),
            attachments = PendingAttachmentCryptoService,
            keys = keys,
        )
    }
}

private object PendingAttachmentCryptoService : AttachmentCryptoService {
    override fun encrypt(
        input: InputStream,
        encryptedStaging: File,
        context: AttachmentCryptoContext,
    ): CryptoResult<FileCryptoReceipt> = CryptoResult.Err(CryptoError.INTERNAL_ERROR)

    override fun decryptForUnprotect(
        encryptedFile: File,
        plaintextStaging: File,
        context: AttachmentCryptoContext,
    ): CryptoResult<FileCryptoReceipt> = CryptoResult.Err(CryptoError.INTERNAL_ERROR)
}
