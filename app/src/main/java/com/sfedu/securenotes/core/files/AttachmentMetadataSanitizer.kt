package com.sfedu.securenotes.core.files

import java.util.Locale

internal data class PickedAttachmentMetadata(
    val displayName: String,
    val mimeType: String?
)

/**
 * Sanitizes untrusted picker metadata (`displayName` and `mimeType`).
 *
 * The resulting `displayName` is strictly a UI/database label and must never be used to
 * construct filesystem paths.
 */
internal object AttachmentMetadataSanitizer {
    const val DEFAULT_DISPLAY_NAME = "attachment"
    const val MAX_DISPLAY_NAME_LENGTH = 255
    const val MAX_MIME_TYPE_LENGTH = 255

    private val MIME_TYPE_REGEX = Regex(
        "^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$"
    )

    fun sanitizeDisplayName(raw: String?): String {
        if (raw == null) {
            return DEFAULT_DISPLAY_NAME
        }

        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (!ch.isISOControl() && ch != '/' && ch != '\\') {
                    append(ch)
                }
            }
        }.trim()

        if (cleaned.isEmpty()) {
            return DEFAULT_DISPLAY_NAME
        }

        val bounded = if (cleaned.length > MAX_DISPLAY_NAME_LENGTH) {
            var end = MAX_DISPLAY_NAME_LENGTH
            if (Character.isHighSurrogate(cleaned[end - 1])) {
                end -= 1
            }
            cleaned.substring(0, end).trimEnd()
        } else {
            cleaned
        }

        if (bounded.isEmpty() || bounded.all { it == '.' }) {
            return DEFAULT_DISPLAY_NAME
        }

        return bounded
    }

    fun sanitizeMimeType(raw: String?): String? {
        if (raw == null || raw.any { it.isISOControl() }) {
            return null
        }

        val mediaType = raw
            .trim()
            .substringBefore(';')
            .trim()
            .lowercase(Locale.ROOT)

        if (mediaType.length !in 3..MAX_MIME_TYPE_LENGTH) {
            return null
        }

        return if (MIME_TYPE_REGEX.matches(mediaType)) mediaType else null
    }

    fun sanitize(displayName: String?, mimeType: String?): PickedAttachmentMetadata =
        PickedAttachmentMetadata(
            displayName = sanitizeDisplayName(displayName),
            mimeType = sanitizeMimeType(mimeType)
        )
}
