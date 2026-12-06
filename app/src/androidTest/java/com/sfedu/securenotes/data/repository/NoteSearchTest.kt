package com.sfedu.securenotes.data.repository

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.SortDirection
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import com.sfedu.securenotes.domain.usecase.SearchNotesUseCase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class NoteSearchTest {

    private lateinit var db: AppDatabase
    private lateinit var noteDao: NoteDao
    private lateinit var repository: RoomNoteRepository
    private lateinit var searchNotesUseCase: SearchNotesUseCase
    private lateinit var ordinaryNoteUseCases: OrdinaryNoteUseCases
    private var currentTime = 1_000L

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        noteDao = db.noteDao()
        repository = RoomNoteRepository(
            noteDao = noteDao,
            categoryDao = db.categoryDao(),
            transactionRunner = RoomTransactionRunner(db),
            clock = { ++currentTime }
        )
        searchNotesUseCase = SearchNotesUseCase(repository)
        ordinaryNoteUseCases = OrdinaryNoteUseCases(
            noteRepository = repository,
            deleteOrdinaryNote = repository::deleteOrdinary
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun searchFindsOrdinaryAndProtectedTitlesAndOrdinaryBodiesOnly() = runBlocking {
        val ordinaryTitleId = (ordinaryNoteUseCases.create(
            CreateNoteInput(title = "Quarterly Report", markdown = "Numbers only")
        ) as AppResult.Success).value

        val ordinaryBodyId = (ordinaryNoteUseCases.create(
            CreateNoteInput(title = "Scratchpad", markdown = "Prepare quarterly summary")
        ) as AppResult.Success).value

        val protectedTitleId = UUID.randomUUID()
        noteDao.insert(
            protectedNote(
                id = protectedTitleId,
                title = "Quarterly Vault",
                encryptedContent = "irrelevant_blob_payload".toByteArray(Charsets.UTF_8),
                updatedAt = 50_000L
            )
        )

        val protectedBodyOnlyId = UUID.randomUUID()
        noteDao.insert(
            protectedNote(
                id = protectedBodyOnlyId,
                title = "Hidden Note",
                encryptedContent = "quarterly secret inside encryptedContent".toByteArray(Charsets.UTF_8),
                updatedAt = 60_000L
            )
        )

        // ASCII case-insensitive match via SQLite LIKE
        val results = searchNotesUseCase("QUARTERLY").first()
        assertEquals(
            listOf(protectedTitleId, ordinaryBodyId, ordinaryTitleId),
            results.map { it.id }
        )
        assertFalse(results.any { it.id == protectedBodyOnlyId })

        // DAO suspend search matches the exact same set and never returns protected-body-only note
        val daoResults = noteDao.search("quarterly")
        assertEquals(
            listOf(protectedTitleId, ordinaryBodyId, ordinaryTitleId),
            daoResults.map { it.id }
        )
        assertTrue(noteDao.search("encryptedContent").isEmpty())
    }

    @Test
    fun likeSpecialCharactersAndCombinationsMatchLiterallyInSqlite() = runBlocking {
        val percentId = UUID.randomUUID()
        val underscoreId = UUID.randomUUID()
        val backslashId = UUID.randomUUID()
        val comboId = UUID.randomUUID()
        val decoyId = UUID.randomUUID()

        noteDao.insert(ordinaryNote(percentId, "Target 100%", "plain", updatedAt = 100L))
        noteDao.insert(ordinaryNote(underscoreId, "Name", "snake_case_var", updatedAt = 200L))
        noteDao.insert(ordinaryNote(backslashId, "Windows", "C:\\Users\\note", updatedAt = 300L))
        noteDao.insert(ordinaryNote(comboId, "Escaped \\%_ token", "body \\%_ end", updatedAt = 400L))
        noteDao.insert(ordinaryNote(decoyId, "Target 1000", "snakexcasexvar C:Usersnote", updatedAt = 500L))

        assertEquals(listOf(comboId, percentId), searchNotesUseCase("%").first().map { it.id })
        assertEquals(listOf(comboId, underscoreId), searchNotesUseCase("_").first().map { it.id })
        assertEquals(listOf(comboId, backslashId), searchNotesUseCase("\\").first().map { it.id })
        assertEquals(listOf(comboId), searchNotesUseCase("\\%_").first().map { it.id })
        assertEquals(listOf(underscoreId), searchNotesUseCase("_case_").first().map { it.id })
        assertEquals(listOf(backslashId), searchNotesUseCase("\\Users\\").first().map { it.id })
    }

    @Test
    fun cyrillicCaseInsensitivityWhitespaceOnlyEmptyAndLongQueriesWorkInRoom() = runBlocking {
        val cyrillicOrdinaryTitleId = UUID.randomUUID()
        val cyrillicOrdinaryBodyId = UUID.randomUUID()
        val cyrillicProtectedTitleId = UUID.randomUUID()
        val cyrillicProtectedBodyOnlyId = UUID.randomUUID()
        val tripleSpaceOrdinaryId = UUID.randomUUID()
        val singleSpaceOrdinaryId = UUID.randomUUID()
        val protectedSpaceBlobId = UUID.randomUUID()

        noteDao.insert(ordinaryNote(cyrillicOrdinaryTitleId, "Заметка о Бюджете", "текст", updatedAt = 100L))
        noteDao.insert(ordinaryNote(cyrillicOrdinaryBodyId, "Список", "Ёжик в тумане", updatedAt = 200L))
        noteDao.insert(
            protectedNote(
                id = cyrillicProtectedTitleId,
                title = "ЗАМЕТКА Секрет",
                encryptedContent = "скрыто".toByteArray(Charsets.UTF_8),
                updatedAt = 300L
            )
        )
        noteDao.insert(
            protectedNote(
                id = cyrillicProtectedBodyOnlyId,
                title = "Без совпадения",
                encryptedContent = "Заметка ёжик внутри шифртекста".toByteArray(Charsets.UTF_8),
                updatedAt = 400L
            )
        )
        noteDao.insert(ordinaryNote(tripleSpaceOrdinaryId, "Tabs   Spaces", "text", updatedAt = 500L))
        noteDao.insert(ordinaryNote(singleSpaceOrdinaryId, "Single Space", "one two", updatedAt = 600L))
        noteDao.insert(
            protectedNote(
                id = protectedSpaceBlobId,
                title = "Compact",
                encryptedContent = "   triple spaces inside cipher   ".toByteArray(Charsets.UTF_8),
                updatedAt = 700L
            )
        )

        // Cyrillic case-insensitive search finds ordinary & protected titles and ordinary bodies only
        assertEquals(
            listOf(cyrillicProtectedTitleId, cyrillicOrdinaryTitleId),
            searchNotesUseCase("заметка").first().map { it.id }
        )
        assertEquals(
            listOf(cyrillicOrdinaryBodyId),
            searchNotesUseCase("ёжик").first().map { it.id }
        )

        // Empty query returns all 7 notes ordered by updatedAt DESC, id ASC
        assertEquals(7, searchNotesUseCase("").first().size)

        // Whitespace-only query ("   ") is NOT trimmed; matches literal three spaces in title/ordinary body only
        assertEquals(
            listOf(tripleSpaceOrdinaryId),
            searchNotesUseCase("   ").first().map { it.id }
        )

        // Long queries exceeding SQLite LIKE pattern length do not throw SQLiteException
        val longToken = "z".repeat(45_000)
        val longOrdinaryId = UUID.randomUUID()
        noteDao.insert(ordinaryNote(longOrdinaryId, "Long", "head_${longToken}_tail", updatedAt = 800L))
        assertEquals(listOf(longOrdinaryId), searchNotesUseCase(longToken).first().map { it.id })
        assertTrue(searchNotesUseCase("\\".repeat(30_000)).first().isEmpty())
    }

    @Test
    fun searchSupportsDefaultAndCustomSortingAndFiltersAndUpdatesReactively() = runBlocking {
        val catWork = UUID.randomUUID()
        val catPersonal = UUID.randomUUID()
        db.categoryDao().insert(CategoryEntity(catWork, "Work", 1L))
        db.categoryDao().insert(CategoryEntity(catPersonal, "Personal", 2L))

        val idLow = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val idMid = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val idHigh = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")

        noteDao.insert(
            ordinaryNote(
                id = idHigh,
                title = "charlie tag",
                plainContent = "a",
                categoryId = catWork,
                isFavorite = true,
                updatedAt = 200L
            )
        )
        noteDao.insert(
            ordinaryNote(
                id = idLow,
                title = "Alpha tag",
                plainContent = "b",
                categoryId = catWork,
                isFavorite = false,
                updatedAt = 200L
            )
        )
        noteDao.insert(
            protectedNote(
                id = idMid,
                title = "bravo tag",
                encryptedContent = byteArrayOf(7, 8, 9),
                categoryId = catPersonal,
                isFavorite = true,
                updatedAt = 300L
            )
        )

        // Default sort: updatedAt DESC, id ASC
        assertEquals(
            listOf(idMid, idLow, idHigh),
            searchNotesUseCase("tag").first().map { it.id }
        )

        // Sort by TITLE ASC & DESC
        assertEquals(
            listOf(idLow, idMid, idHigh),
            searchNotesUseCase("tag", NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idHigh, idMid, idLow),
            searchNotesUseCase("tag", NoteSortOrder(NoteSortField.TITLE, SortDirection.DESCENDING))
                .first().map { it.id }
        )

        // Sort by FAVORITE DESC & UPDATED_AT ASC
        assertEquals(
            listOf(idMid, idHigh, idLow),
            searchNotesUseCase("tag", NoteSortOrder(NoteSortField.FAVORITE, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idLow, idHigh, idMid),
            searchNotesUseCase("tag", NoteSortOrder(NoteSortField.UPDATED_AT, SortDirection.ASCENDING))
                .first().map { it.id }
        )

        // Filter by category and favoritesOnly
        assertEquals(
            listOf(idHigh),
            searchNotesUseCase(
                query = "tag",
                filter = NoteFilter(categoryId = catWork, favoritesOnly = true)
            ).first().map { it.id }
        )

        // Reactive update on rename
        assertEquals(AppResult.Success(1L), ordinaryNoteUseCases.renameNote(idLow, "Alpha updated", expectedRevision = 0L))
        assertEquals(
            listOf(idMid, idHigh),
            searchNotesUseCase("tag").first().map { it.id }
        )
    }

    @Test
    fun databaseSchemaContainsNoFtsTablesOrVirtualSearchIndexes() {
        val sqliteDb = db.openHelper.readableDatabase
        val objects = mutableListOf<Pair<String, String>>()
        sqliteDb.query("SELECT type, name, sql FROM sqlite_master").use { cursor ->
            while (cursor.moveToNext()) {
                val type = cursor.getString(0) ?: ""
                val name = cursor.getString(1) ?: ""
                val sql = cursor.getString(2) ?: ""
                objects += name to "$type $sql"
            }
        }

        assertFalse(objects.any { (name, def) ->
            name.contains("fts", ignoreCase = true) || def.contains("fts", ignoreCase = true)
        })
        val tables = objects.filter { it.second.startsWith("table ") }.map { it.first }.toSet()
        assertTrue(tables.containsAll(setOf("categories", "notes", "attachments")))
    }

    private fun ordinaryNote(
        id: UUID,
        title: String,
        plainContent: String,
        categoryId: UUID? = null,
        isFavorite: Boolean = false,
        updatedAt: Long
    ) = NoteEntity(
        id = id,
        title = title,
        plainContent = plainContent,
        encryptedContent = null,
        isProtected = false,
        categoryId = categoryId,
        isFavorite = isFavorite,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        revision = 0L
    )

    private fun protectedNote(
        id: UUID,
        title: String,
        encryptedContent: ByteArray,
        categoryId: UUID? = null,
        isFavorite: Boolean = false,
        updatedAt: Long
    ) = NoteEntity(
        id = id,
        title = title,
        plainContent = null,
        encryptedContent = encryptedContent,
        isProtected = true,
        categoryId = categoryId,
        isFavorite = isFavorite,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        revision = 0L
    )
}
