package com.sfedu.securenotes.data.repository

import android.net.TestUri
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionUnlockResult
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.VaultStorageResult
import com.sfedu.securenotes.core.files.AttachmentFileTransitionCoordinator
import com.sfedu.securenotes.core.files.AttachmentStreamSource
import com.sfedu.securenotes.core.files.MAX_ATTACHMENT_SIZE_BYTES
import com.sfedu.securenotes.core.files.PickedInputStreamReader
import com.sfedu.securenotes.core.files.PrivateAttachmentStorage
import com.sfedu.securenotes.crypto.api.AttachmentCryptoContext
import com.sfedu.securenotes.crypto.api.AttachmentCryptoService
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.FileCryptoReceipt
import com.sfedu.securenotes.data.local.AttachmentDao
import com.sfedu.securenotes.data.local.AttachmentEntity
import com.sfedu.securenotes.data.local.AttachmentProtectionUpdate
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.NoteSearchCandidate
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ProtectedAttachmentTransitionUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<Job>()

    private lateinit var noteDao: FakeNoteDao
    private lateinit var attachmentDao: FakeAttachmentDao
    private lateinit var sessionManager: SessionManager
    private lateinit var inputSource: FakeAttachmentStreamSource
    private lateinit var storage: PrivateAttachmentStorage
    private lateinit var cryptoService: TestJcaAttachmentCryptoService
    private lateinit var keyedMutex: KeyedMutex<UUID>
    private lateinit var repository: RoomAttachmentRepository
    private lateinit var coordinator: AttachmentFileTransitionCoordinator
    private var onBeforeTransaction: (() -> Unit)? = null
    private var currentTime = 10_000L

    @Before
    fun setUp() = runBlocking {
        noteDao = FakeNoteDao()
        attachmentDao = FakeAttachmentDao(noteDao)
        noteDao.attachmentDaoRef = attachmentDao
        sessionManager = createUnlockedSessionManager()
        inputSource = FakeAttachmentStreamSource()
        storage = PrivateAttachmentStorage(rootDir = tempFolder.root)
        cryptoService = TestJcaAttachmentCryptoService()
        keyedMutex = KeyedMutex()
        val txMutex = Mutex()
        val txRunner = object : TransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                txMutex.withLock {
                    onBeforeTransaction?.invoke()
                    block()
                }
        }
        repository = RoomAttachmentRepository(
            noteDao = noteDao,
            attachmentDao = attachmentDao,
            sessionManager = sessionManager,
            transactionRunner = txRunner,
            inputSource = inputSource,
            storage = storage,
            keyedMutex = keyedMutex,
            attachmentCryptoService = cryptoService,
            clock = { ++currentTime }
        )
        coordinator = AttachmentFileTransitionCoordinator(
            noteDao = noteDao,
            attachmentDao = attachmentDao,
            storage = storage,
            attachmentCryptoService = cryptoService,
            keyedMutex = keyedMutex
        )
    }

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    @Test
    fun protectedAttachEncryptsStreamDirectlyWithoutPlaintextStagingAndCommitsAtomically() = runBlocking {
        val noteId = insertNote(isProtected = true, revision = 2L, updatedAt = 500L)
        val lease = issueLease(noteId)
        val payload = "Protected attachment UTF-8 payload 🔐".toByteArray(Charsets.UTF_8)
        val uri = TestUri.of("content://test.provider/protected/1")
        val streamClosed = AtomicBoolean(false)
        inputSource.registerStream(uri) { TrackedCloseInputStream(payload, streamClosed) }

        var observedStagingFilesAtEncryptStart = -1
        var stagedTargetExistedBeforeCreateNew = true
        cryptoService.onEncryptStart = { stagingFile, _ ->
            observedStagingFilesAtEncryptStart = storage.stagingDir.listFiles().orEmpty().size
            stagedTargetExistedBeforeCreateNew = stagingFile.exists()
        }

        val attachResult = repository.attach(
            noteId = noteId,
            inputUri = uri,
            displayName = "secret-doc.pdf",
            mimeType = "application/pdf",
            lease = lease
        )
        assertTrue(attachResult is AppResult.Success)
        val attachmentId = (attachResult as AppResult.Success).value

        assertTrue(streamClosed.get())
        assertEquals(0, observedStagingFilesAtEncryptStart)
        assertFalse(stagedTargetExistedBeforeCreateNew)
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val entity = attachmentDao.getById(attachmentId)!!
        assertTrue(entity.isEncrypted)
        assertEquals(payload.size.toLong(), entity.sizeBytes)
        assertEquals("secret-doc.pdf", entity.displayName)
        assertEquals("application/pdf", entity.mimeType)

        val encryptedFile = storage.resolveAttachmentFile(entity.storageName)
        assertTrue(encryptedFile.isFile)
        assertFalse(encryptedFile.readBytes().contentEquals(payload))

        // Verify real ciphertext decrypts cleanly via decryptForUnprotect with matching context
        val verifyOut = File(tempFolder.root, "verify_plain.bin")
        val verifyDecrypt = cryptoService.decryptForUnprotect(
            encryptedFile = encryptedFile,
            plaintextStaging = verifyOut,
            context = AttachmentCryptoContext(noteId = noteId, attachmentId = attachmentId)
        )
        assertEquals(CryptoResult.Ok(FileCryptoReceipt(payload.size.toLong())), verifyDecrypt)
        assertArrayEquals(payload, verifyOut.readBytes())

        val note = noteDao.getById(noteId)!!
        assertEquals(3L, note.revision)
        assertEquals(entity.createdAt, note.updatedAt)
        assertEquals(1, repository.observeAttachments(noteId).first().size)
    }

    @Test
    fun protectedAttachRejectsInvalidLeaseAndCleansUpOnRevocationOrErrorBeforeCommit() = runBlocking {
        val noteId = insertNote(isProtected = true, revision = 0L)
        val otherNoteId = insertNote(isProtected = true, revision = 0L)
        val wrongLease = issueLease(otherNoteId)
        val uri = TestUri.of("content://test.provider/protected/err")
        inputSource.register(uri, "secret".toByteArray())

        // Missing or wrong lease -> ACCESS_DENIED before opening stream
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, uri, "a.txt", "text/plain", lease = null)
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, uri, "a.txt", "text/plain", lease = wrongLease)
        )
        assertEquals(0, cryptoService.encryptCalls.get())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())

        // Revoke lease mid-encrypt -> staging file deleted, no promoted file, no Room change
        val lease = issueLease(noteId)
        val encryptStarted = CompletableDeferred<Unit>()
        val releaseEncrypt = CompletableDeferred<Unit>()
        cryptoService.onEncryptStart = { _, _ ->
            encryptStarted.complete(Unit)
            runBlocking { releaseEncrypt.await() }
        }
        val attachJob = async {
            repository.attach(noteId, uri, "revoked.txt", "text/plain", lease = lease)
        }
        encryptStarted.await()
        sessionManager.revokeEditLease(lease)
        releaseEncrypt.complete(Unit)

        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), attachJob.await())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())
        assertTrue(attachmentDao.getByNoteId(noteId).isEmpty())
        assertEquals(0L, noteDao.getById(noteId)!!.revision)
        cryptoService.onEncryptStart = null

        // Lock session right before Room commit (after promote) -> promoted file deleted
        val lease2 = issueLease(noteId)
        val preTxGate = AtomicBoolean(false)
        onBeforeTransaction = {
            if (preTxGate.compareAndSet(false, true)) {
                sessionManager.lock()
            }
        }
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, uri, "locked_before_commit.txt", "text/plain", lease = lease2)
        )
        onBeforeTransaction = null
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())
        assertTrue(attachmentDao.getByNoteId(noteId).isEmpty())

        // Re-unlock and test oversized receipt -> FILE_TOO_LARGE + staging cleaned up
        assertTrue(sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)
        val lease3 = issueLease(noteId)
        val oversizedUri = TestUri.of("content://test.provider/protected/over50mb")
        inputSource.registerStream(oversizedUri) { SyntheticByteStream(MAX_ATTACHMENT_SIZE_BYTES + 1L) }
        assertEquals(
            AppResult.Failure(AppFailure.FILE_TOO_LARGE),
            repository.attach(noteId, oversizedUri, "huge.bin", "application/octet-stream", lease = lease3)
        )
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())

        // Crypto error mapping -> KEY_MISSING + staging cleaned up
        cryptoService.forcedEncryptError = CryptoError.KEY_MISSING
        assertEquals(
            AppResult.Failure(AppFailure.KEY_MISSING),
            repository.attach(noteId, uri, "missing-key.txt", "text/plain", lease = lease3)
        )
        cryptoService.forcedEncryptError = null
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun protectedDeleteRequiresValidNoteBoundLease() = runBlocking {
        val noteId = insertNote(isProtected = true, revision = 0L)
        val otherNoteId = insertNote(isProtected = true, revision = 0L)
        val lease = issueLease(noteId)
        val uri = TestUri.of("content://test.provider/protected/del")
        inputSource.register(uri, "delete me".toByteArray())

        val attachmentId = (repository.attach(noteId, uri, "del.txt", "text/plain", lease) as AppResult.Success).value
        val storageName = attachmentDao.getById(attachmentId)!!.storageName

        // Null lease -> ACCESS_DENIED, file and Room row intact
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteAttachment(attachmentId, null))
        assertTrue(storage.attachmentFileExists(storageName))
        assertNotNull(attachmentDao.getById(attachmentId))

        // Other note's lease -> ACCESS_DENIED (note: issuing new lease revokes previous in SessionManager)
        val otherLease = issueLease(otherNoteId)
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteAttachment(attachmentId, otherLease))
        // Old lease was also revoked when otherLease was issued -> ACCESS_DENIED
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteAttachment(attachmentId, lease))
        assertTrue(storage.attachmentFileExists(storageName))

        // Fresh valid lease for noteId -> Success
        val freshLease = issueLease(noteId)
        assertEquals(AppResult.Success(Unit), repository.deleteAttachment(attachmentId, freshLease))
        assertFalse(storage.attachmentFileExists(storageName))
        assertNull(attachmentDao.getById(attachmentId))
        assertEquals(2L, noteDao.getById(noteId)!!.revision)
    }

    @Test
    fun fileTransitionCoordinatorHandlesPlainToProtectedAndProtectedToPlainWithCleanupAndAbort() = runBlocking {
        val noteId = insertNote(isProtected = false, revision = 1L)
        val payload1 = "First ordinary attachment".toByteArray(Charsets.UTF_8)
        val payload2 = ByteArray(64 * 1024) { (it % 251).toByte() }
        val uri1 = TestUri.of("content://test.provider/cow/1")
        val uri2 = TestUri.of("content://test.provider/cow/2")
        inputSource.register(uri1, payload1)
        inputSource.register(uri2, payload2)

        val id1 = (repository.attach(noteId, uri1, "a.txt", "text/plain") as AppResult.Success).value
        val id2 = (repository.attach(noteId, uri2, "b.bin", "application/octet-stream") as AppResult.Success).value
        val old1 = attachmentDao.getById(id1)!!.storageName
        val old2 = attachmentDao.getById(id2)!!.storageName
        val currentRevision = noteDao.getById(noteId)!!.revision // 3L

        // 1) plain -> protected: stage, promote, abortBeforeCommit leaves old files untouched
        val abortedStage = (coordinator.stageChangeProtection(
            noteId = noteId,
            targetProtected = true,
            expectedRevision = currentRevision
        ) as AppResult.Success).value
        assertEquals(2, abortedStage.files.size)
        assertTrue(abortedStage.files.all { it.newIsEncrypted })
        assertTrue(abortedStage.files.all { storage.resolveStagingFile(it.newStorageName).isFile })
        assertTrue(storage.attachmentFileExists(old1))
        assertTrue(storage.attachmentFileExists(old2))

        assertEquals(AppResult.Success(Unit), coordinator.promoteNewFiles(abortedStage))
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentFileExists(old1))
        assertTrue(storage.attachmentFileExists(old2))
        assertTrue(abortedStage.files.all { storage.attachmentFileExists(it.newStorageName) })

        coordinator.abortBeforeCommit(abortedStage)
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(abortedStage.files.none { storage.attachmentFileExists(it.newStorageName) })
        assertTrue(storage.attachmentFileExists(old1))
        assertTrue(storage.attachmentFileExists(old2))
        assertArrayEquals(payload1, storage.resolveAttachmentFile(old1).readBytes())

        // 2) plain -> protected: full commit + cleanupAfterCommit
        val stagedToProt = (coordinator.stageChangeProtection(
            noteId = noteId,
            targetProtected = true,
            expectedRevision = currentRevision
        ) as AppResult.Success).value
        assertEquals(AppResult.Success(Unit), coordinator.promoteNewFiles(stagedToProt))

        // cleanupAfterCommit called BEFORE Room commit must NOT delete old files still referenced by Room
        coordinator.cleanupAfterCommit(stagedToProt)
        assertTrue(storage.attachmentFileExists(old1))
        assertTrue(storage.attachmentFileExists(old2))

        val switchedToProt = noteDao.switchProtectionCas(
            noteId = noteId,
            targetProtected = true,
            plainContent = null,
            encryptedContent = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1),
            expectedRevision = currentRevision,
            updatedAt = ++currentTime,
            attachmentUpdates = stagedToProt.files.map {
                AttachmentProtectionUpdate(
                    attachmentId = it.attachmentId,
                    storageName = it.newStorageName,
                    isEncrypted = it.newIsEncrypted,
                    sizeBytes = it.plaintextSizeBytes
                )
            }
        )
        assertTrue(switchedToProt)

        coordinator.cleanupAfterCommit(stagedToProt)
        assertFalse(storage.attachmentFileExists(old1))
        assertFalse(storage.attachmentFileExists(old2))
        val prot1 = attachmentDao.getById(id1)!!.storageName
        val prot2 = attachmentDao.getById(id2)!!.storageName
        assertNotEquals(old1, prot1)
        assertNotEquals(old2, prot2)
        assertTrue(storage.attachmentFileExists(prot1))
        assertTrue(storage.attachmentFileExists(prot2))
        assertFalse(storage.resolveAttachmentFile(prot1).readBytes().contentEquals(payload1))

        // 3) protected -> plain: decryptForUnprotect -> promote -> Room commit -> cleanupAfterCommit
        val revAfterProt = noteDao.getById(noteId)!!.revision
        val stagedToPlain = (coordinator.stageChangeProtection(
            noteId = noteId,
            targetProtected = false,
            expectedRevision = revAfterProt
        ) as AppResult.Success).value
        assertEquals(2, stagedToPlain.files.size)
        assertTrue(stagedToPlain.files.all { !it.newIsEncrypted })
        assertTrue(storage.attachmentFileExists(prot1))
        assertTrue(storage.attachmentFileExists(prot2))

        assertEquals(AppResult.Success(Unit), coordinator.promoteNewFiles(stagedToPlain))
        val switchedToPlain = noteDao.switchProtectionCas(
            noteId = noteId,
            targetProtected = false,
            plainContent = "body",
            encryptedContent = null,
            expectedRevision = revAfterProt,
            updatedAt = ++currentTime,
            attachmentUpdates = stagedToPlain.files.map {
                AttachmentProtectionUpdate(
                    attachmentId = it.attachmentId,
                    storageName = it.newStorageName,
                    isEncrypted = it.newIsEncrypted,
                    sizeBytes = it.plaintextSizeBytes
                )
            }
        )
        assertTrue(switchedToPlain)

        coordinator.cleanupAfterCommit(stagedToPlain)
        assertFalse(storage.attachmentFileExists(prot1))
        assertFalse(storage.attachmentFileExists(prot2))
        val final1 = attachmentDao.getById(id1)!!.storageName
        val final2 = attachmentDao.getById(id2)!!.storageName
        assertArrayEquals(payload1, storage.resolveAttachmentFile(final1).readBytes())
        assertArrayEquals(payload2, storage.resolveAttachmentFile(final2).readBytes())
    }

    @Test
    fun fileTransitionCoordinatorCleansUpAllStagingAndPromotedOnMidBatchFailureAndSupportsReentrantLock() = runBlocking {
        val noteId = insertNote(isProtected = false, revision = 0L)
        val uri1 = TestUri.of("content://test.provider/fail/1")
        val uri2 = TestUri.of("content://test.provider/fail/2")
        inputSource.register(uri1, "one".toByteArray())
        inputSource.register(uri2, "two".toByteArray())
        val id1 = (repository.attach(noteId, uri1, "1.txt", "text/plain") as AppResult.Success).value
        val id2 = (repository.attach(noteId, uri2, "2.txt", "text/plain") as AppResult.Success).value
        val old1 = attachmentDao.getById(id1)!!.storageName
        val old2 = attachmentDao.getById(id2)!!.storageName

        // Fail on the 2nd attachment during stageChangeProtection -> 1st staging file cleaned up, old intact
        var seenCount = 0
        cryptoService.onEncryptStart = { _, _ ->
            seenCount++
            if (seenCount == 2) {
                cryptoService.forcedEncryptError = CryptoError.IO_ERROR
            }
        }
        assertEquals(
            AppResult.Failure(AppFailure.STORAGE_FAILURE),
            coordinator.stageChangeProtection(noteId, targetProtected = true, expectedRevision = 2L)
        )
        cryptoService.forcedEncryptError = null
        cryptoService.onEncryptStart = null
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(setOf(old1, old2), storage.attachmentsDir.listFiles().orEmpty().map { it.name }.toSet())

        // Revision / state checks
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            coordinator.stageChangeProtection(noteId, targetProtected = true, expectedRevision = 99L)
        )
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            coordinator.stageChangeProtection(noteId, targetProtected = false, expectedRevision = 2L)
        )
        assertEquals(
            AppResult.Failure(AppFailure.NOT_FOUND),
            coordinator.stageChangeProtection(UUID.randomUUID(), targetProtected = true, expectedRevision = 0L)
        )

        // Fail on 2nd attachment during promoteNewFiles (missing 2nd staging file) -> 1st promoted file rolled back
        val staged = (coordinator.stageChangeProtection(noteId, targetProtected = true, expectedRevision = 2L) as AppResult.Success).value
        assertTrue(storage.resolveStagingFile(staged.files[1].newStorageName).delete())
        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), coordinator.promoteNewFiles(staged))
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(setOf(old1, old2), storage.attachmentsDir.listFiles().orEmpty().map { it.name }.toSet())

        // Reentrant KeyedMutex test: outer lock + coordinator inside works without deadlock,
        // while a concurrent attach waits until outer lock completes.
        val insideLock = CompletableDeferred<Unit>()
        val releaseOuter = CompletableDeferred<Unit>()
        val attachCompletedBeforeRelease = AtomicBoolean(false)
        val outerJob = async {
            keyedMutex.withLock(noteId) {
                val innerStaged = coordinator.stageChangeProtection(noteId, targetProtected = true, expectedRevision = 2L)
                assertTrue(innerStaged is AppResult.Success)
                insideLock.complete(Unit)
                releaseOuter.await()
                coordinator.abortBeforeCommit((innerStaged as AppResult.Success).value)
            }
        }
        insideLock.await()
        val concurrentAttach = async {
            val res = repository.attach(noteId, uri1, "after-lock.txt", "text/plain")
            attachCompletedBeforeRelease.set(!releaseOuter.isCompleted)
            res
        }
        delay(50L)
        assertFalse(concurrentAttach.isCompleted)
        releaseOuter.complete(Unit)
        outerJob.await()
        assertTrue(concurrentAttach.await() is AppResult.Success)
        assertFalse(attachCompletedBeforeRelease.get())
    }

    private suspend fun createUnlockedSessionManager(): SessionManager {
        val dsFile = File(tempFolder.root, "vault_${UUID.randomUUID()}.preferences_pb")
        val job = SupervisorJob()
        activeJobs += job
        val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { dsFile }
        )
        val vaultRepo = VaultStateRepository(ds)
        val verifier = PinVerifier(iterations = 1_000)
        val record = verifier.createVerifier(TEST_PIN)
        assertTrue(vaultRepo.beginProvisioning(record) is VaultStorageResult.Ok)
        assertTrue(vaultRepo.markReady() is VaultStorageResult.Ok)
        val manager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = vaultRepo,
            monotonicClock = MonotonicClock { 1_000L }
        )
        assertTrue(manager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)
        return manager
    }

    private suspend fun insertNote(
        isProtected: Boolean,
        revision: Long = 0L,
        updatedAt: Long = 100L
    ): UUID {
        val id = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = id,
                title = if (isProtected) "Protected" else "Ordinary",
                plainContent = if (isProtected) null else "body",
                encryptedContent = if (isProtected) byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1) else null,
                isProtected = isProtected,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = updatedAt,
                revision = revision
            )
        )
        return id
    }

    private suspend fun issueLease(noteId: UUID): ProtectedEditLease {
        val token = (sessionManager.reauthenticateWithPin(
            noteId,
            ProtectedAction.OPEN,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        return sessionManager.consumeOpenTokenAndIssueLease(token, noteId)!!
    }

    private class TrackedCloseInputStream(
        bytes: ByteArray,
        private val closedFlag: AtomicBoolean
    ) : InputStream() {
        private val delegate = bytes.inputStream()

        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun close() {
            closedFlag.set(true)
            delegate.close()
        }
    }

    private class SyntheticByteStream(private val totalBytes: Long) : InputStream() {
        private var delivered = 0L

        override fun read(): Int {
            if (delivered >= totalBytes) return -1
            delivered++
            return 0x42
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (delivered >= totalBytes) return -1
            val count = minOf(len.toLong(), totalBytes - delivered).toInt()
            b.fill(0x42, off, off + count)
            delivered += count
            return count
        }
    }

    private class FakeAttachmentStreamSource : AttachmentStreamSource {
        private val streamReader = PickedInputStreamReader(ioDispatcher = Dispatchers.Unconfined)
        private val streams = HashMap<String, () -> InputStream>()

        fun register(uri: Uri, bytes: ByteArray) {
            streams[uri.toString()] = { bytes.inputStream() }
        }

        fun registerStream(uri: Uri, factory: () -> InputStream) {
            streams[uri.toString()] = factory
        }

        override suspend fun copyTo(uri: Uri, output: OutputStream, maxBytes: Long): AppResult<Long> {
            val factory = streams[uri.toString()] ?: return AppResult.Failure(AppFailure.INVALID_INPUT)
            return streamReader.copyTo(factory(), output, maxBytes)
        }

        override suspend fun <T> withOpenInputStream(
            uri: Uri,
            block: suspend (InputStream) -> AppResult<T>
        ): AppResult<T> {
            val factory = streams[uri.toString()] ?: return AppResult.Failure(AppFailure.INVALID_INPUT)
            return factory().use { block(it) }
        }
    }

    /**
     * Test-only JCA AES-256-GCM implementation of [AttachmentCryptoService] for JVM unit tests.
     */
    private class TestJcaAttachmentCryptoService : AttachmentCryptoService {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val random = SecureRandom()
        val encryptCalls = AtomicInteger(0)
        var onEncryptStart: ((File, AttachmentCryptoContext) -> Unit)? = null
        var forcedEncryptError: CryptoError? = null

        override fun encrypt(
            input: InputStream,
            encryptedStaging: File,
            context: AttachmentCryptoContext
        ): CryptoResult<FileCryptoReceipt> {
            encryptCalls.incrementAndGet()
            onEncryptStart?.invoke(encryptedStaging, context)
            forcedEncryptError?.let { return CryptoResult.Err(it) }

            val plaintext = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                total += n
                if (total > MAX_ATTACHMENT_SIZE_BYTES) {
                    return CryptoResult.Err(CryptoError.SIZE_LIMIT_EXCEEDED)
                }
                plaintext.write(buf, 0, n)
            }

            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad(context))
            val ciphertextAndTag = cipher.doFinal(plaintext.toByteArray())

            Files.newOutputStream(
                encryptedStaging.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            ).use { out ->
                out.write(MAGIC)
                out.write(iv)
                out.write(ciphertextAndTag)
            }
            return CryptoResult.Ok(FileCryptoReceipt(total))
        }

        override fun decryptForUnprotect(
            encryptedFile: File,
            plaintextStaging: File,
            context: AttachmentCryptoContext
        ): CryptoResult<FileCryptoReceipt> {
            val all = encryptedFile.readBytes()
            if (all.size < 4 + 12 + 16 || !all.copyOfRange(0, 4).contentEquals(MAGIC)) {
                return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
            }
            val iv = all.copyOfRange(4, 16)
            val ct = all.copyOfRange(16, all.size)
            val plain = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD(aad(context))
                cipher.doFinal(ct)
            } catch (_: AEADBadTagException) {
                return CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED)
            }
            Files.newOutputStream(
                plaintextStaging.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            ).use { out ->
                out.write(plain)
            }
            return CryptoResult.Ok(FileCryptoReceipt(plain.size.toLong()))
        }

        private fun aad(context: AttachmentCryptoContext): ByteArray =
            ByteBuffer.allocate(32)
                .putLong(context.noteId.mostSignificantBits)
                .putLong(context.noteId.leastSignificantBits)
                .putLong(context.attachmentId.mostSignificantBits)
                .putLong(context.attachmentId.leastSignificantBits)
                .array()

        private companion object {
            val MAGIC = byteArrayOf(0x53, 0x4E, 0x43, 0x46)
        }
    }

    private class FakeAttachmentDao(private val noteDao: FakeNoteDao) : AttachmentDao {
        private val items = linkedMapOf<UUID, AttachmentEntity>()
        private val state = MutableStateFlow<List<AttachmentEntity>>(emptyList())
        var onBeforeInsert: (() -> Unit)? = null

        private fun notifyChanged() {
            state.value = items.values.sortedWith(
                compareBy<AttachmentEntity> { it.createdAt }.thenBy { it.id.toString() }
            )
        }

        override fun observeByNoteId(noteId: UUID): Flow<List<AttachmentEntity>> =
            state.map { list -> list.filter { it.noteId == noteId } }

        override suspend fun getByNoteId(noteId: UUID): List<AttachmentEntity> =
            state.value.filter { it.noteId == noteId }

        override suspend fun getById(id: UUID): AttachmentEntity? = items[id]

        override suspend fun getAllStorageNames(): List<String> =
            items.values.map { it.storageName }

        override suspend fun insertAttachmentRow(attachment: AttachmentEntity) {
            onBeforeInsert?.invoke()
            require(items.values.none { it.storageName == attachment.storageName }) {
                "Duplicate storageName"
            }
            items[attachment.id] = attachment
            notifyChanged()
        }

        override suspend fun deleteAttachmentRow(attachmentId: UUID): Int =
            if (items.remove(attachmentId) != null) {
                notifyChanged()
                1
            } else {
                0
            }

        override suspend fun bumpNoteRevisionForAttachmentCas(
            noteId: UUID,
            expectedRevision: Long,
            expectedProtected: Boolean,
            updatedAt: Long
        ): Int = noteDao.bumpRevisionCas(noteId, expectedRevision, expectedProtected, updatedAt)

        fun applyProtectionSwitch(noteId: UUID, updates: List<AttachmentProtectionUpdate>) {
            for (u in updates) {
                val existing = items[u.attachmentId] ?: continue
                if (existing.noteId == noteId) {
                    items[u.attachmentId] = existing.copy(
                        storageName = u.storageName,
                        isEncrypted = u.isEncrypted,
                        sizeBytes = u.sizeBytes
                    )
                }
            }
            notifyChanged()
        }

        fun getIdsForNote(noteId: UUID): List<UUID> =
            items.values.filter { it.noteId == noteId }.map { it.id }
    }

    private class FakeNoteDao : NoteDao {
        private val notes = linkedMapOf<UUID, NoteEntity>()
        lateinit var attachmentDaoRef: FakeAttachmentDao

        fun bumpRevisionCas(
            noteId: UUID,
            expectedRevision: Long,
            expectedProtected: Boolean,
            updatedAt: Long
        ): Int {
            val current = notes[noteId] ?: return 0
            if (current.revision != expectedRevision || current.isProtected != expectedProtected) {
                return 0
            }
            notes[noteId] = current.copy(revision = current.revision + 1L, updatedAt = updatedAt)
            return 1
        }

        override suspend fun insertNoteRow(note: NoteEntity) {
            notes[note.id] = note
        }

        override fun observeAllMetadata(): Flow<List<NoteMetadata>> = MutableStateFlow(emptyList())
        override suspend fun getAllMetadata(): List<NoteMetadata> = emptyList()
        override fun observeMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>> = MutableStateFlow(emptyList())
        override fun observeFavoriteMetadata(): Flow<List<NoteMetadata>> = MutableStateFlow(emptyList())
        override fun observeFavoriteMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>> = MutableStateFlow(emptyList())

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

        override suspend fun getById(id: UUID): NoteEntity? = notes[id]
        override suspend fun getOrdinaryBody(id: UUID): OrdinaryNoteBody? = null
        override fun observeSearchByPattern(pattern: String): Flow<List<NoteMetadata>> = MutableStateFlow(emptyList())
        override suspend fun searchByPattern(pattern: String): List<NoteMetadata> = emptyList()
        override fun observeSearchCandidates(): Flow<List<NoteSearchCandidate>> = MutableStateFlow(emptyList())
        override suspend fun getSearchCandidates(): List<NoteSearchCandidate> = emptyList()
        override suspend fun updateOrdinaryBodyRowCas(id: UUID, plainContent: String, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun updateProtectedBodyRowCas(id: UUID, encryptedContent: ByteArray, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun renameNoteRowCas(id: UUID, title: String, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun setFavoriteRowCas(id: UUID, isFavorite: Boolean, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun setCategoryRowCas(id: UUID, categoryId: UUID?, expectedRevision: Long, updatedAt: Long): Int = 0
        override suspend fun deleteById(id: UUID): Int = 0
        override suspend fun deleteOrdinaryById(id: UUID): Int = 0
        override suspend fun getAttachmentIdsForNote(noteId: UUID): List<UUID> =
            if (::attachmentDaoRef.isInitialized) attachmentDaoRef.getIdsForNote(noteId) else emptyList()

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
            if (current.isProtected != expectedCurrentProtected || current.revision != expectedRevision) {
                return 0
            }
            notes[noteId] = current.copy(
                isProtected = targetProtected,
                plainContent = plainContent,
                encryptedContent = encryptedContent,
                revision = current.revision + 1L,
                updatedAt = updatedAt
            )
            return 1
        }

        override suspend fun updateAttachmentForProtectionSwitch(
            attachmentId: UUID,
            noteId: UUID,
            storageName: String,
            isEncrypted: Boolean,
            sizeBytes: Long
        ): Int = 1

        override suspend fun switchProtectionCas(
            noteId: UUID,
            targetProtected: Boolean,
            plainContent: String?,
            encryptedContent: ByteArray?,
            expectedRevision: Long,
            updatedAt: Long,
            attachmentUpdates: List<AttachmentProtectionUpdate>
        ): Boolean {
            val updated = updateNoteProtectionRowCas(
                noteId = noteId,
                expectedCurrentProtected = !targetProtected,
                targetProtected = targetProtected,
                plainContent = plainContent,
                encryptedContent = encryptedContent,
                expectedRevision = expectedRevision,
                updatedAt = updatedAt
            )
            if (updated != 1) return false
            if (::attachmentDaoRef.isInitialized) {
                attachmentDaoRef.applyProtectionSwitch(noteId, attachmentUpdates)
            }
            return true
        }
    }

    init {
        // Initialized in setUp; kept for companion access.
    }

    companion object {
        private const val TEST_PIN = "135790"
    }
}
