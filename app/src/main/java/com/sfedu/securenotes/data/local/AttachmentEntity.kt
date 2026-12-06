package com.sfedu.securenotes.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * Room entity representing file attachment metadata (`attachments` table).
 */
@Entity(
    tableName = "attachments",
    foreignKeys = [
        ForeignKey(
            entity = NoteEntity::class,
            parentColumns = ["id"],
            childColumns = ["noteId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["noteId"]),
        Index(value = ["storageName"], unique = true)
    ]
)
data class AttachmentEntity(
    @PrimaryKey
    val id: UUID,
    val noteId: UUID,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val storageName: String,
    val isEncrypted: Boolean,
    val createdAt: Long
)
