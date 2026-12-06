package com.sfedu.securenotes.data.repository

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.SortDirection
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomNoteRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: RoomNoteRepository
    private lateinit var useCases: OrdinaryNoteUseCases
    private var currentTime = 10_000L

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        repository = createRepository(db)
        useCases = OrdinaryNoteUseCases(
            noteRepository = repository,
            deleteOrdinaryNote = repository::deleteOrdinary
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun createReadUpdateMetadataSearchAndDeleteOrdinaryNote() = runBlocking {
        val categoryId = UUID.randomUUID()
        db.categoryDao().insert(CategoryEntity(categoryId, "Personal", 1_000L))

        val created = useCases.create(
            CreateNoteInput(
                title = "Shopping",
                markdown = "- Milk\n- Bread",
                categoryId = categoryId,
                isFavorite = false
            )
        )
        val noteId = (created as AppResult.Success).value

        val entity = db.noteDao().getById(noteId)!!
        assertFalse(entity.isProtected)
        assertEquals("- Milk\n- Bread", entity.plainContent)
        assertNull(entity.encryptedContent)
        assertEquals(0L, entity.revision)

        val snapshot = (useCases.loadBody(noteId) as AppResult.Success).value
        assertEquals("- Milk\n- Bread", snapshot.markdown)
        assertEquals(0L, snapshot.revision)

        assertEquals(
            AppResult.Success(1L),
            useCases.saveBody(noteId, "- Milk\n- Bread\n- Coffee", expectedRevision = 0L)
        )
        assertEquals(
            AppResult.Success(2L),
            useCases.renameNote(noteId, "Groceries", expectedRevision = 1L)
        )
        assertEquals(
            AppResult.Success(3L),
            useCases.setFavorite(noteId, true, expectedRevision = 2L)
        )
        assertEquals(
            AppResult.Success(4L),
            useCases.setCategory(noteId, null, expectedRevision = 3L)
        )

        val summary = useCases.observeSummaries().first().single()
        assertEquals("Groceries", summary.title)
        assertTrue(summary.isFavorite)
        assertNull(summary.categoryId)
        assertEquals(4L, summary.revision)
        assertEquals(
            "- Milk\n- Bread\n- Coffee",
            (useCases.loadBody(noteId) as AppResult.Success).value.markdown
        )

        val searchByBody = useCases.search("Coffee").first()
        assertEquals(listOf(noteId), searchByBody.map { it.id })

        assertEquals(AppResult.Success(Unit), useCases.deleteOrdinary(noteId))
        assertTrue(useCases.observeSummaries().first().isEmpty())
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), useCases.loadBody(noteId))
    }

    @Test
    fun concurrentSaveOrdinaryBodyAllowsSingleWinnerAndReportsConflict() = runBlocking {
        val noteId = (repository.createOrdinary(CreateNoteInput("Race", "initial")) as AppResult.Success).value

        val results = coroutineScope {
            listOf(
                async { repository.saveOrdinaryBody(noteId, "writer-A", expectedRevision = 0L) },
                async { repository.saveOrdinaryBody(noteId, "writer-B", expectedRevision = 0L) }
            ).awaitAll()
        }

        val successes = results.filterIsInstance<AppResult.Success<Long>>()
        val failures = results.filterIsInstance<AppResult.Failure>()
        assertEquals(1, successes.size)
        assertEquals(1L, successes.single().value)
        assertEquals(listOf(AppResult.Failure(AppFailure.CONFLICT)), failures)

        val snapshot = (repository.loadOrdinaryBody(noteId) as AppResult.Success).value
        assertEquals(1L, snapshot.revision)
        assertTrue(snapshot.markdown == "writer-A" || snapshot.markdown == "writer-B")

        // Stale metadata update after body save also returns CONFLICT
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            repository.renameNote(noteId, "Stale", expectedRevision = 0L)
        )
    }

    @Test
    fun protectedNoteRejectsOrdinaryBodyOperationsAndPreservesCiphertextOnMetadataUpdates() = runBlocking {
        val categoryId = UUID.randomUUID()
        db.categoryDao().insert(CategoryEntity(categoryId, "SecretCat", 500L))

        val protectedId = UUID.randomUUID()
        val cipher = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 10, 20, 30, 40)
        db.noteDao().insert(
            NoteEntity(
                id = protectedId,
                title = "Bank Account",
                plainContent = null,
                encryptedContent = cipher.copyOf(),
                isProtected = true,
                categoryId = null,
                isFavorite = false,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                revision = 0L
            )
        )

        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.loadOrdinaryBody(protectedId))
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.saveOrdinaryBody(protectedId, "tamper", expectedRevision = 0L)
        )
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteOrdinary(protectedId))

        assertEquals(AppResult.Success(1L), repository.renameNote(protectedId, "Bank Updated", 0L))
        assertEquals(AppResult.Success(2L), repository.setFavorite(protectedId, true, 1L))
        assertEquals(AppResult.Success(3L), repository.setCategory(protectedId, categoryId, 2L))

        val stored = db.noteDao().getById(protectedId)!!
        assertEquals("Bank Updated", stored.title)
        assertTrue(stored.isFavorite)
        assertEquals(categoryId, stored.categoryId)
        assertEquals(3L, stored.revision)
        assertNull(stored.plainContent)
        assertArrayEquals(cipher, stored.encryptedContent)
    }

    @Test
    fun missingCategoriesAndSqliteErrorsMapToTypedFailures() = runBlocking {
        val missingCategory = UUID.randomUUID()
        assertEquals(
            AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND),
            repository.createOrdinary(CreateNoteInput("Title", "Body", categoryId = missingCategory))
        )

        val noteId = (repository.createOrdinary(CreateNoteInput("Title", "Body")) as AppResult.Success).value
        assertEquals(
            AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND),
            repository.setCategory(noteId, missingCategory, expectedRevision = 0L)
        )
        assertEquals(
            AppResult.Failure(AppFailure.INVALID_INPUT),
            repository.saveOrdinaryBody(noteId, "Body", expectedRevision = -1L)
        )

        // Duplicate primary key triggers real SQLiteConstraintException -> STORAGE_FAILURE
        val duplicateIdRepo = RoomNoteRepository(
            noteDao = db.noteDao(),
            categoryDao = db.categoryDao(),
            transactionRunner = RoomTransactionRunner(db),
            clock = { ++currentTime },
            uuidGenerator = { noteId }
        )
        assertEquals(
            AppResult.Failure(AppFailure.STORAGE_FAILURE),
            duplicateIdRepo.createOrdinary(CreateNoteInput("Duplicate", "Body"))
        )

        // Read-only SQLite connection triggers real SQLiteException -> STORAGE_FAILURE
        db.openHelper.writableDatabase.execSQL("PRAGMA query_only = ON")
        assertEquals(
            AppResult.Failure(AppFailure.STORAGE_FAILURE),
            repository.saveOrdinaryBody(noteId, "Updated", expectedRevision = 0L)
        )
    }

    @Test
    fun ordinaryNotesPersistAcrossDatabaseReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "sn18-reopen-test-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(dbName)
        try {
            val firstDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            val firstRepo = createRepository(firstDb)
            val categoryId = UUID.randomUUID()
            firstDb.categoryDao().insert(CategoryEntity(categoryId, "Journal", 1_000L))

            val noteId = (firstRepo.createOrdinary(
                CreateNoteInput(
                    title = "Day 1",
                    markdown = "Persisted text",
                    categoryId = categoryId,
                    isFavorite = false
                )
            ) as AppResult.Success).value
            assertEquals(AppResult.Success(1L), firstRepo.saveOrdinaryBody(noteId, "Persisted v2", 0L))
            assertEquals(AppResult.Success(2L), firstRepo.renameNote(noteId, "Day 1 Edited", 1L))
            assertEquals(AppResult.Success(3L), firstRepo.setFavorite(noteId, true, 2L))
            firstDb.close()

            val reopenedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            try {
                val reopenedRepo = createRepository(reopenedDb)
                val summaries = reopenedRepo.observeSummaries().first()
                assertEquals(1, summaries.size)
                val summary = summaries.single()
                assertEquals(noteId, summary.id)
                assertEquals("Day 1 Edited", summary.title)
                assertTrue(summary.isFavorite)
                assertEquals(categoryId, summary.categoryId)
                assertEquals(3L, summary.revision)

                val body = (reopenedRepo.loadOrdinaryBody(noteId) as AppResult.Success).value
                assertEquals("Persisted v2", body.markdown)
                assertEquals(3L, body.revision)

                assertEquals(AppResult.Success(Unit), reopenedRepo.deleteOrdinary(noteId))
            } finally {
                reopenedDb.close()
            }

            val thirdDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            try {
                val thirdRepo = createRepository(thirdDb)
                assertTrue(thirdRepo.observeSummaries().first().isEmpty())
            } finally {
                thirdDb.close()
            }
        } finally {
            deleteDatabaseFiles(dbFile)
        }
    }

    @Test
    fun filteringByCategoryFavoritesAndSortingBothDirectionsWorkInRoom() = runBlocking {
        val catWork = UUID.randomUUID()
        val catPersonal = UUID.randomUUID()
        db.categoryDao().insert(CategoryEntity(catWork, "Work", 10L))
        db.categoryDao().insert(CategoryEntity(catPersonal, "Personal", 20L))

        val idLow = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val idMid = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val idHigh = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")

        db.noteDao().insert(
            NoteEntity(
                id = idLow,
                title = "Alpha",
                plainContent = "project alpha",
                encryptedContent = null,
                isProtected = false,
                categoryId = catWork,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 200L,
                revision = 0L
            )
        )
        db.noteDao().insert(
            NoteEntity(
                id = idHigh,
                title = "charlie",
                plainContent = null,
                encryptedContent = byteArrayOf(1, 2, 3),
                isProtected = true,
                categoryId = catWork,
                isFavorite = true,
                createdAt = 100L,
                updatedAt = 200L,
                revision = 0L
            )
        )
        db.noteDao().insert(
            NoteEntity(
                id = idMid,
                title = "bravo",
                plainContent = "project bravo",
                encryptedContent = null,
                isProtected = false,
                categoryId = catPersonal,
                isFavorite = true,
                createdAt = 100L,
                updatedAt = 300L,
                revision = 0L
            )
        )

        // Filter by category and favorites
        assertEquals(listOf(idLow, idHigh), useCases.observeByCategory(catWork).first().map { it.id })
        assertEquals(listOf(idMid, idHigh), useCases.observeFavorites().first().map { it.id })
        assertEquals(
            listOf(idHigh),
            useCases.observeSummaries(NoteFilter(categoryId = catWork, favoritesOnly = true))
                .first().map { it.id }
        )

        // Sort UPDATED_AT DESC / ASC
        assertEquals(
            listOf(idMid, idLow, idHigh),
            useCases.observeSummaries(NoteSortOrder(NoteSortField.UPDATED_AT, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idLow, idHigh, idMid),
            useCases.observeSummaries(NoteSortOrder(NoteSortField.UPDATED_AT, SortDirection.ASCENDING))
                .first().map { it.id }
        )

        // Sort TITLE ASC / DESC (case-insensitive)
        assertEquals(
            listOf(idLow, idMid, idHigh),
            useCases.observeSummaries(NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idHigh, idMid, idLow),
            useCases.observeSummaries(NoteSortOrder(NoteSortField.TITLE, SortDirection.DESCENDING))
                .first().map { it.id }
        )

        // Sort FAVORITE DESC / ASC
        assertEquals(
            listOf(idMid, idHigh, idLow),
            useCases.observeSummaries(NoteSortOrder(NoteSortField.FAVORITE, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idLow, idMid, idHigh),
            useCases.observeSummaries(NoteSortOrder(NoteSortField.FAVORITE, SortDirection.ASCENDING))
                .first().map { it.id }
        )

        // Search combined with category filter and title descending sort
        assertEquals(
            listOf(idMid, idLow),
            useCases.search("project", NoteSortOrder(NoteSortField.TITLE, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idLow),
            useCases.search(
                query = "project",
                filter = NoteFilter(categoryId = catWork),
                sortOrder = NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING)
            ).first().map { it.id }
        )
    }

    private fun createRepository(database: AppDatabase): RoomNoteRepository =
        RoomNoteRepository(
            noteDao = database.noteDao(),
            categoryDao = database.categoryDao(),
            transactionRunner = RoomTransactionRunner(database),
            clock = { ++currentTime }
        )

    private fun deleteDatabaseFiles(dbFile: File) {
        dbFile.delete()
        File("${dbFile.path}-wal").delete()
        File("${dbFile.path}-shm").delete()
    }
}
