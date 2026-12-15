package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoResult
import javax.crypto.SecretKey

/**
 * Internal provider of existing master keys for `:crypto` encryption engines.
 * Never exposes keys outside `:crypto` and never generates missing keys.
 */
internal interface KeyProvider {
    fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey>
}
