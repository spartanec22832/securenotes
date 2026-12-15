package com.sfedu.securenotes.crypto.internal

import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Immutable output of an AES-GCM encryption operation containing defensive copies
 * of the provider-generated 96-bit IV and `ciphertext || tag`.
 */
internal class EncryptedGcmPayload(
    iv: ByteArray,
    ciphertextAndTag: ByteArray,
) {
    private val _iv: ByteArray = iv.copyOf()
    private val _ciphertextAndTag: ByteArray = ciphertextAndTag.copyOf()

    val iv: ByteArray
        get() = _iv.copyOf()

    val ciphertextAndTag: ByteArray
        get() = _ciphertextAndTag.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedGcmPayload) return false
        return _iv.contentEquals(other._iv) &&
            _ciphertextAndTag.contentEquals(other._ciphertextAndTag)
    }

    override fun hashCode(): Int {
        var result = _iv.contentHashCode()
        result = 31 * result + _ciphertextAndTag.contentHashCode()
        return result
    }

    override fun toString(): String =
        "EncryptedGcmPayload(ivSize=${_iv.size}, ciphertextAndTagSize=${_ciphertextAndTag.size})"
}

/**
 * Internal `AES/GCM/NoPadding` engine backed by a [KeyProvider].
 * Creates a fresh [Cipher] per operation, relies on the provider for random 96-bit IVs
 * on encryption, and verifies 128-bit GCM tags via explicit [Cipher.doFinal].
 */
internal class AesGcmEngine private constructor(
    private val keyProvider: KeyProvider,
    private val cipherFactory: () -> Cipher,
) {
    constructor(keyProvider: KeyProvider) : this(
        keyProvider = keyProvider,
        cipherFactory = { Cipher.getInstance(TRANSFORMATION) },
    )

    internal constructor(
        secretKey: SecretKey,
        supportedKeyVersion: Int = NoteEnvelopeCodec.KEY_VERSION_V1,
    ) : this(
        keyProvider = SingleKeyProvider(secretKey, supportedKeyVersion),
        cipherFactory = { Cipher.getInstance(TRANSFORMATION) },
    )

    fun encryptGcm(
        plaintext: ByteArray,
        aad: ByteArray,
        keyVersion: Int = NoteEnvelopeCodec.KEY_VERSION_V1,
    ): CryptoResult<EncryptedGcmPayload> {
        val secretKey = when (val keyResult = keyProvider.getExistingKey(keyVersion)) {
            is CryptoResult.Ok -> keyResult.value
            is CryptoResult.Err -> return keyResult
        }

        val plaintextCopy = plaintext.copyOf()
        val aadCopy = aad.copyOf()
        return try {
            val cipher = cipherFactory()
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            if (iv == null || iv.size != IV_SIZE_BYTES) {
                CryptoResult.Err(CryptoError.INTERNAL_ERROR)
            } else {
                cipher.updateAAD(aadCopy)
                val ciphertextAndTag = cipher.doFinal(plaintextCopy)
                if (ciphertextAndTag.size < GCM_TAG_SIZE_BYTES) {
                    CryptoResult.Err(CryptoError.INTERNAL_ERROR)
                } else {
                    CryptoResult.Ok(
                        EncryptedGcmPayload(
                            iv = iv,
                            ciphertextAndTag = ciphertextAndTag,
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            CryptoResult.Err(CryptoExceptionMap.mapCipherException(e))
        } finally {
            plaintextCopy.fill(0)
            aadCopy.fill(0)
        }
    }

    fun decryptGcm(
        iv: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
        keyVersion: Int = NoteEnvelopeCodec.KEY_VERSION_V1,
    ): CryptoResult<ByteArray> {
        if (iv.size != IV_SIZE_BYTES || ciphertextAndTag.size < GCM_TAG_SIZE_BYTES) {
            return CryptoResult.Err(CryptoError.INVALID_PAYLOAD)
        }

        val secretKey = when (val keyResult = keyProvider.getExistingKey(keyVersion)) {
            is CryptoResult.Ok -> keyResult.value
            is CryptoResult.Err -> return keyResult
        }

        val ivCopy = iv.copyOf()
        val ciphertextCopy = ciphertextAndTag.copyOf()
        val aadCopy = aad.copyOf()
        var plaintext: ByteArray? = null
        return try {
            val cipher = cipherFactory()
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey,
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, ivCopy),
            )
            cipher.updateAAD(aadCopy)
            plaintext = cipher.doFinal(ciphertextCopy)
            CryptoResult.Ok(plaintext)
        } catch (e: Exception) {
            plaintext?.fill(0)
            CryptoResult.Err(CryptoExceptionMap.mapCipherException(e))
        } finally {
            ivCopy.fill(0)
            ciphertextCopy.fill(0)
            aadCopy.fill(0)
        }
    }

    private class SingleKeyProvider(
        private val secretKey: SecretKey,
        private val supportedKeyVersion: Int,
    ) : KeyProvider {
        override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> =
            if (keyVersion == supportedKeyVersion) {
                CryptoResult.Ok(secretKey)
            } else {
                CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)
            }
    }

    internal companion object {
        const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        const val IV_SIZE_BYTES: Int = 12
        const val GCM_TAG_SIZE_BYTES: Int = 16
        const val GCM_TAG_LENGTH_BITS: Int = 128

        internal fun createForTesting(
            keyProvider: KeyProvider,
            cipherFactory: () -> Cipher,
        ): AesGcmEngine = AesGcmEngine(
            keyProvider = keyProvider,
            cipherFactory = cipherFactory,
        )
    }
}
