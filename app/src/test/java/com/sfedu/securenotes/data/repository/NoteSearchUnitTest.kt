package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.MAX_SQLITE_LIKE_PATTERN_BYTES
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.NoteSearchCandidate
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.data.local.escapeLikePattern
import com.sfedu.securenotes.data.local.matchesQuery
import com.sfedu.securenotes.data.local.shouldUseSqliteLike
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.model.SortDirection
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import com.sfedu.securenotes.domain.usecase.SearchNotesUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class NoteSearchUnitTest {

    private lateinit var noteDao: FakeSearchNoteDao
    private lateinit var categoryDao: FakeSearchCategoryDao
    private lateinit var repository: RoomNoteRepository
    private lateinit var searchNotesUseCase: SearchNotesUseCase
    private lateinit var ordinaryNoteUseCases: OrdinaryNoteUseCases

    @Before
    fun setUp() {
        noteDao = FakeSearchNoteDao()
        categoryDao = FakeSearchCategoryDao()
        val mutex = Mutex()
        repository = RoomNoteRepository(
            noteDao = noteDao,
            categoryDao = categoryDao,
            transactionRunner = object : TransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                    mutex.withLock { block() }
            }
        )
        searchNotesUseCase = SearchNotesUseCase(repository)
        ordinaryNoteUseCases = OrdinaryNoteUseCases(
            noteRepository = repository,
            deleteOrdinaryNote = repository::deleteOrdinary
        )
    }

    @Test
    fun escapeLikePatternEscapesBackslashPercentAndUnderscoreInExactOrder() {
        assertEquals("%%", escapeLikePattern(""))
        assertEquals("%   %", escapeLikePattern("   "))
        assertEquals("%100\\%%", escapeLikePattern("100%"))
        assertEquals("%a\\_b%", escapeLikePattern("a_b"))
        assertEquals("%a\\\\b%", escapeLikePattern("a\\b"))
        assertEquals("%\\\\\\%\\_%", escapeLikePattern("\\%_"))
        assertEquals("%C:\\\\temp\\\\\\_done\\%%", escapeLikePattern("C:\\temp\\_done%"))
    }

    @Test
    fun shouldUseSqliteLikeRoutesAsciiWithinBudgetAndFallsBackForUnicodeAndOversizedQueries() {
        assertTrue(shouldUseSqliteLike("budget 100%_\\"))
        assertTrue(shouldUseSqliteLike("   "))
        assertTrue(shouldUseSqliteLike("a".repeat(MAX_SQLITE_LIKE_PATTERN_BYTES - 2)))

        // Exceeds pattern budget when wrapped in %...% or escaped
        assertFalse(shouldUseSqliteLike("a".repeat(MAX_SQLITE_LIKE_PATTERN_BYTES - 1)))
        assertFalse(shouldUseSqliteLike("\\".repeat(MAX_SQLITE_LIKE_PATTERN_BYTES / 2)))

        // Non-ASCII (Cyrillic / Unicode) uses Unicode-aware case-folding path
        assertFalse(shouldUseSqliteLike("заметка"))
        assertFalse(shouldUseSqliteLike("Ё"))
        assertFalse(shouldUseSqliteLike("note заметка"))
    }

    @Test
    fun searchCandidateRedactsSensitiveTextAndIsolatesProtectedBodies() {
        val candidateProtected = NoteSearchCandidate(
            id = UUID.randomUUID(),
            title = "SecretVaultTitle",
            isProtected = true,
            isFavorite = false,
            categoryId = null,
            updatedAt = 100L,
            revision = 0L,
            ordinaryPlainContent = "LeakBodyShouldNeverMatch"
        )
        assertFalse(candidateProtected.toString().contains("SecretVaultTitle"))
        assertFalse(candidateProtected.toString().contains("LeakBodyShouldNeverMatch"))
        assertTrue(candidateProtected.matchesQuery("vault"))
        assertFalse(candidateProtected.matchesQuery("LeakBody"))

        val candidateOrdinary = NoteSearchCandidate(
            id = UUID.randomUUID(),
            title = "Обычная Заметка",
            isProtected = false,
            isFavorite = true,
            categoryId = null,
            updatedAt = 200L,
            revision = 1L,
            ordinaryPlainContent = "Текст про Ёжика"
        )
        assertTrue(candidateOrdinary.matchesQuery("обычная"))
        assertTrue(candidateOrdinary.matchesQuery("ёжика"))
    }

    @Test
    fun searchMatchesAllTitlesAndOnlyOrdinaryBodiesAndExcludesProtectedContent() = runBlocking {
        val ordinaryTitleMatchId = UUID.randomUUID()
        val ordinaryBodyMatchId = UUID.randomUUID()
        val protectedTitleMatchId = UUID.randomUUID()
        val protectedBodyOnlyId = UUID.randomUUID()

        noteDao.insert(ordinaryNote(ordinaryTitleMatchId, "Project Alpha", "unrelated text", updatedAt = 400L))
        noteDao.insert(ordinaryNote(ordinaryBodyMatchId, "Daily log", "Working on Alpha milestone", updatedAt = 300L))
        noteDao.insert(
            protectedNote(
                id = protectedTitleMatchId,
                title = "Alpha Vault Key",
                encryptedContent = "unrelated_cipher".toByteArray(),
                updatedAt = 500L
            )
        )
        noteDao.insert(
            protectedNote(
                id = protectedBodyOnlyId,
                title = "Private Diary",
                encryptedContent = "Alpha secret inside protected body".toByteArray(),
                updatedAt = 600L
            )
        )

        val hits = searchNotesUseCase("alpha").first()
        assertEquals(
            listOf(protectedTitleMatchId, ordinaryTitleMatchId, ordinaryBodyMatchId),
            hits.map { it.id }
        )
        assertFalse(hits.any { it.id == protectedBodyOnlyId })
        assertEquals(hits, ordinaryNoteUseCases.search("alpha").first())

        // NoteSummary exposes only open metadata fields, never plainContent or encryptedContent
        val fieldNames = NoteSummary::class.java.declaredFields.map { it.name }.toSet()
        assertFalse(fieldNames.contains("plainContent"))
        assertFalse(fieldNames.contains("encryptedContent"))
    }

    @Test
    fun searchEscapesSpecialLikeCharactersAndCombinationsLiterally() = runBlocking {
        val percentId = UUID.randomUUID()
        val underscoreId = UUID.randomUUID()
        val slashId = UUID.randomUUID()
        val comboId = UUID.randomUUID()
        val plainWordId = UUID.randomUUID()

        noteDao.insert(ordinaryNote(percentId, "Discount 50%", "text", updatedAt = 100L))
        noteDao.insert(ordinaryNote(underscoreId, "File", "user_id_01", updatedAt = 200L))
        noteDao.insert(ordinaryNote(slashId, "Path", "C:\\notes\\draft", updatedAt = 300L))
        noteDao.insert(ordinaryNote(comboId, "Mix \\%_ combo", "value \\%_", updatedAt = 400L))
        noteDao.insert(ordinaryNote(plainWordId, "Discount 500", "userid01", updatedAt = 500L))

        assertEquals(listOf(comboId, percentId), searchNotesUseCase("%").first().map { it.id })
        assertEquals(listOf(comboId, underscoreId), searchNotesUseCase("_").first().map { it.id })
        assertEquals(listOf(comboId, slashId), searchNotesUseCase("\\").first().map { it.id })
        assertEquals(listOf(comboId), searchNotesUseCase("\\%_").first().map { it.id })
    }

    @Test
    fun emptyWhitespaceOnlyCyrillicAndVeryLongQueriesBehaveDeterministically() = runBlocking {
        val tripleSpaceTitleId = UUID.randomUUID()
        val tripleSpaceBodyId = UUID.randomUUID()
        val singleSpaceId = UUID.randomUUID()
        val cyrillicProtectedTitleId = UUID.randomUUID()
        val cyrillicProtectedBodyOnlyId = UUID.randomUUID()

        noteDao.insert(ordinaryNote(tripleSpaceTitleId, "Col1   Col2", "plain", updatedAt = 500L))
        noteDao.insert(ordinaryNote(tripleSpaceBodyId, "Indented", "line   value", updatedAt = 400L))
        noteDao.insert(ordinaryNote(singleSpaceId, "Single space", "one two", updatedAt = 300L))
        noteDao.insert(
            protectedNote(
                id = cyrillicProtectedTitleId,
                title = "Секретный Отчёт Ёлка",
                encryptedContent = "   ".toByteArray(),
                updatedAt = 200L
            )
        )
        noteDao.insert(
            protectedNote(
                id = cyrillicProtectedBodyOnlyId,
                title = "Хранилище",
                encryptedContent = "Секретный Отчёт   внутри".toByteArray(Charsets.UTF_8),
                updatedAt = 100L
            )
        )

        // Empty query returns all notes in default order (updatedAt DESC, id ASC)
        assertEquals(
            listOf(
                tripleSpaceTitleId,
                tripleSpaceBodyId,
                singleSpaceId,
                cyrillicProtectedTitleId,
                cyrillicProtectedBodyOnlyId
            ),
            searchNotesUseCase("").first().map { it.id }
        )

        // Whitespace-only query ("   ") is literal (not trimmed) and excludes protected body bytes
        assertEquals(
            listOf(tripleSpaceTitleId, tripleSpaceBodyId),
            searchNotesUseCase("   ").first().map { it.id }
        )

        // Cyrillic case-insensitive matching finds ordinary/protected titles, ignores protected body
        assertEquals(
            listOf(cyrillicProtectedTitleId),
            searchNotesUseCase("отчёт ёлка").first().map { it.id }
        )

        // Very long queries (> SQLite LIKE pattern limit) do not fail and match accurately
        val longToken = "x".repeat(45_000)
        val longNoteId = UUID.randomUUID()
        noteDao.insert(ordinaryNote(longNoteId, "Long", "prefix_${longToken}_suffix", updatedAt = 900L))
        assertEquals(listOf(longNoteId), searchNotesUseCase(longToken).first().map { it.id })
        assertTrue(searchNotesUseCase("\\".repeat(30_000)).first().isEmpty())
    }

    @Test
    fun searchRespectsDefaultTieBreakerCustomSortOrdersAndFilters() = runBlocking {
        val catWork = UUID.randomUUID()
        val catPersonal = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catWork, "Work", 1L))
        categoryDao.insert(CategoryEntity(catPersonal, "Personal", 2L))

        val idLow = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val idMid = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val idHigh = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")

        noteDao.insert(
            ordinaryNote(
                id = idHigh,
                title = "charlie match",
                plainContent = "body",
                categoryId = catWork,
                isFavorite = true,
                updatedAt = 200L
            )
        )
        noteDao.insert(
            ordinaryNote(
                id = idLow,
                title = "Alpha match",
                plainContent = "body",
                categoryId = catWork,
                isFavorite = false,
                updatedAt = 200L
            )
        )
        noteDao.insert(
            protectedNote(
                id = idMid,
                title = "bravo match",
                encryptedContent = byteArrayOf(1, 2, 3),
                categoryId = catPersonal,
                isFavorite = true,
                updatedAt = 300L
            )
        )

        // Default order: updatedAt DESC, id ASC
        assertEquals(listOf(idMid, idLow, idHigh), searchNotesUseCase("match").first().map { it.id })

        // Custom sort orders
        assertEquals(
            listOf(idLow, idMid, idHigh),
            searchNotesUseCase("match", NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idHigh, idMid, idLow),
            searchNotesUseCase("match", NoteSortOrder(NoteSortField.TITLE, SortDirection.DESCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idLow, idHigh, idMid),
            searchNotesUseCase("match", NoteSortOrder(NoteSortField.UPDATED_AT, SortDirection.ASCENDING))
                .first().map { it.id }
        )
        assertEquals(
            listOf(idMid, idHigh, idLow),
            searchNotesUseCase("match", NoteSortOrder(NoteSortField.FAVORITE, SortDirection.DESCENDING))
                .first().map { it.id }
        )

        // Filtering by category, favoritesOnly, and both
        assertEquals(
            listOf(idLow, idHigh),
            searchNotesUseCase("match", NoteFilter(categoryId = catWork)).first().map { it.id }
        )
        assertEquals(
            listOf(idMid, idHigh),
            searchNotesUseCase("match", NoteFilter(favoritesOnly = true)).first().map { it.id }
        )
        assertEquals(
            listOf(idHigh),
            searchNotesUseCase("match", NoteFilter(categoryId = catWork, favoritesOnly = true))
                .first().map { it.id }
        )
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

    private class FakeSearchCategoryDao : CategoryDao {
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
        override suspend fun renameCategoryRow(id: UUID, name: String): Int = 0
        override suspend fun clearNotesCategoryAndBumpRevision(categoryId: UUID, updatedAt: Long): Int = 0
        override suspend fun deleteCategoryRow(categoryId: UUID): Int = 0
    }

    private class FakeSearchNoteDao : NoteDao {
        private val notes = linkedMapOf<UUID, NoteEntity>()
        private val state = MutableStateFlow<List<NoteEntity>>(emptyList())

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

        override suspend fun insertNoteRow(note: NoteEntity) {
            notes[note.id] = note
            state.value = notes.values.toList()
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

        override suspend fun getMetadataById(id: UUID): NoteMetadata? = null
        override suspend fun getById(id: UUID): NoteEntity? = notes[id]
        override suspend fun getOrdinaryBody(id: UUID): OrdinaryNoteBody? = null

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
        ): Int = 0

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
        ): Int = 0

        override suspend fun setFavoriteRowCas(
            id: UUID,
            isFavorite: Boolean,
            expectedRevision: Long,
            updatedAt: Long
        ): Int = 0

        override suspend fun setCategoryRowCas(
            id: UUID,
            categoryId: UUID?,
            expectedRevision: Long,
            updatedAt: Long
        ): Int = 0

        override suspend fun deleteById(id: UUID): Int = 0
        override suspend fun deleteOrdinaryById(id: UUID): Int = 0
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
    }
}
