package com.sfedu.securenotes.domain.repository

import android.net.Uri
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.AttachmentSummary
import kotlinx.coroutines.flow.Flow
import java.util.UUID

interface AttachmentRepository {
    fun observeAttachments(noteId: UUID): Flow<List<AttachmentSummary>>
    suspend fun attach(
        noteId: UUID,
        inputUri: Uri,
        displayName: String,
        mimeType: String?,
        lease: ProtectedEditLease? = null
    ): AppResult<UUID>
    suspend fun deleteAttachment(
        attachmentId: UUID,
        lease: ProtectedEditLease? = null
    ): AppResult<Unit>
}
