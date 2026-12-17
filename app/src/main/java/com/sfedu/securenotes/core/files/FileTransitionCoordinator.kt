package com.sfedu.securenotes.core.files

import com.sfedu.securenotes.domain.model.AppResult
import java.util.UUID

/** Владелец новых файлов до Room commit. Только внутренний код :app. */
internal class StagedFileSet internal constructor(
    internal val operationId: UUID,
    internal val noteId: UUID,
    internal val expectedRevision: Long,
    internal val files: List<StagedFileEntry>
)

internal data class StagedFileEntry(
    val attachmentId: UUID,
    val oldStorageName: String,
    val newStorageName: String,
    val plaintextSizeBytes: Long,
    val newIsEncrypted: Boolean
)

internal interface FileTransitionCoordinator {
    suspend fun stageChangeProtection(
        noteId: UUID,
        targetProtected: Boolean,
        expectedRevision: Long
    ): AppResult<StagedFileSet>

    /** Публикует готовые файлы по новым именам; старые не изменяет. */
    suspend fun promoteNewFiles(staged: StagedFileSet): AppResult<Unit>

    /** Убирает новые файлы, если Room commit ещё не произошёл. */
    suspend fun abortBeforeCommit(staged: StagedFileSet)

    /** Убирает прежние файлы после успешной Room transaction. */
    suspend fun cleanupAfterCommit(staged: StagedFileSet)
}
