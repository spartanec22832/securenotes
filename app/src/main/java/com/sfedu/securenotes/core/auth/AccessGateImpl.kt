package com.sfedu.securenotes.core.auth

import com.sfedu.securenotes.domain.auth.AccessGate
import com.sfedu.securenotes.domain.auth.AppAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import java.util.UUID

internal sealed interface ReauthOutcome {
    class Pin(val pin: CharArray) : ReauthOutcome {
        override fun toString(): String = "ReauthOutcome.Pin(<redacted>)"
    }
    data object BiometricSuccess : ReauthOutcome
    data object Cancelled : ReauthOutcome
    data object Denied : ReauthOutcome
}

internal fun interface ReauthPrompt {
    suspend fun requestReauth(noteId: UUID, action: ProtectedAction): ReauthOutcome
}

/**
 * Public [AccessGate] implementation delegating session lock checks, interactive re-authentication,
 * and single-use capability issuance to [SessionManager].
 */
internal class AccessGateImpl(
    private val sessionManager: SessionManager,
    private val reauthPrompt: ReauthPrompt = ReauthPrompt { _, _ -> ReauthOutcome.Denied }
) : AccessGate {

    override suspend fun requireAppUnlocked(): AppAccessResult =
        if (sessionManager.isUnlocked()) {
            AppAccessResult.Unlocked
        } else {
            AppAccessResult.Locked
        }

    override suspend fun reauthenticateForProtected(
        noteId: UUID,
        action: ProtectedAction
    ): ProtectedAccessResult {
        val snapshot = sessionManager.sessionSnapshot.value
        if (snapshot.state != SessionState.UNLOCKED) {
            return ProtectedAccessResult.Denied
        }
        val epochAtStart = snapshot.sessionEpoch

        return when (val outcome = reauthPrompt.requestReauth(noteId, action)) {
            is ReauthOutcome.Pin -> {
                try {
                    sessionManager.reauthenticateWithPin(
                        noteId = noteId,
                        action = action,
                        pin = outcome.pin,
                        expectedEpoch = epochAtStart
                    )
                } finally {
                    outcome.pin.fill('\u0000')
                }
            }
            ReauthOutcome.BiometricSuccess ->
                sessionManager.reauthenticateWithBiometric(
                    noteId = noteId,
                    action = action,
                    expectedEpoch = epochAtStart
                )
            ReauthOutcome.Cancelled -> ProtectedAccessResult.Cancelled
            ReauthOutcome.Denied -> ProtectedAccessResult.Denied
        }
    }
}
