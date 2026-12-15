package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Shared coordinator for serialized, CAS-guarded note body commits on [ioDispatcher],
 * reused by [ProtectedNoteUseCasesImpl] and [com.sfedu.securenotes.core.session.BackgroundBodySaverImpl].
 */
internal class NoteBodyCommitter(
    private val noteDao: NoteDao,
    private val noteCryptoService: NoteCryptoService,
    private val transactionRunner: TransactionRunner,
    private val keyedMutex: KeyedMutex<UUID>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    /**
     * Encrypts UTF-8 [markdown] off the main thread when [isProtected] is `true`, verifies
     * authorization via [preCheck] and [commitCheckpoint], and updates only the body, `revision`,
     * and `updatedAt` columns via Room CAS.
     */
    suspend fun saveBodyCas(
        noteId: UUID,
        markdown: String,
        isProtected: Boolean,
        expectedRevision: Long,
        preCheck: () -> Boolean,
        commitCheckpoint: () -> Boolean
    ): AppResult<Long> {
        if (expectedRevision < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        if (!preCheck()) {
            return AppResult.Failure(AppFailure.ACCESS_DENIED)
        }
        return withContext(ioDispatcher) {
            keyedMutex.withLock(noteId) {
                if (!preCheck()) {
                    return@withLock AppResult.Failure(AppFailure.ACCESS_DENIED)
                }
                val envelope = if (isProtected) {
                    when (val encrypted = encryptNoteBody(noteCryptoService, noteId, markdown)) {
                        is CryptoResult.Ok -> encrypted.value
                        is CryptoResult.Err -> return@withLock AppResult.Failure(encrypted.code.toAppFailure())
                    }
                } else {
                    null
                }
                executeRepositoryCall {
                    transactionRunner.runInTransaction {
                        if (!commitCheckpoint()) {
                            return@runInTransaction AppResult.Failure(AppFailure.ACCESS_DENIED)
                        }
                        val updatedRows = if (isProtected) {
                            noteDao.updateProtectedBodyCas(
                                id = noteId,
                                encryptedContent = envelope!!,
                                expectedRevision = expectedRevision,
                                updatedAt = clock()
                            )
                        } else {
                            noteDao.updateOrdinaryBodyCas(
                                id = noteId,
                                plainContent = markdown,
                                expectedRevision = expectedRevision,
                                updatedAt = clock()
                            )
                        }
                        if (updatedRows == 1) {
                            return@runInTransaction AppResult.Success(expectedRevision + 1L)
                        }
                        resolveBodyCasFailure(
                            noteId = noteId,
                            expectedProtected = isProtected,
                            expectedRevision = expectedRevision
                        )
                    }
                }
            }
        }
    }

    private suspend fun resolveBodyCasFailure(
        noteId: UUID,
        expectedProtected: Boolean,
        expectedRevision: Long
    ): AppResult.Failure {
        val existing = noteDao.getById(noteId)
            ?: return AppResult.Failure(AppFailure.NOT_FOUND)
        return when {
            existing.isProtected != expectedProtected -> AppResult.Failure(AppFailure.ACCESS_DENIED)
            existing.revision != expectedRevision -> AppResult.Failure(AppFailure.CONFLICT)
            else -> AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
        }
    }
}

internal fun encryptNoteBody(
    noteCryptoService: NoteCryptoService,
    noteId: UUID,
    markdown: String
): CryptoResult<ByteArray> {
    val plaintext = markdown.toByteArray(Charsets.UTF_8)
    return try {
        noteCryptoService.encrypt(plaintext, NoteCryptoContext(noteId))
    } finally {
        plaintext.fill(0)
    }
}
