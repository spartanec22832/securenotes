package com.sfedu.securenotes.crypto.api

enum class ProtectionLevel {
    STRONGBOX, TRUSTED_ENVIRONMENT, SOFTWARE, UNKNOWN
}

data class KeyState(
    val keyVersion: Int,
    val protectionLevel: ProtectionLevel
)

interface KeyAdministration {
    /** Вызывать только в заведомо новом vault. Идемпотентен для существующего ключа. */
    fun initializeNewVault(): CryptoResult<KeyState>

    /** При отсутствии ключа возвращает KEY_MISSING. Ключи не создаёт. */
    fun inspectExisting(): CryptoResult<KeyState>
}
