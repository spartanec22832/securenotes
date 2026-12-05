package com.sfedu.securenotes.crypto.api

sealed interface CryptoResult<out T> {
    data class Ok<T>(val value: T) : CryptoResult<T>
    data class Err(val code: CryptoError) : CryptoResult<Nothing>
}

enum class CryptoError {
    KEY_MISSING,
    KEY_UNAVAILABLE,
    INTEGRITY_CHECK_FAILED,
    INVALID_PAYLOAD,
    UNSUPPORTED_VERSION,
    SIZE_LIMIT_EXCEEDED,
    IO_ERROR,
    INTERNAL_ERROR
}
