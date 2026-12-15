package com.sfedu.securenotes.crypto.internal

import android.os.Build
import android.security.keystore.KeyProperties
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.KeyState
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager.KeyInfoSnapshot
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager.KeyLookupResult
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager.KeyStoreBackend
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
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidKeyManagerTest {

    @Test
    fun inspectExistingWhenMissingReturnsKeyMissingAndNeverGenerates() {
        val backend = FakeKeyStoreBackend()
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )

        val result = manager.inspectExisting()

        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), result)
        assertEquals(0, backend.generateCalls.get())
        assertTrue(backend.keys.isEmpty())
    }

    @Test
    fun getExistingKeyWhenMissingReturnsKeyMissingAndNeverGenerates() {
        val backend = FakeKeyStoreBackend()
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )

        val result = manager.getExistingKey(1)

        assertEquals(CryptoResult.Err(CryptoError.KEY_MISSING), result)
        assertEquals(0, backend.generateCalls.get())
    }

    @Test
    fun getExistingKeyRejectsUnsupportedVersionWithoutTouchingKeystore() {
        val backend = FakeKeyStoreBackend(
            findException = KeyStoreException("Should not be called"),
        )
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )

        assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), manager.getExistingKey(0))
        assertEquals(CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION), manager.getExistingKey(2))
        assertEquals(0, backend.findCalls.get())
    }

    @Test
    fun initializeNewVaultCreatesKeyAndIsIdempotentOnRepeatCall() {
        val backend = FakeKeyStoreBackend(
            strongBoxSupported = false,
            fallbackKeyInfo = KeyInfoSnapshot(
                securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                isInsideSecureHardware = true,
            ),
        )
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )

        val first = manager.initializeNewVault()
        val second = manager.initializeNewVault()
        val inspected = manager.inspectExisting()
        val keyResult = manager.getExistingKey(1)

        val expected = CryptoResult.Ok(
            KeyState(keyVersion = 1, protectionLevel = ProtectionLevel.TRUSTED_ENVIRONMENT),
        )
        assertEquals(expected, first)
        assertEquals(expected, second)
        assertEquals(expected, inspected)
        assertEquals(1, backend.generateCalls.get())
        assertEquals(listOf(false), backend.strongBoxAttempts)
        assertSame(
            backend.keys[AndroidKeyManager.PRODUCTION_ALIAS],
            (keyResult as CryptoResult.Ok).value,
        )
    }

    @Test
    fun initializeNewVaultRequestsStrongBoxOnApi28PlusWhenSupported() {
        val backend = FakeKeyStoreBackend(
            strongBoxSupported = true,
            strongBoxKeyInfo = KeyInfoSnapshot(
                securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
                isInsideSecureHardware = true,
            ),
        )
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.S,
        )

        val result = manager.initializeNewVault()

        assertEquals(
            CryptoResult.Ok(KeyState(keyVersion = 1, protectionLevel = ProtectionLevel.STRONGBOX)),
            result,
        )
        assertEquals(listOf(true), backend.strongBoxAttempts)
    }

    @Test
    fun initializeNewVaultFallsBackToRegularKeystoreWhenStrongBoxFails() {
        val exceptions = listOf(
            ProviderException("StrongBox unavailable"),
            InvalidAlgorithmParameterException("StrongBox unsupported"),
            KeyStoreException("StrongBox failure"),
        )
        for (failure in exceptions) {
            val backend = FakeKeyStoreBackend(
                strongBoxSupported = true,
                strongBoxFailure = failure,
                fallbackKeyInfo = KeyInfoSnapshot(
                    securityLevel = KeyProperties.SECURITY_LEVEL_SOFTWARE,
                    isInsideSecureHardware = false,
                ),
            )
            val manager = AndroidKeyManager(
                alias = AndroidKeyManager.PRODUCTION_ALIAS,
                backend = backend,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            )

            val result = manager.initializeNewVault()

            assertEquals(
                CryptoResult.Ok(KeyState(keyVersion = 1, protectionLevel = ProtectionLevel.SOFTWARE)),
                result,
            )
            assertEquals(listOf(true, false), backend.strongBoxAttempts)
            assertEquals(2, backend.generateCalls.get())
        }
    }

    @Test
    fun initializeNewVaultNeverRequestsStrongBoxBeforeApi28() {
        val backend = FakeKeyStoreBackend(
            strongBoxSupported = true,
            fallbackKeyInfo = KeyInfoSnapshot(
                securityLevel = null,
                isInsideSecureHardware = false,
            ),
        )
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.O_MR1,
        )

        val result = manager.initializeNewVault()

        assertEquals(
            CryptoResult.Ok(KeyState(keyVersion = 1, protectionLevel = ProtectionLevel.SOFTWARE)),
            result,
        )
        assertEquals(listOf(false), backend.strongBoxAttempts)
    }

    @Test
    fun initializeNewVaultReturnsKeyUnavailableWhenFallbackAlsoFails() {
        val backend = FakeKeyStoreBackend(
            strongBoxSupported = true,
            strongBoxFailure = ProviderException("StrongBox unavailable"),
            fallbackFailure = ProviderException("Keystore unavailable"),
        )
        val manager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = backend,
            sdkInt = Build.VERSION_CODES.S,
        )

        val result = manager.initializeNewVault()

        assertEquals(CryptoResult.Err(CryptoError.KEY_UNAVAILABLE), result)
        assertEquals(listOf(true, false), backend.strongBoxAttempts)
    }

    @Test
    fun keystoreExceptionsMapToKeyUnavailableAndUnexpectedToInternalError() {
        val unavailableExceptions = listOf(
            KeyStoreException("ks"),
            UnrecoverableKeyException("uk"),
            UnrecoverableEntryException("ue"),
            ProviderException("prov"),
            NoSuchAlgorithmException("alg"),
            NoSuchProviderException("no_prov"),
            InvalidKeySpecException("spec"),
            InvalidAlgorithmParameterException("param"),
            CertificateException("cert"),
            IOException("io"),
            SecurityException("sec"),
        )
        for (ex in unavailableExceptions) {
            val backend = FakeKeyStoreBackend(findException = ex)
            val manager = AndroidKeyManager(
                alias = AndroidKeyManager.PRODUCTION_ALIAS,
                backend = backend,
                sdkInt = Build.VERSION_CODES.S,
            )
            assertEquals(CryptoResult.Err(CryptoError.KEY_UNAVAILABLE), manager.inspectExisting())
            assertEquals(CryptoResult.Err(CryptoError.KEY_UNAVAILABLE), manager.initializeNewVault())
            assertEquals(CryptoResult.Err(CryptoError.KEY_UNAVAILABLE), manager.getExistingKey(1))
        }

        val unexpectedBackend = FakeKeyStoreBackend(
            findException = IllegalStateException("unexpected"),
        )
        val unexpectedManager = AndroidKeyManager(
            alias = AndroidKeyManager.PRODUCTION_ALIAS,
            backend = unexpectedBackend,
            sdkInt = Build.VERSION_CODES.S,
        )
        assertEquals(CryptoResult.Err(CryptoError.INTERNAL_ERROR), unexpectedManager.inspectExisting())
        assertEquals(CryptoResult.Err(CryptoError.INTERNAL_ERROR), unexpectedManager.initializeNewVault())
        assertEquals(CryptoResult.Err(CryptoError.INTERNAL_ERROR), unexpectedManager.getExistingKey(1))
    }

    @Test
    fun concurrentInitializeNewVaultSerializesKeyGeneration() {
        val backend = FakeKeyStoreBackend(
            strongBoxSupported = false,
            fallbackKeyInfo = KeyInfoSnapshot(
                securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                isInsideSecureHardware = true,
            ),
            generationDelayMs = 25L,
        )
        val managerA = AndroidKeyManager(
            alias = "concurrent_test_alias",
            backend = backend,
            sdkInt = Build.VERSION_CODES.S,
        )
        val managerB = AndroidKeyManager(
            alias = "concurrent_test_alias",
            backend = backend,
            sdkInt = Build.VERSION_CODES.S,
        )

        val threadCount = 6
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            val ready = CountDownLatch(threadCount)
            val start = CountDownLatch(1)
            val futures = (0 until threadCount).map { index ->
                val target = if (index % 2 == 0) managerA else managerB
                executor.submit(
                    Callable {
                        ready.countDown()
                        start.await()
                        target.initializeNewVault()
                    },
                )
            }
            ready.await()
            start.countDown()

            val expected = CryptoResult.Ok(
                KeyState(keyVersion = 1, protectionLevel = ProtectionLevel.TRUSTED_ENVIRONMENT),
            )
            for (future in futures) {
                assertEquals(expected, future.get())
            }
            assertEquals(1, backend.generateCalls.get())
        } finally {
            executor.shutdownNow()
        }
    }

    private class FakeKeyStoreBackend(
        private val strongBoxSupported: Boolean = false,
        private val strongBoxFailure: Exception? = null,
        private val fallbackFailure: Exception? = null,
        private val findException: Exception? = null,
        private val strongBoxKeyInfo: KeyInfoSnapshot = KeyInfoSnapshot(
            securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
            isInsideSecureHardware = true,
        ),
        private val fallbackKeyInfo: KeyInfoSnapshot = KeyInfoSnapshot(
            securityLevel = KeyProperties.SECURITY_LEVEL_SOFTWARE,
            isInsideSecureHardware = false,
        ),
        private val generationDelayMs: Long = 0L,
    ) : KeyStoreBackend {

        val keys = mutableMapOf<String, SecretKey>()
        private val keyInfos = mutableMapOf<SecretKey, KeyInfoSnapshot>()
        val findCalls = AtomicInteger(0)
        val generateCalls = AtomicInteger(0)
        val strongBoxAttempts = mutableListOf<Boolean>()

        override fun findKey(alias: String): KeyLookupResult {
            findCalls.incrementAndGet()
            findException?.let { throw it }
            val key = keys[alias] ?: return KeyLookupResult.Missing
            return KeyLookupResult.Found(key)
        }

        override fun isStrongBoxSupported(): Boolean = strongBoxSupported

        override fun generateKey(alias: String, strongBoxBacked: Boolean): SecretKey {
            generateCalls.incrementAndGet()
            strongBoxAttempts.add(strongBoxBacked)
            if (generationDelayMs > 0L) {
                Thread.sleep(generationDelayMs)
            }
            if (strongBoxBacked) {
                strongBoxFailure?.let { throw it }
            } else {
                fallbackFailure?.let { throw it }
            }
            val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            keys[alias] = key
            keyInfos[key] = if (strongBoxBacked) strongBoxKeyInfo else fallbackKeyInfo
            return key
        }

        override fun readKeyInfo(secretKey: SecretKey): KeyInfoSnapshot =
            keyInfos[secretKey] ?: fallbackKeyInfo
    }
}
