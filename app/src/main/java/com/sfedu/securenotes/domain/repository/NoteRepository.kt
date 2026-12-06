package com.sfedu.securenotes.domain.repository

import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import kotlinx.coroutines.flow.Flow
import java.util.UUID

interface NoteRepository {
    fun observeSummaries(): Flow<List<NoteSummary>>
    fun observeSummaries(sortOrder: NoteSortOrder): Flow<List<NoteSummary>>
    fun observeSummaries(
        filter: NoteFilter,
        sortOrder: NoteSortOrder = NoteSortOrder()
    ): Flow<List<NoteSummary>>

    fun observeByCategory(
        categoryId: UUID,
        sortOrder: NoteSortOrder = NoteSortOrder()
    ): Flow<List<NoteSummary>>

    fun observeFavorites(
        sortOrder: NoteSortOrder = NoteSortOrder()
    ): Flow<List<NoteSummary>>

    /**
     * Searches notes by [query] across all titles and ordinary (`isProtected = false`) plaintext bodies.
     *
     * Empty queries (`""`) return all notes; non-empty queries (including whitespace-only strings)
     * are matched literally without trimming. Protected note bodies are never decrypted or searched.
     */
    fun search(query: String): Flow<List<NoteSummary>>
    fun search(query: String, sortOrder: NoteSortOrder): Flow<List<NoteSummary>>
    fun search(
        query: String,
        filter: NoteFilter,
        sortOrder: NoteSortOrder = NoteSortOrder()
    ): Flow<List<NoteSummary>>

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
