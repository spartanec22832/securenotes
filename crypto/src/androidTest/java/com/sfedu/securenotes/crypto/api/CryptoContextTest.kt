package com.sfedu.securenotes.crypto.api

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CryptoContextTest {
    @Test
    fun contextsPreserveCallerSuppliedIdentifiers() {
        val noteId = UUID(0L, 1L)
        val attachmentId = UUID(0L, 2L)

        val note = NoteCryptoContext(noteId = noteId)
        val attachment = AttachmentCryptoContext(noteId = noteId, attachmentId = attachmentId)

        assertEquals(noteId, note.noteId)
        assertEquals(noteId, attachment.noteId)
        assertEquals(attachmentId, attachment.attachmentId)
    }
}
