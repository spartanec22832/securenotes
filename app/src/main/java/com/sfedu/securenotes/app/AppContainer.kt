package com.sfedu.securenotes.app

import android.content.Context
import android.os.SystemClock
import com.sfedu.securenotes.core.auth.AccessGateImpl
import com.sfedu.securenotes.core.auth.MonotonicClock
import com.sfedu.securenotes.core.auth.PinVerifier
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.VaultProvisioningManager
import com.sfedu.securenotes.core.auth.VaultStateRepository
import com.sfedu.securenotes.core.auth.vaultStateDataStore
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.core.files.AttachmentFileTransitionCoordinator
import com.sfedu.securenotes.core.files.ContentResolverInputSource
import com.sfedu.securenotes.core.files.FileTransitionCoordinator
import com.sfedu.securenotes.core.files.PickedInputStreamReader
import com.sfedu.securenotes.core.files.PrivateAttachmentStorage
import com.sfedu.securenotes.core.session.BackgroundBodySaver
import com.sfedu.securenotes.core.session.BackgroundBodySaverImpl
import com.sfedu.securenotes.crypto.api.AttachmentCryptoService
import com.sfedu.securenotes.crypto.api.CryptoComponents
import com.sfedu.securenotes.crypto.api.CryptoFactory
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.repository.KeyedMutex
import com.sfedu.securenotes.data.repository.NoteBodyCommitter
import com.sfedu.securenotes.data.repository.ProtectedNoteUseCasesImpl
import com.sfedu.securenotes.data.repository.RoomAttachmentRepository
import com.sfedu.securenotes.data.repository.RoomCategoryRepository
import com.sfedu.securenotes.data.repository.RoomNoteRepository
import com.sfedu.securenotes.data.repository.RoomTransactionRunner
import com.sfedu.securenotes.domain.auth.AccessGate
import com.sfedu.securenotes.domain.repository.AttachmentRepository
import com.sfedu.securenotes.domain.repository.CategoryRepository
import com.sfedu.securenotes.domain.repository.NoteRepository
import com.sfedu.securenotes.domain.usecase.CategoryUseCases
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import com.sfedu.securenotes.domain.usecase.ProtectedNoteUseCases
import com.sfedu.securenotes.domain.usecase.SearchNotesUseCase
import java.util.UUID

/** Точка композиции зависимостей со временем жизни приложения. */
internal class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext

    val database: AppDatabase by lazy {
        AppDatabase.create(appContext)
    }

    private val transactionRunner: RoomTransactionRunner by lazy {
        RoomTransactionRunner(database)
    }

    private val roomNoteRepository: RoomNoteRepository by lazy {
        RoomNoteRepository(
            noteDao = database.noteDao(),
            categoryDao = database.categoryDao(),
            transactionRunner = transactionRunner
        )
    }

    private val roomCategoryRepository: RoomCategoryRepository by lazy {
        RoomCategoryRepository(
            categoryDao = database.categoryDao(),
            transactionRunner = transactionRunner
        )
    }

    val noteRepository: NoteRepository
        get() = roomNoteRepository

    val categoryRepository: CategoryRepository
        get() = roomCategoryRepository

    val ordinaryNoteUseCases: OrdinaryNoteUseCases by lazy {
        OrdinaryNoteUseCases(
            noteRepository = roomNoteRepository,
            deleteOrdinaryNote = roomNoteRepository::deleteOrdinary
        )
    }

    val categoryUseCases: CategoryUseCases by lazy {
        CategoryUseCases(categoryRepository = roomCategoryRepository)
    }

    val searchNotesUseCase: SearchNotesUseCase by lazy {
        SearchNotesUseCase(noteRepository = roomNoteRepository)
    }

    val pinVerifier: PinVerifier by lazy {
        PinVerifier()
    }

    val vaultStateRepository: VaultStateRepository by lazy {
        VaultStateRepository(dataStore = appContext.vaultStateDataStore())
    }

    val sessionManager: SessionManager by lazy {
        SessionManager(
            pinVerifier = pinVerifier,
            vaultStateRepository = vaultStateRepository,
            monotonicClock = MonotonicClock { SystemClock.elapsedRealtime() }
        )
    }

    val accessGate: AccessGate by lazy {
        AccessGateImpl(
            sessionManager = sessionManager
        )
    }

    val cryptoComponents: CryptoComponents by lazy {
        CryptoFactory.create(appContext)
    }

    val keyAdministration: KeyAdministration
        get() = cryptoComponents.keys

    val noteCryptoService: NoteCryptoService
        get() = cryptoComponents.notes

    val attachmentCryptoService: AttachmentCryptoService
        get() = cryptoComponents.attachments

    val pickedInputStreamReader: PickedInputStreamReader by lazy {
        PickedInputStreamReader()
    }

    val contentResolverInputSource: ContentResolverInputSource by lazy {
        ContentResolverInputSource(
            contentResolver = appContext.contentResolver,
            streamReader = pickedInputStreamReader
        )
    }

    val privateAttachmentStorage: PrivateAttachmentStorage by lazy {
        PrivateAttachmentStorage(rootDir = appContext.filesDir)
    }

    private val noteMutationLock: KeyedMutex<UUID> by lazy {
        KeyedMutex()
    }

    private val roomAttachmentRepository: RoomAttachmentRepository by lazy {
        RoomAttachmentRepository(
            noteDao = database.noteDao(),
            attachmentDao = database.attachmentDao(),
            sessionManager = sessionManager,
            transactionRunner = transactionRunner,
            inputSource = contentResolverInputSource,
            storage = privateAttachmentStorage,
            keyedMutex = noteMutationLock,
            attachmentCryptoService = attachmentCryptoService
        )
    }

    val attachmentRepository: AttachmentRepository
        get() = roomAttachmentRepository

    val fileTransitionCoordinator: FileTransitionCoordinator by lazy {
        AttachmentFileTransitionCoordinator(
            noteDao = database.noteDao(),
            attachmentDao = database.attachmentDao(),
            storage = privateAttachmentStorage,
            attachmentCryptoService = attachmentCryptoService,
            keyedMutex = noteMutationLock
        )
    }

    private val noteBodyCommitter: NoteBodyCommitter by lazy {
        NoteBodyCommitter(
            noteDao = database.noteDao(),
            noteCryptoService = noteCryptoService,
            transactionRunner = transactionRunner,
            keyedMutex = noteMutationLock
        )
    }

    val protectedNoteUseCases: ProtectedNoteUseCases by lazy {
        ProtectedNoteUseCasesImpl(
            noteDao = database.noteDao(),
            categoryDao = database.categoryDao(),
            noteCryptoService = noteCryptoService,
            sessionManager = sessionManager,
            transactionRunner = transactionRunner,
            bodyCommitter = noteBodyCommitter,
            fileTransitionCoordinator = fileTransitionCoordinator,
            keyedMutex = noteMutationLock
        )
    }

    val backgroundBodySaver: BackgroundBodySaver by lazy {
        BackgroundBodySaverImpl(
            sessionManager = sessionManager,
            bodyCommitter = noteBodyCommitter
        )
    }

    val vaultProvisioningManager: VaultProvisioningManager by lazy {
        createVaultProvisioningManager(keyAdministration)
    }

    /**
     * Создаёт [VaultProvisioningManager] поверх переданной реализации [KeyAdministration]
     * (по умолчанию в продакшене используется [keyAdministration] из `CryptoFactory.create(appContext)`).
     */
    fun createVaultProvisioningManager(
        keyAdministration: KeyAdministration
    ): VaultProvisioningManager =
        VaultProvisioningManager(
            stateRepository = vaultStateRepository,
            pinVerifier = pinVerifier,
            noteDao = database.noteDao(),
            categoryDao = database.categoryDao(),
            keyAdministration = keyAdministration
        )
}
