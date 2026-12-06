package com.sfedu.securenotes.domain.repository

import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CategorySummary
import kotlinx.coroutines.flow.Flow
import java.util.UUID

interface CategoryRepository {
    fun observeCategories(): Flow<List<CategorySummary>>
    suspend fun create(name: String): AppResult<UUID>
    suspend fun rename(id: UUID, name: String): AppResult<Unit>
    suspend fun delete(id: UUID): AppResult<Unit>
}
