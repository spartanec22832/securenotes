package com.sfedu.securenotes.crypto.internal

import android.os.Build
import android.security.keystore.KeyProperties
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager.KeyInfoSnapshot
import com.sfedu.securenotes.crypto.internal.AndroidKeyManager.ProtectionLevelClassifier
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtectionLevelClassifierTest {

    @Test
    fun api31PlusMapsSecurityLevelsAccurately() {
        val sdkVersions = listOf(Build.VERSION_CODES.S, 33, 35)
        for (sdk in sdkVersions) {
            assertEquals(
                ProtectionLevel.STRONGBOX,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
                        isInsideSecureHardware = true,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.TRUSTED_ENVIRONMENT,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                        isInsideSecureHardware = true,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.SOFTWARE,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = KeyProperties.SECURITY_LEVEL_SOFTWARE,
                        isInsideSecureHardware = false,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.UNKNOWN,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = KeyProperties.SECURITY_LEVEL_UNKNOWN,
                        isInsideSecureHardware = false,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.UNKNOWN,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE,
                        isInsideSecureHardware = true,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.UNKNOWN,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = null,
                        isInsideSecureHardware = true,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.UNKNOWN,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = 999,
                        isInsideSecureHardware = true,
                    ),
                ),
            )
        }
    }

    @Test
    fun api26To30ClassifiesSoftwareAndRemainsConservativeForSecureHardware() {
        val legacySdks = listOf(
            Build.VERSION_CODES.O,
            Build.VERSION_CODES.P,
            Build.VERSION_CODES.Q,
            Build.VERSION_CODES.R,
        )
        for (sdk in legacySdks) {
            assertEquals(
                ProtectionLevel.SOFTWARE,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = null,
                        isInsideSecureHardware = false,
                    ),
                ),
            )
            assertEquals(
                ProtectionLevel.UNKNOWN,
                ProtectionLevelClassifier.classify(
                    sdk,
                    KeyInfoSnapshot(
                        securityLevel = null,
                        isInsideSecureHardware = true,
                    ),
                ),
            )
        }
    }

    @Test
    fun preApi26ReturnsUnknownDefensively() {
        assertEquals(
            ProtectionLevel.UNKNOWN,
            ProtectionLevelClassifier.classify(
                sdkInt = 25,
                keyInfo = KeyInfoSnapshot(
                    securityLevel = null,
                    isInsideSecureHardware = true,
                ),
            ),
        )
    }
}
