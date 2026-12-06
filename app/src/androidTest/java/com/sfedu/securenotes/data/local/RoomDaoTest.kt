package com.sfedu.securenotes.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.core.database.AppDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var noteDao: NoteDao
    private lateinit var categoryDao: CategoryDao
    private lateinit var attachmentDao: AttachmentDao

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
        noteDao = db.noteDao()
        categoryDao = db.categoryDao()
        attachmentDao = db.attachmentDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun noteContentAndFieldInvariantsEnforcedOnDaoWrites() = runBlocking {
        // Ordinary note with null plainContent -> rejected
        assertIllegalArgument {
            noteDao.insert(
                NoteEntity(
                    id = UUID.randomUUID(),
                    title = "Bad ordinary",
                    plainContent = null,
                    encryptedContent = null,
                    isProtected = false,
                    categoryId = null,
                    createdAt = 1L,
                    updatedAt = 1L
                )
            )
        }

        // Ordinary note with non-null encryptedContent -> rejected
        assertIllegalArgument {
            noteDao.insert(
                NoteEntity(
                    id = UUID.randomUUID(),
                    title = "Bad ordinary 2",
                    plainContent = "text",
                    encryptedContent = byteArrayOf(1, 2, 3),
                    isProtected = false,
                    categoryId = null,
                    createdAt = 1L,
                    updatedAt = 1L
                )
            )
        }

        // Protected note with non-null plainContent -> rejected
        assertIllegalArgument {
            noteDao.insert(
                NoteEntity(
                    id = UUID.randomUUID(),
                    title = "Bad protected",
                    plainContent = "leak",
                    encryptedContent = byteArrayOf(1, 2, 3),
                    isProtected = true,
                    categoryId = null,
                    createdAt = 1L,
                    updatedAt = 1L
                )
            )
        }

        // Protected note with null encryptedContent -> rejected
        assertIllegalArgument {
            noteDao.insert(
                NoteEntity(
                    id = UUID.randomUUID(),
                    title = "Bad protected 2",
                    plainContent = null,
                    encryptedContent = null,
                    isProtected = true,
                    categoryId = null,
                    createdAt = 1L,
                    updatedAt = 1L
                )
            )
        }

        // Negative revision -> rejected
        assertIllegalArgument {
            noteDao.insert(
                NoteEntity(
                    id = UUID.randomUUID(),
                    title = "Negative rev",
                    plainContent = "",
                    encryptedContent = null,
                    isProtected = false,
                    categoryId = null,
                    createdAt = 1L,
                    updatedAt = 1L,
                    revision = -1L
                )
            )
        }

        // Blank category name -> rejected; surrounding spaces -> trimmed
        assertIllegalArgument {
            categoryDao.insert(CategoryEntity(UUID.randomUUID(), "   \t\n ", 1L))
        }
        val catId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catId, "  Work  ", 1L))
        assertEquals("Work", categoryDao.getById(catId)?.name)
        assertIllegalArgument {
            categoryDao.rename(catId, "   ")
        }

        // Ordinary empty draft "" is allowed
        val ordinaryId = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = ordinaryId,
                title = "",
                plainContent = "",
                encryptedContent = null,
                isProtected = false,
                categoryId = catId,
                createdAt = 10L,
                updatedAt = 10L
            )
        )
        assertEquals("", noteDao.getOrdinaryBody(ordinaryId)?.plainContent)

        // Attachment sizeBytes bounds 0..50_000_000
        assertIllegalArgument {
            attachmentDao.insertAttachmentWithNoteRevision(
                AttachmentEntity(
                    id = UUID.randomUUID(),
                    noteId = ordinaryId,
                    displayName = "too-big.bin",
                    mimeType = null,
                    sizeBytes = 50_000_001L,
                    storageName = "att-too-big",
                    isEncrypted = false,
                    createdAt = 11L
                ),
                expectedNoteRevision = 0L,
                updatedAt = 11L
            )
        }
        assertIllegalArgument {
            attachmentDao.insertAttachmentWithNoteRevision(
                AttachmentEntity(
                    id = UUID.randomUUID(),
                    noteId = ordinaryId,
                    displayName = "neg.bin",
                    mimeType = null,
                    sizeBytes = -1L,
                    storageName = "att-neg",
                    isEncrypted = false,
                    createdAt = 11L
                ),
                expectedNoteRevision = 0L,
                updatedAt = 11L
            )
        }
        assertTrue(
            attachmentDao.insertAttachmentWithNoteRevision(
                AttachmentEntity(
                    id = UUID.randomUUID(),
                    noteId = ordinaryId,
                    displayName = "max.bin",
                    mimeType = "application/octet-stream",
                    sizeBytes = 50_000_000L,
                    storageName = "att-max",
                    isEncrypted = false,
                    createdAt = 12L
                ),
                expectedNoteRevision = 0L,
                updatedAt = 12L
            )
        )
    }

    @Test
    fun metadataListSortsByUpdatedAtDescThenIdAsc() = runBlocking {
        val lowId = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val highId = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        val newestId = UUID.fromString("55555555-5555-5555-5555-555555555555")

        noteDao.insert(ordinaryNote(highId, "High ID same time", "a", updatedAt = 100L))
        noteDao.insert(ordinaryNote(lowId, "Low ID same time", "b", updatedAt = 100L))
        noteDao.insert(protectedNote(newestId, "Newest", byteArrayOf(9, 8, 7), updatedAt = 200L))

        val list = noteDao.observeAllMetadata().first()
        assertEquals(listOf(newestId, lowId, highId), list.map { it.id })
    }

    @Test
    fun concurrentRevisionCasAllowsExactlyOneWinner() = runBlocking {
        val ordinaryId = UUID.randomUUID()
        noteDao.insert(ordinaryNote(ordinaryId, "Concurrent", "initial", updatedAt = 10L))

        val results = coroutineScope {
            val first = async {
                noteDao.updateOrdinaryBodyCas(
                    id = ordinaryId,
                    plainContent = "writer-1",
                    expectedRevision = 0L,
                    updatedAt = 20L
                )
            }
            val second = async {
                noteDao.updateOrdinaryBodyCas(
                    id = ordinaryId,
                    plainContent = "writer-2",
                    expectedRevision = 0L,
                    updatedAt = 30L
                )
            }
            awaitAll(first, second)
        }

        assertEquals(listOf(0, 1), results.sorted())
        val saved = noteDao.getById(ordinaryId)!!
        assertEquals(1L, saved.revision)
        assertTrue(saved.plainContent == "writer-1" || saved.plainContent == "writer-2")

        // Stale revision fails; current revision succeeds for protected note as well
        val protectedId = UUID.randomUUID()
        val initialCipher = byteArrayOf(1, 2, 3, 4)
        val updatedCipher = byteArrayOf(5, 6, 7, 8)
        noteDao.insert(protectedNote(protectedId, "Secret", initialCipher, updatedAt = 10L))

        // Cross-mode updates must return 0
        assertEquals(0, noteDao.updateOrdinaryBodyCas(protectedId, "hack", 0L, 15L))
        assertEquals(0, noteDao.updateProtectedBodyCas(ordinaryId, updatedCipher, 1L, 15L))
        assertNull(noteDao.getOrdinaryBody(protectedId))

        // Protected concurrent CAS
        val protectedResults = coroutineScope {
            listOf(
                async { noteDao.updateProtectedBodyCas(protectedId, updatedCipher, 0L, 40L) },
                async { noteDao.updateProtectedBodyCas(protectedId, byteArrayOf(9, 9), 0L, 50L) }
            ).awaitAll()
        }
        assertEquals(listOf(0, 1), protectedResults.sorted())
        assertEquals(1L, noteDao.getById(protectedId)!!.revision)
    }

    @Test
    fun isolatedMetadataUpdatesPreserveProtectedCiphertextByteForByte() = runBlocking {
        val catId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catId, "Finance", 1L))

        val protectedId = UUID.randomUUID()
        val originalCipher = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 2, 3, 4, 5, 6)
        noteDao.insert(protectedNote(protectedId, "Bank", originalCipher.copyOf(), updatedAt = 10L))

        assertEquals(1, noteDao.renameNoteCas(protectedId, "Bank Renamed", expectedRevision = 0L, updatedAt = 20L))
        assertEquals(1, noteDao.setFavoriteCas(protectedId, isFavorite = true, expectedRevision = 1L, updatedAt = 30L))
        assertEquals(1, noteDao.setCategoryCas(protectedId, categoryId = catId, expectedRevision = 2L, updatedAt = 40L))

        // Stale revision is rejected without touching note
        assertEquals(0, noteDao.renameNoteCas(protectedId, "Stale", expectedRevision = 2L, updatedAt = 50L))

        val after = noteDao.getById(protectedId)!!
        assertEquals("Bank Renamed", after.title)
        assertTrue(after.isFavorite)
        assertEquals(catId, after.categoryId)
        assertEquals(3L, after.revision)
        assertEquals(40L, after.updatedAt)
        assertTrue(after.isProtected)
        assertNull(after.plainContent)
        assertArrayEquals(originalCipher, after.encryptedContent)
    }

    @Test
    fun deletingCategoryDetachesNotesAndBumpsRevisionsTransactionally() = runBlocking {
        val deletedCatId = UUID.randomUUID()
        val keptCatId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(deletedCatId, "Temp", 1L))
        categoryDao.insert(CategoryEntity(keptCatId, "Keep", 2L))

        val ordinaryInCat = UUID.randomUUID()
        val protectedInCat = UUID.randomUUID()
        val noteInOtherCat = UUID.randomUUID()
        val cipher = byteArrayOf(10, 20, 30)

        noteDao.insert(ordinaryNote(ordinaryInCat, "O1", "hello", categoryId = deletedCatId, updatedAt = 10L, revision = 2L))
        noteDao.insert(protectedNote(protectedInCat, "P1", cipher, categoryId = deletedCatId, updatedAt = 15L, revision = 4L))
        noteDao.insert(ordinaryNote(noteInOtherCat, "O2", "world", categoryId = keptCatId, updatedAt = 20L, revision = 7L))

        val deletedCount = categoryDao.deleteCategoryAndDetachNotes(deletedCatId, updatedAt = 999L)
        assertEquals(1, deletedCount)
        assertNull(categoryDao.getById(deletedCatId))
        assertNotNull(categoryDao.getById(keptCatId))

        val o1 = noteDao.getById(ordinaryInCat)!!
        assertNull(o1.categoryId)
        assertEquals(3L, o1.revision)
        assertEquals(999L, o1.updatedAt)

        val p1 = noteDao.getById(protectedInCat)!!
        assertNull(p1.categoryId)
        assertEquals(5L, p1.revision)
        assertEquals(999L, p1.updatedAt)
        assertArrayEquals(cipher, p1.encryptedContent)

        val o2 = noteDao.getById(noteInOtherCat)!!
        assertEquals(keptCatId, o2.categoryId)
        assertEquals(7L, o2.revision)
        assertEquals(20L, o2.updatedAt)
    }

    @Test
    fun attachmentInsertDeleteAndProtectionSwitchUpdateNoteRevisionTransactionally() = runBlocking {
        val noteId = UUID.randomUUID()
        noteDao.insert(ordinaryNote(noteId, "Attachments Note", "plain text", updatedAt = 100L, revision = 0L))

        val att1 = AttachmentEntity(
            id = UUID.randomUUID(),
            noteId = noteId,
            displayName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048L,
            storageName = "plain-storage-1",
            isEncrypted = false,
            createdAt = 105L
        )
        val att2 = AttachmentEntity(
            id = UUID.randomUUID(),
            noteId = noteId,
            displayName = "doc.txt",
            mimeType = "text/plain",
            sizeBytes = 512L,
            storageName = "plain-storage-2",
            isEncrypted = false,
            createdAt = 106L
        )

        // Mismatched isEncrypted rejected without bumping revision
        assertFalse(
            attachmentDao.insertAttachmentWithNoteRevision(
                att1.copy(isEncrypted = true),
                expectedNoteRevision = 0L,
                updatedAt = 105L
            )
        )
        assertEquals(0L, noteDao.getById(noteId)!!.revision)

        assertTrue(attachmentDao.insertAttachmentWithNoteRevision(att1, expectedNoteRevision = 0L, updatedAt = 110L))
        assertTrue(attachmentDao.insertAttachmentWithNoteRevision(att2, expectedNoteRevision = 1L, updatedAt = 120L))
        assertEquals(2L, noteDao.getById(noteId)!!.revision)
        assertEquals(2, attachmentDao.getByNoteId(noteId).size)

        // Incomplete attachment list during switchProtectionCas must fail atomically
        val cipher = byteArrayOf(77, 88, 99)
        assertFalse(
            noteDao.switchProtectionCas(
                noteId = noteId,
                targetProtected = true,
                plainContent = null,
                encryptedContent = cipher,
                expectedRevision = 2L,
                updatedAt = 130L,
                attachmentUpdates = listOf(
                    AttachmentProtectionUpdate(att1.id, "enc-storage-1", isEncrypted = true, sizeBytes = 2048L)
                )
            )
        )
        assertFalse(noteDao.getById(noteId)!!.isProtected)
        assertEquals(2L, noteDao.getById(noteId)!!.revision)

        // Full switch ordinary -> protected succeeds
        assertTrue(
            noteDao.switchProtectionCas(
                noteId = noteId,
                targetProtected = true,
                plainContent = null,
                encryptedContent = cipher,
                expectedRevision = 2L,
                updatedAt = 140L,
                attachmentUpdates = listOf(
                    AttachmentProtectionUpdate(att1.id, "enc-storage-1", isEncrypted = true, sizeBytes = 2048L),
                    AttachmentProtectionUpdate(att2.id, "enc-storage-2", isEncrypted = true, sizeBytes = 512L)
                )
            )
        )

        val protectedNote = noteDao.getById(noteId)!!
        assertTrue(protectedNote.isProtected)
        assertNull(protectedNote.plainContent)
        assertArrayEquals(cipher, protectedNote.encryptedContent)
        assertEquals(3L, protectedNote.revision)
        assertEquals(140L, protectedNote.updatedAt)
        val encryptedAttachments = attachmentDao.getByNoteId(noteId)
        assertTrue(encryptedAttachments.all { it.isEncrypted })
        assertEquals(setOf("enc-storage-1", "enc-storage-2"), encryptedAttachments.map { it.storageName }.toSet())

        // Delete one attachment with stale revision fails; with current revision succeeds
        assertFalse(attachmentDao.deleteAttachmentWithNoteRevision(att1.id, expectedNoteRevision = 2L, updatedAt = 150L))
        assertTrue(attachmentDao.deleteAttachmentWithNoteRevision(att1.id, expectedNoteRevision = 3L, updatedAt = 160L))
        assertEquals(4L, noteDao.getById(noteId)!!.revision)
        assertEquals(160L, noteDao.getById(noteId)!!.updatedAt)
        assertEquals(listOf(att2.id), attachmentDao.getByNoteId(noteId).map { it.id })

        // Switch back protected -> ordinary
        assertTrue(
            noteDao.switchProtectionCas(
                noteId = noteId,
                targetProtected = false,
                plainContent = "restored plain text",
                encryptedContent = null,
                expectedRevision = 4L,
                updatedAt = 170L,
                attachmentUpdates = listOf(
                    AttachmentProtectionUpdate(att2.id, "plain-storage-2-restored", isEncrypted = false, sizeBytes = 512L)
                )
            )
        )
        val restored = noteDao.getById(noteId)!!
        assertFalse(restored.isProtected)
        assertEquals("restored plain text", restored.plainContent)
        assertNull(restored.encryptedContent)
        assertEquals(5L, restored.revision)
        assertFalse(attachmentDao.getById(att2.id)!!.isEncrypted)
    }

    @Test
    fun searchMatchesTitlesAndOrdinaryBodiesWithLikeEscapingAndExcludesProtectedBodies() = runBlocking {
        val ordinaryPercentId = UUID.randomUUID()
        val ordinaryUnderscoreId = UUID.randomUUID()
        val ordinarySlashId = UUID.randomUUID()
        val protectedId = UUID.randomUUID()

        noteDao.insert(ordinaryNote(ordinaryPercentId, "Budget 100% done", "alpha", updatedAt = 400L))
        noteDao.insert(ordinaryNote(ordinaryUnderscoreId, "Normal", "snake_case token", updatedAt = 300L))
        noteDao.insert(ordinaryNote(ordinarySlashId, "Windows path", "C:\\temp\\notes", updatedAt = 200L))
        noteDao.insert(
            protectedNote(
                id = protectedId,
                title = "Vault 100% key",
                encryptedContent = "secret_hidden_marker_xyz".toByteArray(),
                updatedAt = 500L
            )
        )

        // "%" must match literal "%", not act as wildcard for all notes
        val percentHits = noteDao.search("%").map { it.id }
        assertEquals(listOf(protectedId, ordinaryPercentId), percentHits)

        // "_" must match literal "_", not any single character
        val underscoreHits = noteDao.search("_case").map { it.id }
        assertEquals(listOf(ordinaryUnderscoreId), underscoreHits)

        // "\" must match literal "\"
        val slashHits = noteDao.search("\\temp\\").map { it.id }
        assertEquals(listOf(ordinarySlashId), slashHits)

        // Protected payload bytes/text must never be matched by body search
        val secretHits = noteDao.search("secret_hidden_marker_xyz")
        assertTrue(secretHits.isEmpty())

        // Protected title IS searchable
        val protectedTitleHits = noteDao.search("Vault").map { it.id }
        assertEquals(listOf(protectedId), protectedTitleHits)

        // Empty query returns all notes sorted by updatedAt DESC, id ASC
        val allHits = noteDao.observeSearch("").first().map { it.id }
        assertEquals(listOf(protectedId, ordinaryPercentId, ordinaryUnderscoreId, ordinarySlashId), allHits)
    }

    private fun ordinaryNote(
        id: UUID,
        title: String,
        plainContent: String,
        categoryId: UUID? = null,
        updatedAt: Long,
        revision: Long = 0L
    ) = NoteEntity(
        id = id,
        title = title,
        plainContent = plainContent,
        encryptedContent = null,
        isProtected = false,
        categoryId = categoryId,
        isFavorite = false,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        revision = revision
    )

    private fun protectedNote(
        id: UUID,
        title: String,
        encryptedContent: ByteArray,
        categoryId: UUID? = null,
        updatedAt: Long,
        revision: Long = 0L
    ) = NoteEntity(
        id = id,
        title = title,
        plainContent = null,
        encryptedContent = encryptedContent,
        isProtected = true,
        categoryId = categoryId,
        isFavorite = false,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        revision = revision
    )

    private suspend fun assertIllegalArgument(block: suspend () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
