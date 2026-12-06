package com.sfedu.securenotes.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * Data access object for `categories` and transactional category deletion.
 */
@Dao
interface CategoryDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCategoryRow(category: CategoryEntity)

    /**
     * Trims [category]'s name, validates that it is non-blank, and inserts the row.
     */
    suspend fun insert(category: CategoryEntity) {
        val normalized = normalizeCategoryName(category.name)
        insertCategoryRow(category.copy(name = normalized))
    }

    @Query("SELECT * FROM categories ORDER BY name COLLATE NOCASE ASC, createdAt ASC, id ASC")
    fun observeAll(): Flow<List<CategoryEntity>>

    @Query("SELECT * FROM categories ORDER BY name COLLATE NOCASE ASC, createdAt ASC, id ASC")
    suspend fun getAll(): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE id = :id")
    suspend fun getById(id: UUID): CategoryEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM categories WHERE id = :id)")
    suspend fun exists(id: UUID): Boolean

    @Query("UPDATE categories SET name = :name WHERE id = :id")
    suspend fun renameCategoryRow(id: UUID, name: String): Int

    /**
     * Trims [name], validates that it is non-blank, and renames the category with [id].
     */
    suspend fun rename(id: UUID, name: String): Int {
        val normalized = normalizeCategoryName(name)
        return renameCategoryRow(id, normalized)
    }

    @Query(
        """
        UPDATE notes
           SET categoryId = NULL,
               revision = revision + 1,
               updatedAt = :updatedAt
         WHERE categoryId = :categoryId
        """
    )
    suspend fun clearNotesCategoryAndBumpRevision(categoryId: UUID, updatedAt: Long): Int

    @Query("DELETE FROM categories WHERE id = :categoryId")
    suspend fun deleteCategoryRow(categoryId: UUID): Int

    /**
     * Atomically detaches all notes from [categoryId], bumps their `revision` and `updatedAt`,
     * and deletes the category row in a single Room transaction.
     */
    @Transaction
    suspend fun deleteCategoryAndDetachNotes(categoryId: UUID, updatedAt: Long): Int {
        clearNotesCategoryAndBumpRevision(categoryId = categoryId, updatedAt = updatedAt)
        return deleteCategoryRow(categoryId)
    }
}
