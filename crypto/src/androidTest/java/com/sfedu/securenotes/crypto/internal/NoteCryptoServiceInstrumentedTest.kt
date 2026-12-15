package com.sfedu.securenotes.crypto.internal

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoFactory
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import java.security.KeyStore
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteCryptoServiceInstrumentedTest {

    private lateinit var context: Context
    private val testAlias = "secure_notes_test_note_crypto_v1"
    private val noteId = UUID.fromString("11111111-2222-3333-4444-555555555555")
    private val otherNoteId = UUID.fromString("99999999-8888-7777-6666-555555555555")

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        deleteTestAliasIfPresent()
    }

    @After
    fun tearDown() {
        deleteTestAliasIfPresent()
    }

    @Test
    fun roundTripUtf8MarkdownAndEmptyPlaintextWithAndroidKeyStore() {
        val components = CryptoFactory.createForInstrumentedTest(context, testAlias)
        assertTrue(components.keys.initializeNewVault() is CryptoResult.Ok)

        val noteContext = NoteCryptoContext(noteId)
        val markdown = "# Заметка Keystore\n\nТекст **UTF-8** \uD83D\uDD10".toByteArray(Charsets.UTF_8)

        val encrypted = (components.notes.encrypt(markdown, noteContext) as CryptoResult.Ok).value
        val decrypted = (components.notes.decrypt(encrypted, noteContext) as CryptoResult.Ok).value
        assertArrayEquals(markdown, decrypted)

        val emptyEncrypted = (components.notes.encrypt(ByteArray(0), noteContext) as CryptoResult.Ok).value
        assertEquals(NoteEnvelopeCodec.MIN_ENVELOPE_SIZE_BYTES, emptyEncrypted.size)
        val emptyDecrypted = (components.notes.decrypt(emptyEncrypted, noteContext) as CryptoResult.Ok).value
        assertArrayEquals(ByteArray(0), emptyDecrypted)
    }

    @Test
    fun repeatedEncryptProducesDistinctIvAndEnvelopes() {
        val components = CryptoFactory.createForInstrumentedTest(context, testAlias)
        assertTrue(components.keys.initializeNewVault() is CryptoResult.Ok)

        val noteContext = NoteCryptoContext(noteId)
        val plaintext = "repeated-keystore-encrypt".toByteArray(Charsets.UTF_8)

        val first = (components.notes.encrypt(plaintext, noteContext) as CryptoResult.Ok).value
        val second = (components.notes.encrypt(plaintext, noteContext) as CryptoResult.Ok).value

        assertFalse(first.copyOfRange(6, 18).contentEquals(second.copyOfRange(6, 18)))
        assertFalse(first.contentEquals(second))
        assertArrayEquals(plaintext, (components.notes.decrypt(first, noteContext) as CryptoResult.Ok).value)
        assertArrayEquals(plaintext, (components.notes.decrypt(second, noteContext) as CryptoResult.Ok).value)
    }

    @Test
    fun recreatingComponentsFindsExistingKeyWithoutRegenerationAndDecrypts() {
        val firstComponents = CryptoFactory.createForInstrumentedTest(context, testAlias)
        val initialState = (firstComponents.keys.initializeNewVault() as CryptoResult.Ok).value

        val noteContext = NoteCryptoContext(noteId)
        val plaintext = "persist-across-factory-recreation".toByteArray(Charsets.UTF_8)
        val encrypted = (firstComponents.notes.encrypt(plaintext, noteContext) as CryptoResult.Ok).value

        val secondComponents = CryptoFactory.createForInstrumentedTest(context, testAlias)
        assertEquals(CryptoResult.Ok(initialState), secondComponents.keys.inspectExisting())
        val decrypted = (secondComponents.notes.decrypt(encrypted, noteContext) as CryptoResult.Ok).value
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun deletedTestAliasReturnsKeyMissingWithoutCreatingAlias() {
        val components = CryptoFactory.createForInstrumentedTest(context, testAlias)
        assertTrue(components.keys.initializeNewVault() is CryptoResult.Ok)

        val noteContext = NoteCryptoContext(noteId)
        val plaintext = "before-alias-deletion".toByteArray(Charsets.UTF_8)
        val encrypted = (components.notes.encrypt(plaintext, noteContext) as CryptoResult.Ok).value

        deleteTestAliasIfPresent()
        assertFalse(containsAlias(testAlias))

        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), components.notes.decrypt(encrypted, noteContext))
        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), components.notes.encrypt(plaintext, noteContext))
        assertFalse(containsAlias(testAlias))
    }

    @Test
    fun wrongNoteIdAndCorruptedTagOrCiphertextReturnIntegrityCheckFailed() {
        val components = CryptoFactory.createForInstrumentedTest(context, testAlias)
        assertTrue(components.keys.initializeNewVault() is CryptoResult.Ok)

        val plaintext = "authenticated-keystore-payload".toByteArray(Charsets.UTF_8)
        val encrypted = (components.notes.encrypt(plaintext, NoteCryptoContext(noteId)) as CryptoResult.Ok).value

        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            components.notes.decrypt(encrypted, NoteCryptoContext(otherNoteId)),
        )

        val badTag = encrypted.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            components.notes.decrypt(badTag, NoteCryptoContext(noteId)),
        )

        val badCiphertext = encrypted.copyOf().apply { this[18] = (this[18].toInt() xor 0x01).toByte() }
        assertEquals(
            CryptoResult.Err(CryptoError.INTEGRITY_CHECK_FAILED),
            components.notes.decrypt(badCiphertext, NoteCryptoContext(noteId)),
        )
    }

    @Test
    fun malformedPayloadAndUnsupportedVersionReturnExpectedErrors() {
        val components = CryptoFactory.createForInstrumentedTest(context, testAlias)
        assertTrue(components.keys.initializeNewVault() is CryptoResult.Ok)

        val noteContext = NoteCryptoContext(noteId)
        val encrypted = (components.notes.encrypt("payload".toByteArray(), noteContext) as CryptoResult.Ok).value

        assertEquals(
            CryptoResult.Err(CryptoError.INVALID_PAYLOAD),
            components.notes.decrypt(encrypted.copyOf(20), noteContext),
        )

        val unsupportedVersion = encrypted.copyOf().apply { this[4] = 2 }
        assertEquals(
            CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION),
            components.notes.decrypt(unsupportedVersion, noteContext),
        )
    }

    @Test
    fun productionCryptoFactoryCreateDoesNotGenerateProductionAlias() {
        val existedBefore = containsAlias(AndroidKeyManager.PRODUCTION_ALIAS)
        val components = CryptoFactory.create(context)
        assertTrue(components.notes is AndroidNoteCrypto)
        assertTrue(components.keys is AndroidKeyManager)
        assertEquals(existedBefore, containsAlias(AndroidKeyManager.PRODUCTION_ALIAS))
    }

    private fun containsAlias(alias: String): Boolean {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keyStore.containsAlias(alias)
    }

    private fun deleteTestAliasIfPresent() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keyStore.containsAlias(testAlias)) {
            keyStore.deleteEntry(testAlias)
        }
    }
}
