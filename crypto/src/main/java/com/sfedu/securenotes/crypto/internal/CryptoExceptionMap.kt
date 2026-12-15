package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoError
import java.io.IOException
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStoreException
import java.security.NoSuchAlgorithmException
import java.security.NoSuchProviderException
import java.security.ProviderException
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import java.security.cert.CertificateException
import java.security.spec.InvalidKeySpecException

internal object CryptoExceptionMap {
    /**
     * Maps Keystore and JCA exceptions to safe [CryptoError] codes without exposing secrets.
     */
    fun mapKeystoreException(exception: Exception): CryptoError = when (exception) {
        is KeyStoreException,
        is UnrecoverableKeyException,
        is UnrecoverableEntryException,
        is ProviderException,
        is NoSuchAlgorithmException,
        is NoSuchProviderException,
        is InvalidKeySpecException,
        is InvalidAlgorithmParameterException,
        is CertificateException,
        is IOException,
        is SecurityException -> CryptoError.KEY_UNAVAILABLE
        else -> CryptoError.INTERNAL_ERROR
    }
}
