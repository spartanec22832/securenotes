package com.sfedu.securenotes.data.local

import java.util.UUID

/**
 * Metadata-only projection for note lists and search results.
 * Never includes `plainContent` or `encryptedContent`.
 */
data class NoteMetadata(
    val id: UUID,
    val title: String,
    val isProtected: Boolean,
    val isFavorite: Boolean,
    val categoryId: UUID?,
    val updatedAt: Long,
    val revision: Long
) {
    override fun toString(): String =
        "NoteMetadata(id=$id, isProtected=$isProtected, isFavorite=$isFavorite, categoryId=$categoryId, updatedAt=$updatedAt, revision=$revision)"
}

/**
 * Projection for loading the plaintext body of an ordinary (`isProtected = 0`) note.
 */
data class OrdinaryNoteBody(
    val id: UUID,
    val plainContent: String,
    val revision: Long
) {
    override fun toString(): String =
        "OrdinaryNoteBody(id=$id, plainContent=<redacted>, revision=$revision)"
}

/**
 * Internal projection used when a search query requires Unicode case-folding
 * or exceeds SQLite's `LIKE` pattern length limit.
 *
 * `ordinaryPlainContent` is populated via `CASE WHEN isProtected = 0 THEN plainContent ELSE NULL END`,
 * ensuring protected bodies and `encryptedContent` are never read.
 */
data class NoteSearchCandidate(
    val id: UUID,
    val title: String,
    val isProtected: Boolean,
    val isFavorite: Boolean,
    val categoryId: UUID?,
    val updatedAt: Long,
    val revision: Long,
    val ordinaryPlainContent: String?
) {
    override fun toString(): String =
        "NoteSearchCandidate(id=$id, isProtected=$isProtected, isFavorite=$isFavorite, categoryId=$categoryId, updatedAt=$updatedAt, revision=$revision)"

    fun toMetadata(): NoteMetadata =
        NoteMetadata(
            id = id,
            title = title,
            isProtected = isProtected,
            isFavorite = isFavorite,
            categoryId = categoryId,
            updatedAt = updatedAt,
            revision = revision
        )
}

/**
 * Target attachment storage descriptor used in transactional protection switching.
 */
data class AttachmentProtectionUpdate(
    val attachmentId: UUID,
    val storageName: String,
    val isEncrypted: Boolean,
    val sizeBytes: Long
)
