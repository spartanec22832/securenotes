package com.sfedu.securenotes.domain.usecase

import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.repository.NoteRepository
import kotlinx.coroutines.flow.Flow

/**
 * Use case for searching notes across all titles and ordinary-note plaintext bodies only.
 *
 * Protected note bodies are never indexed, decrypted, or matched.
 * Empty queries (`""`) return all summaries matching [filter] and [sortOrder]; non-empty queries
 * (including whitespace-only strings such as `"   "`) are matched literally without trimming.
 */
class SearchNotesUseCase(
    private val noteRepository: NoteRepository
) {
    operator fun invoke(query: String): Flow<List<NoteSummary>> =
        noteRepository.search(query)

    operator fun invoke(query: String, sortOrder: NoteSortOrder): Flow<List<NoteSummary>> =
        noteRepository.search(query = query, sortOrder = sortOrder)

    operator fun invoke(
        query: String,
        filter: NoteFilter,
        sortOrder: NoteSortOrder = NoteSortOrder()
    ): Flow<List<NoteSummary>> =
        noteRepository.search(query = query, filter = filter, sortOrder = sortOrder)
}
