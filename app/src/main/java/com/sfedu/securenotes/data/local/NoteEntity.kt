package com.sfedu.securenotes.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * Room entity representing an ordinary or protected note (`notes` table).
 */
@Entity(
    tableName = "notes",
    foreignKeys = [
        ForeignKey(
            entity = CategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["categoryId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["categoryId"]),
        Index(value = ["updatedAt"], orders = [Index.Order.DESC]),
        Index(value = ["isFavorite", "updatedAt"], orders = [Index.Order.ASC, Index.Order.DESC])
    ]
)
data class NoteEntity(
    @PrimaryKey
    val id: UUID,
    val title: String,
    val plainContent: String?,
    val encryptedContent: ByteArray?,
    val isProtected: Boolean,
    val categoryId: UUID?,
    @ColumnInfo(defaultValue = "0")
    val isFavorite: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "0")
    val revision: Long = 0L
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NoteEntity) return false
        return id == other.id &&
            title == other.title &&
            plainContent == other.plainContent &&
            encryptedContent.contentEquals(other.encryptedContent) &&
            isProtected == other.isProtected &&
            categoryId == other.categoryId &&
            isFavorite == other.isFavorite &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt &&
            revision == other.revision
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + (plainContent?.hashCode() ?: 0)
        result = 31 * result + (encryptedContent?.contentHashCode() ?: 0)
        result = 31 * result + isProtected.hashCode()
        result = 31 * result + (categoryId?.hashCode() ?: 0)
        result = 31 * result + isFavorite.hashCode()
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        result = 31 * result + revision.hashCode()
        return result
    }

    override fun toString(): String =
        "NoteEntity(id=$id, isProtected=$isProtected, categoryId=$categoryId, isFavorite=$isFavorite, createdAt=$createdAt, updatedAt=$updatedAt, revision=$revision)"
}
