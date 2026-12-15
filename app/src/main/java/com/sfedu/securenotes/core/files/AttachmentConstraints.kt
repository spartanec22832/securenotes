package com.sfedu.securenotes.core.files

internal const val MAX_ATTACHMENT_SIZE_BYTES: Long = 50_000_000L

internal fun isValidAttachmentSize(sizeBytes: Long): Boolean =
    sizeBytes in 0L..MAX_ATTACHMENT_SIZE_BYTES
