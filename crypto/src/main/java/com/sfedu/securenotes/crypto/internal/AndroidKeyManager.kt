package com.sfedu.securenotes.crypto.internal

import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.crypto.api.KeyState
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.spec.InvalidKeySpecException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/**
 * Manages the Android Keystore master key lifecycle (`AES/GCM/NoPadding`, 256-bit)
 * for vault provisioning, honest protection-level inspection, and internal key retrieval.
 */
internal class AndroidKeyManager internal constructor(
    private val alias: String,
    private val backend: KeyStoreBackend,
    private val sdkInt: Int,
    private val forceStrongBoxAttempt: Boolean = false,
) : KeyAdministration, KeyProvider {

    constructor(context: Context) : this(
        alias = PRODUCTION_ALIAS,
        backend = SystemKeyStoreBackend(context.applicationContext ?: context),
        sdkInt = Build.VERSION.SDK_INT,
        forceStrongBoxAttempt = false,
    )

    private val lock = aliasLocks.computeIfAbsent(alias) { Any() }

    override fun initializeNewVault(): CryptoResult<KeyState> = synchronized(lock) {
        try {
            when (val lookup = backend.findKey(alias)) {
                is KeyLookupResult.Found -> inspectKey(lookup.key)
                KeyLookupResult.Missing -> {
                    val generatedKey = generateKeyWithFallback()
                    inspectKey(generatedKey)
                }
            }
        } catch (e: Exception) {
            CryptoResult.Err(CryptoExceptionMap.mapKeystoreException(e))
        }
    }

    override fun inspectExisting(): CryptoResult<KeyState> = synchronized(lock) {
        try {
            when (val lookup = backend.findKey(alias)) {
                KeyLookupResult.Missing -> CryptoResult.Err(CryptoError.KEY_MISSING)
                is KeyLookupResult.Found -> inspectKey(lookup.key)
            }
        } catch (e: Exception) {
            CryptoResult.Err(CryptoExceptionMap.mapKeystoreException(e))
        }
    }

    override fun getExistingKey(keyVersion: Int): CryptoResult<SecretKey> {
        if (keyVersion != KEY_VERSION_V1) {
            return CryptoResult.Err(CryptoError.UNSUPPORTED_VERSION)
        }
        return synchronized(lock) {
            try {
                when (val lookup = backend.findKey(alias)) {
                    KeyLookupResult.Missing -> CryptoResult.Err(CryptoError.KEY_MISSING)
                    is KeyLookupResult.Found -> CryptoResult.Ok(lookup.key)
                }
            } catch (e: Exception) {
                CryptoResult.Err(CryptoExceptionMap.mapKeystoreException(e))
            }
        }
    }

    private fun generateKeyWithFallback(): SecretKey {
        val shouldAttemptStrongBox =
            sdkInt >= Build.VERSION_CODES.P && (forceStrongBoxAttempt || backend.isStrongBoxSupported())
        if (shouldAttemptStrongBox) {
            try {
                return backend.generateKey(alias = alias, strongBoxBacked = true)
            } catch (_: ProviderException) {
                // Covers StrongBoxUnavailableException (API 28+) and StrongBox HAL failures.
            } catch (_: InvalidAlgorithmParameterException) {
                // Some devices reject StrongBox parameters during spec validation.
            } catch (_: KeyStoreException) {
                // Fall back to regular AndroidKeyStore when StrongBox cannot provision the key.
            }
        }
        return backend.generateKey(alias = alias, strongBoxBacked = false)
    }

    private fun inspectKey(secretKey: SecretKey): CryptoResult<KeyState> {
        val keyInfo = backend.readKeyInfo(secretKey)
        val protectionLevel = ProtectionLevelClassifier.classify(sdkInt, keyInfo)
        return CryptoResult.Ok(
            KeyState(
                keyVersion = KEY_VERSION_V1,
                protectionLevel = protectionLevel,
            ),
        )
    }

    internal companion object {
        internal const val PRODUCTION_ALIAS = "secure_notes_master_v1"
        internal const val KEY_VERSION_V1 = 1
        private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val AES_KEY_SIZE_BITS = 256
        private val aliasLocks = ConcurrentHashMap<String, Any>()

        /**
         * Creates an [AndroidKeyManager] bound to an isolated test alias for instrumented tests.
         * Rejects [PRODUCTION_ALIAS] so tests never touch or delete the production key.
         */
        internal fun createForInstrumentedTest(
            context: Context,
            testAlias: String,
            forceStrongBoxAttempt: Boolean = false,
        ): AndroidKeyManager {
            require(testAlias.isNotBlank()) { "Test key alias must not be blank" }
            require(testAlias != PRODUCTION_ALIAS) {
                "Instrumented tests must never use production key alias"
            }
            return AndroidKeyManager(
                alias = testAlias,
                backend = SystemKeyStoreBackend(context.applicationContext ?: context),
                sdkInt = Build.VERSION.SDK_INT,
                forceStrongBoxAttempt = forceStrongBoxAttempt,
            )
        }
    }

    internal sealed interface KeyLookupResult {
        data object Missing : KeyLookupResult
        data class Found(val key: SecretKey) : KeyLookupResult
    }

    internal data class KeyInfoSnapshot(
        val securityLevel: Int?,
        val isInsideSecureHardware: Boolean,
    )

    internal interface KeyStoreBackend {
        fun findKey(alias: String): KeyLookupResult
        fun isStrongBoxSupported(): Boolean
        fun generateKey(alias: String, strongBoxBacked: Boolean): SecretKey
        fun readKeyInfo(secretKey: SecretKey): KeyInfoSnapshot
    }

    internal object ProtectionLevelClassifier {
        /**
         * Classifies [ProtectionLevel] from actual `KeyInfo` metadata without claiming
         * unverified hardware protection on older API levels or emulators.
         */
        fun classify(sdkInt: Int, keyInfo: KeyInfoSnapshot): ProtectionLevel = when {
            sdkInt >= Build.VERSION_CODES.S -> when (keyInfo.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> ProtectionLevel.STRONGBOX
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> ProtectionLevel.TRUSTED_ENVIRONMENT
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> ProtectionLevel.SOFTWARE
                KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE,
                KeyProperties.SECURITY_LEVEL_UNKNOWN,
                null -> ProtectionLevel.UNKNOWN
                else -> ProtectionLevel.UNKNOWN
            }

            sdkInt >= Build.VERSION_CODES.O -> {
                if (keyInfo.isInsideSecureHardware) {
                    // API 26-30 cannot distinguish TEE vs StrongBox via KeyInfo alone.
                    ProtectionLevel.UNKNOWN
                } else {
                    ProtectionLevel.SOFTWARE
                }
            }

            else -> ProtectionLevel.UNKNOWN
        }
    }

    private class SystemKeyStoreBackend(
        private val appContext: Context,
    ) : KeyStoreBackend {

        override fun findKey(alias: String): KeyLookupResult {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER)
            keyStore.load(null)
            if (!keyStore.containsAlias(alias)) {
                return KeyLookupResult.Missing
            }
            val key = keyStore.getKey(alias, null)
            if (key == null) {
                return if (!keyStore.containsAlias(alias)) {
                    KeyLookupResult.Missing
                } else {
                    throw KeyStoreException("Keystore entry is not a key")
                }
            }
            if (key !is SecretKey) {
                throw KeyStoreException("Keystore entry is not a SecretKey")
            }
            return KeyLookupResult.Found(key)
        }

        override fun isStrongBoxSupported(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                Api28StrongBoxHelper.hasStrongBoxFeature(appContext)

        override fun generateKey(alias: String, strongBoxBacked: Boolean): SecretKey {
            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE_PROVIDER,
            )
            val builder = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(AES_KEY_SIZE_BITS)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)

            if (strongBoxBacked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Api28StrongBoxHelper.setIsStrongBoxBacked(builder, true)
            }

            keyGenerator.init(builder.build())
            return keyGenerator.generateKey()
        }

        override fun readKeyInfo(secretKey: SecretKey): KeyInfoSnapshot {
            if (!KeyProperties.KEY_ALGORITHM_AES.equals(secretKey.algorithm, ignoreCase = true)) {
                throw KeyStoreException("Unexpected key algorithm")
            }
            val factory = SecretKeyFactory.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE_PROVIDER,
            )
            val keyInfo = factory.getKeySpec(secretKey, KeyInfo::class.java) as? KeyInfo
                ?: throw InvalidKeySpecException("KeyInfo unavailable")

            val securityLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31KeyInfoHelper.getSecurityLevel(keyInfo)
            } else {
                null
            }
            @Suppress("DEPRECATION")
            val isInsideSecureHardware = keyInfo.isInsideSecureHardware
            return KeyInfoSnapshot(
                securityLevel = securityLevel,
                isInsideSecureHardware = isInsideSecureHardware,
            )
        }
    }

    @TargetApi(Build.VERSION_CODES.P)
    private object Api28StrongBoxHelper {
        fun hasStrongBoxFeature(context: Context): Boolean =
            context.packageManager?.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE) == true

        fun setIsStrongBoxBacked(builder: KeyGenParameterSpec.Builder, backed: Boolean) {
            builder.setIsStrongBoxBacked(backed)
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private object Api31KeyInfoHelper {
        fun getSecurityLevel(keyInfo: KeyInfo): Int = keyInfo.securityLevel
    }
}
