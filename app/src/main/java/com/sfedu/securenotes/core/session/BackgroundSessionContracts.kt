package com.sfedu.securenotes.core.session

import com.sfedu.securenotes.domain.model.AppResult
import java.util.UUID

/**
 * In-memory snapshot of the latest unsaved editor body captured right as the app enters `LOCKING`.
 *
 * Plaintext [markdown] must never be logged or persisted in SavedState/Room/DataStore outside
 * the bounded body-only flush.
 */
internal class PendingBodySave(
    val noteId: UUID,
    val editorId: UUID,
    val sessionEpoch: Long,
    val expectedRevision: Long,
    val editorVersion: Long,
    val markdown: String,
    val isProtected: Boolean
) {
    override fun toString(): String = "PendingBodySave(<redacted>)"
}

/** Выдаёт только SessionManager для одного PendingBodySave. */
internal class BackgroundSavePermit internal constructor(internal val handleId: UUID) {
    override fun toString(): String = "BackgroundSavePermit(<redacted>)"
}

internal interface BackgroundBodySaver {
    suspend fun flushLastPendingBody(
        snapshot: PendingBodySave,
        permit: BackgroundSavePermit
    ): AppResult<Long>
}
