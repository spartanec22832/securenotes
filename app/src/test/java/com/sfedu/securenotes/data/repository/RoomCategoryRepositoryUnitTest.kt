package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CategorySummary
import com.sfedu.securenotes.domain.usecase.CategoryUseCases
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.UUID

class RoomCategoryRepositoryUnitTest {

    private lateinit var categoryDao: FakeCategoryDao
    private lateinit var repository: RoomCategoryRepository
    private lateinit var useCases: CategoryUseCases
    private var currentTime = 1_000L

    @Before
    fun setUp() {
        categoryDao = FakeCategoryDao()
        val mutex = Mutex()
        repository = RoomCategoryRepository(
            categoryDao = categoryDao,
            transactionRunner = object : TransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                    mutex.withLock { block() }
            },
            clock = { ++currentTime }
        )
        useCases = CategoryUseCases(categoryRepository = repository)
    }

    @Test
    fun createObserveSortedAndRenameTrimWhitespace() = runBlocking {
        val workId = (useCases.create("  Work  ") as AppResult.Success).value
        val alphaId = (useCases.create("alpha") as AppResult.Success).value
        val betaId = (useCases.create("\tBeta\n") as AppResult.Success).value

        val ordered = useCases.observeCategories().first()
        assertEquals(
            listOf(
                CategorySummary(alphaId, "alpha"),
                CategorySummary(betaId, "Beta"),
                CategorySummary(workId, "Work")
            ),
            ordered
        )

        assertEquals(AppResult.Success(Unit), useCases.rename(workId, "  Archive  "))
        val afterRename = useCases.observeCategories().first()
        assertEquals(
            listOf(
                CategorySummary(alphaId, "alpha"),
                CategorySummary(workId, "Archive"),
                CategorySummary(betaId, "Beta")
            ),
            afterRename
        )
    }

    @Test
    fun blankNamesAndMissingCategoryReturnTypedFailures() = runBlocking {
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), useCases.create(""))
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), useCases.create("   \t\n "))

        val missingId = UUID.randomUUID()
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), useCases.rename(missingId, "   "))
        assertEquals(AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND), useCases.rename(missingId, "Valid"))
        assertEquals(AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND), useCases.delete(missingId))
        assertTrue(useCases.observeCategories().first().isEmpty())
    }

    @Test
    fun deleteDetachesOrdinaryAndProtectedNotesAndBumpsRevisionsAndUpdatedAt() = runBlocking {
        val targetCatId = (useCases.create("Projects") as AppResult.Success).value
        val otherCatId = (useCases.create("Keep") as AppResult.Success).value

        val ordinaryId = UUID.randomUUID()
        val protectedId = UUID.randomUUID()
        val untouchedId = UUID.randomUUID()
        val cipher = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 2, 3)

        categoryDao.notes[ordinaryId] = NoteEntity(
            id = ordinaryId,
            title = "Ordinary",
            plainContent = "body",
            encryptedContent = null,
            isProtected = false,
            categoryId = targetCatId,
            isFavorite = false,
            createdAt = 100L,
            updatedAt = 200L,
            revision = 3L
        )
        categoryDao.notes[protectedId] = NoteEntity(
            id = protectedId,
            title = "Protected",
            plainContent = null,
            encryptedContent = cipher.copyOf(),
            isProtected = true,
            categoryId = targetCatId,
            isFavorite = true,
            createdAt = 100L,
            updatedAt = 250L,
            revision = 5L
        )
        categoryDao.notes[untouchedId] = NoteEntity(
            id = untouchedId,
            title = "Other",
            plainContent = "keep",
            encryptedContent = null,
            isProtected = false,
            categoryId = otherCatId,
            isFavorite = false,
            createdAt = 100L,
            updatedAt = 300L,
            revision = 9L
        )

        val deleteTimeBefore = currentTime
        assertEquals(AppResult.Success(Unit), useCases.delete(targetCatId))
        val expectedUpdatedAt = deleteTimeBefore + 1L

        val detachedOrdinary = categoryDao.notes.getValue(ordinaryId)
        assertNull(detachedOrdinary.categoryId)
        assertEquals(4L, detachedOrdinary.revision)
        assertEquals(expectedUpdatedAt, detachedOrdinary.updatedAt)

        val detachedProtected = categoryDao.notes.getValue(protectedId)
        assertNull(detachedProtected.categoryId)
        assertEquals(6L, detachedProtected.revision)
        assertEquals(expectedUpdatedAt, detachedProtected.updatedAt)
        assertNull(detachedProtected.plainContent)
        assertArrayEquals(cipher, detachedProtected.encryptedContent)

        val untouched = categoryDao.notes.getValue(untouchedId)
        assertEquals(otherCatId, untouched.categoryId)
        assertEquals(9L, untouched.revision)
        assertEquals(300L, untouched.updatedAt)

        assertEquals(listOf(CategorySummary(otherCatId, "Keep")), useCases.observeCategories().first())
    }

    @Test
    fun exceptionsMapToTypedFailuresAndCancellationIsRethrown() = runBlocking {
        categoryDao.forcedError = IllegalArgumentException("bad name")
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), repository.create("Valid"))

        categoryDao.forcedError = IOException("io")
        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), repository.rename(UUID.randomUUID(), "Valid"))

        categoryDao.forcedError = IllegalStateException("bug")
        assertEquals(AppResult.Failure(AppFailure.INTERNAL_ERROR), repository.delete(UUID.randomUUID()))

        categoryDao.forcedError = CancellationException("cancelled")
        var caught = false
        try {
            repository.delete(UUID.randomUUID())
        } catch (_: CancellationException) {
            caught = true
        }
        assertTrue(caught)
    }

    private class FakeCategoryDao : CategoryDao {
        private val categories = linkedMapOf<UUID, CategoryEntity>()
        private val state = MutableStateFlow<List<CategoryEntity>>(emptyList())
        val notes = linkedMapOf<UUID, NoteEntity>()
        var forcedError: Throwable? = null

        private fun checkError() {
            val err = forcedError
            if (err != null) {
                forcedError = null
                throw err
            }
        }

        private fun sortedCategories(items: Collection<CategoryEntity>): List<CategoryEntity> =
            items.sortedWith(
                compareBy<CategoryEntity, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.createdAt }
                    .thenBy { it.id.toString() }
            )

        private fun notifyChanged() {
            state.value = categories.values.toList()
        }

        override suspend fun insertCategoryRow(category: CategoryEntity) {
            checkError()
            categories[category.id] = category
            notifyChanged()
        }

        override fun observeAll(): Flow<List<CategoryEntity>> =
            state.map { sortedCategories(it) }

        override suspend fun getAll(): List<CategoryEntity> = sortedCategories(categories.values)

        override suspend fun getById(id: UUID): CategoryEntity? = categories[id]

        override suspend fun exists(id: UUID): Boolean = categories.containsKey(id)

        override suspend fun renameCategoryRow(id: UUID, name: String): Int {
            checkError()
            val existing = categories[id] ?: return 0
            categories[id] = existing.copy(name = name)
            notifyChanged()
            return 1
        }

        override suspend fun clearNotesCategoryAndBumpRevision(categoryId: UUID, updatedAt: Long): Int {
            checkError()
            var count = 0
            for ((noteId, note) in notes) {
                if (note.categoryId == categoryId) {
                    notes[noteId] = note.copy(
                        categoryId = null,
                        revision = note.revision + 1L,
                        updatedAt = updatedAt
                    )
                    count++
                }
            }
            return count
        }

        override suspend fun deleteCategoryRow(categoryId: UUID): Int {
            checkError()
            return if (categories.remove(categoryId) != null) {
                notifyChanged()
                1
            } else {
                0
            }
        }
    }
}
