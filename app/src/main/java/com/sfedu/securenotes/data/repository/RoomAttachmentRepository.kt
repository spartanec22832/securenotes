package com.sfedu.securenotes.data.repository

import android.net.Uri
import com.sfedu.securenotes.core.auth.SessionManager
import com.sfedu.securenotes.core.auth.SessionState
import com.sfedu.securenotes.core.files.AttachmentMetadataSanitizer
import com.sfedu.securenotes.core.files.AttachmentStreamSource
import com.sfedu.securenotes.core.files.MAX_ATTACHMENT_SIZE_BYTES
import com.sfedu.securenotes.core.files.PrivateAttachmentStorage
import com.sfedu.securenotes.core.files.ReconciliationReport
import com.sfedu.securenotes.data.local.AttachmentDao
import com.sfedu.securenotes.data.local.AttachmentEntity
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.AttachmentSummary
import com.sfedu.securenotes.domain.repository.AttachmentRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Room- and private-storage-backed [AttachmentRepository].
 *
 * Streams untrusted picker inputs into private staging, promotes under a random `storageName`,
 * commits metadata alongside parent `Note.revision`/`updatedAt` in a single Room transaction,
 * and enforces [SessionManager] state and per-note serialization via [KeyedMutex].
 */
internal class RoomAttachmentRepository(
    private val noteDao: NoteDao,
    private val attachmentDao: AttachmentDao,
    private val sessionManager: SessionManager,
    private val transactionRunner: TransactionRunner,
    private val inputSource: AttachmentStreamSource,
    private val storage: PrivateAttachmentStorage,
    private val keyedMutex: KeyedMutex<UUID>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuidGenerator: () -> UUID = UUID::randomUUID,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AttachmentRepository {

    override fun observeAttachments(noteId: UUID): Flow<List<AttachmentSummary>> =
        combine(
            sessionManager.sessionSnapshot,
            attachmentDao.observeByNoteId(noteId)
        ) { snapshot, entities ->
            if (snapshot.state == SessionState.UNLOCKED &&
                sessionManager.isUnlockedAtEpoch(snapshot.sessionEpoch)
            ) {
                entities.map { it.toSummary() }
            } else {
                emptyList()
            }
        }.distinctUntilChanged()

    override suspend fun attach(
        noteId: UUID,
        inputUri: Uri,
        displayName: String,
        mimeType: String?,
        lease: ProtectedEditLease?
    ): AppResult<UUID> {
        val admittedEpoch = sessionManager.tryAdmitUnlockedCommit()
            ?: return AppResult.Failure(AppFailure.ACCESS_DENIED)

        return withContext(ioDispatcher) {
            keyedMutex.withLock(noteId) {
                storage.withActiveStorageOperation {
                    if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                        return@withActiveStorageOperation AppResult.Failure(AppFailure.ACCESS_DENIED)
                    }

                    val initialNoteResult = executeRepositoryCall {
                        AppResult.Success(noteDao.getMetadataById(noteId))
                    }
                    val note = when (initialNoteResult) {
                        is AppResult.Success -> initialNoteResult.value
                            ?: return@withActiveStorageOperation AppResult.Failure(AppFailure.NOT_FOUND)
                        is AppResult.Failure -> return@withActiveStorageOperation initialNoteResult
                    }

                    if (note.isProtected) {
                        return@withActiveStorageOperation authorizeProtectedAttachDenied(noteId, lease)
                    }

                    val sanitized = AttachmentMetadataSanitizer.sanitize(
                        displayName = displayName,
                        mimeType = mimeType
                    )

                    val staged = when (
                        val stageResult = storage.stageFromUri(
                            inputSource = inputSource,
                            inputUri = inputUri,
                            maxBytes = MAX_ATTACHMENT_SIZE_BYTES
                        )
                    ) {
                        is AppResult.Success -> stageResult.value
                        is AppResult.Failure -> return@withActiveStorageOperation stageResult
                    }

                    if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                        withContext(NonCancellable) {
                            storage.deleteStagingFile(staged.stagingName)
                        }
                        return@withActiveStorageOperation AppResult.Failure(AppFailure.ACCESS_DENIED)
                    }

                    val storageName = when (val promoteResult = storage.promoteStagingFile(staged.stagingName)) {
                        is AppResult.Success -> promoteResult.value
                        is AppResult.Failure -> return@withActiveStorageOperation promoteResult
                    }

                    var committed = false
                    try {
                        val commitResult = executeRepositoryCall {
                            transactionRunner.runInTransaction {
                                if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                                    return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                                }
                                val currentNote = noteDao.getMetadataById(noteId)
                                    ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)
                                if (currentNote.isProtected) {
                                    return@runInTransaction authorizeProtectedAttachDenied(noteId, lease)
                                }

                                val attachmentId = uuidGenerator()
                                val now = clock()
                                val entity = AttachmentEntity(
                                    id = attachmentId,
                                    noteId = noteId,
                                    displayName = sanitized.displayName,
                                    mimeType = sanitized.mimeType,
                                    sizeBytes = staged.sizeBytes,
                                    storageName = storageName,
                                    isEncrypted = false,
                                    createdAt = now
                                )
                                val inserted = attachmentDao.insertAttachmentWithNoteRevision(
                                    attachment = entity,
                                    expectedNoteRevision = currentNote.revision,
                                    updatedAt = now
                                )
                                if (inserted) {
                                    AppResult.Success(attachmentId)
                                } else {
                                    resolveInsertFailure(
                                        noteId = noteId,
                                        expectedRevision = currentNote.revision,
                                        lease = lease
                                    )
                                }
                            }
                        }
                        if (commitResult is AppResult.Success) {
                            committed = true
                        }
                        commitResult
                    } finally {
                        if (!committed) {
                            withContext(NonCancellable) {
                                storage.deleteAttachmentFile(storageName)
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun deleteAttachment(
        attachmentId: UUID,
        lease: ProtectedEditLease?
    ): AppResult<Unit> {
        val admittedEpoch = sessionManager.tryAdmitUnlockedCommit()
            ?: return AppResult.Failure(AppFailure.ACCESS_DENIED)

        return withContext(ioDispatcher) {
            val initialLookup = executeRepositoryCall {
                AppResult.Success(attachmentDao.getById(attachmentId))
            }
            val initialAttachment = when (initialLookup) {
                is AppResult.Success -> initialLookup.value
                    ?: return@withContext AppResult.Failure(AppFailure.NOT_FOUND)
                is AppResult.Failure -> return@withContext initialLookup
            }

            keyedMutex.withLock(initialAttachment.noteId) {
                storage.withActiveStorageOperation {
                    val txResult = executeRepositoryCall {
                        transactionRunner.runInTransaction {
                            val currentAttachment = attachmentDao.getById(attachmentId)
                                ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)
                            val note = noteDao.getMetadataById(currentAttachment.noteId)
                                ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)

                            if (note.isProtected) {
                                if (lease == null ||
                                    sessionManager.tryAdmitProtectedLeaseCommit(lease, note.id) == null
                                ) {
                                    return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                                }
                            } else {
                                if (sessionManager.tryAdmitUnlockedCommit(expectedEpoch = admittedEpoch) == null) {
                                    return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                                }
                            }

                            if (currentAttachment.isEncrypted != note.isProtected) {
                                return@runInTransaction AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
                            }

                            val deleted = attachmentDao.deleteAttachmentWithNoteRevision(
                                attachmentId = attachmentId,
                                expectedNoteRevision = note.revision,
                                updatedAt = clock()
                            )
                            if (deleted) {
                                AppResult.Success(currentAttachment.storageName)
                            } else {
                                resolveDeleteFailure(
                                    attachmentId = attachmentId,
                                    noteId = currentAttachment.noteId,
                                    expectedRevision = note.revision
                                )
                            }
                        }
                    }

                    when (txResult) {
                        is AppResult.Failure -> txResult
                        is AppResult.Success -> {
                            // Room metadata is already committed; file delete failure is safely recovered by reconciliation.
                            withContext(NonCancellable) {
                                storage.deleteAttachmentFile(txResult.value)
                            }
                            AppResult.Success(Unit)
                        }
                    }
                }
            }
        }
    }

    suspend fun reconcileOrphanFiles(): AppResult<ReconciliationReport> =
        executeRepositoryCall {
            storage.reconcileOrphanFiles {
                attachmentDao.getAllStorageNames().toSet()
            }
        }

    private fun authorizeProtectedAttachDenied(
        noteId: UUID,
        lease: ProtectedEditLease?
    ): AppResult.Failure =
        if (lease == null || sessionManager.tryAdmitProtectedLeaseCommit(lease, noteId) == null) {
            AppResult.Failure(AppFailure.ACCESS_DENIED)
        } else {
            // Encrypted attachment crypto (AttachmentCryptoService / SN-42) is not yet enabled.
            AppResult.Failure(AppFailure.INTERNAL_ERROR)
        }

    private suspend fun resolveInsertFailure(
        noteId: UUID,
        expectedRevision: Long,
        lease: ProtectedEditLease?
    ): AppResult.Failure {
        val current = noteDao.getMetadataById(noteId)
            ?: return AppResult.Failure(AppFailure.NOT_FOUND)
        return when {
            current.isProtected -> authorizeProtectedAttachDenied(noteId, lease)
            current.revision != expectedRevision -> AppResult.Failure(AppFailure.CONFLICT)
            else -> AppResult.Failure(AppFailure.INTERNAL_ERROR)
        }
    }

    private suspend fun resolveDeleteFailure(
        attachmentId: UUID,
        noteId: UUID,
        expectedRevision: Long
    ): AppResult.Failure {
        val existingAttachment = attachmentDao.getById(attachmentId)
            ?: return AppResult.Failure(AppFailure.NOT_FOUND)
        val note = noteDao.getMetadataById(noteId)
            ?: return AppResult.Failure(AppFailure.NOT_FOUND)
        return when {
            existingAttachment.isEncrypted != note.isProtected -> AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
            note.revision != expectedRevision -> AppResult.Failure(AppFailure.CONFLICT)
            else -> AppResult.Failure(AppFailure.INTERNAL_ERROR)
        }
    }
}

private fun AttachmentEntity.toSummary(): AttachmentSummary =
    AttachmentSummary(
        id = id,
        noteId = noteId,
        displayName = displayName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        createdAt = createdAt
    )
