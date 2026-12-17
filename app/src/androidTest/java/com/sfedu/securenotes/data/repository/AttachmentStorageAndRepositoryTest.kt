package com.sfedu.securenotes.data.repository

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.app.AppContainer
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionUnlockResult
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.VaultStorageResult
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.core.files.ContentResolverInputSource
import com.sfedu.securenotes.core.files.MAX_ATTACHMENT_SIZE_BYTES
import com.sfedu.securenotes.core.files.PickedInputStreamReader
import com.sfedu.securenotes.core.files.PrivateAttachmentStorage
import com.sfedu.securenotes.core.files.TestAttachmentContentProvider
import com.sfedu.securenotes.crypto.api.CryptoFactory
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AttachmentStorageAndRepositoryTest {

    private lateinit var context: Context
    private lateinit var testRootDir: File
    private lateinit var db: AppDatabase
    private lateinit var sessionManager: SessionManager
    private lateinit var storage: PrivateAttachmentStorage
    private lateinit var repository: RoomAttachmentRepository
    private val activeJobs = mutableListOf<Job>()
    private val createdProviderUris = mutableListOf<Uri>()
    private var currentTime = 5_000L

    @Before
    fun setUp() = runBlocking {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testRootDir = File(context.filesDir, "sn41_test_${UUID.randomUUID()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        sessionManager = createUnlockedSessionManager()
        storage = PrivateAttachmentStorage(rootDir = testRootDir)
        val inputSource = ContentResolverInputSource(
            contentResolver = context.contentResolver,
            streamReader = PickedInputStreamReader()
        )
        repository = RoomAttachmentRepository(
            noteDao = db.noteDao(),
            attachmentDao = db.attachmentDao(),
            sessionManager = sessionManager,
            transactionRunner = RoomTransactionRunner(db),
            inputSource = inputSource,
            storage = storage,
            keyedMutex = KeyedMutex(),
            attachmentCryptoService = CryptoFactory.create(context).attachments,
            clock = { ++currentTime }
        )
    }

    @After
    fun tearDown() {
        runBlocking {
            createdProviderUris.forEach { uri ->
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            createdProviderUris.clear()
            activeJobs.forEach { it.cancelAndJoin() }
            activeJobs.clear()
        }
        db.close()
        testRootDir.deleteRecursively()
    }

    @Test
    fun attachObserveAndDeleteOrdinaryAttachmentWithRealContentResolverAndRoom() = runBlocking {
        val noteId = insertOrdinaryNote()
        val payload = "Real ContentResolver attachment payload".toByteArray(Charsets.UTF_8)
        val uri = buildProviderUri(
            path = "file/sample_${UUID.randomUUID()}.txt",
            displayName = "ignored-by-repo.txt",
            reportedSize = payload.size.toLong(),
            mimeType = "text/plain"
        )
        createdProviderUris += uri
        context.contentResolver.openOutputStream(uri, "w")!!.use { out ->
            out.write(payload)
        }

        val attachResult = repository.attach(
            noteId = noteId,
            inputUri = uri,
            displayName = "notes-attachment.txt",
            mimeType = "text/plain; charset=utf-8"
        )
        assertTrue(attachResult is AppResult.Success)
        val attachmentId = (attachResult as AppResult.Success).value

        val summaries = repository.observeAttachments(noteId).first()
        assertEquals(1, summaries.size)
        val summary = summaries.single()
        assertEquals(attachmentId, summary.id)
        assertEquals(noteId, summary.noteId)
        assertEquals("notes-attachment.txt", summary.displayName)
        assertEquals("text/plain", summary.mimeType)
        assertEquals(payload.size.toLong(), summary.sizeBytes)

        val entity = db.attachmentDao().getById(attachmentId)!!
        assertFalse(entity.storageName.contains("notes-attachment"))
        assertFalse(entity.isEncrypted)

        val physicalFile = storage.resolveAttachmentFile(entity.storageName)
        assertTrue(physicalFile.isFile)
        assertArrayEquals(payload, physicalFile.readBytes())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val noteAfterAttach = db.noteDao().getById(noteId)!!
        assertEquals(1L, noteAfterAttach.revision)
        assertEquals(entity.createdAt, noteAfterAttach.updatedAt)

        assertEquals(AppResult.Success(Unit), repository.deleteAttachment(attachmentId))
        assertTrue(repository.observeAttachments(noteId).first().isEmpty())
        assertNull(db.attachmentDao().getById(attachmentId))
        assertFalse(physicalFile.exists())
        assertEquals(2L, db.noteDao().getById(noteId)!!.revision)
    }

    @Test
    fun streamingProviderEnforces50MbLimitAndDeletesStagingOnOverflow() = runBlocking {
        val noteId = insertOrdinaryNote()

        val exactUri = buildProviderUri(
            path = "stream",
            displayName = "exact50mb.bin",
            reportedSize = 1L,
            mimeType = "application/octet-stream",
            streamSizeBytes = MAX_ATTACHMENT_SIZE_BYTES
        )
        val exactResult = repository.attach(
            noteId = noteId,
            inputUri = exactUri,
            displayName = "exact50mb.bin",
            mimeType = "application/octet-stream"
        )
        assertTrue(exactResult is AppResult.Success)
        val exactId = (exactResult as AppResult.Success).value
        val exactEntity = db.attachmentDao().getById(exactId)!!
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, exactEntity.sizeBytes)
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, storage.resolveAttachmentFile(exactEntity.storageName).length())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val overUri = buildProviderUri(
            path = "stream",
            displayName = "overflow.bin",
            reportedSize = 1L,
            mimeType = "application/octet-stream",
            streamSizeBytes = MAX_ATTACHMENT_SIZE_BYTES + 1L
        )
        val overResult = repository.attach(
            noteId = noteId,
            inputUri = overUri,
            displayName = "overflow.bin",
            mimeType = "application/octet-stream"
        )
        assertEquals(AppResult.Failure(AppFailure.FILE_TOO_LARGE), overResult)
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, storage.attachmentsDir.listFiles().orEmpty().size)
        assertEquals(1, db.attachmentDao().getByNoteId(noteId).size)
        assertEquals(1L, db.noteDao().getById(noteId)!!.revision)
    }

    @Test
    fun sanitizesMetadataPreventsTraversalAndEnforcesSessionAndReconciliation() = runBlocking {
        val noteId = insertOrdinaryNote()
        val payload = "Sanitized payload".toByteArray(Charsets.UTF_8)
        val uri = buildProviderUri(
            path = "file/san_${UUID.randomUUID()}.bin",
            displayName = "ignored",
            reportedSize = payload.size.toLong(),
            mimeType = "application/octet-stream"
        )
        createdProviderUris += uri
        context.contentResolver.openOutputStream(uri, "w")!!.use { out ->
            out.write(payload)
        }

        val attachResult = repository.attach(
            noteId = noteId,
            inputUri = uri,
            displayName = "../../etc/passwd\u0000.pdf",
            mimeType = "application/pdf\r\nX-Injected: 1"
        )
        assertTrue(attachResult is AppResult.Success)
        val id = (attachResult as AppResult.Success).value
        val summary = repository.observeAttachments(noteId).first().single()
        assertFalse(summary.displayName.contains('/'))
        assertFalse(summary.displayName.contains('\\'))
        assertFalse(summary.displayName.contains('\u0000'))
        assertNull(summary.mimeType)

        val storageName = db.attachmentDao().getById(id)!!.storageName
        assertFalse(storageName.contains("passwd"))

        var threwTraversal = false
        try {
            storage.resolveAttachmentFile("../escape")
        } catch (_: IllegalArgumentException) {
            threwTraversal = true
        }
        assertTrue(threwTraversal)

        // Reconciliation cleans up staging + unreferenced attachment files while preserving committed file
        val orphanStaging = storage.resolveStagingFile(UUID.randomUUID().toString()).apply { writeText("staging") }
        val orphanAttachment = storage.resolveAttachmentFile(UUID.randomUUID().toString()).apply { writeText("orphan") }
        val report = (repository.reconcileOrphanFiles() as AppResult.Success).value
        assertEquals(1, report.deletedStagingCount)
        assertEquals(1, report.deletedOrphanAttachmentsCount)
        assertTrue(report.missingReferencedStorageNames.isEmpty())
        assertFalse(orphanStaging.exists())
        assertFalse(orphanAttachment.exists())
        assertTrue(storage.attachmentFileExists(storageName))

        // Protected note rejects null lease and session lock hides observed attachments
        val protectedId = insertProtectedNote()
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(protectedId, uri, "prot.txt", "text/plain", lease = null)
        )
        val token = (sessionManager.reauthenticateWithPin(
            protectedId,
            ProtectedAction.OPEN,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        val lease = sessionManager.consumeOpenTokenAndIssueLease(token, protectedId)!!
        assertEquals(
            AppResult.Failure(AppFailure.INTERNAL_ERROR),
            repository.attach(protectedId, uri, "prot.txt", "text/plain", lease = lease)
        )

        sessionManager.lock()
        assertTrue(repository.observeAttachments(noteId).first().isEmpty())
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, uri, "locked.txt", "text/plain")
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.deleteAttachment(id)
        )
        assertTrue(storage.attachmentFileExists(storageName))
    }

    @Test
    fun appContainerWiresPrivateAttachmentStorageAndAttachmentRepository() {
        val container = AppContainer(context)
        assertEquals(
            context.filesDir.canonicalFile,
            container.privateAttachmentStorage.attachmentsDir.parentFile?.canonicalFile
        )
        assertEquals(
            context.filesDir.canonicalFile,
            container.privateAttachmentStorage.stagingDir.parentFile?.canonicalFile
        )
        assertNotNull(container.attachmentRepository)
    }

    private suspend fun createUnlockedSessionManager(): SessionManager {
        val dsFile = File(testRootDir, "vault_${UUID.randomUUID()}.preferences_pb")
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

    private suspend fun insertOrdinaryNote(): UUID {
        val id = UUID.randomUUID()
        db.noteDao().insert(
            NoteEntity(
                id = id,
                title = "Ordinary",
                plainContent = "body",
                encryptedContent = null,
                isProtected = false,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 100L,
                revision = 0L
            )
        )
        return id
    }

    private suspend fun insertProtectedNote(): UUID {
        val id = UUID.randomUUID()
        db.noteDao().insert(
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
                revision = 0L
            )
        )
        return id
    }

    private fun buildProviderUri(
        path: String,
        displayName: String? = null,
        reportedSize: Long? = null,
        mimeType: String? = null,
        streamSizeBytes: Long? = null
    ): Uri {
        val builder = Uri.Builder()
            .scheme("content")
            .authority(TestAttachmentContentProvider.AUTHORITY)
            .appendEncodedPath(path)
        if (displayName != null) {
            builder.appendQueryParameter("displayName", displayName)
        }
        if (reportedSize != null) {
            builder.appendQueryParameter("reportedSize", reportedSize.toString())
        }
        if (mimeType != null) {
            builder.appendQueryParameter("mimeType", mimeType)
        }
        if (streamSizeBytes != null) {
            builder.appendQueryParameter("size", streamSizeBytes.toString())
        }
        return builder.build()
    }

    companion object {
        private const val TEST_PIN = "135790"
    }
}
