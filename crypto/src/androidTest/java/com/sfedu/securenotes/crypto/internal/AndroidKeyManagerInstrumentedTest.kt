package com.sfedu.securenotes.crypto.internal

import android.content.Context
import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import java.security.KeyStore
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidKeyManagerInstrumentedTest {

    private lateinit var context: Context
    private val testAlias = "secure_notes_test_master_v1"

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        deleteTestAliasIfPresent()
    }

    @After
    fun tearDown() {
        deleteTestAliasIfPresent()
    }

    @Test(expected = IllegalArgumentException::class)
    fun testFactoryRejectsProductionAlias() {
        AndroidKeyManager.createForInstrumentedTest(
            context = context,
            testAlias = AndroidKeyManager.PRODUCTION_ALIAS,
        )
    }

    @Test
    fun inspectExistingWhenMissingReturnsKeyMissingWithoutCreatingAlias() {
        val manager = AndroidKeyManager.createForInstrumentedTest(context, testAlias)

        val inspectResult = manager.inspectExisting()
        val keyResult = manager.getExistingKey(1)

        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), inspectResult)
        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), keyResult)
        assertFalse(containsAlias(testAlias))
    }

    @Test
    fun initializeNewVaultCreatesValidAesGcmKeyAndMatchesKeyInfo() {
        val manager = AndroidKeyManager.createForInstrumentedTest(context, testAlias)

        val initResult = manager.initializeNewVault()
        assertTrue(initResult is CryptoResult.Ok)
        val state = (initResult as CryptoResult.Ok).value
        assertEquals(1, state.keyVersion)
        assertTrue(containsAlias(testAlias))

        val inspectResult = manager.inspectExisting()
        assertEquals(CryptoResult.Ok(state), inspectResult)

        val keyResult = manager.getExistingKey(1)
        assertTrue(keyResult is CryptoResult.Ok)
        val secretKey = (keyResult as CryptoResult.Ok).value
        assertEquals(KeyProperties.KEY_ALGORITHM_AES, secretKey.algorithm)

        val keyInfo = loadKeyInfo(secretKey)
        assertEquals(256, keyInfo.keySize)
        assertFalse(keyInfo.isUserAuthenticationRequired)
        assertTrue(keyInfo.blockModes.contains(KeyProperties.BLOCK_MODE_GCM))
        assertTrue(keyInfo.encryptionPaddings.contains(KeyProperties.ENCRYPTION_PADDING_NONE))
        assertEquals(expectedProtectionLevel(keyInfo), state.protectionLevel)

        val sample = "secure-notes-sn34-roundtrip".toByteArray()
        val encrypted = encryptGcm(secretKey, sample)
        val decrypted = decryptGcm(secretKey, encrypted.first, encrypted.second)
        assertArrayEquals(sample, decrypted)
    }

    @Test
    fun initializeNewVaultIsIdempotentAndPreservesExistingKey() {
        val manager = AndroidKeyManager.createForInstrumentedTest(context, testAlias)

        val firstState = (manager.initializeNewVault() as CryptoResult.Ok).value
        val firstKey = (manager.getExistingKey(1) as CryptoResult.Ok).value
        val plaintext = "idempotency-check".toByteArray()
        val (iv, ciphertext) = encryptGcm(firstKey, plaintext)

        val secondState = (manager.initializeNewVault() as CryptoResult.Ok).value
        val secondKey = (manager.getExistingKey(1) as CryptoResult.Ok).value

        assertEquals(firstState, secondState)
        assertArrayEquals(plaintext, decryptGcm(secondKey, iv, ciphertext))
    }

    @Test
    fun inspectExistingAfterTestAliasDeletionReturnsKeyMissingWithoutRecreation() {
        val manager = AndroidKeyManager.createForInstrumentedTest(context, testAlias)
        assertTrue(manager.initializeNewVault() is CryptoResult.Ok)
        assertTrue(containsAlias(testAlias))

        deleteTestAliasIfPresent()
        assertFalse(containsAlias(testAlias))

        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), manager.inspectExisting())
        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), manager.getExistingKey(1))
        assertFalse(containsAlias(testAlias))
    }

    @Test
    fun initializeNewVaultWithForcedStrongBoxAttemptFallsBackCleanlyWithinKeystore() {
        val manager = AndroidKeyManager.createForInstrumentedTest(
            context = context,
            testAlias = testAlias,
            forceStrongBoxAttempt = true,
        )

        val initResult = manager.initializeNewVault()
        assertTrue(initResult is CryptoResult.Ok)
        val state = (initResult as CryptoResult.Ok).value
        assertTrue(containsAlias(testAlias))

        val secretKey = (manager.getExistingKey(1) as CryptoResult.Ok).value
        val keyInfo = loadKeyInfo(secretKey)
        assertEquals(expectedProtectionLevel(keyInfo), state.protectionLevel)

        val sample = "strongbox-fallback-roundtrip".toByteArray()
        val (iv, ciphertext) = encryptGcm(secretKey, sample)
        assertArrayEquals(sample, decryptGcm(secretKey, iv, ciphertext))
    }

    @Test
    fun getExistingKeyRejectsUnsupportedVersion() {
        val manager = AndroidKeyManager.createForInstrumentedTest(context, testAlias)
        assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), manager.getExistingKey(0))
        assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), manager.getExistingKey(2))
    }

    @Test
    fun concurrentInitializeNewVaultProducesSingleWorkingKey() {
        val manager = AndroidKeyManager.createForInstrumentedTest(context, testAlias)
        val threads = 4
        val executor = Executors.newFixedThreadPool(threads)
        try {
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val results = (0 until threads).map {
                executor.submit(
                    Callable {
                        ready.countDown()
                        start.await()
                        manager.initializeNewVault()
                    },
                )
            }
            ready.await()
            start.countDown()

            val states = results.map { (it.get() as CryptoResult.Ok).value }.toSet()
            assertEquals(1, states.size)

            val secretKey = (manager.getExistingKey(1) as CryptoResult.Ok).value
            val sample = "concurrent-init".toByteArray()
            val (iv, ciphertext) = encryptGcm(secretKey, sample)
            assertArrayEquals(sample, decryptGcm(secretKey, iv, ciphertext))
        } finally {
            executor.shutdownNow()
        }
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

    private fun loadKeyInfo(secretKey: SecretKey): KeyInfo {
        val factory = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        return factory.getKeySpec(secretKey, KeyInfo::class.java) as KeyInfo
    }

    private fun expectedProtectionLevel(keyInfo: KeyInfo): ProtectionLevel {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return when (keyInfo.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> ProtectionLevel.STRONGBOX
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> ProtectionLevel.TRUSTED_ENVIRONMENT
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> ProtectionLevel.SOFTWARE
                else -> ProtectionLevel.UNKNOWN
            }
        }
        @Suppress("DEPRECATION")
        return if (keyInfo.isInsideSecureHardware) {
            ProtectionLevel.UNKNOWN
        } else {
            ProtectionLevel.SOFTWARE
        }
    }

    private fun encryptGcm(secretKey: SecretKey, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val ciphertext = cipher.doFinal(plaintext)
        return cipher.iv to ciphertext
    }

    private fun decryptGcm(secretKey: SecretKey, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }
}
