package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.NoteSearchCandidate
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.SortDirection
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.UUID

class RoomNoteRepositoryUnitTest {

    private lateinit var noteDao: FakeNoteDao
    private lateinit var categoryDao: FakeCategoryDao
    private lateinit var repository: RoomNoteRepository
    private lateinit var useCases: OrdinaryNoteUseCases
    private var currentTime = 1_000L

    @Before
    fun setUp() {
        noteDao = FakeNoteDao()
        categoryDao = FakeCategoryDao()
        val mutex = Mutex()
        repository = RoomNoteRepository(
            noteDao = noteDao,
            categoryDao = categoryDao,
            transactionRunner = object : TransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                    mutex.withLock { block() }
            },
            clock = { ++currentTime }
        )
        useCases = OrdinaryNoteUseCases(
            noteRepository = repository,
            deleteOrdinaryNote = repository::deleteOrdinary
        )
    }

    @Test
    fun ordinaryNoteCrudLifecycleWorksThroughRepositoryAndUseCases() = runBlocking {
        val catId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catId, "Work", 500L))

        val createResult = useCases.create(
            CreateNoteInput(
                title = "Initial title",
                markdown = "Initial body",
                categoryId = catId,
                isFavorite = false
            )
        )
        val noteId = (createResult as AppResult.Success).value

        val loaded = (useCases.loadBody(noteId) as AppResult.Success).value
        assertEquals(NoteBodySnapshot(noteId, "Initial body", 0L), loaded)

        val savedRev = (useCases.saveBody(noteId, "Updated body", expectedRevision = 0L) as AppResult.Success).value
        assertEquals(1L, savedRev)

        val renamedRev = (useCases.renameNote(noteId, "Renamed title", expectedRevision = 1L) as AppResult.Success).value
        assertEquals(2L, renamedRev)

        val favRev = (useCases.setFavorite(noteId, true, expectedRevision = 2L) as AppResult.Success).value
        assertEquals(3L, favRev)

        val detachedRev = (useCases.setCategory(noteId, null, expectedRevision = 3L) as AppResult.Success).value
        assertEquals(4L, detachedRev)

        val summaries = useCases.observeSummaries().first()
        assertEquals(1, summaries.size)
        val summary = summaries.single()
        assertEquals("Renamed title", summary.title)
        assertTrue(summary.isFavorite)
        assertNull(summary.categoryId)
        assertEquals(4L, summary.revision)
        assertEquals("Updated body", (useCases.loadBody(noteId) as AppResult.Success).value.markdown)

        val searchHits = useCases.search("Updated").first()
        assertEquals(listOf(noteId), searchHits.map { it.id })

        val deleted = useCases.deleteOrdinary(noteId)
        assertEquals(AppResult.Success(Unit), deleted)
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), useCases.loadBody(noteId))
        assertTrue(useCases.observeSummaries().first().isEmpty())
    }

    @Test
    fun staleRevisionsReturnConflictWithoutOverwritingNewerChanges() = runBlocking {
        val noteId = (repository.createOrdinary(CreateNoteInput("Title", "v0")) as AppResult.Success).value

        assertEquals(
            AppResult.Success(1L),
            repository.saveOrdinaryBody(noteId, "v1", expectedRevision = 0L)
        )

        // Stale body save
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            repository.saveOrdinaryBody(noteId, "stale-v1", expectedRevision = 0L)
        )
        assertEquals("v1", (repository.loadOrdinaryBody(noteId) as AppResult.Success).value.markdown)

        // Stale metadata updates
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            repository.renameNote(noteId, "Stale title", expectedRevision = 0L)
        )
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            repository.setFavorite(noteId, true, expectedRevision = 0L)
        )
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            repository.setCategory(noteId, null, expectedRevision = 0L)
        )

        val summary = repository.observeSummaries().first().single()
        assertEquals("Title", summary.title)
        assertFalse(summary.isFavorite)
        assertEquals(1L, summary.revision)
    }

    @Test
    fun protectedNoteRejectsBodyReadBodyWriteAndOrdinaryDeleteButAllowsOpenMetadataUpdates() = runBlocking {
        val protectedId = UUID.randomUUID()
        val cipher = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 42, 43)
        noteDao.insert(
            NoteEntity(
                id = protectedId,
                title = "Secret Title",
                plainContent = null,
                encryptedContent = cipher.copyOf(),
                isProtected = true,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 100L,
                revision = 0L
            )
        )

        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.loadOrdinaryBody(protectedId))
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.saveOrdinaryBody(protectedId, "overwrite", expectedRevision = 0L)
        )
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteOrdinary(protectedId))

        // Open metadata updates succeed and preserve ciphertext byte-for-byte
        val catId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catId, "Vault", 10L))

        assertEquals(AppResult.Success(1L), repository.renameNote(protectedId, "Updated Secret Title", 0L))
        assertEquals(AppResult.Success(2L), repository.setFavorite(protectedId, true, 1L))
        assertEquals(AppResult.Success(3L), repository.setCategory(protectedId, catId, 2L))

        val stored = noteDao.getById(protectedId)!!
        assertEquals("Updated Secret Title", stored.title)
        assertTrue(stored.isFavorite)
        assertEquals(catId, stored.categoryId)
        assertEquals(3L, stored.revision)
        assertNull(stored.plainContent)
        assertArrayEquals(cipher, stored.encryptedContent)
    }

    @Test
    fun missingNotesMissingCategoriesAndNegativeRevisionsReturnTypedFailures() = runBlocking {
        val missingId = UUID.randomUUID()
        val missingCategoryId = UUID.randomUUID()

        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), repository.loadOrdinaryBody(missingId))
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), repository.saveOrdinaryBody(missingId, "x", 0L))
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), repository.renameNote(missingId, "x", 0L))
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), repository.setFavorite(missingId, true, 0L))
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), repository.setCategory(missingId, null, 0L))
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), repository.deleteOrdinary(missingId))

        assertEquals(
            AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND),
            repository.createOrdinary(CreateNoteInput("T", "B", categoryId = missingCategoryId))
        )

        val noteId = (repository.createOrdinary(CreateNoteInput("T", "B")) as AppResult.Success).value
        assertEquals(
            AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND),
            repository.setCategory(noteId, missingCategoryId, expectedRevision = 0L)
        )

        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), repository.saveOrdinaryBody(noteId, "B", -1L))
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), repository.renameNote(noteId, "T", -1L))
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), repository.setFavorite(noteId, true, -1L))
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), repository.setCategory(noteId, null, -1L))
    }

    @Test
    fun exceptionsMapToTypedFailuresAndCancellationIsRethrown() = runBlocking {
        val noteId = UUID.randomUUID()

        noteDao.forcedError = IllegalArgumentException("bad arg")
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), repository.loadOrdinaryBody(noteId))

        noteDao.forcedError = IOException("disk failure")
        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), repository.loadOrdinaryBody(noteId))

        noteDao.forcedError = IllegalStateException("unexpected bug")
        assertEquals(AppResult.Failure(AppFailure.INTERNAL_ERROR), repository.loadOrdinaryBody(noteId))

        noteDao.forcedError = CancellationException("cancelled")
        var caughtCancellation = false
        try {
            repository.loadOrdinaryBody(noteId)
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    @Test
    fun filteringByCategoryFavoritesAndSearchWorksCorrectly() = runBlocking {
        val catWork = UUID.randomUUID()
        val catHome = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catWork, "Work", 100L))
        categoryDao.insert(CategoryEntity(catHome, "Home", 101L))

        val n1 = (repository.createOrdinary(
            CreateNoteInput("Work Alpha", "task one", categoryId = catWork, isFavorite = true)
        ) as AppResult.Success).value
        val n2 = (repository.createOrdinary(
            CreateNoteInput("Work Beta", "task two", categoryId = catWork, isFavorite = false)
        ) as AppResult.Success).value
        val n3 = (repository.createOrdinary(
            CreateNoteInput("Home Gamma", "task three", categoryId = catHome, isFavorite = true)
        ) as AppResult.Success).value
        val n4 = (repository.createOrdinary(
            CreateNoteInput("Uncategorized", "other body", categoryId = null, isFavorite = false)
        ) as AppResult.Success).value

        assertEquals(listOf(n2, n1), useCases.observeByCategory(catWork).first().map { it.id })
        assertEquals(listOf(n3, n1), useCases.observeFavorites().first().map { it.id })
        assertEquals(
            listOf(n1),
            useCases.observeSummaries(NoteFilter(categoryId = catWork, favoritesOnly = true)).first().map { it.id }
        )
        assertEquals(
            listOf(n4, n3, n2, n1),
            useCases.observeSummaries(NoteFilter()).first().map { it.id }
        )
        assertEquals(
            listOf(n3, n1),
            useCases.search(
                query = "task",
                filter = NoteFilter(favoritesOnly = true),
                sortOrder = NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING)
            ).first().map { it.id }
        )
        assertEquals(
            listOf(n1),
            useCases.search(
                query = "",
                filter = NoteFilter(categoryId = catWork, favoritesOnly = true)
            ).first().map { it.id }
        )
    }

    @Test
    fun sortingSupportsUpdatedAtTitleAndFavoriteInBothDirections() = runBlocking {
        val idLow = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val idMid = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val idHigh = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")

        noteDao.insert(
            NoteEntity(
                id = idHigh,
                title = "charlie",
                plainContent = "c",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = true,
                createdAt = 100L,
                updatedAt = 200L,
                revision = 0L
            )
        )
        noteDao.insert(
            NoteEntity(
                id = idLow,
                title = "Alpha",
                plainContent = "a",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 200L,
                revision = 0L
            )
        )
        noteDao.insert(
            NoteEntity(
                id = idMid,
                title = "bravo",
                plainContent = "b",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = true,
                createdAt = 100L,
                updatedAt = 300L,
                revision = 0L
            )
        )

        // Default & UPDATED_AT DESC -> updatedAt DESC, id ASC
        assertEquals(
            listOf(idMid, idLow, idHigh),
            repository.observeSummaries(NoteSortOrder(NoteSortField.UPDATED_AT, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        // UPDATED_AT ASC -> updatedAt ASC, id ASC
        assertEquals(
            listOf(idLow, idHigh, idMid),
            repository.observeSummaries(NoteSortOrder(NoteSortField.UPDATED_AT, SortDirection.ASCENDING))
                .first().map { it.id }
        )

        // TITLE ASC (case-insensitive)
        assertEquals(
            listOf(idLow, idMid, idHigh),
            repository.observeSummaries(NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING))
                .first().map { it.id }
        )
        // TITLE DESC (case-insensitive)
        assertEquals(
            listOf(idHigh, idMid, idLow),
            repository.observeSummaries(NoteSortOrder(NoteSortField.TITLE, SortDirection.DESCENDING))
                .first().map { it.id }
        )

        // FAVORITE DESC (favorites first, tie-breaker updatedAt DESC, id ASC)
        assertEquals(
            listOf(idMid, idHigh, idLow),
            repository.observeSummaries(NoteSortOrder(NoteSortField.FAVORITE, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        // FAVORITE ASC (non-favorites first, tie-breaker updatedAt DESC, id ASC)
        assertEquals(
            listOf(idLow, idMid, idHigh),
            repository.observeSummaries(NoteSortOrder(NoteSortField.FAVORITE, SortDirection.ASCENDING))
                .first().map { it.id }
        )
    }

    private class FakeCategoryDao : CategoryDao {
        private val categories = linkedMapOf<UUID, CategoryEntity>()
        private val state = MutableStateFlow<List<CategoryEntity>>(emptyList())

        override suspend fun insertCategoryRow(category: CategoryEntity) {
            categories[category.id] = category
            state.value = categories.values.toList()
        }

        override fun observeAll(): Flow<List<CategoryEntity>> = state
        override suspend fun getAll(): List<CategoryEntity> = categories.values.toList()
        override suspend fun getById(id: UUID): CategoryEntity? = categories[id]
        override suspend fun exists(id: UUID): Boolean = categories.containsKey(id)

        override suspend fun renameCategoryRow(id: UUID, name: String): Int {
            val existing = categories[id] ?: return 0
            categories[id] = existing.copy(name = name)
            state.value = categories.values.toList()
            return 1
        }

        override suspend fun clearNotesCategoryAndBumpRevision(categoryId: UUID, updatedAt: Long): Int = 0

        override suspend fun deleteCategoryRow(categoryId: UUID): Int =
            if (categories.remove(categoryId) != null) {
                state.value = categories.values.toList()
                1
            } else {
                0
            }
    }

    private class FakeNoteDao : NoteDao {
        private val notes = linkedMapOf<UUID, NoteEntity>()
        private val state = MutableStateFlow<List<NoteEntity>>(emptyList())
        var forcedError: Throwable? = null

        private fun checkError() {
            val err = forcedError
            if (err != null) {
                forcedError = null
                throw err
            }
        }

        private fun sortedMetadata(items: Collection<NoteEntity>): List<NoteMetadata> =
            items.sortedWith(compareByDescending<NoteEntity> { it.updatedAt }.thenBy { it.id.toString() })
                .map {
                    NoteMetadata(
                        id = it.id,
                        title = it.title,
                        isProtected = it.isProtected,
                        isFavorite = it.isFavorite,
                        categoryId = it.categoryId,
                        updatedAt = it.updatedAt,
                        revision = it.revision
                    )
                }

        private fun notifyChanged() {
            state.value = notes.values.toList()
        }

        override suspend fun insertNoteRow(note: NoteEntity) {
            checkError()
            notes[note.id] = note
            notifyChanged()
        }

        override fun observeAllMetadata(): Flow<List<NoteMetadata>> =
            state.map { sortedMetadata(it) }

        override suspend fun getAllMetadata(): List<NoteMetadata> = sortedMetadata(notes.values)

        override fun observeMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>> =
            state.map { list -> sortedMetadata(list.filter { it.categoryId == categoryId }) }

        override fun observeFavoriteMetadata(): Flow<List<NoteMetadata>> =
            state.map { list -> sortedMetadata(list.filter { it.isFavorite }) }

        override fun observeFavoriteMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>> =
            state.map { list -> sortedMetadata(list.filter { it.categoryId == categoryId && it.isFavorite }) }

        override suspend fun getMetadataById(id: UUID): NoteMetadata? {
            checkError()
            return notes[id]?.let {
                NoteMetadata(
                    id = it.id,
                    title = it.title,
                    isProtected = it.isProtected,
                    isFavorite = it.isFavorite,
                    categoryId = it.categoryId,
                    updatedAt = it.updatedAt,
                    revision = it.revision
                )
            }
        }

        override suspend fun getById(id: UUID): NoteEntity? = notes[id]

        override suspend fun getOrdinaryBody(id: UUID): OrdinaryNoteBody? {
            checkError()
            val note = notes[id] ?: return null
            if (note.isProtected || note.plainContent == null) return null
            return OrdinaryNoteBody(note.id, note.plainContent, note.revision)
        }

        override fun observeSearchByPattern(pattern: String): Flow<List<NoteMetadata>> {
            val term = unescapeLikePattern(pattern)
            return state.map { list ->
                sortedMetadata(
                    list.filter { note ->
                        note.title.contains(term, ignoreCase = true) ||
                            (!note.isProtected && note.plainContent?.contains(term, ignoreCase = true) == true)
                    }
                )
            }
        }

        private fun unescapeLikePattern(pattern: String): String {
            val inner = pattern.removePrefix("%").removeSuffix("%")
            val result = StringBuilder(inner.length)
            var index = 0
            while (index < inner.length) {
                val ch = inner[index]
                if (ch == '\\' && index + 1 < inner.length) {
                    result.append(inner[index + 1])
                    index += 2
                } else {
                    result.append(ch)
                    index += 1
                }
            }
            return result.toString()
        }

        override suspend fun searchByPattern(pattern: String): List<NoteMetadata> =
            observeSearchByPattern(pattern).first()

        override fun observeSearchCandidates(): Flow<List<NoteSearchCandidate>> =
            state.map { list ->
                list.sortedWith(compareByDescending<NoteEntity> { it.updatedAt }.thenBy { it.id.toString() })
                    .map {
                        NoteSearchCandidate(
                            id = it.id,
                            title = it.title,
                            isProtected = it.isProtected,
                            isFavorite = it.isFavorite,
                            categoryId = it.categoryId,
                            updatedAt = it.updatedAt,
                            revision = it.revision,
                            ordinaryPlainContent = if (it.isProtected) null else it.plainContent
                        )
                    }
            }

        override suspend fun getSearchCandidates(): List<NoteSearchCandidate> =
            observeSearchCandidates().first()

        override suspend fun updateOrdinaryBodyRowCas(
            id: UUID,
            plainContent: String,
            expectedRevision: Long,
            updatedAt: Long
        ): Int {
            checkError()
            val current = notes[id] ?: return 0
            if (current.isProtected || current.plainContent == null || current.encryptedContent != null) return 0
            if (current.revision != expectedRevision) return 0
            notes[id] = current.copy(
                plainContent = plainContent,
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            notifyChanged()
            return 1
        }

        override suspend fun updateProtectedBodyRowCas(
            id: UUID,
            encryptedContent: ByteArray,
            expectedRevision: Long,
            updatedAt: Long
        ): Int = 0

        override suspend fun renameNoteRowCas(
            id: UUID,
            title: String,
            expectedRevision: Long,
            updatedAt: Long
        ): Int {
            checkError()
            val current = notes[id] ?: return 0
            if (current.revision != expectedRevision) return 0
            notes[id] = current.copy(
                title = title,
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            notifyChanged()
            return 1
        }

        override suspend fun setFavoriteRowCas(
            id: UUID,
            isFavorite: Boolean,
            expectedRevision: Long,
            updatedAt: Long
        ): Int {
            checkError()
            val current = notes[id] ?: return 0
            if (current.revision != expectedRevision) return 0
            notes[id] = current.copy(
                isFavorite = isFavorite,
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            notifyChanged()
            return 1
        }

        override suspend fun setCategoryRowCas(
            id: UUID,
            categoryId: UUID?,
            expectedRevision: Long,
            updatedAt: Long
        ): Int {
            checkError()
            val current = notes[id] ?: return 0
            if (current.revision != expectedRevision) return 0
            notes[id] = current.copy(
                categoryId = categoryId,
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            notifyChanged()
            return 1
        }

        override suspend fun deleteById(id: UUID): Int =
            if (notes.remove(id) != null) {
                notifyChanged()
                1
            } else {
                0
            }

        override suspend fun deleteOrdinaryById(id: UUID): Int {
            checkError()
            val current = notes[id] ?: return 0
            if (current.isProtected) return 0
            notes.remove(id)
            notifyChanged()
            return 1
        }

        override suspend fun getAttachmentIdsForNote(noteId: UUID): List<UUID> = emptyList()

        override suspend fun updateNoteProtectionRowCas(
            noteId: UUID,
            expectedCurrentProtected: Boolean,
            targetProtected: Boolean,
            plainContent: String?,
            encryptedContent: ByteArray?,
            expectedRevision: Long,
            updatedAt: Long
        ): Int = 0

        override suspend fun updateAttachmentForProtectionSwitch(
            attachmentId: UUID,
            noteId: UUID,
            storageName: String,
            isEncrypted: Boolean,
            sizeBytes: Long
        ): Int = 0
    }
}
