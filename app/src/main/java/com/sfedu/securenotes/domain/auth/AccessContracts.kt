package com.sfedu.securenotes.domain.auth

import java.util.UUID

/**
 * Application-wide authorization gate exposed to UI and domain Use Cases.
 *
 * Distinguishes general application unlock ([requireAppUnlocked]) from per-note
 * re-authentication ([reauthenticateForProtected]) for sensitive operations.
 */
interface AccessGate {
    suspend fun requireAppUnlocked(): AppAccessResult
    suspend fun reauthenticateForProtected(
        noteId: UUID,
        action: ProtectedAction
    ): ProtectedAccessResult
}

enum class ProtectedAction { OPEN, DELETE_NOTE, DISABLE_PROTECTION }

sealed interface AppAccessResult {
    data object Unlocked : AppAccessResult
    data object Locked : AppAccessResult
}

sealed interface ProtectedAccessResult {
    data class Granted(val token: ProtectedActionToken) : ProtectedAccessResult
    data object Denied : ProtectedAccessResult
    data object Cancelled : ProtectedAccessResult
}

/** Opaque handle, созданный только SessionManager; НЕ Kotlin data class. */
class ProtectedActionToken internal constructor(internal val handleId: UUID) {
    override fun toString(): String = "ProtectedActionToken(<redacted>)"
}

/** Opaque handle открытого защищённого редактора; НЕ Kotlin data class. */
class ProtectedEditLease internal constructor(internal val handleId: UUID) {
    override fun toString(): String = "ProtectedEditLease(<redacted>)"
}
