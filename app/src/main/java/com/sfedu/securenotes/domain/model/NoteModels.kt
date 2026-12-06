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
