package com.sfedu.securenotes.app

import android.content.Context
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.data.repository.RoomNoteRepository
import com.sfedu.securenotes.data.repository.RoomTransactionRunner
import com.sfedu.securenotes.domain.repository.NoteRepository
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases

/** Точка композиции зависимостей со временем жизни приложения. */
internal class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext

    val database: AppDatabase by lazy {
        AppDatabase.create(appContext)
    }

    private val roomNoteRepository: RoomNoteRepository by lazy {
        RoomNoteRepository(
            noteDao = database.noteDao(),
            categoryDao = database.categoryDao(),
            transactionRunner = RoomTransactionRunner(database)
        )
    }

    val noteRepository: NoteRepository
        get() = roomNoteRepository

    val ordinaryNoteUseCases: OrdinaryNoteUseCases by lazy {
        OrdinaryNoteUseCases(
            noteRepository = roomNoteRepository,
            deleteOrdinaryNote = roomNoteRepository::deleteOrdinary
        )
    }
}
