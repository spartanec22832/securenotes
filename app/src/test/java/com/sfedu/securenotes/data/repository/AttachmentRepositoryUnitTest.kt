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
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.AttachmentSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class AttachmentRepositoryUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<Job>()

    private lateinit var noteDao: FakeNoteDao
    private lateinit var attachmentDao: FakeAttachmentDao
    private lateinit var sessionManager: SessionManager
    private lateinit var inputSource: FakeAttachmentStreamSource
    private lateinit var storage: PrivateAttachmentStorage
    private lateinit var repository: RoomAttachmentRepository
    private var currentTime = 1_000L

    @Before
    fun setUp() = runBlocking {
        noteDao = FakeNoteDao()
        attachmentDao = FakeAttachmentDao(noteDao)
        sessionManager = createUnlockedSessionManager()
        inputSource = FakeAttachmentStreamSource()
        storage = PrivateAttachmentStorage(rootDir = tempFolder.root)
        val txMutex = Mutex()
        repository = RoomAttachmentRepository(
            noteDao = noteDao,
            attachmentDao = attachmentDao,
            sessionManager = sessionManager,
            transactionRunner = object : TransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T =
                    txMutex.withLock { block() }
            },
            inputSource = inputSource,
            storage = storage,
            keyedMutex = KeyedMutex(),
            attachmentCryptoService = object : AttachmentCryptoService {
                override fun encrypt(
                    input: InputStream,
                    encryptedStaging: File,
                    context: AttachmentCryptoContext
                ): CryptoResult<FileCryptoReceipt> = CryptoResult.Err(CryptoError.INTERNAL_ERROR)

                override fun decryptForUnprotect(
                    encryptedFile: File,
                    plaintextStaging: File,
                    context: AttachmentCryptoContext
                ): CryptoResult<FileCryptoReceipt> = CryptoResult.Err(CryptoError.INTERNAL_ERROR)
            },
            clock = { ++currentTime }
        )
    }

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    @Test
    fun attachObserveAndDeleteOrdinaryAttachmentUpdatesRoomAndFiles() = runBlocking {
        val noteId = insertOrdinaryNote(revision = 0L, updatedAt = 500L)
        val payload = "Hello attachment payload".toByteArray(Charsets.UTF_8)
        val uri = TestUri.of("content://test.provider/doc/1")
        inputSource.register(uri, payload)

        val attachResult = repository.attach(
            noteId = noteId,
            inputUri = uri,
            displayName = "report.txt",
            mimeType = "text/plain"
        )
        assertTrue(attachResult is AppResult.Success)
        val attachmentId = (attachResult as AppResult.Success).value

        val summaries = repository.observeAttachments(noteId).first()
        assertEquals(1, summaries.size)
        val summary = summaries.single()
        assertEquals(attachmentId, summary.id)
        assertEquals(noteId, summary.noteId)
        assertEquals("report.txt", summary.displayName)
        assertEquals("text/plain", summary.mimeType)
        assertEquals(payload.size.toLong(), summary.sizeBytes)

        val summaryFieldNames = AttachmentSummary::class.java.declaredFields.map { it.name }.toSet()
        assertFalse(summaryFieldNames.contains("storageName"))

        val entity = attachmentDao.getById(attachmentId)!!
        assertFalse(entity.storageName.contains("report"))
        assertFalse(entity.isEncrypted)
        assertFalse(summary.toString().contains(entity.storageName))

        val storedFile = storage.resolveAttachmentFile(entity.storageName)
        assertTrue(storedFile.isFile)
        assertArrayEquals(payload, storedFile.readBytes())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val updatedNote = noteDao.getById(noteId)!!
        assertEquals(1L, updatedNote.revision)
        assertEquals(entity.createdAt, updatedNote.updatedAt)

        val deleteResult = repository.deleteAttachment(attachmentId)
        assertEquals(AppResult.Success(Unit), deleteResult)
        assertTrue(repository.observeAttachments(noteId).first().isEmpty())
        assertNull(attachmentDao.getById(attachmentId))
        assertFalse(storedFile.exists())

        val noteAfterDelete = noteDao.getById(noteId)!!
        assertEquals(2L, noteAfterDelete.revision)
        assertTrue(noteAfterDelete.updatedAt > updatedNote.updatedAt)
    }

    @Test
    fun enforces50MbLimitOnActuallyReadBytesAndCleansUpStagingOnOverflow() = runBlocking {
        val noteId = insertOrdinaryNote()

        val exactMaxUri = TestUri.of("content://test.provider/exact")
        inputSource.registerStream(exactMaxUri) { SyntheticByteStream(MAX_ATTACHMENT_SIZE_BYTES) }
        val exactResult = repository.attach(
            noteId = noteId,
            inputUri = exactMaxUri,
            displayName = "exact50mb.bin",
            mimeType = "application/octet-stream"
        )
        assertTrue(exactResult is AppResult.Success)
        val exactId = (exactResult as AppResult.Success).value
        val exactEntity = attachmentDao.getById(exactId)!!
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, exactEntity.sizeBytes)
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, storage.resolveAttachmentFile(exactEntity.storageName).length())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val overMaxUri = TestUri.of("content://test.provider/over")
        inputSource.registerStream(overMaxUri) { SyntheticByteStream(MAX_ATTACHMENT_SIZE_BYTES + 1L) }
        val overResult = repository.attach(
            noteId = noteId,
            inputUri = overMaxUri,
            displayName = "too-big.bin",
            mimeType = "application/octet-stream"
        )
        assertEquals(AppResult.Failure(AppFailure.FILE_TOO_LARGE), overResult)
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, storage.attachmentsDir.listFiles().orEmpty().size)
        assertEquals(1, attachmentDao.getByNoteId(noteId).size)
        assertEquals(1L, noteDao.getById(noteId)!!.revision)
    }

    @Test
    fun sanitizesUntrustedDisplayNameAndRejectsPathTraversal() = runBlocking {
        val noteId = insertOrdinaryNote()
        val uri = TestUri.of("content://test.provider/traversal")
        inputSource.register(uri, "safe bytes".toByteArray())

        val result = repository.attach(
            noteId = noteId,
            inputUri = uri,
            displayName = "../../etc/passwd\u0000.txt",
            mimeType = "  TEXT/Plain; charset=utf-8  "
        )
        assertTrue(result is AppResult.Success)
        val summary = repository.observeAttachments(noteId).first().single()
        assertFalse(summary.displayName.contains('/'))
        assertFalse(summary.displayName.contains('\\'))
        assertFalse(summary.displayName.contains('\u0000'))
        assertEquals("text/plain", summary.mimeType)

        val entity = attachmentDao.getById(summary.id)!!
        assertFalse(entity.storageName.contains("passwd"))
        assertEquals(storage.attachmentsDir.canonicalFile, storage.resolveAttachmentFile(entity.storageName).parentFile)

        val invalidNames = listOf("../secret", "a/b", "a\\b", "..", ".", "", "   ", "bad\u0000name", "foo..bar")
        for (invalid in invalidNames) {
            assertFalse("Expected invalid storageName: $invalid", storage.isValidStorageName(invalid))
            var threw = false
            try {
                storage.resolveAttachmentFile(invalid)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("resolveAttachmentFile must throw for $invalid", threw)

            var stagingThrew = false
            try {
                storage.resolveStagingFile(invalid)
            } catch (_: IllegalArgumentException) {
                stagingThrew = true
            }
            assertTrue("resolveStagingFile must throw for $invalid", stagingThrew)

            assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), storage.deleteAttachmentFile(invalid))
            assertEquals(AppResult.Failure(AppFailure.INVALID_INPUT), storage.deleteStagingFile(invalid))
        }
    }

    @Test
    fun lockedAndMidOperationRevokedSessionRejectsMutationsAndHidesObservedData() = runBlocking {
        val noteId = insertOrdinaryNote()
        val initialUri = TestUri.of("content://test.provider/initial")
        inputSource.register(initialUri, "initial".toByteArray())
        val initialId = (repository.attach(noteId, initialUri, "init.txt", "text/plain") as AppResult.Success).value
        assertEquals(1, repository.observeAttachments(noteId).first().size)

        // Lock session: observe emits empty, attach and delete fail with ACCESS_DENIED
        sessionManager.lock()
        assertTrue(repository.observeAttachments(noteId).first().isEmpty())
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, initialUri, "blocked.txt", "text/plain")
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.deleteAttachment(initialId)
        )
        assertNotNull(attachmentDao.getById(initialId))

        // Unlock again, then lock mid-copy before Room commit
        assertTrue(sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)
        assertEquals(1, repository.observeAttachments(noteId).first().size)

        val copyStarted = CompletableDeferred<Unit>()
        val releaseCopy = CompletableDeferred<Unit>()
        val slowUri = TestUri.of("content://test.provider/slow")
        inputSource.registerHooked(slowUri, "late-bytes".toByteArray()) {
            copyStarted.complete(Unit)
            releaseCopy.await()
        }

        val attachJob = async {
            repository.attach(noteId, slowUri, "late.txt", "text/plain")
        }
        copyStarted.await()
        sessionManager.beginBackgroundLocking(pendingSave = null)
        releaseCopy.complete(Unit)

        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), attachJob.await())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, storage.attachmentsDir.listFiles().orEmpty().size)
        assertEquals(1, attachmentDao.getByNoteId(noteId).size)
        assertEquals(1L, noteDao.getById(noteId)!!.revision)
    }

    @Test
    fun protectedNoteChecksLeaseAndMissingNoteReturnsNotFound() = runBlocking {
        val missingNoteId = UUID.randomUUID()
        val uri = TestUri.of("content://test.provider/p1")
        inputSource.register(uri, "data".toByteArray())

        assertEquals(
            AppResult.Failure(AppFailure.NOT_FOUND),
            repository.attach(missingNoteId, uri, "x.txt", "text/plain")
        )
        assertEquals(
            AppResult.Failure(AppFailure.NOT_FOUND),
            repository.deleteAttachment(UUID.randomUUID())
        )

        val protectedId = insertProtectedNote()
        // Null lease -> ACCESS_DENIED
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(protectedId, uri, "secret.txt", "text/plain", lease = null)
        )
        // Wrong note lease -> ACCESS_DENIED
        val otherProtectedId = insertProtectedNote()
        val otherToken = (sessionManager.reauthenticateWithPin(
            otherProtectedId,
            ProtectedAction.OPEN,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        val wrongLease = sessionManager.consumeOpenTokenAndIssueLease(otherToken, otherProtectedId)!!
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(protectedId, uri, "secret.txt", "text/plain", lease = wrongLease)
        )

        // Valid lease -> safe INTERNAL_ERROR without writing files or Room until SN-42
        val validToken = (sessionManager.reauthenticateWithPin(
            protectedId,
            ProtectedAction.OPEN,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        val validLease = sessionManager.consumeOpenTokenAndIssueLease(validToken, protectedId)!!
        assertEquals(
            AppResult.Failure(AppFailure.INTERNAL_ERROR),
            repository.attach(protectedId, uri, "secret.txt", "text/plain", lease = validLease)
        )
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        // Protected attachment deletion requires valid lease
        val encStorageName = UUID.randomUUID().toString()
        storage.attachmentsDir.mkdirs()
        storage.resolveAttachmentFile(encStorageName).writeBytes(byteArrayOf(1, 2, 3))
        val protAttachmentId = UUID.randomUUID()
        attachmentDao.insertAttachmentRow(
            AttachmentEntity(
                id = protAttachmentId,
                noteId = protectedId,
                displayName = "enc.bin",
                mimeType = "application/octet-stream",
                sizeBytes = 3L,
                storageName = encStorageName,
                isEncrypted = true,
                createdAt = 100L
            )
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.deleteAttachment(protAttachmentId, lease = null)
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.deleteAttachment(protAttachmentId, lease = wrongLease)
        )
        assertTrue(storage.attachmentFileExists(encStorageName))

        assertEquals(
            AppResult.Success(Unit),
            repository.deleteAttachment(protAttachmentId, lease = validLease)
        )
        assertFalse(storage.attachmentFileExists(encStorageName))
        assertEquals(1L, noteDao.getById(protectedId)!!.revision)
    }

    @Test
    fun roomFailureCleansUpPromotedFileAndReconcileDeletesOrphansOnly() = runBlocking {
        val noteId = insertOrdinaryNote()
        val uri = TestUri.of("content://test.provider/r1")
        inputSource.register(uri, "committed".toByteArray())
        val committedId = (repository.attach(noteId, uri, "keep.txt", "text/plain") as AppResult.Success).value
        val committedStorageName = attachmentDao.getById(committedId)!!.storageName

        // Force Room error during next attach -> promoted file must be cleaned up
        attachmentDao.forcedError = IOException("Simulated Room commit error")
        val failedResult = repository.attach(noteId, uri, "fail.txt", "text/plain")
        assertEquals(AppResult.Failure(AppFailure.STORAGE_FAILURE), failedResult)
        assertEquals(setOf(committedStorageName), storage.attachmentsDir.listFiles().orEmpty().map { it.name }.toSet())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        // Create orphan staging and orphan attachment files, then reconcile via repository
        val orphanStaging = storage.resolveStagingFile(UUID.randomUUID().toString()).apply { writeText("temp") }
        val orphanAttachment = storage.resolveAttachmentFile(UUID.randomUUID().toString()).apply { writeText("orphan") }
        assertTrue(orphanStaging.exists())
        assertTrue(orphanAttachment.exists())

        val report = (repository.reconcileOrphanFiles() as AppResult.Success).value
        assertEquals(1, report.deletedStagingCount)
        assertEquals(1, report.deletedOrphanAttachmentsCount)
        assertTrue(report.missingReferencedStorageNames.isEmpty())
        assertFalse(orphanStaging.exists())
        assertFalse(orphanAttachment.exists())
        assertTrue(storage.attachmentFileExists(committedStorageName))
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

    private suspend fun insertOrdinaryNote(revision: Long = 0L, updatedAt: Long = 100L): UUID {
        val id = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = id,
                title = "Ordinary",
                plainContent = "body",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = updatedAt,
                revision = revision
            )
        )
        return id
    }

    private suspend fun insertProtectedNote(revision: Long = 0L): UUID {
        val id = UUID.randomUUID()
        noteDao.insert(
            NoteEntity(
                id = id,
                title = "Protected",
                plainContent = null,
                encryptedContent = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 2),
                isProtected = true,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 100L,
                revision = revision
            )
        )
        return id
    }

    private class FakeAttachmentStreamSource : AttachmentStreamSource {
        private val streamReader = PickedInputStreamReader(ioDispatcher = Dispatchers.Unconfined)
        private val streams = HashMap<String, () -> InputStream>()
        private val hooks = HashMap<String, suspend () -> Unit>()

        fun register(uri: Uri, bytes: ByteArray) {
            streams[uri.toString()] = { bytes.inputStream() }
        }

        fun registerStream(uri: Uri, factory: () -> InputStream) {
            streams[uri.toString()] = factory
        }

        fun registerHooked(uri: Uri, bytes: ByteArray, beforeCopy: suspend () -> Unit) {
            streams[uri.toString()] = { bytes.inputStream() }
            hooks[uri.toString()] = beforeCopy
        }

        override suspend fun copyTo(uri: Uri, output: OutputStream, maxBytes: Long): AppResult<Long> {
            hooks[uri.toString()]?.invoke()
            val factory = streams[uri.toString()] ?: return AppResult.Failure(AppFailure.INVALID_INPUT)
            return streamReader.copyTo(factory(), output, maxBytes)
        }

        override suspend fun <T> withOpenInputStream(
            uri: Uri,
            block: suspend (InputStream) -> AppResult<T>
        ): AppResult<T> {
            hooks[uri.toString()]?.invoke()
            val factory = streams[uri.toString()] ?: return AppResult.Failure(AppFailure.INVALID_INPUT)
            return factory().use { stream -> block(stream) }
        }
    }

    private class SyntheticByteStream(private val totalBytes: Long) : InputStream() {
        private var delivered = 0L

        override fun read(): Int {
            if (delivered >= totalBytes) return -1
            delivered++
            return 0x41
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (delivered >= totalBytes) return -1
            val count = minOf(len.toLong(), totalBytes - delivered).toInt()
            b.fill(0x41, off, off + count)
            delivered += count
            return count
        }
    }

    private class FakeAttachmentDao(private val noteDao: FakeNoteDao) : AttachmentDao {
        private val items = linkedMapOf<UUID, AttachmentEntity>()
        private val state = MutableStateFlow<List<AttachmentEntity>>(emptyList())
        var forcedError: Throwable? = null

        private fun checkError() {
            val err = forcedError
            if (err != null) {
                forcedError = null
                throw err
            }
        }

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
            checkError()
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
        ): Int {
            checkError()
            return noteDao.bumpRevisionCas(noteId, expectedRevision, expectedProtected, updatedAt)
        }
    }

    private class FakeNoteDao : NoteDao {
        private val notes = linkedMapOf<UUID, NoteEntity>()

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

    companion object {
        private const val TEST_PIN = "135790"
    }
}
