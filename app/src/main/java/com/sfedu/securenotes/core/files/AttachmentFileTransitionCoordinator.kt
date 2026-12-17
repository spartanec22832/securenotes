package com.sfedu.securenotes.core.files

import com.sfedu.securenotes.crypto.api.AttachmentCryptoContext
import com.sfedu.securenotes.crypto.api.AttachmentCryptoService
import com.sfedu.securenotes.data.local.AttachmentDao
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.data.repository.KeyedMutex
import com.sfedu.securenotes.data.repository.executeRepositoryCall
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/**
 * Copy-on-write [FileTransitionCoordinator] for note protection transitions.
 *
 * Prepares transformed attachment files under fresh random names in `files/staging/`,
 * promotes them to `files/attachments/` without altering existing committed files,
 * and cleans up uncommitted outputs or superseded files strictly against Room state.
 */
internal class AttachmentFileTransitionCoordinator(
    private val noteDao: NoteDao,
    private val attachmentDao: AttachmentDao,
    private val storage: PrivateAttachmentStorage,
    private val attachmentCryptoService: AttachmentCryptoService,
    private val keyedMutex: KeyedMutex<UUID>,
    private val uuidGenerator: () -> UUID = UUID::randomUUID,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : FileTransitionCoordinator {

    override suspend fun stageChangeProtection(
        noteId: UUID,
        targetProtected: Boolean,
        expectedRevision: Long
    ): AppResult<StagedFileSet> {
        if (expectedRevision < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }

        return withContext(ioDispatcher) {
            keyedMutex.withLock(noteId) {
                storage.withActiveStorageOperation {
                    val noteResult = executeRepositoryCall {
                        AppResult.Success(noteDao.getMetadataById(noteId))
                    }
                    val note = when (noteResult) {
                        is AppResult.Success -> noteResult.value
                            ?: return@withActiveStorageOperation AppResult.Failure(AppFailure.NOT_FOUND)
                        is AppResult.Failure -> return@withActiveStorageOperation noteResult
                    }

                    if (note.revision != expectedRevision || note.isProtected == targetProtected) {
                        return@withActiveStorageOperation AppResult.Failure(AppFailure.CONFLICT)
                    }

                    val attachmentsResult = executeRepositoryCall {
                        AppResult.Success(attachmentDao.getByNoteId(noteId))
                    }
                    val attachments = when (attachmentsResult) {
                        is AppResult.Success -> attachmentsResult.value
                        is AppResult.Failure -> return@withActiveStorageOperation attachmentsResult
                    }

                    for (attachment in attachments) {
                        if (attachment.isEncrypted != note.isProtected ||
                            !isValidAttachmentSize(attachment.sizeBytes) ||
                            !storage.isValidStorageName(attachment.storageName)
                        ) {
                            return@withActiveStorageOperation AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
                        }
                        val sourceFile = storage.resolveAttachmentFile(attachment.storageName)
                        if (!Files.isRegularFile(sourceFile.toPath())) {
                            return@withActiveStorageOperation AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
                        }
                    }

                    val createdStagingNames = mutableListOf<String>()
                    val entries = ArrayList<StagedFileEntry>(attachments.size)
                    val usedNames = attachments.mapTo(HashSet(attachments.size * 2)) { it.storageName }
                    var completed = false

                    try {
                        for (attachment in attachments) {
                            val sourceFile = storage.resolveAttachmentFile(attachment.storageName)
                            val context = AttachmentCryptoContext(
                                noteId = noteId,
                                attachmentId = attachment.id
                            )
                            val stageResult = if (targetProtected) {
                                Files.newInputStream(sourceFile.toPath()).use { input ->
                                    storage.stageCryptoOperation(excludingNames = usedNames) { encryptedStaging ->
                                        attachmentCryptoService.encrypt(
                                            input = input,
                                            encryptedStaging = encryptedStaging,
                                            context = context
                                        )
                                    }
                                }
                            } else {
                                storage.stageCryptoOperation(excludingNames = usedNames) { plaintextStaging ->
                                    attachmentCryptoService.decryptForUnprotect(
                                        encryptedFile = sourceFile,
                                        plaintextStaging = plaintextStaging,
                                        context = context
                                    )
                                }
                            }

                            val staged = when (stageResult) {
                                is AppResult.Success -> stageResult.value
                                is AppResult.Failure -> return@withActiveStorageOperation stageResult
                            }
                            createdStagingNames.add(staged.stagingName)
                            usedNames.add(staged.stagingName)
                            entries.add(
                                StagedFileEntry(
                                    attachmentId = attachment.id,
                                    oldStorageName = attachment.storageName,
                                    newStorageName = staged.stagingName,
                                    plaintextSizeBytes = staged.sizeBytes,
                                    newIsEncrypted = targetProtected
                                )
                            )
                        }

                        completed = true
                        AppResult.Success(
                            StagedFileSet(
                                operationId = uuidGenerator(),
                                noteId = noteId,
                                expectedRevision = expectedRevision,
                                files = entries
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: IOException) {
                        AppResult.Failure(AppFailure.STORAGE_FAILURE)
                    } catch (_: SecurityException) {
                        AppResult.Failure(AppFailure.STORAGE_FAILURE)
                    } catch (_: Exception) {
                        AppResult.Failure(AppFailure.INTERNAL_ERROR)
                    } finally {
                        if (!completed) {
                            withContext(NonCancellable) {
                                for (stagingName in createdStagingNames) {
                                    storage.deleteStagingFile(stagingName)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun promoteNewFiles(staged: StagedFileSet): AppResult<Unit> {
        if (staged.files.isEmpty()) {
            return AppResult.Success(Unit)
        }

        return withContext(ioDispatcher) {
            keyedMutex.withLock(staged.noteId) {
                storage.withActiveStorageOperation {
                    val promotedNames = mutableListOf<String>()
                    var completed = false

                    try {
                        for (entry in staged.files) {
                            val result = storage.promoteStagingFile(
                                stagingName = entry.newStorageName,
                                targetStorageName = entry.newStorageName
                            )
                            when (result) {
                                is AppResult.Success -> promotedNames.add(entry.newStorageName)
                                is AppResult.Failure -> return@withActiveStorageOperation result
                            }
                        }
                        completed = true
                        AppResult.Success(Unit)
                    } finally {
                        if (!completed) {
                            withContext(NonCancellable) {
                                cleanupUncommittedEntries(staged, promotedNames)
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun abortBeforeCommit(staged: StagedFileSet) {
        if (staged.files.isEmpty()) {
            return
        }

        withContext(ioDispatcher + NonCancellable) {
            keyedMutex.withLock(staged.noteId) {
                storage.withActiveStorageOperation {
                    cleanupUncommittedEntries(
                        staged = staged,
                        candidateAttachmentNames = staged.files.map { it.newStorageName }
                    )
                }
            }
        }
    }

    override suspend fun cleanupAfterCommit(staged: StagedFileSet) {
        if (staged.files.isEmpty()) {
            return
        }

        withContext(ioDispatcher + NonCancellable) {
            keyedMutex.withLock(staged.noteId) {
                storage.withActiveStorageOperation {
                    val referencedInRoom = readReferencedStorageNamesOrNull()
                        ?: return@withActiveStorageOperation
                    val newNames = staged.files.mapTo(HashSet(staged.files.size)) { it.newStorageName }

                    for (entry in staged.files) {
                        if (entry.oldStorageName !in referencedInRoom &&
                            entry.oldStorageName !in newNames
                        ) {
                            storage.deleteAttachmentFile(entry.oldStorageName)
                        }
                    }
                }
            }
        }
    }

    private suspend fun cleanupUncommittedEntries(
        staged: StagedFileSet,
        candidateAttachmentNames: List<String>
    ) {
        for (entry in staged.files) {
            storage.deleteStagingFile(entry.newStorageName)
        }
        if (candidateAttachmentNames.isEmpty()) {
            return
        }
        val referencedInRoom = readReferencedStorageNamesOrNull() ?: return
        for (name in candidateAttachmentNames) {
            if (name !in referencedInRoom) {
                storage.deleteAttachmentFile(name)
            }
        }
    }

    private suspend fun readReferencedStorageNamesOrNull(): Set<String>? =
        try {
            attachmentDao.getAllStorageNames().toSet()
        } catch (_: Exception) {
            null
        }
}
