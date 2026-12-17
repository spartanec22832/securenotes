package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.files.FileTransitionCoordinator
import com.sfedu.securenotes.core.files.StagedFileSet
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.local.AttachmentProtectionUpdate
import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.local.NoteEntity
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.auth.ProtectedActionToken
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.usecase.ProtectedNoteUseCases
import com.sfedu.securenotes.domain.usecase.ProtectedOpened
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Production implementation of [ProtectedNoteUseCases] backed by [NoteCryptoService],
 * Room ([NoteDao], [CategoryDao]), and [SessionManager] capability checks.
 */
internal class ProtectedNoteUseCasesImpl(
    private val noteDao: NoteDao,
    private val categoryDao: CategoryDao,
    private val noteCryptoService: NoteCryptoService,
    private val sessionManager: SessionManager,
    private val transactionRunner: TransactionRunner,
    private val bodyCommitter: NoteBodyCommitter,
    private val fileTransitionCoordinator: FileTransitionCoordinator,
    private val keyedMutex: KeyedMutex<UUID>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuidGenerator: () -> UUID = UUID::randomUUID,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ProtectedNoteUseCases {

    override suspend fun open(id: UUID, grant: ProtectedActionToken): AppResult<ProtectedOpened> {
        val lease = sessionManager.consumeOpenTokenAndIssueLease(token = grant, noteId = id)
            ?: return AppResult.Failure(AppFailure.ACCESS_DENIED)

        var keepLease = false
        return try {
            val result = withContext(ioDispatcher) {
                keyedMutex.withLock(id) {
                    openWithLeaseLocked(id, lease)
                }
            }
            if (result is AppResult.Success) {
                keepLease = true
            }
            result
        } finally {
            if (!keepLease) {
                sessionManager.revokeEditLease(lease)
            }
        }
    }

    override suspend fun createProtected(input: CreateNoteInput): AppResult<UUID> {
        val admittedEpoch = sessionManager.tryAdmitUnlockedCommit()
            ?: return AppResult.Failure(AppFailure.ACCESS_DENIED)

        val noteId = uuidGenerator()
        return withContext(ioDispatcher) {
            if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                return@withContext AppResult.Failure(AppFailure.ACCESS_DENIED)
            }

            val envelope = when (val encrypted = encryptNoteBody(noteCryptoService, noteId, input.markdown)) {
                is CryptoResult.Ok -> encrypted.value
                is CryptoResult.Err -> return@withContext AppResult.Failure(encrypted.code.toAppFailure())
            }

            executeRepositoryCall(
                onConstraintViolation = {
                    val categoryId = input.categoryId
                    if (categoryId != null && !safeCategoryExists(categoryId)) {
                        AppFailure.CATEGORY_NOT_FOUND
                    } else {
                        AppFailure.STORAGE_FAILURE
                    }
                }
            ) {
                transactionRunner.runInTransaction {
                    if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                        return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                    }
                    val categoryId = input.categoryId
                    if (categoryId != null && !categoryDao.exists(categoryId)) {
                        return@runInTransaction AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND)
                    }
                    val now = clock()
                    noteDao.insert(
                        NoteEntity(
                            id = noteId,
                            title = input.title,
                            plainContent = null,
                            encryptedContent = envelope,
                            isProtected = true,
                            categoryId = categoryId,
                            isFavorite = input.isFavorite,
                            createdAt = now,
                            updatedAt = now,
                            revision = 0L
                        )
                    )
                    AppResult.Success(noteId)
                }
            }
        }
    }

    override suspend fun saveProtectedBody(
        id: UUID,
        markdown: String,
        lease: ProtectedEditLease,
        expectedRevision: Long
    ): AppResult<Long> =
        bodyCommitter.saveBodyCas(
            noteId = id,
            markdown = markdown,
            isProtected = true,
            expectedRevision = expectedRevision,
            preCheck = { sessionManager.isEditLeaseValid(lease, id) },
            commitCheckpoint = { sessionManager.tryAdmitProtectedLeaseCommit(lease, id) != null }
        )

    override suspend fun setProtection(
        id: UUID,
        enable: Boolean,
        grant: ProtectedActionToken?
    ): AppResult<Unit> {
        val admittedEpoch = sessionManager.tryAdmitUnlockedCommit()
            ?: return AppResult.Failure(AppFailure.ACCESS_DENIED)
        if (!enable && grant == null) {
            return AppResult.Failure(AppFailure.ACCESS_DENIED)
        }

        return withContext(ioDispatcher) {
            keyedMutex.withLock(id) {
                if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                    return@withLock AppResult.Failure(AppFailure.ACCESS_DENIED)
                }
                if (!enable) {
                    val token = grant ?: return@withLock AppResult.Failure(AppFailure.ACCESS_DENIED)
                    if (!sessionManager.consumeActionToken(token, id, ProtectedAction.DISABLE_PROTECTION)) {
                        return@withLock AppResult.Failure(AppFailure.ACCESS_DENIED)
                    }
                }

                val note = when (val read = readNoteSafely(id)) {
                    is AppResult.Success -> read.value ?: return@withLock AppResult.Failure(AppFailure.NOT_FOUND)
                    is AppResult.Failure -> return@withLock read
                }

                if (note.isProtected == enable) {
                    return@withLock AppResult.Success(Unit)
                }

                if (enable) {
                    switchOrdinaryToProtected(note, admittedEpoch)
                } else {
                    switchProtectedToOrdinary(note, admittedEpoch)
                }
            }
        }
    }

    override suspend fun deleteNote(id: UUID, grant: ProtectedActionToken?): AppResult<Unit> {
        val admittedEpoch = sessionManager.tryAdmitUnlockedCommit()
            ?: return AppResult.Failure(AppFailure.ACCESS_DENIED)

        return withContext(ioDispatcher) {
            keyedMutex.withLock(id) {
                executeRepositoryCall {
                    transactionRunner.runInTransaction {
                        if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                            return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                        }
                        val metadata = noteDao.getMetadataById(id)
                            ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)
                        if (metadata.isProtected) {
                            if (grant == null ||
                                !sessionManager.consumeActionToken(grant, id, ProtectedAction.DELETE_NOTE)
                            ) {
                                return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                            }
                            if (noteDao.deleteById(id) == 1) {
                                sessionManager.revokeEditLeaseForNote(id)
                                AppResult.Success(Unit)
                            } else {
                                AppResult.Failure(AppFailure.NOT_FOUND)
                            }
                        } else {
                            if (noteDao.deleteOrdinaryById(id) == 1) {
                                AppResult.Success(Unit)
                            } else {
                                AppResult.Failure(AppFailure.CONFLICT)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun openWithLeaseLocked(
        id: UUID,
        lease: ProtectedEditLease
    ): AppResult<ProtectedOpened> {
        if (!sessionManager.isEditLeaseValid(lease, id)) {
            return AppResult.Failure(AppFailure.ACCESS_DENIED)
        }
        val note = when (val read = readNoteSafely(id)) {
            is AppResult.Success -> read.value ?: return AppResult.Failure(AppFailure.NOT_FOUND)
            is AppResult.Failure -> return read
        }
        if (!note.isProtected) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        val encrypted = note.encryptedContent
        if (note.plainContent != null || encrypted == null) {
            return AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
        }

        val plaintext = when (
            val decrypted = noteCryptoService.decrypt(encrypted, NoteCryptoContext(id))
        ) {
            is CryptoResult.Ok -> decrypted.value
            is CryptoResult.Err -> return AppResult.Failure(decrypted.code.toAppFailure())
        }
        return try {
            if (!sessionManager.isEditLeaseValid(lease, id)) {
                AppResult.Failure(AppFailure.ACCESS_DENIED)
            } else {
                AppResult.Success(
                    ProtectedOpened(
                        snapshot = NoteBodySnapshot(
                            noteId = id,
                            markdown = plaintext.toString(Charsets.UTF_8),
                            revision = note.revision
                        ),
                        lease = lease
                    )
                )
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun switchOrdinaryToProtected(
        note: NoteEntity,
        admittedEpoch: Long
    ): AppResult<Unit> {
        val plain = note.plainContent
        if (plain == null || note.encryptedContent != null) {
            return AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
        }
        val envelope = when (val encrypted = encryptNoteBody(noteCryptoService, note.id, plain)) {
            is CryptoResult.Ok -> encrypted.value
            is CryptoResult.Err -> return AppResult.Failure(encrypted.code.toAppFailure())
        }
        return executeProtectionTransition(
            note = note,
            targetProtected = true,
            plainContent = null,
            encryptedContent = envelope,
            admittedEpoch = admittedEpoch
        )
    }

    private suspend fun switchProtectedToOrdinary(
        note: NoteEntity,
        admittedEpoch: Long
    ): AppResult<Unit> {
        val encrypted = note.encryptedContent
        if (note.plainContent != null || encrypted == null) {
            return AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
        }
        val plaintextBytes = when (
            val decrypted = noteCryptoService.decrypt(encrypted, NoteCryptoContext(note.id))
        ) {
            is CryptoResult.Ok -> decrypted.value
            is CryptoResult.Err -> return AppResult.Failure(decrypted.code.toAppFailure())
        }
        val plainContent = try {
            if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                return AppResult.Failure(AppFailure.ACCESS_DENIED)
            }
            plaintextBytes.toString(Charsets.UTF_8)
        } finally {
            plaintextBytes.fill(0)
        }
        return executeProtectionTransition(
            note = note,
            targetProtected = false,
            plainContent = plainContent,
            encryptedContent = null,
            admittedEpoch = admittedEpoch
        )
    }

    private suspend fun executeProtectionTransition(
        note: NoteEntity,
        targetProtected: Boolean,
        plainContent: String?,
        encryptedContent: ByteArray?,
        admittedEpoch: Long
    ): AppResult<Unit> {
        if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
            return AppResult.Failure(AppFailure.ACCESS_DENIED)
        }

        val staged = when (
            val stageResult = fileTransitionCoordinator.stageChangeProtection(
                noteId = note.id,
                targetProtected = targetProtected,
                expectedRevision = note.revision
            )
        ) {
            is AppResult.Success -> stageResult.value
            is AppResult.Failure -> return stageResult
        }

        var committed = false
        val commitResult = try {
            if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                return AppResult.Failure(AppFailure.ACCESS_DENIED)
            }
            when (val promoteResult = fileTransitionCoordinator.promoteNewFiles(staged)) {
                is AppResult.Success -> Unit
                is AppResult.Failure -> return promoteResult
            }
            val result = commitProtectionSwitch(
                note = note,
                targetProtected = targetProtected,
                plainContent = plainContent,
                encryptedContent = encryptedContent,
                admittedEpoch = admittedEpoch,
                staged = staged
            )
            if (result is AppResult.Success) {
                committed = true
            }
            result
        } finally {
            if (!committed) {
                fileTransitionCoordinator.abortBeforeCommit(staged)
            }
        }

        if (commitResult is AppResult.Success) {
            if (!targetProtected) {
                sessionManager.revokeEditLeaseForNote(note.id)
            }
            withContext(ioDispatcher + NonCancellable) {
                try {
                    fileTransitionCoordinator.cleanupAfterCommit(staged)
                } catch (_: Exception) {
                    // Best-effort cleanup after committed Room transaction; startup reconciliation handles leftovers.
                }
            }
        }
        return commitResult
    }

    private suspend fun commitProtectionSwitch(
        note: NoteEntity,
        targetProtected: Boolean,
        plainContent: String?,
        encryptedContent: ByteArray?,
        admittedEpoch: Long,
        staged: StagedFileSet
    ): AppResult<Unit> {
        val attachmentUpdates = staged.files.map { entry ->
            AttachmentProtectionUpdate(
                attachmentId = entry.attachmentId,
                storageName = entry.newStorageName,
                isEncrypted = entry.newIsEncrypted,
                sizeBytes = entry.plaintextSizeBytes
            )
        }
        return executeRepositoryCall {
            transactionRunner.runInTransaction {
                if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                    return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                }
                val switched = noteDao.switchProtectionCas(
                    noteId = note.id,
                    targetProtected = targetProtected,
                    plainContent = plainContent,
                    encryptedContent = encryptedContent,
                    expectedRevision = note.revision,
                    updatedAt = clock(),
                    attachmentUpdates = attachmentUpdates
                )
                if (switched) {
                    AppResult.Success(Unit)
                } else {
                    if (noteDao.getMetadataById(note.id) == null) {
                        AppResult.Failure(AppFailure.NOT_FOUND)
                    } else {
                        AppResult.Failure(AppFailure.CONFLICT)
                    }
                }
            }
        }
    }

    private suspend fun readNoteSafely(id: UUID): AppResult<NoteEntity?> =
        executeRepositoryCall {
            AppResult.Success(noteDao.getById(id))
        }

    private suspend fun safeCategoryExists(categoryId: UUID): Boolean =
        try {
            categoryDao.exists(categoryId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
}
