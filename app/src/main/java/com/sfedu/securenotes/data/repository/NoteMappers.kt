package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteSummary
import java.util.UUID

internal fun NoteMetadata.toDomain(): NoteSummary =
    NoteSummary(
        id = id,
        title = title,
        isProtected = isProtected,
        isFavorite = isFavorite,
        categoryId = categoryId,
        updatedAt = updatedAt,
        revision = revision
    )

internal fun NoteEntity.toSummary(): NoteSummary =
    NoteSummary(
        id = id,
        title = title,
        isProtected = isProtected,
        isFavorite = isFavorite,
        categoryId = categoryId,
        updatedAt = updatedAt,
        revision = revision
    )

internal fun OrdinaryNoteBody.toDomain(): NoteBodySnapshot =
    NoteBodySnapshot(
        noteId = id,
        markdown = plainContent,
        revision = revision
    )

internal fun NoteEntity.toOrdinaryBodySnapshotOrNull(): NoteBodySnapshot? {
    if (isProtected || plainContent == null || encryptedContent != null) {
        return null
    }
    return NoteBodySnapshot(
        noteId = id,
        markdown = plainContent,
        revision = revision
    )
}

internal fun CreateNoteInput.toOrdinaryEntity(id: UUID, nowMillis: Long): NoteEntity =
    NoteEntity(
        id = id,
        title = title,
        plainContent = markdown,
        encryptedContent = null,
        isProtected = false,
        categoryId = categoryId,
        isFavorite = isFavorite,
        createdAt = nowMillis,
        updatedAt = nowMillis,
        revision = 0L
    )
