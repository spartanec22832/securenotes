package com.sfedu.securenotes.core.session

import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.data.repository.NoteBodyCommitter
import com.sfedu.securenotes.domain.model.AppResult

/**
 * Internal [BackgroundBodySaver] flushing at most one captured [PendingBodySave] during `LOCKING`
 * after verifying and consuming a single-use [BackgroundSavePermit] at the Room commit checkpoint.
 */
internal class BackgroundBodySaverImpl(
    private val sessionManager: SessionManager,
    private val bodyCommitter: NoteBodyCommitter
) : BackgroundBodySaver {

    override suspend fun flushLastPendingBody(
        snapshot: PendingBodySave,
        permit: BackgroundSavePermit
    ): AppResult<Long> =
        bodyCommitter.saveBodyCas(
            noteId = snapshot.noteId,
            markdown = snapshot.markdown,
            isProtected = snapshot.isProtected,
            expectedRevision = snapshot.expectedRevision,
            preCheck = { sessionManager.canAdmitBackgroundSave(snapshot, permit) },
            commitCheckpoint = { sessionManager.tryConsumeBackgroundSavePermit(snapshot, permit) }
        )
}
