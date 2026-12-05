package com.sfedu.securenotes.crypto.api

import org.junit.Assert.assertEquals
import org.junit.Test

class CryptoResultTest {
    @Test
    fun successCarriesTypedValue() {
        val receipt = FileCryptoReceipt(originalSizeBytes = 50_000_000L)
        val result: CryptoResult<FileCryptoReceipt> = CryptoResult.Ok(receipt)

        assertEquals(receipt, (result as CryptoResult.Ok).value)
    }

    @Test
    fun failureCarriesErrorForAnyResultType() {
        val error = CryptoResult.Err(CryptoError.KEY_MISSING)
        val keyResult: CryptoResult<KeyState> = error
        val noteResult: CryptoResult<ByteArray> = error

        assertEquals(CryptoError.KEY_MISSING, (keyResult as CryptoResult.Err).code)
        assertEquals(CryptoError.KEY_MISSING, (noteResult as CryptoResult.Err).code)
    }
}
