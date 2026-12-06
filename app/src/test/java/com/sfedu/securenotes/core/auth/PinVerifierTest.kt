package com.sfedu.securenotes.core.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64

class PinVerifierTest {

    @Test
    fun defaultParametersMatchSecuritySpecification() {
        val defaultVerifier = PinVerifier()
        assertEquals(300_000, PinVerifier.DEFAULT_ITERATIONS)
        assertTrue(PinVerifier.MIN_SALT_BYTES >= 16)
        assertEquals("PBKDF2WithHmacSHA256", PinVerifier.DEFAULT_ALGORITHM)
        assertTrue(defaultVerifier.isValidPin("012345"))
    }

    @Test
    fun pinFormatValidationAcceptsOnlySixAsciiDigits() {
        val verifier = PinVerifier(iterations = 1_000)

        assertTrue(verifier.isValidPin("000000"))
        assertTrue(verifier.isValidPin("123456"))
        assertTrue(verifier.isValidPin("987654".toCharArray()))

        val invalidPins = listOf(
            "",
            "12345",
            "1234567",
            "12345a",
            "abcdef",
            " 12345",
            "123 45",
            "123456 ",
            "123-45",
            "\u0661\u0662\u0663\u0664\u0665\u0666" // Arabic-Indic digits
        )

        invalidPins.forEach { invalid ->
            assertFalse("Expected invalid for '$invalid'", verifier.isValidPin(invalid))
            assertFalse("Expected invalid CharArray for '$invalid'", verifier.isValidPin(invalid.toCharArray()))
        }
    }

    @Test
    fun invalidPinIsRejectedBeforeRunningKdf() {
        var kdfInvocations = 0
        val spyVerifier = PinVerifier(
            iterations = 1_000,
            saltLengthBytes = 16,
            keyLengthBits = 256,
            algorithm = PinVerifier.DEFAULT_ALGORITHM,
            random = SecureRandom(),
            pbkdf2Engine = Pbkdf2Engine { algorithm, password, salt, iterations, keyLengthBits ->
                kdfInvocations++
                JcaPbkdf2Engine.deriveKey(algorithm, password, salt, iterations, keyLengthBits)
            }
        )

        val validRecord = spyVerifier.createVerifier("123456")
        assertEquals(1, kdfInvocations)

        val invalidInputs = listOf("", "12345", "1234567", "12a456", " 12345", "123 56", "\u0661\u0662\u0663\u0664\u0665\u0666")
        for (invalid in invalidInputs) {
            try {
                spyVerifier.createVerifier(invalid)
                fail("Expected IllegalArgumentException for '$invalid'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertFalse(spyVerifier.verify(invalid, validRecord))
        }

        assertEquals("KDF must not run for invalid PIN formats", 1, kdfInvocations)
    }

    @Test
    fun createAndVerifyPinWithPbkdf2AndRandomSalt() {
        val verifier = PinVerifier(iterations = 1_000)
        val pin = "482910".toCharArray()

        val record1 = verifier.createVerifier(pin)
        val record2 = verifier.createVerifier("482910")

        assertEquals(PinVerifier.DEFAULT_ALGORITHM, record1.algorithm)
        assertEquals(1_000, record1.iterations)

        val salt1 = Base64.getDecoder().decode(record1.saltBase64)
        val hash1 = Base64.getDecoder().decode(record1.verifierBase64)
        assertTrue(salt1.size >= 16)
        assertEquals(32, hash1.size)

        assertNotEquals(record1.saltBase64, record2.saltBase64)
        assertNotEquals(record1.verifierBase64, record2.verifierBase64)

        assertTrue(verifier.verify(pin, record1))
        assertTrue(verifier.verify("482910", record2))
        assertFalse(verifier.verify("482911", record1))
        assertFalse(verifier.verify("000000", record1))
        assertTrue(verifier.isRecordValid(record1))
    }

    @Test
    fun verifyUsesStoredRecordParametersInsteadOfVerifierDefaults() {
        val creator = PinVerifier(iterations = 750)
        val record = creator.createVerifier("654321")

        // Different configured iterations on verifier instance must NOT override stored record.iterations
        val verifierWithDifferentConfig = PinVerifier(iterations = 2_500)
        assertTrue(verifierWithDifferentConfig.verify("654321", record))
        assertFalse(verifierWithDifferentConfig.verify("123456", record))
    }

    @Test
    fun recordToStringRedactsSaltAndVerifier() {
        val verifier = PinVerifier(iterations = 1_000)
        val record = verifier.createVerifier("112233")

        val rendered = record.toString()
        assertFalse(rendered.contains(record.saltBase64))
        assertFalse(rendered.contains(record.verifierBase64))
        assertFalse(rendered.contains("112233"))
        assertTrue(rendered.contains("salt=<redacted>"))
        assertTrue(rendered.contains("verifier=<redacted>"))
    }

    @Test
    fun malformedVerifierRecordsAreRejectedSafely() {
        val verifier = PinVerifier(iterations = 1_000)
        val valid = verifier.createVerifier("123456")

        val malformedRecords = listOf(
            valid.copy(algorithm = "UnknownAlgo"),
            valid.copy(iterations = 0),
            valid.copy(iterations = -10),
            valid.copy(saltBase64 = "not-base64!!!"),
            valid.copy(verifierBase64 = "not-base64!!!"),
            valid.copy(saltBase64 = Base64.getEncoder().encodeToString(ByteArray(8))),
            valid.copy(verifierBase64 = Base64.getEncoder().encodeToString(ByteArray(8)))
        )

        malformedRecords.forEach { bad ->
            assertFalse("Expected invalid record: $bad", verifier.isRecordValid(bad))
            assertFalse("Expected verify failure for bad record: $bad", verifier.verify("123456", bad))
        }
    }

    @Test
    fun temporaryBuffersAreZeroedInFinallyOnSuccessAndFailure() {
        val capturedPasswords = mutableListOf<CharArray>()
        val capturedSalts = mutableListOf<ByteArray>()
        val capturedDerived = mutableListOf<ByteArray>()
        var shouldThrow = false

        val verifier = PinVerifier(
            iterations = 1_000,
            saltLengthBytes = 16,
            keyLengthBits = 256,
            algorithm = PinVerifier.DEFAULT_ALGORITHM,
            random = SecureRandom(),
            pbkdf2Engine = Pbkdf2Engine { algorithm, password, salt, iterations, keyLengthBits ->
                capturedPasswords += password
                capturedSalts += salt
                if (shouldThrow) {
                    throw GeneralSecurityException("Simulated KDF failure")
                }
                val result = JcaPbkdf2Engine.deriveKey(algorithm, password, salt, iterations, keyLengthBits)
                capturedDerived += result
                result
            }
        )

        val callerPin = "246810".toCharArray()
        val record = verifier.createVerifier(callerPin)
        assertTrue(verifier.verify(callerPin, record))

        shouldThrow = true
        assertFalse(verifier.verify(callerPin, record))

        // Caller's input CharArray remains intact, while all temporary buffers inside PinVerifier are wiped.
        assertEquals("246810", String(callerPin))
        assertEquals(3, capturedPasswords.size)
        assertEquals(3, capturedSalts.size)
        assertEquals(2, capturedDerived.size)

        capturedPasswords.forEach { buf ->
            assertTrue("Temporary password CharArray was not zeroed", buf.all { it == '\u0000' })
        }
        capturedSalts.forEach { buf ->
            assertTrue("Temporary salt ByteArray was not zeroed", buf.all { it == 0.toByte() })
        }
        capturedDerived.forEach { buf ->
            assertTrue("Temporary derived ByteArray was not zeroed", buf.all { it == 0.toByte() })
        }
    }
}
