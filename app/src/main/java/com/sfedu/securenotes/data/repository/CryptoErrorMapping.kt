package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.domain.model.AppFailure

/**
 * Maps `:crypto` [CryptoError] codes into domain [AppFailure] values without exposing
 * secret payloads or raw exception details.
 */
internal fun CryptoError.toAppFailure(): AppFailure = when (this) {
    CryptoError.KEY_MISSING -> AppFailure.KEY_MISSING
    CryptoError.KEY_UNAVAILABLE -> AppFailure.KEY_UNAVAILABLE
    CryptoError.INTEGRITY_CHECK_FAILED -> AppFailure.INTEGRITY_FAILURE
    CryptoError.INVALID_PAYLOAD -> AppFailure.INTEGRITY_FAILURE
    CryptoError.UNSUPPORTED_VERSION -> AppFailure.INTEGRITY_FAILURE
    CryptoError.SIZE_LIMIT_EXCEEDED -> AppFailure.FILE_TOO_LARGE
    CryptoError.IO_ERROR -> AppFailure.STORAGE_FAILURE
    CryptoError.INTERNAL_ERROR -> AppFailure.INTERNAL_ERROR
}
