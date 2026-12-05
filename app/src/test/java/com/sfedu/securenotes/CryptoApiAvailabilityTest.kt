package com.sfedu.securenotes

import com.sfedu.securenotes.crypto.api.AttachmentCryptoContext
import com.sfedu.securenotes.crypto.api.AttachmentCryptoService
import com.sfedu.securenotes.crypto.api.CryptoComponents
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.FileCryptoReceipt
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.crypto.api.KeyState
import com.sfedu.securenotes.crypto.api.NoteCryptoContext
import com.sfedu.securenotes.crypto.api.NoteCryptoService
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import java.lang.reflect.Modifier
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoApiAvailabilityTest {
    @Test
    fun publicCryptoTypesAreAvailableToApp() {
        val types = listOf(
            CryptoResult::class.java,
            CryptoResult.Ok::class.java,
            CryptoResult.Err::class.java,
            CryptoError::class.java,
            NoteCryptoContext::class.java,
            NoteCryptoService::class.java,
            AttachmentCryptoContext::class.java,
            FileCryptoReceipt::class.java,
            AttachmentCryptoService::class.java,
            ProtectionLevel::class.java,
            KeyState::class.java,
            KeyAdministration::class.java,
            CryptoComponents::class.java
        )

        types.forEach { type ->
            assertTrue(type.name, Modifier.isPublic(type.modifiers))
        }
    }
}
