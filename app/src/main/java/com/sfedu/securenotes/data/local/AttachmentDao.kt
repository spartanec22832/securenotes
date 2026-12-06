package com.sfedu.securenotes.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * Data access object for `attachments` with transactional parent note revision updates.
 */
@Dao
interface AttachmentDao {
    @Query("SELECT * FROM attachments WHERE noteId = :noteId ORDER BY createdAt ASC, id ASC")
    fun observeByNoteId(noteId: UUID): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE noteId = :noteId ORDER BY createdAt ASC, id ASC")
    suspend fun getByNoteId(noteId: UUID): List<AttachmentEntity>

    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun getById(id: UUID): AttachmentEntity?

    @Query("SELECT storageName FROM attachments")
    suspend fun getAllStorageNames(): List<String>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAttachmentRow(attachment: AttachmentEntity)

    @Query("DELETE FROM attachments WHERE id = :attachmentId")
    suspend fun deleteAttachmentRow(attachmentId: UUID): Int

    @Query(
        """
        UPDATE notes
           SET revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :noteId
           AND revision = :expectedRevision
           AND isProtected = :expectedProtected
        """
    )
    suspend fun bumpNoteRevisionForAttachmentCas(
        noteId: UUID,
        expectedRevision: Long,
        expectedProtected: Boolean,
        updatedAt: Long
    ): Int

    /**
     * Validates [attachment], verifies parent note's `revision` and `isProtected` state,
     * bumps parent note's `revision` and `updatedAt`, and inserts [attachment] in one transaction.
     */
    @Transaction
    suspend fun insertAttachmentWithNoteRevision(
        attachment: AttachmentEntity,
        expectedNoteRevision: Long,
        updatedAt: Long
    ): Boolean {
        validateRevision(expectedNoteRevision)
        validateAttachment(attachment)

        val updatedNoteRows = bumpNoteRevisionForAttachmentCas(
            noteId = attachment.noteId,
            expectedRevision = expectedNoteRevision,
            expectedProtected = attachment.isEncrypted,
            updatedAt = updatedAt
        )
        if (updatedNoteRows != 1) {
            return false
        }

        insertAttachmentRow(attachment)
        return true
    }

    /**
     * Deletes the attachment identified by [attachmentId] and increments parent note's `revision`
     * and `updatedAt` in one transaction when `revision == expectedNoteRevision`.
     */
    @Transaction
    suspend fun deleteAttachmentWithNoteRevision(
        attachmentId: UUID,
        expectedNoteRevision: Long,
        updatedAt: Long
    ): Boolean {
        validateRevision(expectedNoteRevision)
        val existing = getById(attachmentId) ?: return false

        val updatedNoteRows = bumpNoteRevisionForAttachmentCas(
            noteId = existing.noteId,
            expectedRevision = expectedNoteRevision,
            expectedProtected = existing.isEncrypted,
            updatedAt = updatedAt
        )
        if (updatedNoteRows != 1) {
            return false
        }

        return deleteAttachmentRow(attachmentId) == 1
    }
}
