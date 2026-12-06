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
 * Target attachment storage descriptor used in transactional protection switching.
 */
data class AttachmentProtectionUpdate(
    val attachmentId: UUID,
    val storageName: String,
    val isEncrypted: Boolean,
    val sizeBytes: Long
)
