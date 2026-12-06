package com.sfedu.securenotes.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * Data access object for `notes`, enforcing storage invariants, metadata-only projections,
 * escaped LIKE search, and `revision` CAS mutations.
 */
@Dao
interface NoteDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertNoteRow(note: NoteEntity)

    /**
     * Validates `revision >= 0` and content mutual-exclusivity invariants before inserting [note].
     */
    suspend fun insert(note: NoteEntity) {
        validateNoteForInsert(note)
        insertNoteRow(note)
    }

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         ORDER BY updatedAt DESC, id ASC
        """
    )
    fun observeAllMetadata(): Flow<List<NoteMetadata>>

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         ORDER BY updatedAt DESC, id ASC
        """
    )
    suspend fun getAllMetadata(): List<NoteMetadata>

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         WHERE categoryId = :categoryId
         ORDER BY updatedAt DESC, id ASC
        """
    )
    fun observeMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>>

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         WHERE isFavorite = 1
         ORDER BY updatedAt DESC, id ASC
        """
    )
    fun observeFavoriteMetadata(): Flow<List<NoteMetadata>>

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         WHERE categoryId = :categoryId
           AND isFavorite = 1
         ORDER BY updatedAt DESC, id ASC
        """
    )
    fun observeFavoriteMetadataByCategory(categoryId: UUID): Flow<List<NoteMetadata>>

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         WHERE id = :id
        """
    )
    suspend fun getMetadataById(id: UUID): NoteMetadata?

    @Query("SELECT * FROM notes WHERE id = :id")
    suspend fun getById(id: UUID): NoteEntity?

    @Query(
        """
        SELECT id, plainContent, revision
          FROM notes
         WHERE id = :id
           AND isProtected = 0
           AND plainContent IS NOT NULL
        """
    )
    suspend fun getOrdinaryBody(id: UUID): OrdinaryNoteBody?

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         WHERE title LIKE :pattern ESCAPE '\'
            OR (isProtected = 0 AND plainContent LIKE :pattern ESCAPE '\')
         ORDER BY updatedAt DESC, id ASC
        """
    )
    fun observeSearchByPattern(pattern: String): Flow<List<NoteMetadata>>

    @Query(
        """
        SELECT id, title, isProtected, isFavorite, categoryId, updatedAt, revision
          FROM notes
         WHERE title LIKE :pattern ESCAPE '\'
            OR (isProtected = 0 AND plainContent LIKE :pattern ESCAPE '\')
         ORDER BY updatedAt DESC, id ASC
        """
    )
    suspend fun searchByPattern(pattern: String): List<NoteMetadata>

    /**
     * Observes notes matching [query] across all titles and ordinary-note plaintext bodies only.
     */
    fun observeSearch(query: String): Flow<List<NoteMetadata>> =
        if (query.isEmpty()) {
            observeAllMetadata()
        } else {
            observeSearchByPattern(escapeLikePattern(query))
        }

    /**
     * Searches notes matching [query] across all titles and ordinary-note plaintext bodies only.
     */
    suspend fun search(query: String): List<NoteMetadata> =
        if (query.isEmpty()) {
            getAllMetadata()
        } else {
            searchByPattern(escapeLikePattern(query))
        }

    @Query(
        """
        UPDATE notes
           SET plainContent = :plainContent,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :id
           AND isProtected = 0
           AND plainContent IS NOT NULL
           AND encryptedContent IS NULL
           AND revision = :expectedRevision
        """
    )
    suspend fun updateOrdinaryBodyRowCas(
        id: UUID,
        plainContent: String,
        expectedRevision: Long,
        updatedAt: Long
    ): Int

    /**
     * Atomically updates `plainContent` of an ordinary note when `revision == expectedRevision`.
     */
    suspend fun updateOrdinaryBodyCas(
        id: UUID,
        plainContent: String,
        expectedRevision: Long,
        updatedAt: Long
    ): Int {
        validateRevision(expectedRevision)
        return updateOrdinaryBodyRowCas(id, plainContent, expectedRevision, updatedAt)
    }

    @Query(
        """
        UPDATE notes
           SET encryptedContent = :encryptedContent,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :id
           AND isProtected = 1
           AND plainContent IS NULL
           AND encryptedContent IS NOT NULL
           AND revision = :expectedRevision
        """
    )
    suspend fun updateProtectedBodyRowCas(
        id: UUID,
        encryptedContent: ByteArray,
        expectedRevision: Long,
        updatedAt: Long
    ): Int

    /**
     * Atomically updates `encryptedContent` of a protected note when `revision == expectedRevision`.
     */
    suspend fun updateProtectedBodyCas(
        id: UUID,
        encryptedContent: ByteArray,
        expectedRevision: Long,
        updatedAt: Long
    ): Int {
        validateRevision(expectedRevision)
        return updateProtectedBodyRowCas(id, encryptedContent, expectedRevision, updatedAt)
    }

    @Query(
        """
        UPDATE notes
           SET title = :title,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :id
           AND revision = :expectedRevision
        """
    )
    suspend fun renameNoteRowCas(
        id: UUID,
        title: String,
        expectedRevision: Long,
        updatedAt: Long
    ): Int

    /**
     * Atomically updates only `title`, `revision`, and `updatedAt` without touching body columns.
     */
    suspend fun renameNoteCas(
        id: UUID,
        title: String,
        expectedRevision: Long,
        updatedAt: Long
    ): Int {
        validateRevision(expectedRevision)
        return renameNoteRowCas(id, title, expectedRevision, updatedAt)
    }

    @Query(
        """
        UPDATE notes
           SET isFavorite = :isFavorite,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :id
           AND revision = :expectedRevision
        """
    )
    suspend fun setFavoriteRowCas(
        id: UUID,
        isFavorite: Boolean,
        expectedRevision: Long,
        updatedAt: Long
    ): Int

    /**
     * Atomically updates only `isFavorite`, `revision`, and `updatedAt` without touching body columns.
     */
    suspend fun setFavoriteCas(
        id: UUID,
        isFavorite: Boolean,
        expectedRevision: Long,
        updatedAt: Long
    ): Int {
        validateRevision(expectedRevision)
        return setFavoriteRowCas(id, isFavorite, expectedRevision, updatedAt)
    }

    @Query(
        """
        UPDATE notes
           SET categoryId = :categoryId,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :id
           AND revision = :expectedRevision
        """
    )
    suspend fun setCategoryRowCas(
        id: UUID,
        categoryId: UUID?,
        expectedRevision: Long,
        updatedAt: Long
    ): Int

    /**
     * Atomically updates only `categoryId`, `revision`, and `updatedAt` without touching body columns.
     */
    suspend fun setCategoryCas(
        id: UUID,
        categoryId: UUID?,
        expectedRevision: Long,
        updatedAt: Long
    ): Int {
        validateRevision(expectedRevision)
        return setCategoryRowCas(id, categoryId, expectedRevision, updatedAt)
    }

    @Query("DELETE FROM notes WHERE id = :id")
    suspend fun deleteById(id: UUID): Int

    @Query("DELETE FROM notes WHERE id = :id AND isProtected = 0")
    suspend fun deleteOrdinaryById(id: UUID): Int

    @Query("SELECT id FROM attachments WHERE noteId = :noteId")
    suspend fun getAttachmentIdsForNote(noteId: UUID): List<UUID>

    @Query(
        """
        UPDATE notes
           SET isProtected = :targetProtected,
               plainContent = :plainContent,
               encryptedContent = :encryptedContent,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE id = :noteId
           AND isProtected = :expectedCurrentProtected
           AND revision = :expectedRevision
        """
    )
    suspend fun updateNoteProtectionRowCas(
        noteId: UUID,
        expectedCurrentProtected: Boolean,
        targetProtected: Boolean,
        plainContent: String?,
        encryptedContent: ByteArray?,
        expectedRevision: Long,
        updatedAt: Long
    ): Int

    @Query(
        """
        UPDATE attachments
           SET storageName = :storageName,
               isEncrypted = :isEncrypted,
               sizeBytes = :sizeBytes
         WHERE id = :attachmentId
           AND noteId = :noteId
        """
    )
    suspend fun updateAttachmentForProtectionSwitch(
        attachmentId: UUID,
        noteId: UUID,
        storageName: String,
        isEncrypted: Boolean,
        sizeBytes: Long
    ): Int

    /**
     * Atomically toggles a note's protection status, switches its content representation,
     * increments `revision`, and updates all attachment storage descriptors in one transaction.
     */
    @Transaction
    suspend fun switchProtectionCas(
        noteId: UUID,
        targetProtected: Boolean,
        plainContent: String?,
        encryptedContent: ByteArray?,
        expectedRevision: Long,
        updatedAt: Long,
        attachmentUpdates: List<AttachmentProtectionUpdate>
    ): Boolean {
        validateRevision(expectedRevision)
        validateNoteContentInvariant(targetProtected, plainContent, encryptedContent)
        val seenIds = HashSet<UUID>(attachmentUpdates.size)
        for (update in attachmentUpdates) {
            require(seenIds.add(update.attachmentId)) {
                "Duplicate attachmentId in protection switch"
            }
            require(update.isEncrypted == targetProtected) {
                "Attachment isEncrypted must match targetProtected"
            }
            validateAttachmentFields(update.storageName, update.sizeBytes)
        }

        val currentAttachmentIds = getAttachmentIdsForNote(noteId).toSet()
        if (currentAttachmentIds != seenIds) {
            return false
        }

        val updatedNoteRows = updateNoteProtectionRowCas(
            noteId = noteId,
            expectedCurrentProtected = !targetProtected,
            targetProtected = targetProtected,
            plainContent = plainContent,
            encryptedContent = encryptedContent,
            expectedRevision = expectedRevision,
            updatedAt = updatedAt
        )
        if (updatedNoteRows != 1) {
            return false
        }

        for (update in attachmentUpdates) {
            val updatedAttachmentRows = updateAttachmentForProtectionSwitch(
                attachmentId = update.attachmentId,
                noteId = noteId,
                storageName = update.storageName,
                isEncrypted = update.isEncrypted,
                sizeBytes = update.sizeBytes
            )
            if (updatedAttachmentRows != 1) {
                throw IllegalStateException("Failed to update attachment during protection switch")
            }
        }
        return true
    }
}
