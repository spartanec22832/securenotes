package com.sfedu.securenotes.data.local

import com.sfedu.securenotes.core.files.MAX_ATTACHMENT_SIZE_BYTES
import com.sfedu.securenotes.core.files.isValidAttachmentSize

internal const val MAX_SQLITE_LIKE_PATTERN_BYTES = 40_000

/**
 * Escapes `\`, `%`, and `_` in [query] in that exact order and wraps it with `%...%`
 * for parameterized `LIKE :pattern ESCAPE '\'` queries.
 */
fun escapeLikePattern(query: String): String {
    val escaped = query
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
    return "%$escaped%"
}

/**
 * Returns `true` when [query] can be evaluated directly via SQLite `LIKE :pattern ESCAPE '\'`
 * (pure ASCII within SQLite's `LIKE` pattern byte budget).
 *
 * Queries containing non-ASCII characters (such as Cyrillic) or exceeding the `LIKE` pattern
 * byte budget fall back to Unicode case-insensitive literal matching over `title` and
 * ordinary-only `plainContent`, avoiding SQLite's ASCII-only `LIKE` folding and
 * `SQLITE_MAX_LIKE_PATTERN_LENGTH` errors.
 */
internal fun shouldUseSqliteLike(query: String): Boolean {
    if (query.any { it.code > 0x7F }) {
        return false
    }
    return escapeLikePattern(query).toByteArray(Charsets.UTF_8).size <= MAX_SQLITE_LIKE_PATTERN_BYTES
}

/**
 * Evaluates literal case-insensitive substring matching for [NoteSearchCandidate],
 * checking `title` for all notes and `ordinaryPlainContent` strictly when `isProtected == false`.
 */
internal fun NoteSearchCandidate.matchesQuery(query: String): Boolean =
    title.contains(query, ignoreCase = true) ||
        (!isProtected && ordinaryPlainContent?.contains(query, ignoreCase = true) == true)

internal fun validateRevision(revision: Long) {
    require(revision >= 0L) { "Revision must be non-negative" }
}

internal fun validateNoteContentInvariant(
    isProtected: Boolean,
    plainContent: String?,
    encryptedContent: ByteArray?
) {
    if (isProtected) {
        require(plainContent == null && encryptedContent != null) {
            "Protected note must have null plainContent and non-null encryptedContent"
        }
    } else {
        require(plainContent != null && encryptedContent == null) {
            "Ordinary note must have non-null plainContent and null encryptedContent"
        }
    }
}

internal fun validateNoteForInsert(note: NoteEntity) {
    validateRevision(note.revision)
    validateNoteContentInvariant(
        isProtected = note.isProtected,
        plainContent = note.plainContent,
        encryptedContent = note.encryptedContent
    )
}

internal fun normalizeCategoryName(name: String): String {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "Category name must not be blank" }
    return trimmed
}

internal fun validateAttachment(attachment: AttachmentEntity) {
    validateAttachmentFields(
        storageName = attachment.storageName,
        sizeBytes = attachment.sizeBytes
    )
}

internal fun validateAttachmentFields(storageName: String, sizeBytes: Long) {
    require(isValidAttachmentSize(sizeBytes)) {
        "Attachment sizeBytes must be in 0..$MAX_ATTACHMENT_SIZE_BYTES"
    }
    require(storageName.isNotBlank()) { "Attachment storageName must not be blank" }
}
