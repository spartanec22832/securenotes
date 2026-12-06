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
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.data.repository.RoomCategoryRepository
import com.sfedu.securenotes.data.repository.RoomNoteRepository
import com.sfedu.securenotes.data.repository.RoomTransactionRunner
import com.sfedu.securenotes.domain.auth.AccessGate
import com.sfedu.securenotes.domain.repository.CategoryRepository
import com.sfedu.securenotes.domain.repository.NoteRepository
import com.sfedu.securenotes.domain.usecase.CategoryUseCases
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import com.sfedu.securenotes.domain.usecase.SearchNotesUseCase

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

    /**
     * Создаёт [VaultProvisioningManager] поверх переданной реализации [KeyAdministration]
     * (в продакшене передаётся `CryptoFactory.create(appContext).keys` после SN-34).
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
