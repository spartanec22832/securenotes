package com.sfedu.securenotes.data.local

import com.sfedu.securenotes.core.database.RoomConverters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class LocalStorageUnitTest {

    @Test
    fun uuidConverterRoundTripsCanonicalString() {
        val converters = RoomConverters()
        val uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")

        val text = converters.fromUuid(uuid)
        assertEquals("123e4567-e89b-12d3-a456-426614174000", text)
        assertEquals(uuid, converters.toUuid(text))
        assertNull(converters.fromUuid(null))
        assertNull(converters.toUuid(null))
    }

    @Test
    fun escapeLikePatternEscapesBackslashPercentAndUnderscoreInOrder() {
        assertEquals("%100\\%%", escapeLikePattern("100%"))
        assertEquals("%a\\_b%", escapeLikePattern("a_b"))
        assertEquals("%C:\\\\temp\\\\\\_%", escapeLikePattern("C:\\temp\\_"))
    }

    @Test
    fun entityAndProjectionToStringsRedactSensitiveContent() {
        val id = UUID.randomUUID()
        val note = NoteEntity(
            id = id,
            title = "SensitiveTitle",
            plainContent = "SensitivePlainBody",
            encryptedContent = byteArrayOf(1, 2, 3),
            isProtected = false,
            categoryId = null,
            createdAt = 1L,
            updatedAt = 2L
        )
        assertFalse(note.toString().contains("SensitivePlainBody"))
        assertFalse(note.toString().contains("SensitiveTitle"))

        val metadata = NoteMetadata(
            id = id,
            title = "SensitiveTitle",
            isProtected = true,
            isFavorite = false,
            categoryId = null,
            updatedAt = 2L,
            revision = 1L
        )
        assertFalse(metadata.toString().contains("SensitiveTitle"))

        val body = OrdinaryNoteBody(id = id, plainContent = "SensitivePlainBody", revision = 0L)
        assertFalse(body.toString().contains("SensitivePlainBody"))
    }
}
