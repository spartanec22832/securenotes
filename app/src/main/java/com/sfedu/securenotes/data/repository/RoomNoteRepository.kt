package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.NoteDao
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import com.sfedu.securenotes.domain.model.NoteFilter
import com.sfedu.securenotes.domain.model.NoteSortOrder
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.repository.NoteRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

/**
 * Room-backed [NoteRepository] implementation for ordinary note CRUD and open metadata CAS updates.
 */
internal class RoomNoteRepository(
    private val noteDao: NoteDao,
    private val categoryDao: CategoryDao,
    private val transactionRunner: TransactionRunner,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uuidGenerator: () -> UUID = UUID::randomUUID
) : NoteRepository {

    override fun observeSummaries(): Flow<List<NoteSummary>> =
        observeSummaries(filter = NoteFilter(), sortOrder = NoteSortOrder())

    override fun observeSummaries(sortOrder: NoteSortOrder): Flow<List<NoteSummary>> =
        observeSummaries(filter = NoteFilter(), sortOrder = sortOrder)

    override fun observeSummaries(
        filter: NoteFilter,
        sortOrder: NoteSortOrder
    ): Flow<List<NoteSummary>> {
        val source = when {
            filter.categoryId != null && filter.favoritesOnly ->
                noteDao.observeFavoriteMetadataByCategory(filter.categoryId)

            filter.categoryId != null ->
                noteDao.observeMetadataByCategory(filter.categoryId)

            filter.favoritesOnly ->
                noteDao.observeFavoriteMetadata()

            else ->
                noteDao.observeAllMetadata()
        }
        return source.map { metadataList ->
            metadataList.map { it.toDomain() }.sortedWithOrder(sortOrder)
        }
    }

    override fun observeByCategory(
        categoryId: UUID,
        sortOrder: NoteSortOrder
    ): Flow<List<NoteSummary>> =
        observeSummaries(filter = NoteFilter(categoryId = categoryId), sortOrder = sortOrder)

    override fun observeFavorites(sortOrder: NoteSortOrder): Flow<List<NoteSummary>> =
        observeSummaries(filter = NoteFilter(favoritesOnly = true), sortOrder = sortOrder)

    override fun search(query: String): Flow<List<NoteSummary>> =
        search(query = query, filter = NoteFilter(), sortOrder = NoteSortOrder())

    override fun search(query: String, sortOrder: NoteSortOrder): Flow<List<NoteSummary>> =
        search(query = query, filter = NoteFilter(), sortOrder = sortOrder)

    /**
     * Searches notes literally by [query] (no trimming; `""` returns all matching notes) across
     * all titles and ordinary-note plaintext bodies only, then applies [filter] and [sortOrder].
     */
    override fun search(
        query: String,
        filter: NoteFilter,
        sortOrder: NoteSortOrder
    ): Flow<List<NoteSummary>> {
        if (query.isEmpty()) {
            return observeSummaries(filter = filter, sortOrder = sortOrder)
        }
        return noteDao.observeSearch(query).map { metadataList ->
            metadataList
                .map { it.toDomain() }
                .filter { it.matchesFilter(filter) }
                .sortedWithOrder(sortOrder)
        }
    }

    override suspend fun createOrdinary(input: CreateNoteInput): AppResult<UUID> =
        executeSafely(categoryIdForFkCheck = input.categoryId) {
            transactionRunner.runInTransaction {
                val categoryId = input.categoryId
                if (categoryId != null && !categoryDao.exists(categoryId)) {
                    return@runInTransaction AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND)
                }
                val noteId = uuidGenerator()
                val now = clock()
                noteDao.insert(input.toOrdinaryEntity(id = noteId, nowMillis = now))
                AppResult.Success(noteId)
            }
        }

    override suspend fun loadOrdinaryBody(noteId: UUID): AppResult<NoteBodySnapshot> =
        executeSafely {
            transactionRunner.runInTransaction {
                val body = noteDao.getOrdinaryBody(noteId)
                if (body != null) {
                    return@runInTransaction AppResult.Success(body.toDomain())
                }
                val metadata = noteDao.getMetadataById(noteId)
                    ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)
                if (metadata.isProtected) {
                    AppResult.Failure(AppFailure.ACCESS_DENIED)
                } else {
                    AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
                }
            }
        }

    override suspend fun saveOrdinaryBody(
        noteId: UUID,
        markdown: String,
        expectedRevision: Long
    ): AppResult<Long> {
        if (expectedRevision < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return executeSafely {
            transactionRunner.runInTransaction {
                val updatedRows = noteDao.updateOrdinaryBodyCas(
                    id = noteId,
                    plainContent = markdown,
                    expectedRevision = expectedRevision,
                    updatedAt = clock()
                )
                if (updatedRows == 1) {
                    return@runInTransaction AppResult.Success(expectedRevision + 1L)
                }
                val metadata = noteDao.getMetadataById(noteId)
                    ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)
                when {
                    metadata.isProtected -> AppResult.Failure(AppFailure.ACCESS_DENIED)
                    metadata.revision != expectedRevision -> AppResult.Failure(AppFailure.CONFLICT)
                    else -> AppResult.Failure(AppFailure.INTEGRITY_FAILURE)
                }
            }
        }
    }

    override suspend fun renameNote(
        noteId: UUID,
        title: String,
        expectedRevision: Long
    ): AppResult<Long> {
        if (expectedRevision < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return executeSafely {
            transactionRunner.runInTransaction {
                val updatedRows = noteDao.renameNoteCas(
                    id = noteId,
                    title = title,
                    expectedRevision = expectedRevision,
                    updatedAt = clock()
                )
                resolveMetadataMutationResult(noteId, updatedRows, expectedRevision)
            }
        }
    }

    override suspend fun setFavorite(
        noteId: UUID,
        isFavorite: Boolean,
        expectedRevision: Long
    ): AppResult<Long> {
        if (expectedRevision < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return executeSafely {
            transactionRunner.runInTransaction {
                val updatedRows = noteDao.setFavoriteCas(
                    id = noteId,
                    isFavorite = isFavorite,
                    expectedRevision = expectedRevision,
                    updatedAt = clock()
                )
                resolveMetadataMutationResult(noteId, updatedRows, expectedRevision)
            }
        }
    }

    override suspend fun setCategory(
        noteId: UUID,
        categoryId: UUID?,
        expectedRevision: Long
    ): AppResult<Long> {
        if (expectedRevision < 0L) {
            return AppResult.Failure(AppFailure.INVALID_INPUT)
        }
        return executeSafely(categoryIdForFkCheck = categoryId) {
            transactionRunner.runInTransaction {
                if (categoryId != null && !categoryDao.exists(categoryId)) {
                    return@runInTransaction AppResult.Failure(AppFailure.CATEGORY_NOT_FOUND)
                }
                val updatedRows = noteDao.setCategoryCas(
                    id = noteId,
                    categoryId = categoryId,
                    expectedRevision = expectedRevision,
                    updatedAt = clock()
                )
                resolveMetadataMutationResult(noteId, updatedRows, expectedRevision)
            }
        }
    }

    suspend fun deleteOrdinary(noteId: UUID): AppResult<Unit> =
        executeSafely {
            transactionRunner.runInTransaction {
                val deletedRows = noteDao.deleteOrdinaryById(noteId)
                if (deletedRows == 1) {
                    return@runInTransaction AppResult.Success(Unit)
                }
                val metadata = noteDao.getMetadataById(noteId)
                    ?: return@runInTransaction AppResult.Failure(AppFailure.NOT_FOUND)
                if (metadata.isProtected) {
                    AppResult.Failure(AppFailure.ACCESS_DENIED)
                } else {
                    AppResult.Failure(AppFailure.INTERNAL_ERROR)
                }
            }
        }

    private suspend fun resolveMetadataMutationResult(
        noteId: UUID,
        updatedRows: Int,
        expectedRevision: Long
    ): AppResult<Long> {
        if (updatedRows == 1) {
            return AppResult.Success(expectedRevision + 1L)
        }
        val metadata = noteDao.getMetadataById(noteId)
            ?: return AppResult.Failure(AppFailure.NOT_FOUND)
        return if (metadata.revision != expectedRevision) {
            AppResult.Failure(AppFailure.CONFLICT)
        } else {
            AppResult.Failure(AppFailure.INTERNAL_ERROR)
        }
    }

    private suspend fun <T> executeSafely(
        categoryIdForFkCheck: UUID? = null,
        block: suspend () -> AppResult<T>
    ): AppResult<T> =
        executeRepositoryCall(
            onConstraintViolation = {
                if (categoryIdForFkCheck != null && !safeCategoryExists(categoryIdForFkCheck)) {
                    AppFailure.CATEGORY_NOT_FOUND
                } else {
                    AppFailure.STORAGE_FAILURE
                }
            },
            block = block
        )

    private suspend fun safeCategoryExists(categoryId: UUID): Boolean =
        try {
            categoryDao.exists(categoryId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
}
