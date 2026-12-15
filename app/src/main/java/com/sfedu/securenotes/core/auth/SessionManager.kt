package com.sfedu.securenotes.core.auth

import com.sfedu.securenotes.core.session.BackgroundBodySaver
import com.sfedu.securenotes.core.session.BackgroundSavePermit
import com.sfedu.securenotes.core.session.PendingBodySave
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.auth.ProtectedActionToken
import com.sfedu.securenotes.domain.auth.ProtectedEditLease
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal enum class SessionState {
    LOCKED,
    UNLOCKED,
    LOCKING
}

internal data class SessionSnapshot(
    val state: SessionState,
    val sessionEpoch: Long
)

internal fun interface MonotonicClock {
    fun elapsedMs(): Long
}

internal sealed interface SessionUnlockResult {
    data class Unlocked(val sessionEpoch: Long) : SessionUnlockResult
    data object InvalidPinFormat : SessionUnlockResult
    data object WrongPin : SessionUnlockResult
    data object VaultNotReady : SessionUnlockResult
    data object BiometricNotEnabled : SessionUnlockResult
    data object CancelledByLock : SessionUnlockResult
    data class StorageFailure(val error: VaultStorageError) : SessionUnlockResult
}

internal sealed interface BackgroundFlushResult {
    data object LockedImmediately : BackgroundFlushResult
    data object AlreadyLocking : BackgroundFlushResult
    data class Completed(val result: AppResult<Long>) : BackgroundFlushResult
    data object TimedOut : BackgroundFlushResult
}

/**
 * In-memory session authority managing app lock state, monotonic [sessionEpoch],
 * single-use [ProtectedActionToken] capabilities (<= 30 s TTL), active [ProtectedEditLease],
 * and bounded [BackgroundSavePermit] lifecycle during `LOCKING`.
 *
 * All capability registries live strictly in RAM and are never persisted or serialized.
 */
internal class SessionManager(
    private val pinVerifier: PinVerifier,
    private val vaultStateRepository: VaultStateRepository,
    private val monotonicClock: MonotonicClock = MonotonicClock { System.nanoTime() / 1_000_000L },
    private val actionTokenTtlMs: Long = DEFAULT_ACTION_TOKEN_TTL_MS,
    private val backgroundFlushTimeoutMs: Long = BACKGROUND_FLUSH_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val uuidGenerator: () -> UUID = UUID::randomUUID
) {
    init {
        require(actionTokenTtlMs in 1..MAX_ACTION_TOKEN_TTL_MS) {
            "Action token TTL must be in 1..$MAX_ACTION_TOKEN_TTL_MS ms"
        }
        require(backgroundFlushTimeoutMs in 1..BACKGROUND_FLUSH_TIMEOUT_MS) {
            "Background flush timeout must be in 1..$BACKGROUND_FLUSH_TIMEOUT_MS ms"
        }
    }

    private val stateLock = Any()

    private var status: SessionState = SessionState.LOCKED
    private var sessionEpoch: Long = 0L
    private var lockGeneration: Long = 0L

    private val actionTokens = HashMap<UUID, ActionTokenEntry>()
    private var activeEditLease: EditLeaseEntry? = null
    private var activeBackgroundPermit: BackgroundPermitEntry? = null

    private val _sessionSnapshot = MutableStateFlow(SessionSnapshot(SessionState.LOCKED, 0L))
    val sessionSnapshot: StateFlow<SessionSnapshot> = _sessionSnapshot.asStateFlow()

    val currentState: SessionState
        get() = synchronized(stateLock) { status }

    val currentEpoch: Long
        get() = synchronized(stateLock) { sessionEpoch }

    fun isUnlocked(): Boolean =
        synchronized(stateLock) { status == SessionState.UNLOCKED }

    fun isUnlockedAtEpoch(epoch: Long): Boolean =
        synchronized(stateLock) { status == SessionState.UNLOCKED && sessionEpoch == epoch }

    /**
     * Verifies [pin] against persisted vault verifier and transitions `LOCKED` (or `LOCKING`)
     * into `UNLOCKED`. Caller should zero [pin] after invocation if reused.
     */
    suspend fun unlockWithPin(pin: CharArray): SessionUnlockResult {
        if (!pinVerifier.isValidPin(pin)) {
            return SessionUnlockResult.InvalidPinFormat
        }
        val lockGenAtStart = synchronized(stateLock) { lockGeneration }
        return when (val check = verifyPinAgainstStoredVault(pin)) {
            VaultPinCheck.InvalidFormat -> SessionUnlockResult.InvalidPinFormat
            VaultPinCheck.WrongPin -> SessionUnlockResult.WrongPin
            VaultPinCheck.VaultNotReady -> SessionUnlockResult.VaultNotReady
            is VaultPinCheck.StorageError -> SessionUnlockResult.StorageFailure(check.error)
            VaultPinCheck.Verified -> completeUnlock(lockGenAtStart)
        }
    }

    /** Convenience overload copying [CharSequence] input to a temporary buffer cleared in `finally`. */
    suspend fun unlockWithPin(pin: CharSequence): SessionUnlockResult {
        if (!pinVerifier.isValidPin(pin)) {
            return SessionUnlockResult.InvalidPinFormat
        }
        val chars = CharArray(pin.length) { pin[it] }
        return try {
            unlockWithPin(chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    /**
     * Unlocks the session after an authentic platform biometric success event, provided the vault
     * is `READY` and `biometricEnabled == true` in persisted settings.
     */
    suspend fun unlockWithBiometric(): SessionUnlockResult {
        val lockGenAtStart = synchronized(stateLock) { lockGeneration }
        return when (val check = checkBiometricAllowedInVault()) {
            VaultBiometricCheck.VaultNotReady -> SessionUnlockResult.VaultNotReady
            VaultBiometricCheck.NotEnabled -> SessionUnlockResult.BiometricNotEnabled
            is VaultBiometricCheck.StorageError -> SessionUnlockResult.StorageFailure(check.error)
            VaultBiometricCheck.Allowed -> completeUnlock(lockGenAtStart)
        }
    }

    /**
     * Re-authenticates the user via PIN for a specific ([noteId], [action]) pair while unlocked,
     * issuing a single-use [ProtectedActionToken] bound to the current [sessionEpoch].
     */
    suspend fun reauthenticateWithPin(
        noteId: UUID,
        action: ProtectedAction,
        pin: CharArray,
        expectedEpoch: Long? = null
    ): ProtectedAccessResult {
        val epochAtStart = synchronized(stateLock) {
            if (status != SessionState.UNLOCKED) return ProtectedAccessResult.Denied
            if (expectedEpoch != null && sessionEpoch != expectedEpoch) {
                return ProtectedAccessResult.Denied
            }
            sessionEpoch
        }
        if (!pinVerifier.isValidPin(pin)) {
            return ProtectedAccessResult.Denied
        }
        if (verifyPinAgainstStoredVault(pin) != VaultPinCheck.Verified) {
            return ProtectedAccessResult.Denied
        }
        return synchronized(stateLock) {
            if (status != SessionState.UNLOCKED || sessionEpoch != epochAtStart) {
                ProtectedAccessResult.Denied
            } else {
                ProtectedAccessResult.Granted(issueActionTokenLocked(noteId, action))
            }
        }
    }

    /** Convenience overload copying [CharSequence] input to a temporary buffer cleared in `finally`. */
    suspend fun reauthenticateWithPin(
        noteId: UUID,
        action: ProtectedAction,
        pin: CharSequence,
        expectedEpoch: Long? = null
    ): ProtectedAccessResult {
        if (!pinVerifier.isValidPin(pin)) {
            return ProtectedAccessResult.Denied
        }
        val chars = CharArray(pin.length) { pin[it] }
        return try {
            reauthenticateWithPin(noteId = noteId, action = action, pin = chars, expectedEpoch = expectedEpoch)
        } finally {
            chars.fill('\u0000')
        }
    }

    /**
     * Re-authenticates the user after an authentic biometric prompt for ([noteId], [action]),
     * checking `biometricEnabled` and issuing a single-use [ProtectedActionToken] if still unlocked.
     */
    suspend fun reauthenticateWithBiometric(
        noteId: UUID,
        action: ProtectedAction,
        expectedEpoch: Long? = null
    ): ProtectedAccessResult {
        val epochAtStart = synchronized(stateLock) {
            if (status != SessionState.UNLOCKED) return ProtectedAccessResult.Denied
            if (expectedEpoch != null && sessionEpoch != expectedEpoch) {
                return ProtectedAccessResult.Denied
            }
            sessionEpoch
        }
        if (checkBiometricAllowedInVault() != VaultBiometricCheck.Allowed) {
            return ProtectedAccessResult.Denied
        }
        return synchronized(stateLock) {
            if (status != SessionState.UNLOCKED || sessionEpoch != epochAtStart) {
                ProtectedAccessResult.Denied
            } else {
                ProtectedAccessResult.Granted(issueActionTokenLocked(noteId, action))
            }
        }
    }

    /**
     * Atomically validates and consumes a single-use [ProtectedActionToken] for ([noteId], [expectedAction]).
     */
    fun consumeActionToken(
        token: ProtectedActionToken,
        noteId: UUID,
        expectedAction: ProtectedAction
    ): Boolean = synchronized(stateLock) {
        consumeActionTokenLocked(token, noteId, expectedAction)
    }

    /**
     * Atomically consumes a fresh [ProtectedAction.OPEN] token for [noteId] and issues a new
     * [ProtectedEditLease] bound to ([noteId], [editorId], [sessionEpoch]), revoking any prior
     * active editor lease.
     */
    fun consumeOpenTokenAndIssueLease(
        token: ProtectedActionToken,
        noteId: UUID,
        editorId: UUID = uuidGenerator()
    ): ProtectedEditLease? = synchronized(stateLock) {
        if (!consumeActionTokenLocked(token, noteId, ProtectedAction.OPEN)) {
            return null
        }
        activeEditLease?.revoked = true
        val lease = ProtectedEditLease(uuidGenerator())
        activeEditLease = EditLeaseEntry(
            handleId = lease.handleId,
            sessionEpoch = sessionEpoch,
            noteId = noteId,
            activeEditorId = editorId,
            revoked = false
        )
        lease
    }

    /**
     * Validates whether [lease] is currently active for ([noteId], optional [editorId]) in `UNLOCKED`.
     */
    fun isEditLeaseValid(
        lease: ProtectedEditLease,
        noteId: UUID,
        editorId: UUID? = null
    ): Boolean = synchronized(stateLock) {
        isEditLeaseValidLocked(lease, noteId, editorId)
    }

    fun revokeEditLease(lease: ProtectedEditLease) {
        synchronized(stateLock) {
            val current = activeEditLease ?: return
            if (current.handleId == lease.handleId) {
                current.revoked = true
                activeEditLease = null
            }
        }
    }

    fun revokeActiveEditLease() {
        synchronized(stateLock) {
            activeEditLease?.revoked = true
            activeEditLease = null
        }
    }

    fun revokeEditLeaseForNote(noteId: UUID) {
        synchronized(stateLock) {
            val current = activeEditLease ?: return
            if (current.noteId == noteId) {
                current.revoked = true
                activeEditLease = null
            }
        }
    }

    /**
     * Revokes the active [ProtectedEditLease] when navigating away from its note or closing the editor.
     */
    fun onActiveNoteChanged(noteId: UUID?) {
        synchronized(stateLock) {
            val current = activeEditLease ?: return
            if (noteId == null || current.noteId != noteId) {
                current.revoked = true
                activeEditLease = null
            }
        }
    }

    /**
     * Fast, synchronized pre-commit checkpoint for ordinary or unlocked metadata/create operations.
     * Returns the admitted `sessionEpoch` if `UNLOCKED` (and matching [expectedEpoch]), or `null`.
     */
    fun tryAdmitUnlockedCommit(expectedEpoch: Long? = null): Long? =
        synchronized(stateLock) {
            if (status == SessionState.UNLOCKED &&
                (expectedEpoch == null || sessionEpoch == expectedEpoch)
            ) {
                sessionEpoch
            } else {
                null
            }
        }

    /**
     * Fast, synchronized pre-commit checkpoint for protected body/attachment mutations requiring
     * a valid active [ProtectedEditLease]. Returns the admitted `sessionEpoch`, or `null`.
     */
    fun tryAdmitProtectedLeaseCommit(
        lease: ProtectedEditLease,
        noteId: UUID,
        editorId: UUID? = null
    ): Long? = synchronized(stateLock) {
        if (isEditLeaseValidLocked(lease, noteId, editorId)) sessionEpoch else null
    }

    /**
     * Transitions `UNLOCKED` into `LOCKING` (or `LOCKED` if [pendingSave] is null/stale) immediately
     * without blocking on I/O, revoking all action tokens and edit leases.
     *
     * Issues at most one [BackgroundSavePermit] bound to [pendingSave] and the current [sessionEpoch],
     * valid for up to [backgroundFlushTimeoutMs] (<= 1_500 ms). Subsequent calls while already
     * `LOCKING` never create a second permit and return `null`.
     */
    fun beginBackgroundLocking(pendingSave: PendingBodySave? = null): BackgroundSavePermit? =
        synchronized(stateLock) {
            lockGeneration++
            when (status) {
                SessionState.LOCKED -> null
                SessionState.LOCKING -> {
                    val existing = activeBackgroundPermit
                    if (existing != null && monotonicClock.elapsedMs() >= existing.expiresAtMs) {
                        finalizeLockingLocked()
                    }
                    null
                }
                SessionState.UNLOCKED -> {
                    revokeTokensAndLeaseLocked()
                    if (pendingSave == null || pendingSave.sessionEpoch != sessionEpoch) {
                        sessionEpoch++
                        status = SessionState.LOCKED
                        publishSnapshotLocked()
                        return null
                    }
                    val now = monotonicClock.elapsedMs()
                    val permit = BackgroundSavePermit(uuidGenerator())
                    activeBackgroundPermit = BackgroundPermitEntry(
                        handleId = permit.handleId,
                        sessionEpoch = sessionEpoch,
                        expiresAtMs = now + backgroundFlushTimeoutMs,
                        snapshot = pendingSave,
                        consumed = false,
                        revoked = false
                    )
                    status = SessionState.LOCKING
                    publishSnapshotLocked()
                    permit
                }
            }
        }

    /**
     * Non-consuming pre-check verifying that `LOCKING` is active and [permit] is still valid
     * for [snapshot] before running expensive encryption work prior to the Room commit checkpoint.
     */
    fun canAdmitBackgroundSave(
        snapshot: PendingBodySave,
        permit: BackgroundSavePermit
    ): Boolean = synchronized(stateLock) {
        isBackgroundPermitAdmissibleLocked(snapshot, permit)
    }

    /**
     * Synchronized commit checkpoint for [BackgroundBodySaver]: verifies `LOCKING`, [permit],
     * exact [snapshot] match, original [sessionEpoch], single-use consumption, and the 1_500 ms
     * deadline. Consumes the permit and releases the in-memory snapshot reference on admission.
     */
    fun tryConsumeBackgroundSavePermit(
        snapshot: PendingBodySave,
        permit: BackgroundSavePermit
    ): Boolean = synchronized(stateLock) {
        if (!isBackgroundPermitAdmissibleLocked(snapshot, permit)) {
            return false
        }
        val entry = activeBackgroundPermit ?: return false
        entry.consumed = true
        entry.clearSnapshot()
        true
    }

    private fun isBackgroundPermitAdmissibleLocked(
        snapshot: PendingBodySave,
        permit: BackgroundSavePermit
    ): Boolean {
        if (status != SessionState.LOCKING) {
            return false
        }
        val entry = activeBackgroundPermit ?: return false
        if (entry.handleId != permit.handleId || entry.revoked || entry.consumed) {
            return false
        }
        val now = monotonicClock.elapsedMs()
        if (now >= entry.expiresAtMs) {
            finalizeLockingLocked()
            return false
        }
        if (entry.sessionEpoch != sessionEpoch || snapshot.sessionEpoch != sessionEpoch) {
            return false
        }
        return entry.matchesSnapshot(snapshot)
    }

    /**
     * Finalizes `LOCKING` -> `LOCKED`, revoking any outstanding [BackgroundSavePermit],
     * releasing sensitive snapshot references, and incrementing [sessionEpoch].
     */
    fun completeBackgroundLocking(expectedEpoch: Long? = null) {
        synchronized(stateLock) {
            if (status != SessionState.LOCKING) return
            if (expectedEpoch != null && sessionEpoch != expectedEpoch) return
            finalizeLockingLocked()
        }
    }

    /**
     * Enters background locking immediately and, when a [pendingSave] permit is issued and
     * [backgroundBodySaver] is provided, executes a single bounded flush on [ioDispatcher]
     * within [backgroundFlushTimeoutMs] before finalizing `LOCKED`.
     */
    suspend fun lockOnBackground(
        pendingSave: PendingBodySave? = null,
        backgroundBodySaver: BackgroundBodySaver? = null
    ): BackgroundFlushResult {
        var capturedEpoch = 0L
        var alreadyLocking = false
        val permit = synchronized(stateLock) {
            alreadyLocking = status == SessionState.LOCKING
            val issued = beginBackgroundLocking(pendingSave)
            capturedEpoch = sessionEpoch
            issued
        }
        if (alreadyLocking) {
            return BackgroundFlushResult.AlreadyLocking
        }
        if (permit == null || pendingSave == null) {
            return BackgroundFlushResult.LockedImmediately
        }
        if (backgroundBodySaver == null) {
            completeBackgroundLocking(expectedEpoch = capturedEpoch)
            return BackgroundFlushResult.LockedImmediately
        }

        return try {
            withContext(ioDispatcher) {
                val result = withTimeoutOrNull(backgroundFlushTimeoutMs) {
                    backgroundBodySaver.flushLastPendingBody(pendingSave, permit)
                }
                if (result == null) {
                    BackgroundFlushResult.TimedOut
                } else {
                    BackgroundFlushResult.Completed(result)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BackgroundFlushResult.Completed(AppResult.Failure(AppFailure.INTERNAL_ERROR))
        } finally {
            completeBackgroundLocking(expectedEpoch = capturedEpoch)
        }
    }

    /**
     * Explicit lock or inactivity timeout: transitions directly to `LOCKED` without issuing
     * any [BackgroundSavePermit], revoking all tokens/leases/permits and incrementing [sessionEpoch].
     */
    fun lock() {
        synchronized(stateLock) {
            lockGeneration++
            revokeTokensAndLeaseLocked()
            activeBackgroundPermit?.clear()
            activeBackgroundPermit = null
            if (status != SessionState.LOCKED) {
                sessionEpoch++
                status = SessionState.LOCKED
                publishSnapshotLocked()
            }
        }
    }

    private fun completeUnlock(lockGenAtStart: Long): SessionUnlockResult =
        synchronized(stateLock) {
            if (lockGeneration != lockGenAtStart) {
                return SessionUnlockResult.CancelledByLock
            }
            if (status == SessionState.LOCKING) {
                finalizeLockingLocked()
            }
            status = SessionState.UNLOCKED
            publishSnapshotLocked()
            SessionUnlockResult.Unlocked(sessionEpoch)
        }

    private fun issueActionTokenLocked(
        noteId: UUID,
        action: ProtectedAction
    ): ProtectedActionToken {
        val now = monotonicClock.elapsedMs()
        pruneExpiredTokensLocked(now)
        val token = ProtectedActionToken(uuidGenerator())
        actionTokens[token.handleId] = ActionTokenEntry(
            handleId = token.handleId,
            sessionEpoch = sessionEpoch,
            noteId = noteId,
            action = action,
            expiresAtMs = now + actionTokenTtlMs,
            consumed = false
        )
        return token
    }

    private fun consumeActionTokenLocked(
        token: ProtectedActionToken,
        noteId: UUID,
        expectedAction: ProtectedAction
    ): Boolean {
        if (status != SessionState.UNLOCKED) {
            return false
        }
        val entry = actionTokens[token.handleId] ?: return false
        if (entry.consumed) {
            actionTokens.remove(token.handleId)
            return false
        }
        if (entry.sessionEpoch != sessionEpoch) {
            actionTokens.remove(token.handleId)
            return false
        }
        val now = monotonicClock.elapsedMs()
        if (now >= entry.expiresAtMs) {
            actionTokens.remove(token.handleId)
            return false
        }
        if (entry.noteId != noteId || entry.action != expectedAction) {
            return false
        }
        entry.consumed = true
        actionTokens.remove(token.handleId)
        return true
    }

    private fun isEditLeaseValidLocked(
        lease: ProtectedEditLease,
        noteId: UUID,
        editorId: UUID?
    ): Boolean {
        if (status != SessionState.UNLOCKED) return false
        val entry = activeEditLease ?: return false
        return !entry.revoked &&
            entry.handleId == lease.handleId &&
            entry.sessionEpoch == sessionEpoch &&
            entry.noteId == noteId &&
            (editorId == null || entry.activeEditorId == editorId)
    }

    private fun pruneExpiredTokensLocked(nowMs: Long) {
        val iterator = actionTokens.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.consumed || entry.sessionEpoch != sessionEpoch || nowMs >= entry.expiresAtMs) {
                iterator.remove()
            }
        }
    }

    private fun revokeTokensAndLeaseLocked() {
        actionTokens.values.forEach { it.consumed = true }
        actionTokens.clear()
        activeEditLease?.revoked = true
        activeEditLease = null
    }

    private fun finalizeLockingLocked() {
        revokeTokensAndLeaseLocked()
        activeBackgroundPermit?.clear()
        activeBackgroundPermit = null
        sessionEpoch++
        status = SessionState.LOCKED
        publishSnapshotLocked()
    }

    private fun publishSnapshotLocked() {
        _sessionSnapshot.value = SessionSnapshot(state = status, sessionEpoch = sessionEpoch)
    }

    private suspend fun verifyPinAgainstStoredVault(pin: CharArray): VaultPinCheck {
        if (!pinVerifier.isValidPin(pin)) return VaultPinCheck.InvalidFormat
        val tempPin = pin.copyOf()
        return try {
            withContext(ioDispatcher) {
                val stored = when (val read = vaultStateRepository.readState()) {
                    is VaultStorageResult.Err -> return@withContext VaultPinCheck.StorageError(read.error)
                    is VaultStorageResult.Ok -> read.value
                }
                val record = stored.pinVerifier
                if (stored.lifecycleStatus != VaultLifecycleStatus.READY ||
                    stored.hasInconsistentFields ||
                    record == null ||
                    !pinVerifier.isRecordValid(record)
                ) {
                    return@withContext VaultPinCheck.VaultNotReady
                }
                if (pinVerifier.verify(tempPin, record)) {
                    VaultPinCheck.Verified
                } else {
                    VaultPinCheck.WrongPin
                }
            }
        } finally {
            tempPin.fill('\u0000')
        }
    }

    private suspend fun checkBiometricAllowedInVault(): VaultBiometricCheck =
        withContext(ioDispatcher) {
            val stored = when (val read = vaultStateRepository.readState()) {
                is VaultStorageResult.Err -> return@withContext VaultBiometricCheck.StorageError(read.error)
                is VaultStorageResult.Ok -> read.value
            }
            val record = stored.pinVerifier
            if (stored.lifecycleStatus != VaultLifecycleStatus.READY ||
                stored.hasInconsistentFields ||
                record == null ||
                !pinVerifier.isRecordValid(record)
            ) {
                return@withContext VaultBiometricCheck.VaultNotReady
            }
            if (!stored.biometricEnabled) {
                VaultBiometricCheck.NotEnabled
            } else {
                VaultBiometricCheck.Allowed
            }
        }

    private class ActionTokenEntry(
        val handleId: UUID,
        val sessionEpoch: Long,
        val noteId: UUID,
        val action: ProtectedAction,
        val expiresAtMs: Long,
        var consumed: Boolean
    )

    private class EditLeaseEntry(
        val handleId: UUID,
        val sessionEpoch: Long,
        val noteId: UUID,
        val activeEditorId: UUID,
        var revoked: Boolean
    )

    private class BackgroundPermitEntry(
        val handleId: UUID,
        val sessionEpoch: Long,
        val expiresAtMs: Long,
        var snapshot: PendingBodySave?,
        var consumed: Boolean,
        var revoked: Boolean
    ) {
        fun matchesSnapshot(candidate: PendingBodySave): Boolean {
            val registered = snapshot ?: return false
            return registered.noteId == candidate.noteId &&
                registered.editorId == candidate.editorId &&
                registered.sessionEpoch == candidate.sessionEpoch &&
                registered.expectedRevision == candidate.expectedRevision &&
                registered.editorVersion == candidate.editorVersion &&
                registered.markdown == candidate.markdown &&
                registered.isProtected == candidate.isProtected
        }

        fun clearSnapshot() {
            snapshot = null
        }

        fun clear() {
            revoked = true
            snapshot = null
        }
    }

    private sealed interface VaultPinCheck {
        data object Verified : VaultPinCheck
        data object InvalidFormat : VaultPinCheck
        data object WrongPin : VaultPinCheck
        data object VaultNotReady : VaultPinCheck
        data class StorageError(val error: VaultStorageError) : VaultPinCheck
    }

    private sealed interface VaultBiometricCheck {
        data object Allowed : VaultBiometricCheck
        data object VaultNotReady : VaultBiometricCheck
        data object NotEnabled : VaultBiometricCheck
        data class StorageError(val error: VaultStorageError) : VaultBiometricCheck
    }

    companion object {
        const val MAX_ACTION_TOKEN_TTL_MS = 30_000L
        const val DEFAULT_ACTION_TOKEN_TTL_MS = 30_000L
        const val BACKGROUND_FLUSH_TIMEOUT_MS = 1_500L
    }
}
