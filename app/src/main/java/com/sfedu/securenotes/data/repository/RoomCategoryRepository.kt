package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CategorySummary
import com.sfedu.securenotes.domain.repository.CategoryRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

/**
 * Room-backed [CategoryRepository] implementation handling category CRUD and transactional note detachment.
 */
internal class RoomCategoryRepository(
    private val categoryDao: CategoryDao,
    private val transactionRunner: TransactionRunner,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuidGenerator: () -> UUID = UUID::randomUUID
) : CategoryRepository {

    override fun observeCategories(): Flow<List<CategorySummary>> =
        categoryDao.observeAll().map { entities ->
            entities.map { it.toDomain() }
        }

    override suspend fun create(name: String): AppResult<UUID> {
        val normalized = name.trim()
        if (normalized.isEmpty()) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return executeRepositoryCall {
            transactionRunner.runInTransaction {
                val categoryId = uuidGenerator()
                categoryDao.insert(
                    CategoryEntity(
                        id = categoryId,
                        name = normalized,
                        createdAt = clock()
                    )
                )
                AppResult.Success(categoryId)
            }
        }
    }

    override suspend fun rename(id: UUID, name: String): AppResult<Unit> {
        val normalized = name.trim()
        if (normalized.isEmpty()) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return executeRepositoryCall {
            transactionRunner.runInTransaction {
                val updatedRows = categoryDao.rename(id = id, name = normalized)
                if (updatedRows == 1) {
                    AppResult.Success(Unit)
                } else {
                    AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND)
                }
            }
        }
    }

    override suspend fun delete(id: UUID): AppResult<Unit> =
        executeRepositoryCall {
            transactionRunner.runInTransaction {
                val deletedRows = categoryDao.deleteCategoryAndDetachNotes(
                    categoryId = id,
                    updatedAt = clock()
                )
                if (deletedRows == 1) {
                    AppResult.Success(Unit)
                } else {
                    AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND)
                }
            }
        }
}
