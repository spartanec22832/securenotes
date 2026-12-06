package com.sfedu.securenotes.domain.usecase

import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CategorySummary
import com.sfedu.securenotes.domain.repository.CategoryRepository
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * Use cases for managing note categories.
 */
class CategoryUseCases(
    private val categoryRepository: CategoryRepository
) {
    fun observeCategories(): Flow<List<CategorySummary>> =
        categoryRepository.observeCategories()

    suspend fun create(name: String): AppResult<UUID> =
        categoryRepository.create(name)

    suspend fun rename(id: UUID, name: String): AppResult<Unit> =
        categoryRepository.rename(id, name)

    suspend fun delete(id: UUID): AppResult<Unit> =
        categoryRepository.delete(id)
}
