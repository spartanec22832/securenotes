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
import com.sfedu.securenotes.app.AppContainer
import com.sfedu.securenotes.core.auth.BackgroundFlushResult
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionState
import com.sfedu.securenotes.core.auth.SessionUnlockResult
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.VaultStorageResult
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.core.files.AttachmentFileTransitionCoordinator
import com.sfedu.securenotes.core.files.PrivateAttachmentStorage
import com.sfedu.securenotes.core.session.BackgroundBodySaverImpl
import com.sfedu.securenotes.core.session.PendingBodySave
import com.sfedu.securenotes.crypto.api.AttachmentCryptoContext
import com.sfedu.securenotes.crypto.api.AttachmentCryptoService
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.FileCryptoReceipt
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.auth.ProtectedActionToken
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.usecase.ProtectedOpened
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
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
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(AndroidJUnit4::class)
class ProtectedNoteCryptoInstrumentedTest {

    private lateinit var context: Context
    private lateinit var testDir: File
    private lateinit var db: AppDatabase
    private lateinit var clock: FakeClock
    private lateinit var sessionManager: SessionManager
    private lateinit var noteRepository: RoomNoteRepository
    private lateinit var useCases: ProtectedNoteUseCasesImpl
    private lateinit var backgroundSaver: BackgroundBodySaverImpl
    private val activeJobs = mutableListOf<Job>()
    private var currentTime = 10_000L

    @Before
    fun setUp() = runBlocking {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        deleteTestAliasIfPresent()
        generateTestKeystoreKey()

        testDir = File(context.filesDir, "protected_note_test_${UUID.randomUUID()}")
        assertTrue(testDir.mkdirs())

        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val txRunner = RoomTransactionRunner(db)
        noteRepository = RoomNoteRepository(
            noteDao = db.noteDao(),
            categoryDao = db.categoryDao(),
            transactionRunner = txRunner,
            clock = { ++currentTime }
        )

        val job = SupervisorJob()
        activeJobs += job
        val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { File(testDir, "vault_state.preferences_pb") }
        )
        val vaultRepo = VaultStateRepository(ds)
        val pinVerifier = PinVerifier(iterations = 1_000)
        assertTrue(vaultRepo.beginProvisioning(pinVerifier.createVerifier(TEST_PIN)) is VaultStorageResult.Ok)
        assertTrue(vaultRepo.markReady() is VaultStorageResult.Ok)

        clock = FakeClock()
        sessionManager = SessionManager(
            pinVerifier = pinVerifier,
            vaultStateRepository = vaultRepo,
            monotonicClock = clock
        )

        val cryptoService = IsolatedAliasKeystoreNoteCryptoService(TEST_KEY_ALIAS)
        val keyedMutex = KeyedMutex<UUID>()
        val storage = PrivateAttachmentStorage(rootDir = testDir)
        val fileTransitionCoordinator = AttachmentFileTransitionCoordinator(
            noteDao = db.noteDao(),
            attachmentDao = db.attachmentDao(),
            storage = storage,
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
            keyedMutex = keyedMutex
        )
        val committer = NoteBodyCommitter(
            noteDao = db.noteDao(),
            noteCryptoService = cryptoService,
            transactionRunner = txRunner,
            keyedMutex = keyedMutex,
            clock = { ++currentTime },
            ioDispatcher = Dispatchers.IO
        )
        useCases = ProtectedNoteUseCasesImpl(
            noteDao = db.noteDao(),
            categoryDao = db.categoryDao(),
            noteCryptoService = cryptoService,
            sessionManager = sessionManager,
            transactionRunner = txRunner,
            bodyCommitter = committer,
            fileTransitionCoordinator = fileTransitionCoordinator,
            keyedMutex = keyedMutex,
            clock = { ++currentTime },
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
        db.close()
        testDir.deleteRecursively()
        deleteTestAliasIfPresent()
    }

    @Test
    fun appContainerWiresCryptoFactoryAndUseCasesWithoutCreatingProductionKey() {
        val existedBefore = containsAlias(PRODUCTION_ALIAS)
        val container = AppContainer(context)
        assertNotNull(container.protectedNoteUseCases)
        assertNotNull(container.backgroundBodySaver)
        assertNotNull(container.vaultProvisioningManager)
        assertEquals(existedBefore, containsAlias(PRODUCTION_ALIAS))
    }

    @Test
    fun createOpenSaveConflictTamperAndKeyMissingWithRealRoomAndAndroidKeyStore() = runBlocking {
        val categoryId = UUID.randomUUID()
        db.categoryDao().insert(CategoryEntity(categoryId, "Private", 100L))

        val ordinaryId = (noteRepository.createOrdinary(
            CreateNoteInput("Ordinary", "Always available after unlock")
        ) as AppResult.Success).value

        unlockSession()

        // Create protected note
        val secretText = "# Top Secret\n\nUTF-8 \uD83D\uDD10 Кириллица"
        val noteId = (useCases.createProtected(
            CreateNoteInput(
                title = "Open Metadata Title",
                markdown = secretText,
                categoryId = categoryId,
                isFavorite = true
            )
        ) as AppResult.Success).value

        val stored = db.noteDao().getById(noteId)!!
        assertTrue(stored.isProtected)
        assertEquals("Open Metadata Title", stored.title)
        assertNull(stored.plainContent)
        val envelope0 = stored.encryptedContent!!
        assertArrayEquals(byteArrayOf(0x53, 0x4E, 0x4E, 0x42, 1, 1), envelope0.copyOfRange(0, 6))

        // Open requires single-use OPEN token
        val openToken = issueToken(noteId, ProtectedAction.OPEN)
        val opened = (useCases.open(noteId, openToken) as AppResult.Success<ProtectedOpened>).value
        assertEquals(secretText, opened.snapshot.markdown)
        assertEquals(0L, opened.snapshot.revision)
        assertEquals(AppResult.Failure(AppFailure.ACCESS_DENIED), useCases.open(noteId, openToken))

        // Save protected body updates only encryptedContent + revision + updatedAt
        val lease = opened.lease
        assertEquals(
            AppResult.Success(1L),
            useCases.saveProtectedBody(noteId, "Updated secret v1", lease, expectedRevision = 0L)
        )
        val afterSave = db.noteDao().getById(noteId)!!
        assertEquals("Open Metadata Title", afterSave.title)
        assertTrue(afterSave.isFavorite)
        assertEquals(categoryId, afterSave.categoryId)
        assertNull(afterSave.plainContent)
        assertEquals(1L, afterSave.revision)
        assertFalse(envelope0.contentEquals(afterSave.encryptedContent))

        // Stale revision returns CONFLICT
        assertEquals(
            AppResult.Failure(AppFailure.CONFLICT),
            useCases.saveProtectedBody(noteId, "Stale overwrite", lease, expectedRevision = 0L)
        )

        // Tampered ciphertext returns INTEGRITY_FAILURE without issuing lease
        val tampered = afterSave.encryptedContent!!.copyOf().apply {
            this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte()
        }
        db.noteDao().updateProtectedBodyCas(noteId, tampered, expectedRevision = 1L, updatedAt = 99_999L)
        val tamperToken = issueToken(noteId, ProtectedAction.OPEN)
        assertEquals(AppResult.Failure(AppFailure.INTEGRITY_FAILURE), useCases.open(noteId, tamperToken))

        // Restore valid ciphertext via BackgroundBodySaver within 1500 ms
        val epoch = sessionManager.currentEpoch
        val pendingSave = PendingBodySave(
            noteId = noteId,
            editorId = UUID.randomUUID(),
            sessionEpoch = epoch,
            expectedRevision = 2L,
            editorVersion = 5L,
            markdown = "Background flushed v3",
            isProtected = true
        )
        val flushResult = sessionManager.lockOnBackground(pendingSave, backgroundSaver)
        assertEquals(BackgroundFlushResult.Completed(AppResult.Success(3L)), flushResult)
        assertEquals(SessionState.LOCKED, sessionManager.currentState)

        // Re-unlock and verify background-flushed text
        unlockSession()
        val reopened = (useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN)) as AppResult.Success).value
        assertEquals("Background flushed v3", reopened.snapshot.markdown)
        assertEquals(3L, reopened.snapshot.revision)

        // Delete isolated test alias -> KEY_MISSING for protected open, ordinary notes still readable
        deleteTestAliasIfPresent()
        assertFalse(containsAlias(TEST_KEY_ALIAS))
        assertEquals(
            AppResult.Failure(AppFailure.KEY_MISSING),
            useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN))
        )
        assertEquals(
            "Always available after unlock",
            (noteRepository.loadOrdinaryBody(ordinaryId) as AppResult.Success).value.markdown
        )
    }

    @Test
    fun setProtectionTogglesOrdinaryAndProtectedNotesWithRealRoomAndAndroidKeyStore() = runBlocking {
        unlockSession()
        val ordinaryText = "Ordinary note ready to protect \uD83D\uDD12"
        val noteId = (noteRepository.createOrdinary(
            CreateNoteInput(title = "Toggle Target", markdown = ordinaryText, isFavorite = true)
        ) as AppResult.Success).value

        // ordinary -> protected
        assertEquals(AppResult.Success(Unit), useCases.setProtection(noteId, enable = true))
        val protectedEntity = db.noteDao().getById(noteId)!!
        assertTrue(protectedEntity.isProtected)
        assertNull(protectedEntity.plainContent)
        assertNotNull(protectedEntity.encryptedContent)
        assertEquals(1L, protectedEntity.revision)

        val opened = (useCases.open(noteId, issueToken(noteId, ProtectedAction.OPEN)) as AppResult.Success).value
        assertEquals(ordinaryText, opened.snapshot.markdown)
        assertTrue(sessionManager.isEditLeaseValid(opened.lease, noteId))

        // protected -> ordinary without valid DISABLE_PROTECTION token fails
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.setProtection(noteId, enable = false, grant = null)
        )
        assertEquals(
            AppResult.Failure(AppFailure.ACCESS_DENIED),
            useCases.setProtection(noteId, enable = false, grant = issueToken(noteId, ProtectedAction.OPEN))
        )
        assertTrue(db.noteDao().getById(noteId)!!.isProtected)

        // protected -> ordinary with valid DISABLE_PROTECTION token succeeds and revokes lease
        val disableToken = issueToken(noteId, ProtectedAction.DISABLE_PROTECTION)
        assertEquals(AppResult.Success(Unit), useCases.setProtection(noteId, enable = false, grant = disableToken))
        assertFalse(sessionManager.isEditLeaseValid(opened.lease, noteId))
        val ordinaryAfter = db.noteDao().getById(noteId)!!
        assertFalse(ordinaryAfter.isProtected)
        assertEquals(ordinaryText, ordinaryAfter.plainContent)
        assertNull(ordinaryAfter.encryptedContent)
        assertEquals(2L, ordinaryAfter.revision)
    }

    private suspend fun unlockSession() {
        assertTrue(sessionManager.unlockWithPin(TEST_PIN) is SessionUnlockResult.Unlocked)
    }

    private suspend fun issueToken(noteId: UUID, action: ProtectedAction): ProtectedActionToken =
        (sessionManager.reauthenticateWithPin(noteId, action, TEST_PIN) as ProtectedAccessResult.Granted).token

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

    private class FakeClock(var elapsed: Long = 1_000L) : MonotonicClock {
        override fun elapsedMs(): Long = elapsed
    }

    /**
     * Test-only `NoteCryptoService` backed by real `AndroidKeyStore` under [alias] (never touching
     * `secure_notes_master_v1`), encoding/decoding the `SNNB` v1 AES-GCM format.
     */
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

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val PRODUCTION_ALIAS = "secure_notes_master_v1"
        const val TEST_KEY_ALIAS = "secure_notes_test_app_protected_v1"
        const val TEST_PIN = "135790"
    }
}
