package com.sfedu.securenotes.domain.model

import java.util.UUID

data class NoteSummary(
    val id: UUID,
    val title: String,
    val isProtected: Boolean,
    val isFavorite: Boolean,
    val categoryId: UUID?,
    val updatedAt: Long,
    val revision: Long
)

data class CreateNoteInput(
    val title: String,
    val markdown: String,
    val categoryId: UUID? = null,
    val isFavorite: Boolean = false
) {
    override fun toString(): String = "CreateNoteInput(<redacted>)"
}

data class NoteBodySnapshot(
    val noteId: UUID,
    val markdown: String,
    val revision: Long
) {
    override fun toString(): String =
        "NoteBodySnapshot(noteId=$noteId, markdown=<redacted>, revision=$revision)"
}

data class CategorySummary(
    val id: UUID,
    val name: String
)

data class AttachmentSummary(
    val id: UUID,
    val noteId: UUID,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val createdAt: Long
)

enum class NoteSortField {
    UPDATED_AT,
    TITLE,
    FAVORITE
}

enum class SortDirection {
    ASCENDING,
    DESCENDING
}

data class NoteSortOrder(
    val field: NoteSortField = NoteSortField.UPDATED_AT,
    val direction: SortDirection = SortDirection.DESCENDING
)

data class NoteFilter(
    val categoryId: UUID? = null,
    val favoritesOnly: Boolean = false
)
