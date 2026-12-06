package com.sfedu.securenotes.data.repository

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CategorySummary
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.usecase.CategoryUseCases
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomCategoryRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: RoomCategoryRepository
    private lateinit var useCases: CategoryUseCases
    private lateinit var noteRepository: RoomNoteRepository
    private var currentTime = 20_000L

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        repository = createCategoryRepository(db)
        useCases = CategoryUseCases(categoryRepository = repository)
        noteRepository = RoomNoteRepository(
            noteDao = db.noteDao(),
            categoryDao = db.categoryDao(),
            transactionRunner = RoomTransactionRunner(db),
            clock = { ++currentTime }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun createObserveCaseInsensitiveAndRenameTrimWhitespace() = runBlocking {
        val workId = (useCases.create("  Work  ") as AppResult.Success).value
        val alphaId = (useCases.create("alpha") as AppResult.Success).value
        val betaId = (useCases.create(" Beta ") as AppResult.Success).value

        assertEquals(
            listOf(
                CategorySummary(alphaId, "alpha"),
                CategorySummary(betaId, "Beta"),
                CategorySummary(workId, "Work")
            ),
            useCases.observeCategories().first()
        )

        assertEquals(AppResult.Success(Unit), useCases.rename(workId, "  Archive  "))
        assertEquals(
            listOf(
                CategorySummary(alphaId, "alpha"),
                CategorySummary(workId, "Archive"),
                CategorySummary(betaId, "Beta")
            ),
            useCases.observeCategories().first()
        )
    }

    @Test
    fun blankNamesMissingCategoriesAndSqliteErrorsReturnTypedFailures() = runBlocking {
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), useCases.create("   "))

        val missingId = UUID.randomUUID()
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), useCases.rename(missingId, "\t\n"))
        assertEquals(AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND), useCases.rename(missingId, "Valid"))
        assertEquals(AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND), useCases.delete(missingId))

        val existingId = (useCases.create("Finance") as AppResult.Success).value
        val duplicateIdRepo = RoomCategoryRepository(
            categoryDao = db.categoryDao(),
            transactionRunner = RoomTransactionRunner(db),
            clock = { ++currentTime },
            uuidGenerator = { existingId }
        )
        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), duplicateIdRepo.create("Duplicate"))

        db.openHelper.writableDatabase.execSQL("PRAGMA query_only = ON")
        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), useCases.rename(existingId, "Blocked"))
    }

    @Test
    fun deleteDetachesOrdinaryAndProtectedNotesAndBumpsRevisionsTransactionally() = runBlocking {
        val deletedCatId = (useCases.create("Temp") as AppResult.Success).value
        val keptCatId = (useCases.create("Keep") as AppResult.Success).value

        val ordinaryId = (noteRepository.createOrdinary(
            CreateNoteInput("Ordinary", "text", categoryId = deletedCatId)
        ) as AppResult.Success).value
        val otherNoteId = (noteRepository.createOrdinary(
            CreateNoteInput("Kept", "body", categoryId = keptCatId)
        ) as AppResult.Success).value

        val protectedId = UUID.randomUUID()
        val cipher = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 7, 8, 9, 10)
        db.noteDao().insert(
            NoteEntity(
                id = protectedId,
                title = "Secret",
                plainContent = null,
                encryptedContent = cipher.copyOf(),
                isProtected = true,
                categoryId = deletedCatId,
                isFavorite = true,
                createdAt = 100L,
                updatedAt = 200L,
                revision = 2L
            )
        )

        val timeBeforeDelete = currentTime
        assertEquals(AppResult.Success(Unit), useCases.delete(deletedCatId))
        val expectedUpdatedAt = timeBeforeDelete + 1L

        val detachedOrdinary = db.noteDao().getById(ordinaryId)!!
        assertNull(detachedOrdinary.categoryId)
        assertEquals(1L, detachedOrdinary.revision)
        assertEquals(expectedUpdatedAt, detachedOrdinary.updatedAt)

        val detachedProtected = db.noteDao().getById(protectedId)!!
        assertNull(detachedProtected.categoryId)
        assertEquals(3L, detachedProtected.revision)
        assertEquals(expectedUpdatedAt, detachedProtected.updatedAt)
        assertNull(detachedProtected.plainContent)
        assertArrayEquals(cipher, detachedProtected.encryptedContent)

        val untouchedNote = db.noteDao().getById(otherNoteId)!!
        assertEquals(keptCatId, untouchedNote.categoryId)
        assertEquals(0L, untouchedNote.revision)

        assertEquals(listOf(CategorySummary(keptCatId, "Keep")), useCases.observeCategories().first())
    }

    @Test
    fun categoriesPersistAcrossDatabaseReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "sn19-cat-reopen-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(dbName)
        try {
            val firstDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            val firstRepo = createCategoryRepository(firstDb)
            val catId = (firstRepo.create("Reading") as AppResult.Success).value
            assertEquals(AppResult.Success(Unit), firstRepo.rename(catId, "Books"))
            firstDb.close()

            val reopenedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            try {
                val reopenedRepo = createCategoryRepository(reopenedDb)
                assertEquals(
                    listOf(CategorySummary(catId, "Books")),
                    reopenedRepo.observeCategories().first()
                )
            } finally {
                reopenedDb.close()
            }
        } finally {
            dbFile.delete()
            File("${dbFile.path}-wal").delete()
            File("${dbFile.path}-shm").delete()
        }
    }

    private fun createCategoryRepository(database: AppDatabase): RoomCategoryRepository =
        RoomCategoryRepository(
            categoryDao = database.categoryDao(),
            transactionRunner = RoomTransactionRunner(database),
            clock = { ++currentTime }
        )
}
