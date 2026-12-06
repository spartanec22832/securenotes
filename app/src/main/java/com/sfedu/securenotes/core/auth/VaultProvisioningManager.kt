package com.sfedu.securenotes.core.auth

import android.database.SQLException
import android.database.sqlite.SQLiteException
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.crypto.api.KeyState
import com.sfedu.securenotes.data.local.CategoryDao
import com.sfedu.securenotes.data.local.NoteDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Summary of existing user records in Room used to distinguish a genuinely fresh install
 * from a device that already holds notes or categories.
 */
data class VaultDataPresence(
    val hasAnyNotes: Boolean,
    val hasProtectedNotes: Boolean,
    val hasAnyCategories: Boolean
) {
    val hasAnyUserData: Boolean
        get() = hasAnyNotes || hasAnyCategories
}

/**
 * Inspects Room database presence for vault lifecycle state diagnostics.
 */
fun interface VaultDataInspector {
    suspend fun inspect(): VaultDataPresence
}

internal class RoomVaultDataInspector(
    private val noteDao: NoteDao,
    private val categoryDao: CategoryDao
) : VaultDataInspector {
    override suspend fun inspect(): VaultDataPresence {
        val notes = noteDao.getAllMetadata()
        val categories = categoryDao.getAll()
        return VaultDataPresence(
            hasAnyNotes = notes.isNotEmpty(),
            hasProtectedNotes = notes.any { it.isProtected },
            hasAnyCategories = categories.isNotEmpty()
        )
    }
}

enum class RecoveryReason {
    /** PROVISIONING was persisted before crash/interrupt, and the Keystore key was not created yet. */
    PROVISIONING_INTERRUPTED_KEY_MISSING,

    /** PROVISIONING was persisted without a valid verifier record. */
    PROVISIONING_INCOMPLETE_NO_VERIFIER,

    /** Vault marker is UNINITIALIZED, but user data already exists in Room. */
    DATA_EXISTS_WITHOUT_VAULT_STATE,

    /** Vault marker is UNINITIALIZED, but the master key already exists in Android Keystore. */
    KEY_EXISTS_WITHOUT_VAULT_STATE,

    /** Vault is still in PROVISIONING, yet Room already contains user data. */
    INCONSISTENT_EXISTING_DATA
}

enum class VaultStartupError {
    CORRUPTED_VAULT_STATE,
    MISSING_OR_INVALID_VERIFIER,
    STORAGE_FAILURE,
    DATABASE_FAILURE,
    KEY_UNAVAILABLE,
    KEY_INSPECTION_FAILED
}

sealed interface VaultStartupState {
    /** Clean install: DataStore is UNINITIALIZED, Room is empty, and Keystore key is missing. */
    data object Uninitialized : VaultStartupState

    /**
     * Setup was interrupted after durable PROVISIONING and Keystore key creation,
     * with no user data yet. Requires PIN confirmation to complete transition to READY
     * without regenerating the existing key.
     */
    data class ProvisioningKeyExists(val keyState: KeyState) : VaultStartupState

    /** Vault is READY and locked; PIN (or enabled biometrics in SN-31) is required to unlock. */
    data class ReadyLocked(
        val keyState: KeyState,
        val biometricEnabled: Boolean
    ) : VaultStartupState

    /**
     * Vault is READY with a valid PIN verifier, but Keystore key is missing (KEY_MISSING).
     * Ordinary notes remain accessible after PIN verification; protected notes stay unavailable
     * and no replacement key is generated.
     */
    data class Degraded(val biometricEnabled: Boolean) : VaultStartupState

    /**
     * Startup detected an incomplete provisioning or storage/key mismatch prior to READY.
     * No silent auto-reset or key regeneration is performed.
     */
    data class RecoveryRequired(val reason: RecoveryReason) : VaultStartupState

    /**
     * Startup detected corrupted DataStore, missing/invalid verifier in READY, or transient
     * storage/Keystore failure. No replacement key is created and no data is deleted.
     */
    data class Error(val reason: VaultStartupError) : VaultStartupState
}

sealed interface VaultSetupResult {
    data class Success(val state: VaultStartupState.ReadyLocked) : VaultSetupResult
    data object InvalidPinFormat : VaultSetupResult
    data object PinMismatch : VaultSetupResult
    data class NotAllowedInState(val currentState: VaultStartupState) : VaultSetupResult
    data class KeyProvisioningFailed(val error: CryptoError) : VaultSetupResult
    data class StorageFailed(val error: VaultStorageError) : VaultSetupResult
}

sealed interface VaultCompletionResult {
    data class Success(val state: VaultStartupState.ReadyLocked) : VaultCompletionResult
    data object InvalidPinFormat : VaultCompletionResult
    data object WrongPin : VaultCompletionResult
    data class NotAllowedInState(val currentState: VaultStartupState) : VaultCompletionResult
    data class KeyInspectionFailed(val error: CryptoError) : VaultCompletionResult
    data class StorageFailed(val error: VaultStorageError) : VaultCompletionResult
}

sealed interface PinVerificationResult {
    data class Verified(val vaultState: VaultStartupState) : PinVerificationResult
    data object InvalidPinFormat : PinVerificationResult
    data object WrongPin : PinVerificationResult
    data class NotAllowedInState(val currentState: VaultStartupState) : PinVerificationResult
}

/**
 * Coordinates startup diagnostics, first-launch vault provisioning, crash recovery,
 * and PIN verification across [VaultStateRepository], Room data presence, and [KeyAdministration].
 */
class VaultProvisioningManager(
    private val stateRepository: VaultStateRepository,
    private val pinVerifier: PinVerifier,
    private val dataInspector: VaultDataInspector,
    private val keyAdministration: KeyAdministration,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        stateRepository: VaultStateRepository,
        pinVerifier: PinVerifier,
        noteDao: NoteDao,
        categoryDao: CategoryDao,
        keyAdministration: KeyAdministration,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        stateRepository = stateRepository,
        pinVerifier = pinVerifier,
        dataInspector = RoomVaultDataInspector(noteDao, categoryDao),
        keyAdministration = keyAdministration,
        ioDispatcher = ioDispatcher
    )

    private val mutex = Mutex()

    /**
     * Inspects DataStore state, Room data presence, and [KeyAdministration.inspectExisting]
     * without ever creating or regenerating a Keystore key.
     */
    suspend fun resolveStartupState(): VaultStartupState =
        withContext(ioDispatcher) {
            mutex.withLock {
                resolveStartupStateInternal().startupState
            }
        }

    /**
     * Performs initial vault provisioning for a strictly [VaultStartupState.Uninitialized] vault:
     * validates PIN format & confirmation, writes PROVISIONING + verifier atomically,
     * invokes [KeyAdministration.initializeNewVault], verifies [KeyAdministration.inspectExisting],
     * and atomically transitions to READY.
     */
    suspend fun setupNewVault(pin: CharArray, confirmPin: CharArray): VaultSetupResult =
        withContext(ioDispatcher) {
            if (!pinVerifier.isValidPin(pin) || !pinVerifier.isValidPin(confirmPin)) {
                return@withContext VaultSetupResult.InvalidPinFormat
            }
            if (!PinVerifier.constantTimeEquals(pin, confirmPin)) {
                return@withContext VaultSetupResult.PinMismatch
            }

            mutex.withLock {
                val diagnosis = resolveStartupStateInternal()
                if (diagnosis.startupState != VaultStartupState.Uninitialized) {
                    return@withLock VaultSetupResult.NotAllowedInState(diagnosis.startupState)
                }
                executeProvisioning(pin)
            }
        }

    /** Convenience overload copying [CharSequence] inputs to temporary buffers cleared in `finally`. */
    suspend fun setupNewVault(pin: CharSequence, confirmPin: CharSequence): VaultSetupResult {
        if (!pinVerifier.isValidPin(pin) || !pinVerifier.isValidPin(confirmPin)) {
            return VaultSetupResult.InvalidPinFormat
        }
        val pinChars = CharArray(pin.length) { pin[it] }
        val confirmChars = CharArray(confirmPin.length) { confirmPin[it] }
        return try {
            setupNewVault(pinChars, confirmChars)
        } finally {
            pinChars.fill('\u0000')
            confirmChars.fill('\u0000')
        }
    }

    /**
     * Explicitly retries setup from [VaultStartupState.RecoveryRequired] when provisioning was
     * interrupted after writing PROVISIONING but before Keystore key creation (`KEY_MISSING`),
     * and Room still has no user data.
     */
    suspend fun retryInterruptedProvisioning(
        pin: CharArray,
        confirmPin: CharArray
    ): VaultSetupResult =
        withContext(ioDispatcher) {
            if (!pinVerifier.isValidPin(pin) || !pinVerifier.isValidPin(confirmPin)) {
                return@withContext VaultSetupResult.InvalidPinFormat
            }
            if (!PinVerifier.constantTimeEquals(pin, confirmPin)) {
                return@withContext VaultSetupResult.PinMismatch
            }

            mutex.withLock {
                val diagnosis = resolveStartupStateInternal()
                val expectedRecovery = VaultStartupState.RecoveryRequired(
                    RecoveryReason.PROVISIONING_INTERRUPTED_KEY_MISSING
                )
                if (diagnosis.startupState != expectedRecovery) {
                    return@withLock VaultSetupResult.NotAllowedInState(diagnosis.startupState)
                }
                executeProvisioning(pin)
            }
        }

    /** Convenience overload copying [CharSequence] inputs to temporary buffers cleared in `finally`. */
    suspend fun retryInterruptedProvisioning(
        pin: CharSequence,
        confirmPin: CharSequence
    ): VaultSetupResult {
        if (!pinVerifier.isValidPin(pin) || !pinVerifier.isValidPin(confirmPin)) {
            return VaultSetupResult.InvalidPinFormat
        }
        val pinChars = CharArray(pin.length) { pin[it] }
        val confirmChars = CharArray(confirmPin.length) { confirmPin[it] }
        return try {
            retryInterruptedProvisioning(pinChars, confirmChars)
        } finally {
            pinChars.fill('\u0000')
            confirmChars.fill('\u0000')
        }
    }

    /**
     * Completes an interrupted provisioning flow when `PROVISIONING` and the Keystore key both
     * exist (`ProvisioningKeyExists`) by verifying [pin] against the stored verifier and
     * transitioning atomically to `READY` without replacing the key.
     */
    suspend fun completeProvisioningWithExistingKey(pin: CharArray): VaultCompletionResult =
        withContext(ioDispatcher) {
            if (!pinVerifier.isValidPin(pin)) {
                return@withContext VaultCompletionResult.InvalidPinFormat
            }

            mutex.withLock {
                val diagnosis = resolveStartupStateInternal()
                if (diagnosis.startupState !is VaultStartupState.ProvisioningKeyExists) {
                    return@withLock VaultCompletionResult.NotAllowedInState(diagnosis.startupState)
                }
                val storedRecord = diagnosis.storedState?.pinVerifier
                    ?: return@withLock VaultCompletionResult.NotAllowedInState(diagnosis.startupState)

                if (!pinVerifier.verify(pin, storedRecord)) {
                    return@withLock VaultCompletionResult.WrongPin
                }

                val keyState = when (val inspected = keyAdministration.inspectExisting()) {
                    is CryptoResult.Ok -> inspected.value
                    is CryptoResult.Err ->
                        return@withLock VaultCompletionResult.KeyInspectionFailed(inspected.code)
                }

                when (val readyResult = stateRepository.markReady()) {
                    is VaultStorageResult.Err ->
                        VaultCompletionResult.StorageFailed(readyResult.error)
                    is VaultStorageResult.Ok ->
                        VaultCompletionResult.Success(
                            VaultStartupState.ReadyLocked(
                                keyState = keyState,
                                biometricEnabled = readyResult.value.biometricEnabled
                            )
                        )
                }
            }
        }

    /** Convenience overload copying [CharSequence] input to a temporary buffer cleared in `finally`. */
    suspend fun completeProvisioningWithExistingKey(pin: CharSequence): VaultCompletionResult {
        if (!pinVerifier.isValidPin(pin)) {
            return VaultCompletionResult.InvalidPinFormat
        }
        val chars = CharArray(pin.length) { pin[it] }
        return try {
            completeProvisioningWithExistingKey(chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    /**
     * Verifies [pin] against the persisted verifier for [VaultStartupState.ReadyLocked] and
     * [VaultStartupState.Degraded] states without calling [KeyAdministration.initializeNewVault].
     */
    suspend fun verifyPin(pin: CharArray): PinVerificationResult =
        withContext(ioDispatcher) {
            if (!pinVerifier.isValidPin(pin)) {
                return@withContext PinVerificationResult.InvalidPinFormat
            }

            mutex.withLock {
                val diagnosis = resolveStartupStateInternal()
                val startupState = diagnosis.startupState
                if (startupState !is VaultStartupState.ReadyLocked &&
                    startupState !is VaultStartupState.Degraded
                ) {
                    return@withLock PinVerificationResult.NotAllowedInState(startupState)
                }

                val record = diagnosis.storedState?.pinVerifier
                    ?: return@withLock PinVerificationResult.NotAllowedInState(startupState)

                if (pinVerifier.verify(pin, record)) {
                    PinVerificationResult.Verified(startupState)
                } else {
                    PinVerificationResult.WrongPin
                }
            }
        }

    /** Convenience overload copying [CharSequence] input to a temporary buffer cleared in `finally`. */
    suspend fun verifyPin(pin: CharSequence): PinVerificationResult {
        if (!pinVerifier.isValidPin(pin)) {
            return PinVerificationResult.InvalidPinFormat
        }
        val chars = CharArray(pin.length) { pin[it] }
        return try {
            verifyPin(chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    private suspend fun executeProvisioning(pin: CharArray): VaultSetupResult {
        val verifierRecord = pinVerifier.createVerifier(pin)
        when (val beginResult = stateRepository.beginProvisioning(verifierRecord)) {
            is VaultStorageResult.Err -> return VaultSetupResult.StorageFailed(beginResult.error)
            is VaultStorageResult.Ok -> Unit
        }

        when (val initResult = keyAdministration.initializeNewVault()) {
            is CryptoResult.Err -> return VaultSetupResult.KeyProvisioningFailed(initResult.code)
            is CryptoResult.Ok -> Unit
        }

        val verifiedKeyState = when (val inspectResult = keyAdministration.inspectExisting()) {
            is CryptoResult.Err -> return VaultSetupResult.KeyProvisioningFailed(inspectResult.code)
            is CryptoResult.Ok -> inspectResult.value
        }

        return when (val readyResult = stateRepository.markReady()) {
            is VaultStorageResult.Err -> VaultSetupResult.StorageFailed(readyResult.error)
            is VaultStorageResult.Ok -> VaultSetupResult.Success(
                VaultStartupState.ReadyLocked(
                    keyState = verifiedKeyState,
                    biometricEnabled = readyResult.value.biometricEnabled
                )
            )
        }
    }

    private suspend fun resolveStartupStateInternal(): StartupDiagnosis {
        val storedState = when (val readResult = stateRepository.readState()) {
            is VaultStorageResult.Err -> {
                val error = when (readResult.error) {
                    VaultStorageError.CORRUPTED_STATE -> VaultStartupError.CORRUPTED_VAULT_STATE
                    VaultStorageError.IO_ERROR,
                    VaultStorageError.INVALID_STATE_TRANSITION,
                    VaultStorageError.INVALID_INPUT -> VaultStartupError.STORAGE_FAILURE
                }
                return StartupDiagnosis(VaultStartupState.Error(error), null)
            }
            is VaultStorageResult.Ok -> readResult.value
        }

        val dataPresence = try {
            dataInspector.inspect()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SQLiteException) {
            return StartupDiagnosis(VaultStartupState.Error(VaultStartupError.DATABASE_FAILURE), storedState)
        } catch (_: SQLException) {
            return StartupDiagnosis(VaultStartupState.Error(VaultStartupError.DATABASE_FAILURE), storedState)
        } catch (_: IOException) {
            return StartupDiagnosis(VaultStartupState.Error(VaultStartupError.DATABASE_FAILURE), storedState)
        } catch (_: Exception) {
            return StartupDiagnosis(VaultStartupState.Error(VaultStartupError.DATABASE_FAILURE), storedState)
        }

        val keyResult = keyAdministration.inspectExisting()

        val startupState = when (storedState.lifecycleStatus) {
            VaultLifecycleStatus.UNINITIALIZED ->
                resolveUninitialized(storedState, dataPresence, keyResult)
            VaultLifecycleStatus.PROVISIONING ->
                resolveProvisioning(storedState, dataPresence, keyResult)
            VaultLifecycleStatus.READY ->
                resolveReady(storedState, keyResult)
        }

        return StartupDiagnosis(startupState, storedState)
    }

    private fun resolveUninitialized(
        storedState: VaultStoredState,
        dataPresence: VaultDataPresence,
        keyResult: CryptoResult<KeyState>
    ): VaultStartupState {
        if (storedState.hasInconsistentFields) {
            return VaultStartupState.Error(VaultStartupError.CORRUPTED_VAULT_STATE)
        }
        if (dataPresence.hasAnyUserData) {
            return VaultStartupState.RecoveryRequired(RecoveryReason.DATA_EXISTS_WITHOUT_VAULT_STATE)
        }
        return when (keyResult) {
            is CryptoResult.Ok ->
                VaultStartupState.RecoveryRequired(RecoveryReason.KEY_EXISTS_WITHOUT_VAULT_STATE)
            is CryptoResult.Err -> when (keyResult.code) {
                CryptoError.KEY_MISSING -> VaultStartupState.Uninitialized
                CryptoError.KEY_UNAVAILABLE ->
                    VaultStartupState.Error(VaultStartupError.KEY_UNAVAILABLE)
                else -> VaultStartupState.Error(VaultStartupError.KEY_INSPECTION_FAILED)
            }
        }
    }

    private fun resolveProvisioning(
        storedState: VaultStoredState,
        dataPresence: VaultDataPresence,
        keyResult: CryptoResult<KeyState>
    ): VaultStartupState {
        val verifier = storedState.pinVerifier
        if (storedState.hasInconsistentFields ||
            verifier == null ||
            !pinVerifier.isRecordValid(verifier)
        ) {
            val reason = if (dataPresence.hasAnyUserData) {
                RecoveryReason.INCONSISTENT_EXISTING_DATA
            } else {
                RecoveryReason.PROVISIONING_INCOMPLETE_NO_VERIFIER
            }
            return VaultStartupState.RecoveryRequired(reason)
        }

        if (dataPresence.hasAnyUserData) {
            return VaultStartupState.RecoveryRequired(RecoveryReason.INCONSISTENT_EXISTING_DATA)
        }

        return when (keyResult) {
            is CryptoResult.Ok -> VaultStartupState.ProvisioningKeyExists(keyResult.value)
            is CryptoResult.Err -> when (keyResult.code) {
                CryptoError.KEY_MISSING ->
                    VaultStartupState.RecoveryRequired(
                        RecoveryReason.PROVISIONING_INTERRUPTED_KEY_MISSING
                    )
                CryptoError.KEY_UNAVAILABLE ->
                    VaultStartupState.Error(VaultStartupError.KEY_UNAVAILABLE)
                else -> VaultStartupState.Error(VaultStartupError.KEY_INSPECTION_FAILED)
            }
        }
    }

    private fun resolveReady(
        storedState: VaultStoredState,
        keyResult: CryptoResult<KeyState>
    ): VaultStartupState {
        val verifier = storedState.pinVerifier
        if (storedState.hasInconsistentFields ||
            verifier == null ||
            !pinVerifier.isRecordValid(verifier)
        ) {
            return VaultStartupState.Error(VaultStartupError.MISSING_OR_INVALID_VERIFIER)
        }

        return when (keyResult) {
            is CryptoResult.Ok ->
                VaultStartupState.ReadyLocked(
                    keyState = keyResult.value,
                    biometricEnabled = storedState.biometricEnabled
                )
            is CryptoResult.Err -> when (keyResult.code) {
                CryptoError.KEY_MISSING ->
                    VaultStartupState.Degraded(biometricEnabled = storedState.biometricEnabled)
                CryptoError.KEY_UNAVAILABLE ->
                    VaultStartupState.Error(VaultStartupError.KEY_UNAVAILABLE)
                else -> VaultStartupState.Error(VaultStartupError.KEY_INSPECTION_FAILED)
            }
        }
    }

    private data class StartupDiagnosis(
        val startupState: VaultStartupState,
        val storedState: VaultStoredState?
    )
}
