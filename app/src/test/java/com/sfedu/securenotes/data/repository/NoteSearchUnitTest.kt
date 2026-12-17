package com.sfedu.securenotes.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.sfedu.securenotes.core.auth.AccessGateImpl
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.ReauthOutcome
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionState
import com.sfedu.securenotes.core.auth.SessionUnlockResult
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.VaultStorageResult
import com.sfedu.securenotes.core.files.FileTransitionCoordinator
import com.sfedu.securenotes.core.files.StagedFileSet
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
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
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.model.SortDirection
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import com.sfedu.securenotes.domain.usecase.ProtectedOpened
import com.sfedu.securenotes.domain.usecase.SearchNotesUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class NoteSearchUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var noteDao: FakeSearchNoteDao
    private lateinit var categoryDao: FakeSearchCategoryDao
    private lateinit var repository: RoomNoteRepository
    private lateinit var searchNotesUseCase: SearchNotesUseCase
    private lateinit var ordinaryNoteUseCases: OrdinaryNoteUseCases
    private lateinit var transactionRunner: TransactionRunner
    private var wallClock = 1_000L

    @Before
    fun setUp() {
        wallClock = 1_000L
        noteDao = FakeSearchNoteDao()
        categoryDao = FakeSearchCategoryDao()
        val mutex = Mutex()
        transactionRunner = object : TransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                mutex.withLock { block() }
        }
        repository = RoomNoteRepository(
            noteDao = noteDao,
            categoryDao = categoryDao,
            transactionRunner = transactionRunner,
            clock = { ++wallClock }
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

    @Test
    fun protectedNoteTitleMatchesWhileOriginalMarkdownAndEncryptedEnvelopeAreNeverMatched() = runBlocking {
        val harness = createProtectedSearchHarness()
        try {
            assertTrue(harness.sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)

            val ordinaryId = (ordinaryNoteUseCases.create(
                CreateNoteInput(
                    title = "Ordinary Log",
                    markdown = "OrdinaryBodyOnly 100%_\\ Запрос"
                )
            ) as AppResult.Success).value

            val protectedTitle = "Protected VaultTitle 100%_\\ Кириллица"
            val protectedMarkdown = "HiddenMarkdownSecret КириллическийСекретТела body_only_100%_\\   triple"
            val protectedId = (harness.protectedUseCases.createProtected(
                CreateNoteInput(
                    title = protectedTitle,
                    markdown = protectedMarkdown,
                    isFavorite = true
                )
            ) as AppResult.Success).value

            // Protected note with literal ASCII sequence inside raw envelope bytes must also never match.
            val rawEnvelopeNoteId = UUID.randomUUID()
            noteDao.insert(
                protectedNote(
                    id = rawEnvelopeNoteId,
                    title = "Opaque Envelope Note",
                    encryptedContent = "SNNB_RawEnvelopePayloadMarker_100%".toByteArray(Charsets.UTF_8),
                    updatedAt = 999L
                )
            )

            val storedProtected = noteDao.getById(protectedId)!!
            assertTrue(storedProtected.isProtected)
            assertNull(storedProtected.plainContent)
            val envelope = storedProtected.encryptedContent
            assertNotNull(envelope)
            assertArrayEquals(byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1), envelope!!.copyOfRange(0, 6))

            // Protected title matches across ASCII, Cyrillic, and LIKE special chars
            assertEquals(listOf(protectedId), searchNotesUseCase("VaultTitle").first().map { it.id })
            assertEquals(listOf(protectedId), searchNotesUseCase("кириллица").first().map { it.id })
            assertEquals(listOf(protectedId, ordinaryId), searchNotesUseCase("100%_\\").first().map { it.id })

            // Original protected markdown never matches
            assertTrue(searchNotesUseCase("HiddenMarkdownSecret").first().isEmpty())
            assertTrue(searchNotesUseCase("кириллическийсекреттела").first().isEmpty())
            assertTrue(searchNotesUseCase("body_only_100%_\\").first().isEmpty())
            assertTrue(searchNotesUseCase("   ").first().isEmpty())

            // Encrypted envelope header / payload bytes never match
            assertTrue(searchNotesUseCase("SNNB").first().isEmpty())
            assertTrue(searchNotesUseCase("RawEnvelopePayloadMarker").first().isEmpty())

            // NoteSummary & NoteMetadata/NoteSearchCandidate never expose body contents in toString
            val summary = searchNotesUseCase("VaultTitle").first().single()
            assertFalse(summary.toString().contains("HiddenMarkdownSecret"))
            assertFalse(noteDao.getSearchCandidates().first { it.id == protectedId }.toString().contains("VaultTitle"))
        } finally {
            harness.close()
        }
    }

    @Test
    fun searchNeverCallsCryptoDecryptEncryptOrReauthInUnlockedOpenedOrLockedSessions() = runBlocking {
        val harness = createProtectedSearchHarness()
        try {
            assertTrue(harness.sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)

            val ordinaryId = (ordinaryNoteUseCases.create(
                CreateNoteInput(
                    title = "Public Note",
                    markdown = "PublicBodyToken КириллицаПубличная 100%_\\"
                )
            ) as AppResult.Success).value

            val protectedId = (harness.protectedUseCases.createProtected(
                CreateNoteInput(
                    title = "VaultTitleToken КириллицаЗаголовок \\%_",
                    markdown = "ConfidentialBodyToken КириллицаСекретТела   triple_secret"
                )
            ) as AppResult.Success).value

            // Explicitly open the protected note once so an active ProtectedEditLease exists in SessionManager.
            val openToken = (harness.sessionManager.reauthenticateWithPin(
                noteId = protectedId,
                action = ProtectedAction.OPEN,
                pin = TEST_PIN
            ) as ProtectedAccessResult.Granted).token
            val opened = (harness.protectedUseCases.open(protectedId, openToken) as AppResult.Success<ProtectedOpened>).value
            assertTrue(harness.sessionManager.isEditLeaseValid(opened.lease, protectedId))
            assertEquals(1, harness.cryptoSpy.encryptCalls)
            assertEquals(1, harness.cryptoSpy.decryptCalls)

            val longQuery = "q".repeat(45_000)
            val queries = listOf(
                "",
                "   ",
                "VaultTitleToken",
                "ConfidentialBodyToken",
                "PublicBodyToken",
                "SNNB",
                "кириллицазаголовок",
                "кириллицасекреттела",
                "%",
                "_",
                "\\",
                "\\%_",
                longQuery
            )

            // Phase 1: UNLOCKED with an active ProtectedEditLease
            harness.resetCounters()
            val unlockedEpoch = harness.sessionManager.currentEpoch
            for (query in queries) {
                val viaUseCase = searchNotesUseCase(query).first()
                val viaRepo = repository.search(query).first()
                assertEquals(viaUseCase, viaRepo)
                assertFalse(viaUseCase.any { it.id == protectedId && query == "ConfidentialBodyToken" })
                assertFalse(viaUseCase.any { it.id == protectedId && query == "кириллицасекреттела" })
            }
            assertEquals(
                listOf(protectedId),
                searchNotesUseCase(
                    query = "VaultTitleToken",
                    filter = NoteFilter(),
                    sortOrder = NoteSortOrder(NoteSortField.TITLE, SortDirection.ASCENDING)
                ).first().map { it.id }
            )
            assertEquals(listOf(ordinaryId), noteDao.search("PublicBodyToken").map { it.id })
            assertTrue(noteDao.search("ConfidentialBodyToken").isEmpty())

            assertEquals(0, harness.cryptoSpy.decryptCalls)
            assertEquals(0, harness.cryptoSpy.encryptCalls)
            assertEquals(0, harness.dataStoreSpy.readCount)
            assertEquals(0, harness.sessionUuidCalls)
            assertEquals(0, harness.reauthPromptCalls)
            assertEquals(unlockedEpoch, harness.sessionManager.currentEpoch)
            assertTrue(harness.sessionManager.isEditLeaseValid(opened.lease, protectedId))

            // Phase 2: LOCKED session
            harness.sessionManager.lock()
            assertEquals(SessionState.LOCKED, harness.sessionManager.currentState)
            val lockedEpoch = harness.sessionManager.currentEpoch
            assertEquals(unlockedEpoch + 1L, lockedEpoch)

            harness.resetCounters()
            for (query in queries) {
                val viaUseCase = searchNotesUseCase(query).first()
                val viaRepo = repository.search(query).first()
                assertEquals(viaUseCase, viaRepo)
            }
            assertEquals(0, harness.cryptoSpy.decryptCalls)
            assertEquals(0, harness.cryptoSpy.encryptCalls)
            assertEquals(0, harness.dataStoreSpy.readCount)
            assertEquals(0, harness.sessionUuidCalls)
            assertEquals(0, harness.reauthPromptCalls)
            assertEquals(SessionState.LOCKED, harness.sessionManager.currentState)
            assertEquals(lockedEpoch, harness.sessionManager.currentEpoch)
        } finally {
            harness.close()
        }
    }

    private suspend fun createProtectedSearchHarness(): ProtectedSearchHarness {
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawDataStore = PreferenceDataStoreFactory.create(
            scope = dsScope,
            produceFile = { tempFolder.newFile("search_vault_${UUID.randomUUID()}.preferences_pb") }
        )
        val dataStoreSpy = SpyDataStore(rawDataStore)
        val vaultRepo = VaultStateRepository(dataStoreSpy)
        val pinVerifier = PinVerifier(iterations = 1_000)
        val record = pinVerifier.createVerifier(TEST_PIN)
        assertTrue(vaultRepo.beginProvisioning(record) is VaultStorageResult.Ok)
        assertTrue(vaultRepo.markReady() is VaultStorageResult.Ok)

        var uuidCalls = 0
        val sessionManager = SessionManager(
            pinVerifier = pinVerifier,
            vaultStateRepository = vaultRepo,
            monotonicClock = MonotonicClock { 1_000L },
            uuidGenerator = {
                uuidCalls++
                UUID.randomUUID()
            }
        )
        var promptCalls = 0
        AccessGateImpl(
            sessionManager = sessionManager,
            reauthPrompt = { _, _ ->
                promptCalls++
                ReauthOutcome.Denied
            }
        )

        val cryptoSpy = SpyAesGcmNoteCryptoService()
        val keyedMutex = KeyedMutex<UUID>()
        val committer = NoteBodyCommitter(
            noteDao = noteDao,
            noteCryptoService = cryptoSpy,
            transactionRunner = transactionRunner,
            keyedMutex = keyedMutex,
            clock = { ++wallClock },
            ioDispatcher = Dispatchers.IO
        )
        val noOpTransitions = object : FileTransitionCoordinator {
            override suspend fun stageChangeProtection(
                noteId: UUID,
                targetProtected: Boolean,
                expectedRevision: Long
            ): AppResult<StagedFileSet> = AppResult.Failure(AppFailure.INTERNAL_ERROR)

            override suspend fun promoteNewFiles(staged: StagedFileSet): AppResult<Unit> =
                AppResult.Success(Unit)

            override suspend fun abortBeforeCommit(staged: StagedFileSet) = Unit
            override suspend fun cleanupAfterCommit(staged: StagedFileSet) = Unit
        }
        val protectedUseCases = ProtectedNoteUseCasesImpl(
            noteDao = noteDao,
            categoryDao = categoryDao,
            noteCryptoService = cryptoSpy,
            sessionManager = sessionManager,
            transactionRunner = transactionRunner,
            bodyCommitter = committer,
            fileTransitionCoordinator = noOpTransitions,
            keyedMutex = keyedMutex,
            clock = { ++wallClock },
            ioDispatcher = Dispatchers.IO
        )

        return ProtectedSearchHarness(
            dsScope = dsScope,
            dataStoreSpy = dataStoreSpy,
            sessionManager = sessionManager,
            cryptoSpy = cryptoSpy,
            protectedUseCases = protectedUseCases,
            readSessionUuidCalls = { uuidCalls },
            resetSessionUuidCalls = { uuidCalls = 0 },
            readReauthPromptCalls = { promptCalls },
            resetReauthPromptCalls = { promptCalls = 0 }
        )
    }

    private class ProtectedSearchHarness(
        private val dsScope: CoroutineScope,
        val dataStoreSpy: SpyDataStore,
        val sessionManager: SessionManager,
        val cryptoSpy: SpyAesGcmNoteCryptoService,
        val protectedUseCases: ProtectedNoteUseCasesImpl,
        private val readSessionUuidCalls: () -> Int,
        private val resetSessionUuidCalls: () -> Unit,
        private val readReauthPromptCalls: () -> Int,
        private val resetReauthPromptCalls: () -> Unit
    ) {
        val sessionUuidCalls: Int
            get() = readSessionUuidCalls()

        val reauthPromptCalls: Int
            get() = readReauthPromptCalls()

        fun resetCounters() {
            cryptoSpy.resetCounts()
            dataStoreSpy.readCount = 0
            resetSessionUuidCalls()
            resetReauthPromptCalls()
        }

        fun close() {
            dsScope.cancel()
        }
    }

    private class SpyDataStore(
        private val delegate: DataStore<Preferences>
    ) : DataStore<Preferences> {
        var readCount = 0

        override val data: Flow<Preferences>
            get() = delegate.data.onStart { readCount++ }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences
        ): Preferences = delegate.updateData(transform)
    }

    private class SpyAesGcmNoteCryptoService : NoteCryptoService {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val random = SecureRandom()
        var encryptCalls = 0
            private set
        var decryptCalls = 0
            private set

        fun resetCounts() {
            encryptCalls = 0
            decryptCalls = 0
        }

        override fun encrypt(plaintext: ByteArray, context: NoteCryptoContext): CryptoResult<ByteArray> {
            encryptCalls++
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val aad = buildAad(context.noteId)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                val ciphertextAndTag = cipher.doFinal(plaintext)
                val envelope = ByteArray(6 + 12 + ciphertextAndTag.size)
                MAGIC.copyInto(envelope, 0)
                envelope[4] = 1
                envelope[5] = 1
                iv.copyInto(envelope, 6)
                ciphertextAndTag.copyInto(envelope, 18)
                CryptoResult.Ok(envelope)
            } finally {
                aad.fill(0)
            }
        }

        override fun decrypt(encryptedEnvelope: ByteArray, context: NoteCryptoContext): CryptoResult<ByteArray> {
            decryptCalls++
            if (encryptedEnvelope.size < 34 || !encryptedEnvelope.copyOfRange(0, 4).contentEquals(MAGIC)) {
                return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
            }
            val iv = encryptedEnvelope.copyOfRange(6, 18)
            val ciphertextAndTag = encryptedEnvelope.copyOfRange(18, encryptedEnvelope.size)
            val aad = buildAad(context.noteId)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD(aad)
                CryptoResult.Ok(cipher.doFinal(ciphertextAndTag))
            } catch (_: AEADBadTagException) {
                CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED)
            } finally {
                aad.fill(0)
            }
        }

        private fun buildAad(noteId: UUID): ByteArray {
            val aad = ByteArray(32)
            "SN-NOTE-v1".toByteArray(Charsets.US_ASCII).copyInto(aad, 0)
            MAGIC.copyInto(aad, 10)
            aad[14] = 1
            aad[15] = 1
            ByteBuffer.wrap(aad, 16, 16)
                .putLong(noteId.mostSignificantBits)
                .putLong(noteId.leastSignificantBits)
            return aad
        }

        private companion object {
            val MAGIC = byteArrayOf(0x53, 0x4E, 0x4E, 0x42)
        }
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
            notes[note.id] = note.copy(encryptedContent = note.encryptedContent?.copyOf())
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

        override suspend fun getMetadataById(id: UUID): NoteMetadata? =
            notes[id]?.let {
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

        override suspend fun getById(id: UUID): NoteEntity? =
            notes[id]?.let { it.copy(encryptedContent = it.encryptedContent?.copyOf()) }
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

    private companion object {
        const val TEST_PIN = "135790"
    }
}
