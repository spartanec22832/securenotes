package com.sfedu.securenotes.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.core.auth.AccessGateImpl
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.ReauthOutcome
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionState
import com.sfedu.securenotes.core.auth.SessionUnlockResult
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.VaultStorageResult
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.core.files.FileTransitionCoordinator
import com.sfedu.securenotes.core.files.StagedFileSet
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.SortDirection
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import com.sfedu.securenotes.domain.usecase.ProtectedOpened
import com.sfedu.securenotes.domain.usecase.SearchNotesUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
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
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(AndroidJUnit4::class)
class NoteSearchTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var noteDao: NoteDao
    private lateinit var repository: RoomNoteRepository
    private lateinit var searchNotesUseCase: SearchNotesUseCase
    private lateinit var ordinaryNoteUseCases: OrdinaryNoteUseCases
    private var currentTime = 1_000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        deleteTestAliasIfPresent()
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
        deleteTestAliasIfPresent()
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

    @Test
    fun realRoomSessionAndIsolatedKeystoreSearchMatchesTitleExcludesProtectedBodyAndNeverCallsDecryptOrReauth() = runBlocking {
        val prodAliasBefore = containsAlias(PRODUCTION_ALIAS)
        generateTestKeystoreKey()

        val testDir = File(context.filesDir, "note_search_protected_${UUID.randomUUID()}")
        assertTrue(testDir.mkdirs())
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val rawDataStore = PreferenceDataStoreFactory.create(
                scope = dsScope,
                produceFile = { File(testDir, "vault_state.preferences_pb") }
            )
            val dataStoreSpy = SpyDataStore(rawDataStore)
            val vaultRepo = VaultStateRepository(dataStoreSpy)
            val pinVerifier = PinVerifier(iterations = 1_000)
            assertTrue(vaultRepo.beginProvisioning(pinVerifier.createVerifier(TEST_PIN)) is VaultStorageResult.Ok)
            assertTrue(vaultRepo.markReady() is VaultStorageResult.Ok)

            var sessionUuidCount = 0
            val sessionManager = SessionManager(
                pinVerifier = pinVerifier,
                vaultStateRepository = vaultRepo,
                monotonicClock = MonotonicClock { 1_000L },
                uuidGenerator = {
                    sessionUuidCount++
                    UUID.randomUUID()
                }
            )
            var reauthPromptCount = 0
            AccessGateImpl(
                sessionManager = sessionManager,
                reauthPrompt = { _, _ ->
                    reauthPromptCount++
                    ReauthOutcome.Denied
                }
            )

            val cryptoSpy = IsolatedAliasKeystoreNoteCryptoSpy(TEST_KEY_ALIAS)
            val txRunner = RoomTransactionRunner(db)
            val keyedMutex = KeyedMutex<UUID>()
            val committer = NoteBodyCommitter(
                noteDao = noteDao,
                noteCryptoService = cryptoSpy,
                transactionRunner = txRunner,
                keyedMutex = keyedMutex,
                clock = { ++currentTime },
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
                categoryDao = db.categoryDao(),
                noteCryptoService = cryptoSpy,
                sessionManager = sessionManager,
                transactionRunner = txRunner,
                bodyCommitter = committer,
                fileTransitionCoordinator = noOpTransitions,
                keyedMutex = keyedMutex,
                clock = { ++currentTime },
                ioDispatcher = Dispatchers.IO
            )

            // Unlock session and create both an ordinary note and a real Keystore-encrypted protected note.
            assertTrue(sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)

            val ordinaryId = (ordinaryNoteUseCases.create(
                CreateNoteInput(
                    title = "Ordinary Control Note",
                    markdown = "OrdinaryUniqueBody_5512"
                )
            ) as AppResult.Success).value

            val uniqueTitleKeyword = "UniqueProtectedTitle_9182"
            val uniqueBodyKeyword = "UniqueProtectedBody_4731"
            val cyrillicTitleKeyword = "СекретныйЗаголовок"
            val cyrillicBodyKeyword = "ТайныйТекстТела"

            val protectedId = (protectedUseCases.createProtected(
                CreateNoteInput(
                    title = "$uniqueTitleKeyword $cyrillicTitleKeyword",
                    markdown = "$uniqueBodyKeyword $cyrillicBodyKeyword",
                    isFavorite = true
                )
            ) as AppResult.Success).value

            val storedProtected = noteDao.getById(protectedId)!!
            assertTrue(storedProtected.isProtected)
            assertNull(storedProtected.plainContent)
            val envelope = storedProtected.encryptedContent
            assertNotNull(envelope)
            assertArrayEquals(byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1), envelope!!.copyOfRange(0, 6))

            // Open once via explicit reauth so an active ProtectedEditLease exists in UNLOCKED state.
            val openToken = (sessionManager.reauthenticateWithPin(
                noteId = protectedId,
                action = ProtectedAction.OPEN,
                pin = TEST_PIN
            ) as ProtectedAccessResult.Granted).token
            val opened = (protectedUseCases.open(protectedId, openToken) as AppResult.Success<ProtectedOpened>).value
            assertEquals("$uniqueBodyKeyword $cyrillicBodyKeyword", opened.snapshot.markdown)
            assertEquals(1, cryptoSpy.encryptCount)
            assertEquals(1, cryptoSpy.decryptCount)

            // Phase 1: UNLOCKED (even with an active ProtectedEditLease)
            cryptoSpy.resetCounts()
            dataStoreSpy.readCount = 0
            sessionUuidCount = 0
            reauthPromptCount = 0
            val unlockedEpoch = sessionManager.currentEpoch

            assertEquals(listOf(protectedId), searchNotesUseCase(uniqueTitleKeyword).first().map { it.id })
            assertEquals(listOf(protectedId), searchNotesUseCase(cyrillicTitleKeyword.lowercase()).first().map { it.id })
            assertEquals(listOf(protectedId), repository.search(uniqueTitleKeyword).first().map { it.id })
            assertEquals(listOf(ordinaryId), searchNotesUseCase("OrdinaryUniqueBody_5512").first().map { it.id })

            assertTrue(searchNotesUseCase(uniqueBodyKeyword).first().isEmpty())
            assertTrue(searchNotesUseCase(cyrillicBodyKeyword).first().isEmpty())
            assertTrue(searchNotesUseCase("SNNB").first().isEmpty())
            assertTrue(noteDao.search(uniqueBodyKeyword).isEmpty())
            assertTrue(noteDao.search("SNNB").isEmpty())
            assertEquals(setOf(protectedId, ordinaryId), searchNotesUseCase("").first().map { it.id }.toSet())

            assertEquals(0, cryptoSpy.decryptCount)
            assertEquals(0, cryptoSpy.encryptCount)
            assertEquals(0, dataStoreSpy.readCount)
            assertEquals(0, sessionUuidCount)
            assertEquals(0, reauthPromptCount)
            assertEquals(unlockedEpoch, sessionManager.currentEpoch)
            assertTrue(sessionManager.isEditLeaseValid(opened.lease, protectedId))

            // Phase 2: LOCKED
            sessionManager.lock()
            assertEquals(SessionState.LOCKED, sessionManager.currentState)
            val lockedEpoch = sessionManager.currentEpoch

            cryptoSpy.resetCounts()
            dataStoreSpy.readCount = 0
            sessionUuidCount = 0
            reauthPromptCount = 0

            assertEquals(listOf(protectedId), searchNotesUseCase(uniqueTitleKeyword).first().map { it.id })
            assertEquals(listOf(protectedId), repository.search(cyrillicTitleKeyword).first().map { it.id })
            assertTrue(searchNotesUseCase(uniqueBodyKeyword).first().isEmpty())
            assertTrue(searchNotesUseCase(cyrillicBodyKeyword).first().isEmpty())
            assertTrue(searchNotesUseCase("SNNB").first().isEmpty())
            assertEquals(setOf(protectedId, ordinaryId), searchNotesUseCase("").first().map { it.id }.toSet())

            assertEquals(0, cryptoSpy.decryptCount)
            assertEquals(0, cryptoSpy.encryptCount)
            assertEquals(0, dataStoreSpy.readCount)
            assertEquals(0, sessionUuidCount)
            assertEquals(0, reauthPromptCount)
            assertEquals(SessionState.LOCKED, sessionManager.currentState)
            assertEquals(lockedEpoch, sessionManager.currentEpoch)
            assertEquals(prodAliasBefore, containsAlias(PRODUCTION_ALIAS))
        } finally {
            dsScope.cancel()
            testDir.deleteRecursively()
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

    private fun generateTestKeystoreKey() {
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            TEST_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .build()
        keyGenerator.init(spec)
        keyGenerator.generateKey()
    }

    private fun containsAlias(alias: String): Boolean {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.containsAlias(alias)
    }

    private fun deleteTestAliasIfPresent() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(TEST_KEY_ALIAS)) {
            keyStore.deleteEntry(TEST_KEY_ALIAS)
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

    /**
     * Test-only `NoteCryptoService` backed by real `AndroidKeyStore` under an isolated [alias]
     * (never touching `secure_notes_master_v1`), counting `encrypt` and `decrypt` invocations.
     */
    private class IsolatedAliasKeystoreNoteCryptoSpy(
        private val alias: String
    ) : NoteCryptoService {
        var encryptCount = 0
            private set
        var decryptCount = 0
            private set

        fun resetCounts() {
            encryptCount = 0
            decryptCount = 0
        }

        override fun encrypt(plaintext: ByteArray, context: NoteCryptoContext): CryptoResult<ByteArray> {
            encryptCount++
            val key = findKey() ?: return CryptoResult.Err(CryptoError.KEY_MISSING)
            val aad = buildAad(context.noteId)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.updateAAD(aad)
                val iv = cipher.iv
                val ciphertextAndTag = cipher.doFinal(plaintext)
                val envelope = ByteArray(6 + 12 + ciphertextAndTag.size)
                MAGIC.copyInto(envelope, 0)
                envelope[4] = 1
                envelope[5] = 1
                iv.copyInto(envelope, 6)
                ciphertextAndTag.copyInto(envelope, 18)
                CryptoResult.Ok(envelope)
            } catch (_: Exception) {
                CryptoResult.Err(CryptoError.INTERNAL_ERROR)
            } finally {
                aad.fill(0)
            }
        }

        override fun decrypt(encryptedEnvelope: ByteArray, context: NoteCryptoContext): CryptoResult<ByteArray> {
            decryptCount++
            if (encryptedEnvelope.size < 34 || !encryptedEnvelope.copyOfRange(0, 4).contentEquals(MAGIC)) {
                return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
            }
            if (encryptedEnvelope[4].toInt() != 1 || encryptedEnvelope[5].toInt() != 1) {
                return CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)
            }
            val key = findKey() ?: return CryptoResult.Err(CryptoError.KEY_MISSING)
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
            } catch (_: Exception) {
                CryptoResult.Err(CryptoError.INTERNAL_ERROR)
            } finally {
                aad.fill(0)
            }
        }

        private fun findKey(): SecretKey? {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(alias)) return null
            return keyStore.getKey(alias, null) as? SecretKey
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

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val PRODUCTION_ALIAS = "secure_notes_master_v1"
        const val TEST_KEY_ALIAS = "secure_notes_test_search_protected_v1"
        const val TEST_PIN = "135790"
    }
}
