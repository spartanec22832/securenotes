package com.sfedu.securenotes.data.repository

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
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
import com.sfedu.securenotes.core.files.AttachmentFileTransitionCoordinator
import com.sfedu.securenotes.core.files.ContentResolverInputSource
import com.sfedu.securenotes.core.files.MAX_ATTACHMENT_SIZE_BYTES
import com.sfedu.securenotes.core.files.PickedInputStreamReader
import com.sfedu.securenotes.core.files.PrivateAttachmentStorage
import com.sfedu.securenotes.core.files.TestAttachmentContentProvider
import com.sfedu.securenotes.crypto.api.AttachmentCryptoContext
import com.sfedu.securenotes.crypto.api.AttachmentCryptoService
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.FileCryptoReceipt
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.local.AttachmentProtectionUpdate
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(AndroidJUnit4::class)
class ProtectedAttachmentTransitionInstrumentedTest {

    private lateinit var context: Context
    private lateinit var testRootDir: File
    private lateinit var db: AppDatabase
    private lateinit var sessionManager: SessionManager
    private lateinit var storage: PrivateAttachmentStorage
    private lateinit var cryptoService: IsolatedAliasKeystoreAttachmentCryptoService
    private lateinit var noteCryptoService: IsolatedAliasKeystoreNoteCryptoService
    private lateinit var repository: RoomAttachmentRepository
    private lateinit var coordinator: AttachmentFileTransitionCoordinator
    private lateinit var protectedNoteUseCases: ProtectedNoteUseCasesImpl
    private val activeJobs = mutableListOf<Job>()
    private val createdProviderUris = mutableListOf<Uri>()
    private var currentTime = 20_000L

    @Before
    fun setUp() = runBlocking {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        deleteTestAliasIfPresent()
        generateTestKeystoreKey()

        testRootDir = File(context.filesDir, "sn42_test_${UUID.randomUUID()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        sessionManager = createUnlockedSessionManager()
        storage = PrivateAttachmentStorage(rootDir = testRootDir)
        cryptoService = IsolatedAliasKeystoreAttachmentCryptoService(TEST_KEY_ALIAS)
        noteCryptoService = IsolatedAliasKeystoreNoteCryptoService(TEST_KEY_ALIAS)
        val inputSource = ContentResolverInputSource(
            contentResolver = context.contentResolver,
            streamReader = PickedInputStreamReader()
        )
        val keyedMutex = KeyedMutex<UUID>()
        val txRunner = RoomTransactionRunner(db)
        repository = RoomAttachmentRepository(
            noteDao = db.noteDao(),
            attachmentDao = db.attachmentDao(),
            sessionManager = sessionManager,
            transactionRunner = txRunner,
            inputSource = inputSource,
            storage = storage,
            keyedMutex = keyedMutex,
            attachmentCryptoService = cryptoService,
            clock = { ++currentTime }
        )
        coordinator = AttachmentFileTransitionCoordinator(
            noteDao = db.noteDao(),
            attachmentDao = db.attachmentDao(),
            storage = storage,
            attachmentCryptoService = cryptoService,
            keyedMutex = keyedMutex
        )
        val bodyCommitter = NoteBodyCommitter(
            noteDao = db.noteDao(),
            noteCryptoService = noteCryptoService,
            transactionRunner = txRunner,
            keyedMutex = keyedMutex,
            clock = { ++currentTime }
        )
        protectedNoteUseCases = ProtectedNoteUseCasesImpl(
            noteDao = db.noteDao(),
            categoryDao = db.categoryDao(),
            noteCryptoService = noteCryptoService,
            sessionManager = sessionManager,
            transactionRunner = txRunner,
            bodyCommitter = bodyCommitter,
            fileTransitionCoordinator = coordinator,
            keyedMutex = keyedMutex,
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
        deleteTestAliasIfPresent()
    }

    @Test
    fun appContainerWiresFileTransitionCoordinatorWithoutCreatingProductionKey() {
        val existedBefore = containsAlias(PRODUCTION_ALIAS)
        val container = AppContainer(context)
        assertNotNull(container.attachmentRepository)
        assertNotNull(container.fileTransitionCoordinator)
        assertEquals(existedBefore, containsAlias(PRODUCTION_ALIAS))
    }

    @Test
    fun protectedAttachAndDeleteWithRealContentResolverRoomAndAndroidKeyStore() = runBlocking {
        val noteId = insertNote(isProtected = true)
        val otherNoteId = insertNote(isProtected = true)
        val payload = "Real ContentResolver protected SNCF payload 🔐".toByteArray(Charsets.UTF_8)
        val uri = buildProviderUri(
            path = "file/prot_${UUID.randomUUID()}.bin",
            displayName = "classified.bin",
            reportedSize = payload.size.toLong(),
            mimeType = "application/octet-stream"
        )
        createdProviderUris += uri
        context.contentResolver.openOutputStream(uri, "w")!!.use { out ->
            out.write(payload)
        }

        // Reject missing or wrong-note lease
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, uri, "classified.bin", "application/octet-stream", lease = null)
        )
        val otherLease = issueLease(otherNoteId)
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            repository.attach(noteId, uri, "classified.bin", "application/octet-stream", lease = otherLease)
        )
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())

        // Valid lease -> encrypts stream directly to staging without plaintext staging, promotes, commits
        val lease = issueLease(noteId)
        var stagingCountAtEncryptStart = -1
        cryptoService.onEncryptStart = {
            stagingCountAtEncryptStart = storage.stagingDir.listFiles().orEmpty().size
        }
        val attachResult = repository.attach(
            noteId = noteId,
            inputUri = uri,
            displayName = "classified.bin",
            mimeType = "application/octet-stream",
            lease = lease
        )
        cryptoService.onEncryptStart = null
        assertTrue(attachResult is AppResult.Success)
        val attachmentId = (attachResult as AppResult.Success).value
        assertEquals(0, stagingCountAtEncryptStart)
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val entity = db.attachmentDao().getById(attachmentId)!!
        assertTrue(entity.isEncrypted)
        assertEquals(payload.size.toLong(), entity.sizeBytes)
        assertEquals(1L, db.noteDao().getById(noteId)!!.revision)
        assertEquals(1, repository.observeAttachments(noteId).first().size)

        val encryptedFile = storage.resolveAttachmentFile(entity.storageName)
        assertTrue(encryptedFile.isFile)
        val header = encryptedFile.inputStream().use { ins -> ByteArray(6).also { ins.read(it) } }
        assertArrayEquals(byteArrayOf(0x53, 0x4E, 0x43, 0x46, 1, 1), header)

        // Delete requires valid lease
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteAttachment(attachmentId, null))
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), repository.deleteAttachment(attachmentId, otherLease))
        assertTrue(storage.attachmentFileExists(entity.storageName))

        val freshLease = issueLease(noteId)
        assertEquals(AppResult.Success(Unit), repository.deleteAttachment(attachmentId, freshLease))
        assertFalse(storage.attachmentFileExists(entity.storageName))
        assertNull(db.attachmentDao().getById(attachmentId))
        assertEquals(2L, db.noteDao().getById(noteId)!!.revision)
    }

    @Test
    fun protectedAttachEnforces50MbLimitAndCleansUpOnRevokedLeaseBeforeCommit() = runBlocking {
        val noteId = insertNote(isProtected = true)
        val lease = issueLease(noteId)

        // 1) Revoke lease mid-encrypt -> staging deleted, no promoted file, no Room row
        val payloadUri = buildProviderUri(
            path = "file/revoke_${UUID.randomUUID()}.txt",
            displayName = "revoke.txt",
            reportedSize = 10L,
            mimeType = "text/plain"
        )
        createdProviderUris += payloadUri
        context.contentResolver.openOutputStream(payloadUri, "w")!!.use { out ->
            out.write("0123456789".toByteArray())
        }

        val encryptEntered = CompletableDeferred<Unit>()
        val releaseEncrypt = CompletableDeferred<Unit>()
        cryptoService.onEncryptStart = {
            encryptEntered.complete(Unit)
            runBlocking { releaseEncrypt.await() }
        }
        val job = async {
            repository.attach(noteId, payloadUri, "revoke.txt", "text/plain", lease = lease)
        }
        encryptEntered.await()
        sessionManager.revokeEditLease(lease)
        releaseEncrypt.complete(Unit)
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), job.await())
        cryptoService.onEncryptStart = null
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentsDir.listFiles().orEmpty().isEmpty())
        assertTrue(db.attachmentDao().getByNoteId(noteId).isEmpty())

        // 2) Streaming 50_000_000 bytes succeeds; 50_000_001 fails with FILE_TOO_LARGE
        val freshLease = issueLease(noteId)
        val exact50MbUri = buildProviderUri(
            path = "stream",
            displayName = "exact50mb.bin",
            reportedSize = 1L,
            mimeType = "application/octet-stream",
            streamSizeBytes = MAX_ATTACHMENT_SIZE_BYTES
        )
        val exactResult = repository.attach(
            noteId = noteId,
            inputUri = exact50MbUri,
            displayName = "exact50mb.bin",
            mimeType = "application/octet-stream",
            lease = freshLease
        )
        assertTrue(exactResult is AppResult.Success)
        val exactId = (exactResult as AppResult.Success).value
        assertEquals(MAX_ATTACHMENT_SIZE_BYTES, db.attachmentDao().getById(exactId)!!.sizeBytes)
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        val over50MbUri = buildProviderUri(
            path = "stream",
            displayName = "over50mb.bin",
            reportedSize = 1L,
            mimeType = "application/octet-stream",
            streamSizeBytes = MAX_ATTACHMENT_SIZE_BYTES + 1L
        )
        assertEquals(
            AppResult.Failure(AppFailure.FILE_TOO_LARGE),
            repository.attach(noteId, over50MbUri, "over50mb.bin", "application/octet-stream", lease = freshLease)
        )
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertEquals(1, storage.attachmentsDir.listFiles().orEmpty().size)
        assertEquals(1, db.attachmentDao().getByNoteId(noteId).size)
    }

    @Test
    fun fileTransitionCoordinatorExecutesRealRoomAndKeystoreTransitionsWithRollbackAndKeyMissingSafety() = runBlocking {
        val noteId = insertNote(isProtected = false)
        val data1 = "Plain attachment one".toByteArray(Charsets.UTF_8)
        val data2 = ByteArray(1_100_000) { (it % 199).toByte() } // > 1 MiB (multi-frame SNCF)
        val uri1 = buildProviderUri(path = "file/tr1_${UUID.randomUUID()}.txt", displayName = "one.txt")
        val uri2 = buildProviderUri(path = "file/tr2_${UUID.randomUUID()}.bin", displayName = "two.bin")
        createdProviderUris += uri1
        createdProviderUris += uri2
        context.contentResolver.openOutputStream(uri1, "w")!!.use { it.write(data1) }
        context.contentResolver.openOutputStream(uri2, "w")!!.use { it.write(data2) }

        val id1 = (repository.attach(noteId, uri1, "one.txt", "text/plain") as AppResult.Success).value
        val id2 = (repository.attach(noteId, uri2, "two.bin", "application/octet-stream") as AppResult.Success).value
        val old1 = db.attachmentDao().getById(id1)!!.storageName
        val old2 = db.attachmentDao().getById(id2)!!.storageName

        // Abort before commit preserves original ordinary files
        val rev0 = db.noteDao().getById(noteId)!!.revision
        val abortStaged = (coordinator.stageChangeProtection(noteId, targetProtected = true, expectedRevision = rev0) as AppResult.Success).value
        assertEquals(AppResult.Success(Unit), coordinator.promoteNewFiles(abortStaged))
        coordinator.abortBeforeCommit(abortStaged)
        assertTrue(storage.attachmentFileExists(old1))
        assertTrue(storage.attachmentFileExists(old2))
        assertTrue(abortStaged.files.none { storage.attachmentFileExists(it.newStorageName) })

        // Commit plain -> protected
        val toProt = (coordinator.stageChangeProtection(noteId, targetProtected = true, expectedRevision = rev0) as AppResult.Success).value
        assertEquals(AppResult.Success(Unit), coordinator.promoteNewFiles(toProt))
        val switchedToProt = db.noteDao().switchProtectionCas(
            noteId = noteId,
            targetProtected = true,
            plainContent = null,
            encryptedContent = byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1),
            expectedRevision = rev0,
            updatedAt = ++currentTime,
            attachmentUpdates = toProt.files.map {
                AttachmentProtectionUpdate(it.attachmentId, it.newStorageName, it.newIsEncrypted, it.plaintextSizeBytes)
            }
        )
        assertTrue(switchedToProt)
        coordinator.cleanupAfterCommit(toProt)

        assertFalse(storage.attachmentFileExists(old1))
        assertFalse(storage.attachmentFileExists(old2))
        val prot1 = db.attachmentDao().getById(id1)!!.storageName
        val prot2 = db.attachmentDao().getById(id2)!!.storageName
        assertNotEquals(old1, prot1)
        assertNotEquals(old2, prot2)
        assertTrue(storage.attachmentFileExists(prot1))
        assertTrue(storage.attachmentFileExists(prot2))

        // Delete isolated test key -> stageChangeProtection(false) fails with KEY_MISSING, ciphertext untouched
        deleteTestAliasIfPresent()
        val revProt = db.noteDao().getById(noteId)!!.revision
        assertEquals(
            AppResult.Failure(AppFailure.KEY_MISSING),
            coordinator.stageChangeProtection(noteId, targetProtected = false, expectedRevision = revProt)
        )
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
        assertTrue(storage.attachmentFileExists(prot1))
        assertTrue(storage.attachmentFileExists(prot2))

        // Re-create key? No, AndroidKeyStore key loss wouldn't decrypt old ciphertext; instead test with a fresh encrypted note
        // Wait: before deleting key, let's test protected -> plain first, or test KEY_MISSING at the end!
        // Let's test protected -> plain BEFORE deleting the key by creating a second protected note or reordering:
        // Re-generate key and verify KEY_MISSING kept old files intact; then create a fresh protected note to test protected -> plain.
        generateTestKeystoreKey()
        val protNote2 = insertNote(isProtected = true)
        val lease2 = issueLease(protNote2)
        val pId1 = (repository.attach(protNote2, uri1, "one.txt", "text/plain", lease2) as AppResult.Success).value
        val pId2 = (repository.attach(protNote2, uri2, "two.bin", "application/octet-stream", lease2) as AppResult.Success).value
        val pOld1 = db.attachmentDao().getById(pId1)!!.storageName
        val pOld2 = db.attachmentDao().getById(pId2)!!.storageName
        val revProt2 = db.noteDao().getById(protNote2)!!.revision

        val toPlain = (coordinator.stageChangeProtection(protNote2, targetProtected = false, expectedRevision = revProt2) as AppResult.Success).value
        assertEquals(AppResult.Success(Unit), coordinator.promoteNewFiles(toPlain))
        val switchedToPlain = db.noteDao().switchProtectionCas(
            noteId = protNote2,
            targetProtected = false,
            plainContent = "unprotected body",
            encryptedContent = null,
            expectedRevision = revProt2,
            updatedAt = ++currentTime,
            attachmentUpdates = toPlain.files.map {
                AttachmentProtectionUpdate(it.attachmentId, it.newStorageName, it.newIsEncrypted, it.plaintextSizeBytes)
            }
        )
        assertTrue(switchedToPlain)
        coordinator.cleanupAfterCommit(toPlain)

        assertFalse(storage.attachmentFileExists(pOld1))
        assertFalse(storage.attachmentFileExists(pOld2))
        val plain1 = db.attachmentDao().getById(pId1)!!.storageName
        val plain2 = db.attachmentDao().getById(pId2)!!.storageName
        assertArrayEquals(data1, storage.resolveAttachmentFile(plain1).readBytes())
        assertArrayEquals(data2, storage.resolveAttachmentFile(plain2).readBytes())
    }

    @Test
    fun protectedNoteUseCasesSetProtectionCoordinatesBodyAndAttachmentsEndToEnd() = runBlocking {
        val noteRepository = RoomNoteRepository(
            noteDao = db.noteDao(),
            categoryDao = db.categoryDao(),
            transactionRunner = RoomTransactionRunner(db),
            clock = { ++currentTime }
        )
        val secretMarkdown = "Note body with multi-frame attachments \uD83D\uDD10"
        val noteId = (noteRepository.createOrdinary(
            CreateNoteInput(title = "COW Target", markdown = secretMarkdown, isFavorite = true)
        ) as AppResult.Success).value
        val otherNoteId = (noteRepository.createOrdinary(
            CreateNoteInput(title = "Other Note", markdown = "Other body")
        ) as AppResult.Success).value

        val data1 = "Small attachment".toByteArray(Charsets.UTF_8)
        val data2 = ByteArray(1_100_000) { (it % 197).toByte() }
        val otherData = "Keep untouched".toByteArray(Charsets.UTF_8)
        val uri1 = buildProviderUri(path = "file/uc1_${UUID.randomUUID()}.txt", displayName = "one.txt")
        val uri2 = buildProviderUri(path = "file/uc2_${UUID.randomUUID()}.bin", displayName = "two.bin")
        val otherUri = buildProviderUri(path = "file/uc3_${UUID.randomUUID()}.txt", displayName = "other.txt")
        createdProviderUris += listOf(uri1, uri2, otherUri)
        context.contentResolver.openOutputStream(uri1, "w")!!.use { it.write(data1) }
        context.contentResolver.openOutputStream(uri2, "w")!!.use { it.write(data2) }
        context.contentResolver.openOutputStream(otherUri, "w")!!.use { it.write(otherData) }

        val attId1 = (repository.attach(noteId, uri1, "one.txt", "text/plain") as AppResult.Success).value
        val attId2 = (repository.attach(noteId, uri2, "two.bin", "application/octet-stream") as AppResult.Success).value
        val otherAttId = (repository.attach(otherNoteId, otherUri, "other.txt", "text/plain") as AppResult.Success).value
        val old1 = db.attachmentDao().getById(attId1)!!.storageName
        val old2 = db.attachmentDao().getById(attId2)!!.storageName
        val otherStorageName = db.attachmentDao().getById(otherAttId)!!.storageName
        val revBeforeProtect = db.noteDao().getById(noteId)!!.revision

        // 1) ordinary -> protected via ProtectedNoteUseCases.setProtection
        assertEquals(AppResult.Success(Unit), protectedNoteUseCases.setProtection(noteId, enable = true))
        val protNote = db.noteDao().getById(noteId)!!
        assertTrue(protNote.isProtected)
        assertNull(protNote.plainContent)
        assertNotNull(protNote.encryptedContent)
        assertEquals(revBeforeProtect + 1L, protNote.revision)

        val protAtt1 = db.attachmentDao().getById(attId1)!!
        val protAtt2 = db.attachmentDao().getById(attId2)!!
        assertTrue(protAtt1.isEncrypted)
        assertTrue(protAtt2.isEncrypted)
        assertNotEquals(old1, protAtt1.storageName)
        assertNotEquals(old2, protAtt2.storageName)
        assertFalse(storage.attachmentFileExists(old1))
        assertFalse(storage.attachmentFileExists(old2))
        assertTrue(storage.attachmentFileExists(protAtt1.storageName))
        assertTrue(storage.attachmentFileExists(protAtt2.storageName))
        assertTrue(storage.attachmentFileExists(otherStorageName))
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())

        // Open and keep active lease
        val openToken = (sessionManager.reauthenticateWithPin(
            noteId,
            ProtectedAction.OPEN,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        val opened = (protectedNoteUseCases.open(noteId, openToken) as AppResult.Success).value
        assertEquals(secretMarkdown, opened.snapshot.markdown)
        assertTrue(sessionManager.isEditLeaseValid(opened.lease, noteId))

        // Session locked before commit / invalid token -> ACCESS_DENIED, last committed files intact
        val unprotectBeforeLockToken = (sessionManager.reauthenticateWithPin(
            noteId,
            ProtectedAction.DISABLE_PROTECTION,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        sessionManager.lock()
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            protectedNoteUseCases.setProtection(noteId, enable = false, grant = unprotectBeforeLockToken)
        )
        assertTrue(db.noteDao().getById(noteId)!!.isProtected)
        assertTrue(storage.attachmentFileExists(protAtt1.storageName))
        assertTrue(storage.attachmentFileExists(protAtt2.storageName))

        // Re-unlock: KEY_MISSING fails safely without deleting ciphertext
        assertTrue(sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)
        deleteTestAliasIfPresent()
        val keyMissingToken = (sessionManager.reauthenticateWithPin(
            noteId,
            ProtectedAction.DISABLE_PROTECTION,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        assertEquals(
            AppResult.Failure(AppFailure.KEY_MISSING),
            protectedNoteUseCases.setProtection(noteId, enable = false, grant = keyMissingToken)
        )
        assertTrue(db.noteDao().getById(noteId)!!.isProtected)
        assertTrue(storage.attachmentFileExists(protAtt1.storageName))
        assertTrue(storage.attachmentFileExists(protAtt2.storageName))

        // Re-generate key and create a fresh protected note to test protected -> ordinary end-to-end
        generateTestKeystoreKey()
        val protNoteId = (protectedNoteUseCases.createProtected(
            CreateNoteInput(title = "Protected COW", markdown = secretMarkdown)
        ) as AppResult.Success).value
        val protLease = issueLease(protNoteId)
        val pAttId1 = (repository.attach(protNoteId, uri1, "one.txt", "text/plain", protLease) as AppResult.Success).value
        val pAttId2 = (repository.attach(protNoteId, uri2, "two.bin", "application/octet-stream", protLease) as AppResult.Success).value
        val pOld1 = db.attachmentDao().getById(pAttId1)!!.storageName
        val pOld2 = db.attachmentDao().getById(pAttId2)!!.storageName
        val revBeforeUnprotect = db.noteDao().getById(protNoteId)!!.revision

        val disableToken = (sessionManager.reauthenticateWithPin(
            protNoteId,
            ProtectedAction.DISABLE_PROTECTION,
            TEST_PIN
        ) as ProtectedAccessResult.Granted).token
        assertEquals(
            AppResult.Success(Unit),
            protectedNoteUseCases.setProtection(protNoteId, enable = false, grant = disableToken)
        )
        assertFalse(sessionManager.isEditLeaseValid(protLease, protNoteId))

        val plainNote = db.noteDao().getById(protNoteId)!!
        assertFalse(plainNote.isProtected)
        assertEquals(secretMarkdown, plainNote.plainContent)
        assertNull(plainNote.encryptedContent)
        assertEquals(revBeforeUnprotect + 1L, plainNote.revision)

        val plainAtt1 = db.attachmentDao().getById(pAttId1)!!
        val plainAtt2 = db.attachmentDao().getById(pAttId2)!!
        assertFalse(plainAtt1.isEncrypted)
        assertFalse(plainAtt2.isEncrypted)
        assertFalse(storage.attachmentFileExists(pOld1))
        assertFalse(storage.attachmentFileExists(pOld2))
        assertArrayEquals(data1, storage.resolveAttachmentFile(plainAtt1.storageName).readBytes())
        assertArrayEquals(data2, storage.resolveAttachmentFile(plainAtt2.storageName).readBytes())
        assertTrue(storage.attachmentFileExists(otherStorageName))
        assertArrayEquals(otherData, storage.resolveAttachmentFile(otherStorageName).readBytes())
        assertTrue(storage.stagingDir.listFiles().orEmpty().isEmpty())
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

    private suspend fun insertNote(isProtected: Boolean): UUID {
        val id = UUID.randomUUID()
        db.noteDao().insert(
            NoteEntity(
                id = id,
                title = if (isProtected) "Protected" else "Ordinary",
                plainContent = if (isProtected) null else "body",
                encryptedContent = if (isProtected) byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1) else null,
                isProtected = isProtected,
                categoryId = null,
                isFavorite = false,
                createdAt = 100L,
                updatedAt = 100L,
                revision = 0L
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

    private class IsolatedAliasKeystoreNoteCryptoService(
        private val alias: String
    ) : NoteCryptoService {

        override fun encrypt(plaintext: ByteArray, context: NoteCryptoContext): CryptoResult<ByteArray> {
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

    /**
     * Test-only streaming `SNCF` v1 implementation backed by real `AndroidKeyStore` under [alias]
     * (never touching `secure_notes_master_v1`), enforcing 1 MiB frames, 50 MB limit,
     * `CREATE_NEW`, SHA-256 FINAL authentication, and cleanup on error.
     */
    private class IsolatedAliasKeystoreAttachmentCryptoService(
        private val alias: String
    ) : AttachmentCryptoService {
        var onEncryptStart: (() -> Unit)? = null

        override fun encrypt(
            input: InputStream,
            encryptedStaging: File,
            context: AttachmentCryptoContext
        ): CryptoResult<FileCryptoReceipt> {
            onEncryptStart?.invoke()
            val key = findKey() ?: return CryptoResult.Err(CryptoError.KEY_MISSING)
            val header = buildHeader()
            val dataDigest = MessageDigest.getInstance("SHA-256")
            var success = false

            return try {
                val outStream = Files.newOutputStream(
                    encryptedStaging.toPath(),
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
                )
                (outStream as? FileOutputStream)?.let { fos ->
                    fos.use { writeEncryptedStream(input, it, key, header, context, dataDigest) }
                } ?: outStream.use { writeEncryptedStream(input, it, key, header, context, dataDigest) }
                success = true
                lastResultReceipt
            } catch (e: SizeLimitExceededException) {
                CryptoResult.Err(CryptoError.SIZE_LIMIT_EXCEEDED)
            } catch (_: IOException) {
                CryptoResult.Err(CryptoError.IO_ERROR)
            } catch (_: Exception) {
                CryptoResult.Err(CryptoError.INTERNAL_ERROR)
            } finally {
                if (!success) {
                    runCatching { Files.deleteIfExists(encryptedStaging.toPath()) }
                }
            }
        }

        private var lastResultReceipt: CryptoResult<FileCryptoReceipt> = CryptoResult.Err(CryptoError.INTERNAL_ERROR)

        private fun writeEncryptedStream(
            input: InputStream,
            out: java.io.OutputStream,
            key: SecretKey,
            header: ByteArray,
            context: AttachmentCryptoContext,
            dataDigest: MessageDigest
        ) {
            out.write(header)
            val buffer = ByteArray(CHUNK_SIZE)
            var totalRead = 0L
            var sequence = 0

            while (true) {
                val filled = readFullChunk(input, buffer)
                if (filled == 0) {
                    break
                }
                if (totalRead + filled > MAX_ATTACHMENT_SIZE_BYTES) {
                    throw SizeLimitExceededException()
                }
                totalRead += filled

                val aad = buildDataAad(header, context, sequence, filled)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.updateAAD(aad)
                val iv = cipher.iv
                val ctAndTag = cipher.doFinal(buffer, 0, filled)

                val frameHeader = ByteBuffer.allocate(9)
                    .put(FRAME_DATA)
                    .putInt(sequence)
                    .putInt(filled)
                    .array()

                dataDigest.update(frameHeader)
                dataDigest.update(iv)
                dataDigest.update(ctAndTag)

                out.write(frameHeader)
                out.write(iv)
                out.write(ctAndTag)
                sequence++
            }

            // Probe for EOF / overflow if last read filled CHUNK_SIZE at 50_000_000
            if (totalRead == MAX_ATTACHMENT_SIZE_BYTES) {
                val extra = input.read()
                if (extra != -1) {
                    throw SizeLimitExceededException()
                }
            }

            val finalAad = buildFinalAad(header, context, sequence, totalRead, dataDigest.digest())
            val finalCipher = Cipher.getInstance("AES/GCM/NoPadding")
            finalCipher.init(Cipher.ENCRYPT_MODE, key)
            finalCipher.updateAAD(finalAad)
            val finalIv = finalCipher.iv
            val finalTag = finalCipher.doFinal(ByteArray(0))

            val finalHeader = ByteBuffer.allocate(9)
                .put(FRAME_FINAL)
                .putInt(sequence)
                .putInt(0)
                .array()

            out.write(finalHeader)
            out.write(finalIv)
            out.write(finalTag)
            out.flush()
            (out as? FileOutputStream)?.fd?.sync()
            lastResultReceipt = CryptoResult.Ok(FileCryptoReceipt(totalRead))
        }

        override fun decryptForUnprotect(
            encryptedFile: File,
            plaintextStaging: File,
            context: AttachmentCryptoContext
        ): CryptoResult<FileCryptoReceipt> {
            val key = findKey() ?: return CryptoResult.Err(CryptoError.KEY_MISSING)
            var success = false
            return try {
                DataInputStream(encryptedFile.inputStream().buffered()).use { input ->
                    val header = ByteArray(10)
                    input.readFully(header)
                    if (!header.copyOfRange(0, 4).contentEquals(MAGIC)) {
                        return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                    }
                    if (header[4].toInt() != 1 || header[5].toInt() != 1) {
                        return CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)
                    }
                    val chunkSize = ByteBuffer.wrap(header, 6, 4).int
                    if (chunkSize != CHUNK_SIZE) {
                        return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                    }

                    val dataDigest = MessageDigest.getInstance("SHA-256")
                    var expectedSequence = 0
                    var totalPlain = 0L

                    val result = Files.newOutputStream(
                        plaintextStaging.toPath(),
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE
                    ).use { out ->
                        while (true) {
                            val frameTypeByte = input.read()
                            if (frameTypeByte == -1) {
                                return@use CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                            }
                            val frameType = frameTypeByte.toByte()
                            val seq = input.readInt()
                            val plainLen = input.readInt()
                            val iv = ByteArray(12)
                            input.readFully(iv)

                            if (frameType == FRAME_DATA) {
                                if (seq != expectedSequence || plainLen !in 1..CHUNK_SIZE) {
                                    return@use CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                                }
                                if (totalPlain + plainLen > MAX_ATTACHMENT_SIZE_BYTES) {
                                    return@use CryptoResult.Err(CryptoError.SIZE_LIMIT_EXCEEDED)
                                }
                                val ctAndTag = ByteArray(plainLen + 16)
                                input.readFully(ctAndTag)

                                val frameHeader = ByteBuffer.allocate(9)
                                    .put(FRAME_DATA)
                                    .putInt(seq)
                                    .putInt(plainLen)
                                    .array()
                                dataDigest.update(frameHeader)
                                dataDigest.update(iv)
                                dataDigest.update(ctAndTag)

                                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                                cipher.updateAAD(buildDataAad(header, context, seq, plainLen))
                                val plain = cipher.doFinal(ctAndTag)
                                out.write(plain)
                                totalPlain += plain.size
                                expectedSequence++
                            } else if (frameType == FRAME_FINAL) {
                                if (seq != expectedSequence || plainLen != 0) {
                                    return@use CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                                }
                                val tag = ByteArray(16)
                                input.readFully(tag)
                                val finalAad = buildFinalAad(header, context, seq, totalPlain, dataDigest.digest())
                                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                                cipher.updateAAD(finalAad)
                                cipher.doFinal(tag)

                                if (input.read() != -1) {
                                    return@use CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                                }
                                out.flush()
                                success = true
                                return@use CryptoResult.Ok(FileCryptoReceipt(totalPlain))
                            } else {
                                return@use CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        CryptoResult.Err(CryptoError.INTERNAL_ERROR)
                    }
                    result
                }
            } catch (_: AEADBadTagException) {
                CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED)
            } catch (_: EOFException) {
                CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
            } catch (_: IOException) {
                CryptoResult.Err(CryptoError.IO_ERROR)
            } catch (_: Exception) {
                CryptoResult.Err(CryptoError.INTERNAL_ERROR)
            } finally {
                if (!success) {
                    runCatching { Files.deleteIfExists(plaintextStaging.toPath()) }
                }
            }
        }

        private fun readFullChunk(input: InputStream, buffer: ByteArray): Int {
            var offset = 0
            while (offset < buffer.size) {
                val n = input.read(buffer, offset, buffer.size - offset)
                if (n == -1) break
                offset += n
            }
            return offset
        }

        private fun findKey(): SecretKey? {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(alias)) return null
            return keyStore.getKey(alias, null) as? SecretKey
        }

        private fun buildHeader(): ByteArray =
            ByteBuffer.allocate(10)
                .put(MAGIC)
                .put(1)
                .put(1)
                .putInt(CHUNK_SIZE)
                .array()

        private fun buildDataAad(
            header: ByteArray,
            context: AttachmentCryptoContext,
            sequence: Int,
            plaintextLength: Int
        ): ByteArray =
            ByteBuffer.allocate(61)
                .put(DOMAIN)
                .put(header)
                .putLong(context.noteId.mostSignificantBits)
                .putLong(context.noteId.leastSignificantBits)
                .putLong(context.attachmentId.mostSignificantBits)
                .putLong(context.attachmentId.leastSignificantBits)
                .put(FRAME_DATA)
                .putInt(sequence)
                .putInt(plaintextLength)
                .array()

        private fun buildFinalAad(
            header: ByteArray,
            context: AttachmentCryptoContext,
            sequence: Int,
            totalBytes: Long,
            sha256: ByteArray
        ): ByteArray =
            ByteBuffer.allocate(97)
                .put(DOMAIN)
                .put(header)
                .putLong(context.noteId.mostSignificantBits)
                .putLong(context.noteId.leastSignificantBits)
                .putLong(context.attachmentId.mostSignificantBits)
                .putLong(context.attachmentId.leastSignificantBits)
                .put(FRAME_FINAL)
                .putInt(sequence)
                .putLong(totalBytes)
                .put(sha256)
                .array()

        private class SizeLimitExceededException : RuntimeException()

        private companion object {
            val MAGIC = byteArrayOf(0x53, 0x4E, 0x43, 0x46)
            val DOMAIN = "SN-FILE-v1".toByteArray(Charsets.US_ASCII)
            const val CHUNK_SIZE = 1_048_576
            const val FRAME_DATA: Byte = 1
            const val FRAME_FINAL: Byte = 2
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val PRODUCTION_ALIAS = "secure_notes_master_v1"
        const val TEST_KEY_ALIAS = "secure_notes_test_app_protected_attachment_v1"
        const val TEST_PIN = "135790"
    }
}
