package com.sfedu.securenotes.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.sfedu.securenotes.core.auth.BackgroundFlushResult
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionState
import com.sfedu.securenotes.core.auth.SessionUnlockResult
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.VaultStorageResult
import com.sfedu.securenotes.core.session.BackgroundBodySaverImpl
import com.sfedu.securenotes.core.session.BackgroundSavePermit
import com.sfedu.securenotes.core.session.PendingBodySave
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.NoteSearchCandidate
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.auth.ProtectedActionToken
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.usecase.ProtectedOpened
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch

class ProtectedNoteUseCasesUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<Job>()

    private lateinit var noteDao: FakeNoteDao
    private lateinit var categoryDao: FakeCategoryDao
    private lateinit var cryptoService: FakeNoteCryptoService
    private lateinit var clock: FakeClock
    private lateinit var sessionManager: SessionManager
    private lateinit var useCases: ProtectedNoteUseCasesImpl
    private lateinit var backgroundSaver: BackgroundBodySaverImpl
    private var wallClock = 1_000L

    @Before
    fun setUp() = runBlocking {
        noteDao = FakeNoteDao()
        categoryDao = FakeCategoryDao()
        cryptoService = FakeNoteCryptoService()
        clock = FakeClock()

        val ds = createDataStore("protected_uc_${UUID.randomUUID()}.preferences_pb")
        val vaultRepo = VaultStateRepository(ds)
        val pinVerifier = PinVerifier(iterations = 1_000)
        val record = pinVerifier.createVerifier(TEST_PIN)
        assertTrue(vaultRepo.beginProvisioning(record) is VaultStorageResult.Ok)
        assertTrue(vaultRepo.markReady() is VaultStorageResult.Ok)

        sessionManager = SessionManager(
            pinVerifier = pinVerifier,
            vaultStateRepository = vaultRepo,
            monotonicClock = clock
        )

        val mutex = Mutex()
        val txRunner = object : TransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                mutex.withLock { block() }
        }
        val keyedMutex = KeyedMutex<UUID>()
        val committer = NoteBodyCommitter(
            noteDao = noteDao,
            noteCryptoService = cryptoService,
            transactionRunner = txRunner,
            keyedMutex = keyedMutex,
            clock = { ++wallClock },
            ioDispatcher = Dispatchers.IO
        )
        useCases = ProtectedNoteUseCasesImpl(
            noteDao = noteDao,
            categoryDao = categoryDao,
            noteCryptoService = cryptoService,
            sessionManager = sessionManager,
            transactionRunner = txRunner,
            bodyCommitter = committer,
            keyedMutex = keyedMutex,
            clock = { ++wallClock },
            ioDispatcher = Dispatchers.IO
        )
        backgroundSaver = BackgroundBodySaverImpl(
            sessionManager = sessionManager,
            bodyCommitter = committer
        )
    }

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    @Test
    fun cryptoErrorMappingCoversAllContractEntries() {
        assertEquals(AppFailure.KEY_MISSING, CryptoError.KEY_MISSING.toAppFailure())
        assertEquals(AppFailure.KEY_UNAVAILABLE, CryptoError.KEY_UNAVAILABLE.toAppFailure())
        assertEquals(AppFailure.INTEGRITY_FAILURE, CryptoError.INTEGRITY_CHECK_FAILED.toAppFailure())
        assertEquals(AppFailure.INTEGRITY_FAILURE, CryptoError.INVALID_PAYLOAD.toAppFailure())
        assertEquals(AppFailure.INTEGRITY_FAILURE, CryptoError.UNSUPPORTED_VERSION.toAppFailure())
        assertEquals(AppFailure.FILE_TOO_LARGE, CryptoError.SIZE_LIMIT_EXCEEDED.toAppFailure())
        assertEquals(AppFailure.STORAGE_FAILURE, CryptoError.IO_ERROR.toAppFailure())
        assertEquals(AppFailure.INTERNAL_ERROR, CryptoError.INTERNAL_ERROR.toAppFailure())
    }

    @Test
    fun sensitiveModelsRedactMarkdownInToString() {
        val id = UUID.randomUUID()
        val input = CreateNoteInput(title = "Top Secret", markdown = "super-sensitive-markdown")
        val snapshot = NoteBodySnapshot(noteId = id, markdown = "super-sensitive-markdown", revision = 2L)
        val pending = PendingBodySave(
            noteId = id,
            editorId = UUID.randomUUID(),
            sessionEpoch = 0L,
            expectedRevision = 2L,
            editorVersion = 1L,
            markdown = "super-sensitive-markdown",
            isProtected = true
        )
        assertFalse(input.toString().contains("super-sensitive-markdown"))
        assertFalse(snapshot.toString().contains("super-sensitive-markdown"))
        assertFalse(pending.toString().contains("super-sensitive-markdown"))
    }

    @Test
    fun createProtectedRequiresUnlockedSessionGeneratesIdBeforeCryptoAndStoresEncryptedBody() = runBlocking {
        val catId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catId, "Vault", 500L))

        // Locked session fails without calling crypto or inserting into Room
        val lockedResult = useCases.createProtected(CreateNoteInput("Title", "Secret", catId, isFavorite = true))
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), lockedResult)
        assertEquals(0, cryptoService.encryptCalls)
        assertTrue(noteDao.getAllMetadata().isEmpty())

        unlockSession()

        // Crypto failure does not insert a partial row into Room
        cryptoService.forcedEncryptError = CryptoError.KEY_MISSING
        assertEquals(
            AppResult.Failure(AppFailure.KEY_MISSING),
            useCases.createProtected(CreateNoteInput("Title", "Secret", catId, isFavorite = true))
        )
        assertTrue(noteDao.getAllMetadata().isEmpty())
        cryptoService.forcedEncryptError = null

        // Missing category returns CATEGORY_NOT_FOUND without creating a note
        assertEquals(
            AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND),
            useCases.createProtected(CreateNoteInput("Title", "Secret", categoryId = UUID.randomUUID()))
        )
        assertTrue(noteDao.getAllMetadata().isEmpty())

        // Successful creation
        val secretMarkdown = "Private markdown body \uD83D\uDD10"
        val created = useCases.createProtected(
            CreateNoteInput(
                title = "Open Title",
                markdown = secretMarkdown,
                categoryId = catId,
                isFavorite = true
            )
        )
        val noteId = (created as AppResult.Success).value
        assertEquals(noteId, cryptoService.lastEncryptContext?.noteId)
        assertTrue(cryptoService.checkLastEncryptBufferZeroed())

        val stored = noteDao.getById(noteId)!!
        assertEquals("Open Title", stored.title)
        assertTrue(stored.isProtected)
        assertNull(stored.plainContent)
        assertNotNull(stored.encryptedContent)
        assertEquals(catId, stored.categoryId)
        assertTrue(stored.isFavorite)
        assertEquals(0L, stored.revision)
        assertFalse(String(stored.encryptedContent!!, Charsets.UTF_8).contains(secretMarkdown))
    }

    @Test
    fun createProtectedAbortsInsertWhenSessionLocksDuringEncryption() = runBlocking {
        unlockSession()
        cryptoService.onEncrypt = {
            sessionManager.lock()
        }

        val result = useCases.createProtected(CreateNoteInput("Race", "Body"))
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), result)
        assertTrue(noteDao.getAllMetadata().isEmpty())
    }

    @Test
    fun openValidatesSingleUseTokenNoteIntegrityAndCryptoErrorsAndRevokesLeaseOnFailure() = runBlocking {
        unlockSession()
        val noteId = (useCases.createProtected(
            CreateNoteInput("Secret", "Classified body")
        ) as AppResult.Success).value
        val otherNoteId = UUID.randomUUID()

        // Wrong action token (DELETE_NOTE instead of OPEN)
        val deleteToken = issueToken(noteId, ProtectedAction.DELETE_NOTE)
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, deleteToken))

        // Wrong note token
        val otherToken = issueToken(otherNoteId, ProtectedAction.OPEN)
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, otherToken))

        // Expired token (> 30_000 ms)
        val expiredToken = issueToken(noteId, ProtectedAction.OPEN)
        clock.advanceBy(SessionManager.MAX_ACTION_TOKEN_TTL_MS)
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, expiredToken))

        // Integrity failure revokes lease and consumes token
        cryptoService.forcedDecryptError = CryptoError.INTEGRITY_CHECK_FAILED
        val failToken = issueToken(noteId, ProtectedAction.OPEN)
        assertEquals(AppResult.Failure(AppFailure.INTEGRITY_FAILURE), useCases.open(noteId, failToken))
        // Token cannot be reused after failure
        cryptoService.forcedDecryptError = null
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, failToken))

        // Key missing maps cleanly
        cryptoService.forcedDecryptError = CryptoError.KEY_MISSING
        val keyMissingToken = issueToken(noteId, ProtectedAction.OPEN)
        assertEquals(AppResult.Failure(AppFailure.KEY_MISSING), useCases.open(noteId, keyMissingToken))
        cryptoService.forcedDecryptError = null

        // Missing note returns NOT_FOUND and revokes lease
        val missingToken = issueToken(otherNoteId, ProtectedAction.OPEN)
        assertEquals(AppResult.Failure(AppFailure.NOT_FOUND), useCases.open(otherNoteId, missingToken))

        // Ordinary note returns INVALID_INPUT and revokes lease
        val ordinaryId = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = ordinaryId,
                title = "Plain",
                plainContent = "Plain text",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = false,
                createdAt = 10L,
                updatedAt = 10L,
                revision = 0L
            )
        )
        val ordinaryToken = issueToken(ordinaryId, ProtectedAction.OPEN)
        assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), useCases.open(ordinaryId, ordinaryToken))

        // Session locked during decrypt refuses to return plaintext
        val raceToken = issueToken(noteId, ProtectedAction.OPEN)
        cryptoService.onDecrypt = { sessionManager.lock() }
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, raceToken))
        cryptoService.onDecrypt = null

        // Re-unlock and open successfully
        unlockSession()
        val validToken = issueToken(noteId, ProtectedAction.OPEN)
        val opened = (useCases.open(noteId, validToken) as AppResult.Success<ProtectedOpened>).value
        assertFalse(opened.toString().contains("Classified body"))
        assertEquals(NoteBodySnapshot(noteId, "Classified body", 0L), opened.snapshot)
        assertTrue(sessionManager.isEditLeaseValid(opened.lease, noteId))

        // Reusing valid OPEN token fails
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, validToken))

        // Locked session rejects open
        sessionManager.lock()
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, validToken))
        assertFalse(sessionManager.isEditLeaseValid(opened.lease, noteId))
    }

    @Test
    fun saveProtectedBodyUpdatesOnlyBodyAndRevisionAndDetectsConflictsAndLeaseRevocation() = runBlocking {
        unlockSession()
        val catId = UUID.randomUUID()
        categoryDao.insert(CategoryEntity(catId, "Cat", 1L))
        val noteId = (useCases.createProtected(
            CreateNoteInput("Title A", "v0", categoryId = catId, isFavorite = true)
        ) as AppResult.Success).value
        val initialCipher = noteDao.getById(noteId)!!.encryptedContent!!.copyOf()

        val opened = (useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN)) as AppResult.Success).value
        val lease = opened.lease

        // Negative revision rejected
        assertEquals(
            AppResult.Failure(AppFailure.INVALID_INPUT),
            useCases.saveProtectedBody(noteId, "v1", lease, expectedRevision = -1L)
        )

        // Valid save bumps revision and keeps open metadata intact
        assertEquals(
            AppResult.Success(1L),
            useCases.saveProtectedBody(noteId, "v1", lease, expectedRevision = 0L)
        )
        val afterSave = noteDao.getById(noteId)!!
        assertEquals("Title A", afterSave.title)
        assertTrue(afterSave.isFavorite)
        assertEquals(catId, afterSave.categoryId)
        assertNull(afterSave.plainContent)
        assertEquals(1L, afterSave.revision)
        assertFalse(initialCipher.contentEquals(afterSave.encryptedContent))

        // Stale revision returns CONFLICT without overwriting v1
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            useCases.saveProtectedBody(noteId, "stale-v1", lease, expectedRevision = 0L)
        )
        val reopenedAfterConflict = (useCases.open(
            noteId,
            issueToken(noteId, ProtectedAction.OPEN)
        ) as AppResult.Success).value
        assertEquals("v1", reopenedAfterConflict.snapshot.markdown)
        assertEquals(1L, reopenedAfterConflict.snapshot.revision)

        // Old lease was revoked by opening again, so saving with old lease fails
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.saveProtectedBody(noteId, "v2", lease, expectedRevision = 1L)
        )

        // Session locking during encrypt blocks Room commit checkpoint
        val activeLease = reopenedAfterConflict.lease
        val cipherBeforeRace = noteDao.getById(noteId)!!.encryptedContent!!.copyOf()
        cryptoService.onEncrypt = { sessionManager.lock() }
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.saveProtectedBody(noteId, "should-not-commit", activeLease, expectedRevision = 1L)
        )
        cryptoService.onEncrypt = null
        assertArrayEquals(cipherBeforeRace, noteDao.getById(noteId)!!.encryptedContent)
    }

    @Test
    fun concurrentSaveProtectedBodySerializesPerNoteIdWithSingleWinner() = runBlocking {
        unlockSession()
        val noteId = (useCases.createProtected(CreateNoteInput("Concurrent", "v0")) as AppResult.Success).value
        val lease = (useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN)) as AppResult.Success).value.lease

        val gate = CountDownLatch(1)
        val results = listOf(
            async(Dispatchers.Default) {
                gate.await()
                useCases.saveProtectedBody(noteId, "writer-A", lease, expectedRevision = 0L)
            },
            async(Dispatchers.Default) {
                gate.await()
                useCases.saveProtectedBody(noteId, "writer-B", lease, expectedRevision = 0L)
            }
        )
        gate.countDown()
        val outcomes = results.awaitAll()

        assertEquals(1, outcomes.count { it == AppResult.Success(1L) })
        assertEquals(1, outcomes.count { it == AppResult.Failure(AppFailure.CONFLICT) })
    }

    @Test
    fun setProtectionAndDeleteNoteEnforceTokensAndKeepConsistentState() = runBlocking {
        unlockSession()
        val ordinaryId = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = ordinaryId,
                title = "Note",
                plainContent = "Plain body",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = false,
                createdAt = 10L,
                updatedAt = 10L,
                revision = 0L
            )
        )

        // Ordinary -> Protected succeeds with unlocked session (no reauth token required)
        assertEquals(AppResult.Success(Unit), useCases.setProtection(ordinaryId, enable = true))
        val protectedEntity = noteDao.getById(ordinaryId)!!
        assertTrue(protectedEntity.isProtected)
        assertNull(protectedEntity.plainContent)
        assertNotNull(protectedEntity.encryptedContent)
        assertEquals(1L, protectedEntity.revision)

        // Protected -> Ordinary requires DISABLE_PROTECTION token (not null, not OPEN)
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.setProtection(ordinaryId, enable = false, grant = null)
        )
        val openToken = issueToken(ordinaryId, ProtectedAction.OPEN)
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.setProtection(ordinaryId, enable = false, grant = openToken)
        )

        // Notes with attachments fail safely in SN-21 (COW handled by SN-22)
        noteDao.attachmentsByNote[ordinaryId] = listOf(UUID.randomUUID())
        val unprotectTokenBlocked = issueToken(ordinaryId, ProtectedAction.DISABLE_PROTECTION)
        assertEquals(
            AppResult.Failure(AppFailure.INTERNAL_ERROR),
            useCases.setProtection(ordinaryId, enable = false, grant = unprotectTokenBlocked)
        )
        assertTrue(noteDao.getById(ordinaryId)!!.isProtected)
        noteDao.attachmentsByNote.remove(ordinaryId)

        // Valid DISABLE_PROTECTION token decrypts and revokes active edit lease
        val lease = (useCases.open(ordinaryId, issueToken(ordinaryId, ProtectedAction.OPEN)) as AppResult.Success).value.lease
        assertTrue(sessionManager.isEditLeaseValid(lease, ordinaryId))

        val disableToken = issueToken(ordinaryId, ProtectedAction.DISABLE_PROTECTION)
        assertEquals(AppResult.Success(Unit), useCases.setProtection(ordinaryId, enable = false, grant = disableToken))
        assertFalse(sessionManager.isEditLeaseValid(lease, ordinaryId))
        val unprotectedEntity = noteDao.getById(ordinaryId)!!
        assertFalse(unprotectedEntity.isProtected)
        assertEquals("Plain body", unprotectedEntity.plainContent)
        assertNull(unprotectedEntity.encryptedContent)
        assertEquals(2L, unprotectedEntity.revision)

        // Re-protect and test deleteNote requires DELETE_NOTE token
        assertEquals(AppResult.Success(Unit), useCases.setProtection(ordinaryId, enable = true))
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.deleteNote(ordinaryId, grant = null))
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.deleteNote(ordinaryId, grant = issueToken(ordinaryId, ProtectedAction.OPEN))
        )
        assertNotNull(noteDao.getById(ordinaryId))

        val deleteToken = issueToken(ordinaryId, ProtectedAction.DELETE_NOTE)
        assertEquals(AppResult.Success(Unit), useCases.deleteNote(ordinaryId, grant = deleteToken))
        assertNull(noteDao.getById(ordinaryId))
    }

    @Test
    fun backgroundBodySaverFlushesProtectedAndOrdinaryWithinDeadlineAndRejectsInvalidOrTimedOutPermits() = runBlocking {
        val epoch0 = (sessionManager.unlockWithPin(TEST_PIN) as SessionUnlockResult.Unlocked).sessionEpoch
        val noteId = (useCases.createProtected(
            CreateNoteInput("Background Title", "initial", isFavorite = true)
        ) as AppResult.Success).value
        val editorId = UUID.randomUUID()
        val opened = (useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN)) as AppResult.Success).value

        // 1. Valid background flush encrypts and commits body-only CAS within 1500 ms
        val snapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = epoch0,
            expectedRevision = 0L,
            editorVersion = 1L,
            markdown = "flushed-in-background",
            isProtected = true
        )
        val flushResult = sessionManager.lockOnBackground(
            pendingSave = snapshot,
            backgroundBodySaver = backgroundSaver
        )
        assertEquals(BackgroundFlushResult.Completed(AppResult.Success(1L)), flushResult)
        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertNotEquals(epoch0, sessionManager.currentEpoch)
        assertFalse(sessionManager.isEditLeaseValid(opened.lease, noteId))

        val afterFlush = noteDao.getById(noteId)!!
        assertEquals("Background Title", afterFlush.title)
        assertTrue(afterFlush.isFavorite)
        assertEquals(1L, afterFlush.revision)
        assertNull(afterFlush.plainContent)

        // Verify decrypted content matches flushed body
        val epoch1 = (sessionManager.unlockWithPin(TEST_PIN) as SessionUnlockResult.Unlocked).sessionEpoch
        val reopened = (useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN)) as AppResult.Success).value
        assertEquals("flushed-in-background", reopened.snapshot.markdown)

        // 2. Tampered snapshot & expired permit are rejected with ACCESS_DENIED without modifying Room
        val validSnapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = epoch1,
            expectedRevision = 1L,
            editorVersion = 2L,
            markdown = "dirty-v2",
            isProtected = true
        )
        val permit = sessionManager.beginBackgroundLocking(validSnapshot)!!
        val tamperedSnapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = epoch1,
            expectedRevision = 1L,
            editorVersion = 2L,
            markdown = "tampered-v2",
            isProtected = true
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            backgroundSaver.flushLastPendingBody(tamperedSnapshot, permit)
        )
        assertEquals(1L, noteDao.getById(noteId)!!.revision)

        // Advance clock past 1500 ms deadline
        clock.advanceBy(SessionManager.BACKGROUND_FLUSH_TIMEOUT_MS)
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            backgroundSaver.flushLastPendingBody(validSnapshot, permit)
        )
        assertEquals(1L, noteDao.getById(noteId)!!.revision)
        assertEquals(SessionState.LOCKED, sessionManager.currentState)

        // 3. Permit revoked during encryption (before commit checkpoint) must not write to Room
        val epoch2 = (sessionManager.unlockWithPin(TEST_PIN) as SessionUnlockResult.Unlocked).sessionEpoch
        val raceSnapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = epoch2,
            expectedRevision = 1L,
            editorVersion = 3L,
            markdown = "race-dirty",
            isProtected = true
        )
        val racePermit = sessionManager.beginBackgroundLocking(raceSnapshot)!!
        val cipherBefore = noteDao.getById(noteId)!!.encryptedContent!!.copyOf()
        cryptoService.onEncrypt = {
            sessionManager.lock()
        }
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            backgroundSaver.flushLastPendingBody(raceSnapshot, racePermit)
        )
        cryptoService.onEncrypt = null
        assertArrayEquals(cipherBefore, noteDao.getById(noteId)!!.encryptedContent)
        assertEquals(1L, noteDao.getById(noteId)!!.revision)

        // 4. Stale expectedRevision returns CONFLICT without overwriting newer body
        val epoch3 = (sessionManager.unlockWithPin(TEST_PIN) as SessionUnlockResult.Unlocked).sessionEpoch
        val staleSnapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = epoch3,
            expectedRevision = 0L,
            editorVersion = 4L,
            markdown = "stale-overwrite",
            isProtected = true
        )
        assertEquals(
            BackgroundFlushResult.Completed(AppResult.Failure(AppFailure.CONFLICT)),
            sessionManager.lockOnBackground(staleSnapshot, backgroundSaver)
        )
        assertArrayEquals(cipherBefore, noteDao.getById(noteId)!!.encryptedContent)

        // 5. Ordinary note background flush updates plainContent without encryption
        val epoch4 = (sessionManager.unlockWithPin(TEST_PIN) as SessionUnlockResult.Unlocked).sessionEpoch
        val ordinaryId = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = ordinaryId,
                title = "Ordinary Bg",
                plainContent = "old-plain",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = false,
                createdAt = 1L,
                updatedAt = 1L,
                revision = 0L
            )
        )
        val encryptsBeforeOrdinary = cryptoService.encryptCalls
        val ordinarySnapshot = PendingBodySave(
            noteId = ordinaryId,
            editorId = editorId,
            sessionEpoch = epoch4,
            expectedRevision = 0L,
            editorVersion = 5L,
            markdown = "new-ordinary-bg",
            isProtected = false
        )
        assertEquals(
            BackgroundFlushResult.Completed(AppResult.Success(1L)),
            sessionManager.lockOnBackground(ordinarySnapshot, backgroundSaver)
        )
        assertEquals(encryptsBeforeOrdinary, cryptoService.encryptCalls)
        val ordinaryAfter = noteDao.getById(ordinaryId)!!
        assertEquals("new-ordinary-bg", ordinaryAfter.plainContent)
        assertNull(ordinaryAfter.encryptedContent)
        assertEquals(1L, ordinaryAfter.revision)
    }

    private fun createDataStore(name: String): DataStore<Preferences> {
        val file = File(tempFolder.root, name)
        val job = SupervisorJob()
        activeJobs += job
        return PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { file }
        )
    }

    private suspend fun unlockSession(): Long =
        (sessionManager.unlockWithPin(TEST_PIN) as SessionUnlockResult.Unlocked).sessionEpoch

    private suspend fun issueToken(noteId: UUID, action: ProtectedAction): ProtectedActionToken =
        (sessionManager.reauthenticateWithPin(noteId, action, TEST_PIN) as ProtectedAccessResult.Granted).token

    private class FakeClock(var elapsed: Long = 1_000L) : MonotonicClock {
        override fun elapsedMs(): Long = elapsed
        fun advanceBy(deltaMs: Long) {
            elapsed += deltaMs
        }
    }

    private class FakeNoteCryptoService : NoteCryptoService {
        var encryptCalls = 0
        var lastEncryptContext: NoteCryptoContext? = null
        var lastPlaintextBufferZeroed = false
        private var lastPlaintextRef: ByteArray? = null
        var forcedEncryptError: CryptoError? = null
        var forcedDecryptError: CryptoError? = null
        var onEncrypt: (() -> Unit)? = null
        var onDecrypt: (() -> Unit)? = null
        private var ivCounter = 0

        override fun encrypt(
            plaintext: ByteArray,
            context: NoteCryptoContext
        ): CryptoResult<ByteArray> {
            encryptCalls++
            lastEncryptContext = context
            lastPlaintextRef = plaintext
            onEncrypt?.invoke()
            forcedEncryptError?.let { return CryptoResult.Err(it) }

            val iv = (++ivCounter).toByte()
            val header = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1)
            val uuidBytes = ByteBuffer.allocate(16)
                .putLong(context.noteId.mostSignificantBits)
                .putLong(context.noteId.leastSignificantBits)
                .array()
            val masked = ByteArray(plaintext.size) { index ->
                (plaintext[index].toInt() xor 0x5A xor iv.toInt()).toByte()
            }
            val envelope = header + byteArrayOf(iv) + uuidBytes + masked
            return CryptoResult.Ok(envelope)
        }

        override fun decrypt(
            encryptedEnvelope: ByteArray,
            context: NoteCryptoContext
        ): CryptoResult<ByteArray> {
            onDecrypt?.invoke()
            forcedDecryptError?.let { return CryptoResult.Err(it) }
            // Check buffer zeroing observation from previous encrypt if tracked
            lastPlaintextRef?.let { ref ->
                lastPlaintextBufferZeroed = ref.all { it == 0.toByte() }
            }
            if (encryptedEnvelope.size < 23) {
                return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
            }
            val iv = encryptedEnvelope[6]
            val expectedUuid = ByteBuffer.allocate(16)
                .putLong(context.noteId.mostSignificantBits)
                .putLong(context.noteId.leastSignificantBits)
                .array()
            val storedUuid = encryptedEnvelope.copyOfRange(7, 23)
            if (!expectedUuid.contentEquals(storedUuid)) {
                return CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED)
            }
            val masked = encryptedEnvelope.copyOfRange(23, encryptedEnvelope.size)
            val plaintext = ByteArray(masked.size) { index ->
                (masked[index].toInt() xor 0x5A xor iv.toInt()).toByte()
            }
            return CryptoResult.Ok(plaintext)
        }

        fun checkLastEncryptBufferZeroed(): Boolean =
            lastPlaintextRef?.all { it == 0.toByte() } == true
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
        override suspend fun renameCategoryRow(id: UUID, name: String): Int = 0
        override suspend fun clearNotesCategoryAndBumpRevision(categoryId: UUID, updatedAt: Long): Int = 0
        override suspend fun deleteCategoryRow(categoryId: UUID): Int = 0
    }

    private class FakeNoteDao : NoteDao {
        private val notes = linkedMapOf<UUID, NoteEntity>()
        private val state = MutableStateFlow<List<NoteEntity>>(emptyList())
        val attachmentsByNote = hashMapOf<UUID, List<UUID>>()

        private fun notifyChanged() {
            state.value = notes.values.map { it.copy(encryptedContent = it.encryptedContent?.copyOf()) }
        }

        override suspend fun insertNoteRow(note: NoteEntity) {
            notes[note.id] = note.copy(encryptedContent = note.encryptedContent?.copyOf())
            notifyChanged()
        }

        override fun observeAllMetadata(): Flow<List<NoteMetadata>> =
            state.map { list ->
                list.map {
                    NoteMetadata(it.id, it.title, it.isProtected, it.isFavorite, it.categoryId, it.updatedAt, it.revision)
                }
            }

        override suspend fun getAllMetadata(): List<NoteMetadata> = observeAllMetadata().first()
        override fun observeMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>> = observeAllMetadata()
        override fun observeFavoriteMetadata(): Flow<List<NoteMetadata>> = observeAllMetadata()
        override fun observeFavoriteMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>> = observeAllMetadata()

        override suspend fun getMetadataById(id: UUID): NoteMetadata? =
            notes[id]?.let {
                NoteMetadata(it.id, it.title, it.isProtected, it.isFavorite, it.categoryId, it.updatedAt, it.revision)
            }

        override suspend fun getById(id: UUID): NoteEntity? =
            notes[id]?.let { it.copy(encryptedContent = it.encryptedContent?.copyOf()) }

        override suspend fun getOrdinaryBody(id: UUID): OrdinaryNoteBody? =
            notes[id]?.takeIf { !it.isProtected && it.plainContent != null }
                ?.let { OrdinaryNoteBody(it.id, it.plainContent!!, it.revision) }

        override fun observeSearchByPattern(pattern: String): Flow<List<NoteMetadata>> = observeAllMetadata()
        override suspend fun searchByPattern(pattern: String): List<NoteMetadata> = emptyList()
        override fun observeSearchCandidates(): Flow<List<NoteSearchCandidate>> = MutableStateFlow(emptyList())
        override suspend fun getSearchCandidates(): List<NoteSearchCandidate> = emptyList()

        override suspend fun updateOrdinaryBodyRowCas(
            id: UUID,
            plainContent: String,
            expectedRevision: Long,
            updatedAt: Long
        ): Int {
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
        ): Int {
            val current = notes[id] ?: return 0
            if (!current.isProtected || current.plainContent != null || current.encryptedContent == null) return 0
            if (current.revision != expectedRevision) return 0
            notes[id] = current.copy(
                encryptedContent = encryptedContent.copyOf(),
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            notifyChanged()
            return 1
        }

        override suspend fun renameNoteRowCas(id: UUID, title: String, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun setFavoriteRowCas(id: UUID, isFavorite: Boolean, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun setCategoryRowCas(id: UUID, categoryId: UUID?, expectedRevision: Long, updatedAt: Long): Int = 0

        override suspend fun deleteById(id: UUID): Int =
            if (notes.remove(id) != null) {
                notifyChanged()
                1
            } else {
                0
            }

        override suspend fun deleteOrdinaryById(id: UUID): Int {
            val current = notes[id] ?: return 0
            if (current.isProtected) return 0
            notes.remove(id)
            notifyChanged()
            return 1
        }

        override suspend fun getAttachmentIdsForNote(noteId: UUID): List<UUID> =
            attachmentsByNote[noteId].orEmpty()

        override suspend fun updateNoteProtectionRowCas(
            noteId: UUID,
            expectedCurrentProtected: Boolean,
            targetProtected: Boolean,
            plainContent: String?,
            encryptedContent: ByteArray?,
            expectedRevision: Long,
            updatedAt: Long
        ): Int {
            val current = notes[noteId] ?: return 0
            if (current.isProtected != expectedCurrentProtected || current.revision != expectedRevision) return 0
            notes[noteId] = current.copy(
                isProtected = targetProtected,
                plainContent = plainContent,
                encryptedContent = encryptedContent?.copyOf(),
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            notifyChanged()
            return 1
        }

        override suspend fun updateAttachmentForProtectionSwitch(
            attachmentId: UUID,
            noteId: UUID,
            storageName: String,
            isEncrypted: Boolean,
            sizeBytes: Long
        ): Int = 0
    }

    private companion object {
        const val TEST_PIN = "135790"
    }
}
