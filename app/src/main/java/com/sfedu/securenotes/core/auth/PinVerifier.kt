package com.sfedu.securenotes.core.auth

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Persisted PBKDF2 verification metadata for the 6-digit application PIN.
 *
 * The raw PIN is never stored; [toString] redacts salt and verifier bytes.
 */
data class PinVerifierRecord(
    val algorithm: String,
    val iterations: Int,
    val saltBase64: String,
    val verifierBase64: String
) {
    override fun toString(): String =
        "PinVerifierRecord(algorithm=$algorithm, iterations=$iterations, salt=<redacted>, verifier=<redacted>)"
}

internal fun interface Pbkdf2Engine {
    fun deriveKey(
        algorithm: String,
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyLengthBits: Int
    ): ByteArray
}

internal object JcaPbkdf2Engine : Pbkdf2Engine {
    override fun deriveKey(
        algorithm: String,
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyLengthBits: Int
    ): ByteArray {
        val factory = SecretKeyFactory.getInstance(algorithm)
        val spec = PBEKeySpec(password, salt, iterations, keyLengthBits)
        return try {
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

/**
 * Validates 6-digit ASCII PINs, derives salted PBKDF2WithHmacSHA256 verifiers,
 * and checks candidate PINs in constant time while wiping temporary buffers.
 */
class PinVerifier internal constructor(
    private val iterations: Int,
    private val saltLengthBytes: Int,
    private val keyLengthBits: Int,
    private val algorithm: String,
    private val random: SecureRandom,
    private val pbkdf2Engine: Pbkdf2Engine
) {
    constructor(
        iterations: Int = DEFAULT_ITERATIONS,
        saltLengthBytes: Int = DEFAULT_SALT_BYTES,
        keyLengthBits: Int = DEFAULT_KEY_LENGTH_BITS,
        algorithm: String = DEFAULT_ALGORITHM,
        random: SecureRandom = SecureRandom()
    ) : this(
        iterations = iterations,
        saltLengthBytes = saltLengthBytes,
        keyLengthBits = keyLengthBits,
        algorithm = algorithm,
        random = random,
        pbkdf2Engine = JcaPbkdf2Engine
    )

    init {
        require(iterations > 0) { "KDF iterations must be positive" }
        require(saltLengthBytes >= MIN_SALT_BYTES) {
            "Salt length must be at least $MIN_SALT_BYTES bytes"
        }
        require(keyLengthBits >= MIN_VERIFIER_BYTES * 8 && keyLengthBits % 8 == 0) {
            "Key length must be a multiple of 8 bits and at least ${MIN_VERIFIER_BYTES * 8} bits"
        }
        require(algorithm.isNotBlank()) { "KDF algorithm must not be blank" }
    }

    /** Returns `true` iff [pin] consists of exactly 6 ASCII decimal digits (`'0'..'9'`). */
    fun isValidPin(pin: CharSequence): Boolean =
        pin.length == PIN_LENGTH && pin.all { it in '0'..'9' }

    /** Returns `true` iff [pin] consists of exactly 6 ASCII decimal digits (`'0'..'9'`). */
    fun isValidPin(pin: CharArray): Boolean =
        pin.size == PIN_LENGTH && pin.all { it in '0'..'9' }

    /**
     * Validates structural integrity of [record] without executing the KDF.
     */
    fun isRecordValid(record: PinVerifierRecord): Boolean {
        if (!record.algorithm.startsWith("PBKDF2") || record.iterations <= 0) {
            return false
        }
        if (!isAlgorithmSupported(record.algorithm)) {
            return false
        }

        var salt: ByteArray? = null
        var verifier: ByteArray? = null
        return try {
            val decoder = Base64.getDecoder()
            salt = decoder.decode(record.saltBase64)
            verifier = decoder.decode(record.verifierBase64)
            salt.size >= MIN_SALT_BYTES && verifier.size >= MIN_VERIFIER_BYTES
        } catch (_: IllegalArgumentException) {
            false
        } finally {
            salt?.fill(0)
            verifier?.fill(0)
        }
    }

    /**
     * Generates a fresh random salt (`>= 16` bytes) and computes a PBKDF2 verifier for [pin].
     *
     * @throws IllegalArgumentException if [pin] is not exactly 6 ASCII decimal digits.
     */
    fun createVerifier(pin: CharArray): PinVerifierRecord {
        require(isValidPin(pin)) { "PIN must consist of exactly $PIN_LENGTH decimal digits" }

        val tempPin = pin.copyOf()
        val salt = ByteArray(saltLengthBytes)
        var derived: ByteArray? = null
        return try {
            random.nextBytes(salt)
            derived = pbkdf2Engine.deriveKey(
                algorithm = algorithm,
                password = tempPin,
                salt = salt,
                iterations = iterations,
                keyLengthBits = keyLengthBits
            )
            val encoder = Base64.getEncoder()
            PinVerifierRecord(
                algorithm = algorithm,
                iterations = iterations,
                saltBase64 = encoder.encodeToString(salt),
                verifierBase64 = encoder.encodeToString(derived)
            )
        } finally {
            tempPin.fill('\u0000')
            salt.fill(0)
            derived?.fill(0)
        }
    }

    /**
     * Generates a fresh random salt (`>= 16` bytes) and computes a PBKDF2 verifier for [pin].
     *
     * @throws IllegalArgumentException if [pin] is not exactly 6 ASCII decimal digits.
     */
    fun createVerifier(pin: CharSequence): PinVerifierRecord {
        require(isValidPin(pin)) { "PIN must consist of exactly $PIN_LENGTH decimal digits" }
        val chars = CharArray(pin.length) { pin[it] }
        return try {
            createVerifier(chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    /**
     * Verifies [pin] against [record] using the parameters stored inside [record]
     * (`algorithm`, `iterations`, `saltBase64`) and constant-time comparison.
     *
     * Invalid PIN formats are rejected prior to running the KDF.
     */
    fun verify(pin: CharArray, record: PinVerifierRecord): Boolean {
        if (!isValidPin(pin)) return false
        if (!record.algorithm.startsWith("PBKDF2") || record.iterations <= 0) return false

        val tempPin = pin.copyOf()
        var salt: ByteArray? = null
        var expected: ByteArray? = null
        var actual: ByteArray? = null
        return try {
            val decoder = Base64.getDecoder()
            salt = decoder.decode(record.saltBase64)
            expected = decoder.decode(record.verifierBase64)
            if (salt.size < MIN_SALT_BYTES || expected.size < MIN_VERIFIER_BYTES) {
                return false
            }
            actual = pbkdf2Engine.deriveKey(
                algorithm = record.algorithm,
                password = tempPin,
                salt = salt,
                iterations = record.iterations,
                keyLengthBits = expected.size * 8
            )
            MessageDigest.isEqual(expected, actual)
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        } finally {
            tempPin.fill('\u0000')
            salt?.fill(0)
            expected?.fill(0)
            actual?.fill(0)
        }
    }

    /**
     * Verifies [pin] against [record] using the parameters stored inside [record].
     *
     * Invalid PIN formats are rejected prior to running the KDF.
     */
    fun verify(pin: CharSequence, record: PinVerifierRecord): Boolean {
        if (!isValidPin(pin)) return false
        val chars = CharArray(pin.length) { pin[it] }
        return try {
            verify(chars, record)
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun isAlgorithmSupported(algorithm: String): Boolean =
        try {
            SecretKeyFactory.getInstance(algorithm)
            true
        } catch (_: GeneralSecurityException) {
            false
        }

    companion object {
        const val PIN_LENGTH = 6
        const val MIN_SALT_BYTES = 16
        const val DEFAULT_SALT_BYTES = 16
        const val MIN_VERIFIER_BYTES = 16
        const val DEFAULT_KEY_LENGTH_BITS = 256
        const val DEFAULT_ITERATIONS = 300_000
        const val DEFAULT_ALGORITHM = "PBKDF2WithHmacSHA256"

        internal fun constantTimeEquals(first: CharArray, second: CharArray): Boolean {
            if (first.size != second.size) return false
            var diff = 0
            for (i in first.indices) {
                diff = diff or (first[i].code xor second[i].code)
            }
            return diff == 0
        }
    }
}
