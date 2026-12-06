package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.domain.model.CategorySummary
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.model.SortDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class NoteModelsAndMappersTest {

    @Test
    fun sensitiveDomainModelsRedactContentInToString() {
        val noteId = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        val input = CreateNoteInput(
            title = "SecretTitle",
            markdown = "TopSecretMarkdownBody",
            categoryId = UUID.randomUUID(),
            isFavorite = true
        )
        val inputStr = input.toString()
        assertEquals("CreateNoteInput(<redacted>)", inputStr)
        assertFalse(inputStr.contains("SecretTitle"))
        assertFalse(inputStr.contains("TopSecretMarkdownBody"))

        val snapshot = NoteBodySnapshot(
            noteId = noteId,
            markdown = "SensitiveBodyText",
            revision = 7L
        )
        val snapshotStr = snapshot.toString()
        assertEquals(
            "NoteBodySnapshot(noteId=$noteId, markdown=<redacted>, revision=7)",
            snapshotStr
        )
        assertFalse(snapshotStr.contains("SensitiveBodyText"))
    }

    @Test
    fun mappersConvertMetadataBodyAndEntityAccurately() {
        val id = UUID.randomUUID()
        val categoryId = UUID.randomUUID()

        val metadata = NoteMetadata(
            id = id,
            title = "Meeting notes",
            isProtected = false,
            isFavorite = true,
            categoryId = categoryId,
            updatedAt = 1_700_000_000_000L,
            revision = 3L
        )
        assertEquals(
            NoteSummary(
                id = id,
                title = "Meeting notes",
                isProtected = false,
                isFavorite = true,
                categoryId = categoryId,
                updatedAt = 1_700_000_000_000L,
                revision = 3L
            ),
            metadata.toDomain()
        )

        val ordinaryBody = OrdinaryNoteBody(
            id = id,
            plainContent = "# Hello\nWorld",
            revision = 3L
        )
        assertEquals(
            NoteBodySnapshot(
                noteId = id,
                markdown = "# Hello\nWorld",
                revision = 3L
            ),
            ordinaryBody.toDomain()
        )

        val input = CreateNoteInput(
            title = "New note",
            markdown = "Body text",
            categoryId = categoryId,
            isFavorite = true
        )
        val createdEntity = input.toOrdinaryEntity(id = id, nowMillis = 555L)
        assertEquals(id, createdEntity.id)
        assertEquals("New note", createdEntity.title)
        assertEquals("Body text", createdEntity.plainContent)
        assertNull(createdEntity.encryptedContent)
        assertFalse(createdEntity.isProtected)
        assertEquals(categoryId, createdEntity.categoryId)
        assertTrue(createdEntity.isFavorite)
        assertEquals(555L, createdEntity.createdAt)
        assertEquals(555L, createdEntity.updatedAt)
        assertEquals(0L, createdEntity.revision)

        assertEquals(metadata.copy(updatedAt = 555L, revision = 0L, title = "New note").toDomain(), createdEntity.toSummary())
        assertEquals(
            NoteBodySnapshot(noteId = id, markdown = "Body text", revision = 0L),
            createdEntity.toOrdinaryBodySnapshotOrNull()
        )
    }

    @Test
    fun entityBodyMapperRejectsProtectedAndMalformedNotes() {
        val id = UUID.randomUUID()

        val protectedEntity = NoteEntity(
            id = id,
            title = "Protected",
            plainContent = null,
            encryptedContent = byteArrayOf(1, 2, 3),
            isProtected = true,
            categoryId = null,
            createdAt = 1L,
            updatedAt = 1L,
            revision = 0L
        )
        assertNull(protectedEntity.toOrdinaryBodySnapshotOrNull())

        val brokenOrdinaryMissingPlain = NoteEntity(
            id = id,
            title = "Broken",
            plainContent = null,
            encryptedContent = null,
            isProtected = false,
            categoryId = null,
            createdAt = 1L,
            updatedAt = 1L,
            revision = 0L
        )
        assertNull(brokenOrdinaryMissingPlain.toOrdinaryBodySnapshotOrNull())

        val brokenOrdinaryWithCipher = NoteEntity(
            id = id,
            title = "Broken2",
            plainContent = "text",
            encryptedContent = byteArrayOf(9),
            isProtected = false,
            categoryId = null,
            createdAt = 1L,
            updatedAt = 1L,
            revision = 0L
        )
        assertNull(brokenOrdinaryWithCipher.toOrdinaryBodySnapshotOrNull())
    }

    @Test
    fun categoryMapperConvertsEntityToCategorySummary() {
        val categoryId = UUID.randomUUID()
        val entity = CategoryEntity(
            id = categoryId,
            name = "Personal",
            createdAt = 123_456L
        )
        assertEquals(CategorySummary(id = categoryId, name = "Personal"), entity.toDomain())
    }

    @Test
    fun noteSortOrderDefaultsToUpdatedAtDescending() {
        val defaultOrder = NoteSortOrder()
        assertEquals(NoteSortField.UPDATED_AT, defaultOrder.field)
        assertEquals(SortDirection.DESCENDING, defaultOrder.direction)
    }
}
