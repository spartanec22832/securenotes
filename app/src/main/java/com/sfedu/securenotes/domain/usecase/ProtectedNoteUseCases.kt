package com.sfedu.securenotes.domain.usecase

import com.sfedu.securenotes.domain.auth.ProtectedActionToken
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteBodySnapshot
import java.util.UUID

// Результат подтверждённого открытия protected note; только память.
data class ProtectedOpened(
    val snapshot: NoteBodySnapshot,
    val lease: ProtectedEditLease
) {
    override fun toString(): String = "ProtectedOpened(<redacted>)"
}

interface ProtectedNoteUseCases {
    /** Требует свежий одноразовый токен OPEN; потребляет его. */
    suspend fun open(id: UUID, grant: ProtectedActionToken): AppResult<ProtectedOpened>

    /** Пользователь должен быть уже вошедшим в приложение. */
    suspend fun createProtected(input: CreateNoteInput): AppResult<UUID>

    suspend fun saveProtectedBody(
        id: UUID,
        markdown: String,
        lease: ProtectedEditLease,
        expectedRevision: Long
    ): AppResult<Long>

    /** enable=true: достаточно app unlocked; enable=false: свежий DISABLE_PROTECTION */
    suspend fun setProtection(
        id: UUID,
        enable: Boolean,
        grant: ProtectedActionToken? = null
    ): AppResult<Unit>

    /** protected: свежий DELETE_NOTE; ordinary: app unlocked */
    suspend fun deleteNote(
        id: UUID,
        grant: ProtectedActionToken? = null
    ): AppResult<Unit>
}
