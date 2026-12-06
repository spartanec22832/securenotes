package com.sfedu.securenotes.domain.model

sealed interface AppResult<out T> {
    data class Success<T>(val value: T) : AppResult<T>
    data class Failure(val reason: AppFailure) : AppResult<Nothing>
}

enum class AppFailure {
    NOT_FOUND,
    ACCESS_DENIED,
    CONFLICT,
    INVALID_INPUT,
    CATEGORY_NOT_FOUND,
    KEY_MISSING,
    KEY_UNAVAILABLE,
    INTEGRITY_FAILURE,
    STORAGE_FAILURE,
    FILE_TOO_LARGE,
    CANCELLED,
    INTERNAL_ERROR
}
