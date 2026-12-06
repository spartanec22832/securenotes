package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.data.local.NoteMetadata
import com.sfedu.securenotes.data.local.OrdinaryNoteBody
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortField
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.model.SortDirection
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

internal fun NoteSummary.matchesFilter(filter: NoteFilter): Boolean {
    if (filter.categoryId != null && categoryId != filter.categoryId) {
        return false
    }
    if (filter.favoritesOnly && !isFavorite) {
        return false
    }
    return true
}

internal fun List<NoteSummary>.sortedWithOrder(sortOrder: NoteSortOrder): List<NoteSummary> =
    sortedWith(sortOrder.toComparator())

private fun NoteSortOrder.toComparator(): Comparator<NoteSummary> {
    val defaultTieBreaker = compareByDescending<NoteSummary> { it.updatedAt }
        .thenBy { it.id.toString() }
    return when (field) {
        NoteSortField.UPDATED_AT -> when (direction) {
            SortDirection.DESCENDING -> defaultTieBreaker
            SortDirection.ASCENDING -> compareBy<NoteSummary> { it.updatedAt }
                .thenBy { it.id.toString() }
        }

        NoteSortField.TITLE -> when (direction) {
            SortDirection.ASCENDING ->
                compareBy<NoteSummary, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
                    .then(defaultTieBreaker)

            SortDirection.DESCENDING ->
                compareByDescending<NoteSummary, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
                    .then(defaultTieBreaker)
        }

        NoteSortField.FAVORITE -> when (direction) {
            SortDirection.DESCENDING ->
                compareByDescending<NoteSummary> { it.isFavorite }
                    .then(defaultTieBreaker)

            SortDirection.ASCENDING ->
                compareBy<NoteSummary> { it.isFavorite }
                    .then(defaultTieBreaker)
        }
    }
}
