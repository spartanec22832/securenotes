package com.sfedu.securenotes.domain.usecase

import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.repository.NoteRepository
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * Use cases for ordinary note CRUD and open metadata mutations.
 */
class OrdinaryNoteUseCases(
    private val noteRepository: NoteRepository,
    private val deleteOrdinaryNote: suspend (UUID) -> AppResult<Unit>
) {
    fun observeSummaries(): Flow<List<NoteSummary>> = noteRepository.observeSummaries()

    fun search(query: String): Flow<List<NoteSummary>> = noteRepository.search(query)

    suspend fun create(input: CreateNoteInput): AppResult<UUID> =
        noteRepository.createOrdinary(input)

    suspend fun loadBody(noteId: UUID): AppResult<NoteBodySnapshot> =
        noteRepository.loadOrdinaryBody(noteId)

    suspend fun saveBody(
        noteId: UUID,
        markdown: String,
        expectedRevision: Long
    ): AppResult<Long> =
        noteRepository.saveOrdinaryBody(
            noteId = noteId,
            markdown = markdown,
            expectedRevision = expectedRevision
        )

    suspend fun renameNote(
        noteId: UUID,
        title: String,
        expectedRevision: Long
    ): AppResult<Long> =
        noteRepository.renameNote(
            noteId = noteId,
            title = title,
            expectedRevision = expectedRevision
        )

    suspend fun setFavorite(
        noteId: UUID,
        isFavorite: Boolean,
        expectedRevision: Long
    ): AppResult<Long> =
        noteRepository.setFavorite(
            noteId = noteId,
            isFavorite = isFavorite,
            expectedRevision = expectedRevision
        )

    suspend fun setCategory(
        noteId: UUID,
        categoryId: UUID?,
        expectedRevision: Long
    ): AppResult<Long> =
        noteRepository.setCategory(
            noteId = noteId,
            categoryId = categoryId,
            expectedRevision = expectedRevision
        )

    suspend fun deleteOrdinary(noteId: UUID): AppResult<Unit> =
        deleteOrdinaryNote(noteId)
}
