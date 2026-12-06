package com.sfedu.securenotes.data.repository

import android.database.SQLException
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Executes a repository database operation, mapping storage and validation exceptions
 * into typed [AppResult.Failure] values while preserving coroutine cancellation.
 */
internal suspend fun <T> executeRepositoryCall(
    onConstraintViolation: suspend (SQLiteConstraintException) -> AppFailure = { AppFailure.STORAGE_FAILURE },
    block: suspend () -> AppResult<T>
): AppResult<T> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalArgumentException) {
        AppResult.Failure(AppFailure.INVALID_INPUT)
    } catch (e: SQLiteConstraintException) {
        AppResult.Failure(onConstraintViolation(e))
    } catch (_: SQLiteException) {
        AppResult.Failure(AppFailure.STORAGE_FAILURE)
    } catch (_: SQLException) {
        AppResult.Failure(AppFailure.STORAGE_FAILURE)
    } catch (_: IOException) {
        AppResult.Failure(AppFailure.STORAGE_FAILURE)
    } catch (_: Exception) {
        AppResult.Failure(AppFailure.INTERNAL_ERROR)
    }
