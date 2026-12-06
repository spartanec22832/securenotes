package com.sfedu.securenotes.domain.repository

import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteSummary
import kotlinx.coroutines.flow.Flow
import java.util.UUID

interface NoteRepository {
    fun observeSummaries(): Flow<List<NoteSummary>>
    fun search(query: String): Flow<List<NoteSummary>>
    suspend fun createOrdinary(input: CreateNoteInput): AppResult<UUID>
    suspend fun loadOrdinaryBody(noteId: UUID): AppResult<NoteBodySnapshot>
    suspend fun saveOrdinaryBody(
        noteId: UUID,
        markdown: String,
        expectedRevision: Long
    ): AppResult<Long>

    /** Открытые поля: разрешены после обычного входа, даже у protected. */
    suspend fun renameNote(
        noteId: UUID,
        title: String,
        expectedRevision: Long
    ): AppResult<Long>

    suspend fun setFavorite(
        noteId: UUID,
        isFavorite: Boolean,
        expectedRevision: Long
    ): AppResult<Long>

    suspend fun setCategory(
        noteId: UUID,
        categoryId: UUID?,
        expectedRevision: Long
    ): AppResult<Long>
}
