package com.sfedu.securenotes.core.auth

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

private const val VAULT_STATE_DATASTORE_NAME = "secure_notes_vault_state"

private val Context.vaultStatePreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = VAULT_STATE_DATASTORE_NAME
)

internal fun Context.vaultStateDataStore(): DataStore<Preferences> =
    applicationContext.vaultStatePreferencesDataStore

enum class VaultLifecycleStatus {
    UNINITIALIZED,
    PROVISIONING,
    READY
}

/**
 * Persisted vault lifecycle and PIN metadata stored in private Preferences DataStore.
 *
 * Raw PIN values are never stored here; [toString] redacts verifier details.
 */
data class VaultStoredState(
    val schemaVersion: Int = VaultStateRepository.CURRENT_SCHEMA_VERSION,
    val lifecycleStatus: VaultLifecycleStatus = VaultLifecycleStatus.UNINITIALIZED,
    val pinVerifier: PinVerifierRecord? = null,
    val biometricEnabled: Boolean = false,
    val failedAttempts: Int = 0,
    val lockUntilEpochMs: Long = 0L,
    val hasInconsistentFields: Boolean = false
) {
    override fun toString(): String =
        "VaultStoredState(schemaVersion=$schemaVersion, lifecycleStatus=$lifecycleStatus, " +
            "hasPinVerifier=${pinVerifier != null}, biometricEnabled=$biometricEnabled, " +
            "failedAttempts=$failedAttempts, lockUntilEpochMs=$lockUntilEpochMs, " +
            "hasInconsistentFields=$hasInconsistentFields)"
}

enum class VaultStorageError {
    IO_ERROR,
    CORRUPTED_STATE,
    INVALID_STATE_TRANSITION,
    INVALID_INPUT
}

sealed interface VaultStorageResult<out T> {
    data class Ok<T>(val value: T) : VaultStorageResult<T>
    data class Err(val error: VaultStorageError) : VaultStorageResult<Nothing>
}

/**
 * Atomic repository over Jetpack Preferences [DataStore] storing vault lifecycle status,
 * PIN verifier parameters, biometric preference, schema version, and lockout counters.
 */
class VaultStateRepository(
    private val dataStore: DataStore<Preferences>
) {
    private val mutex = Mutex()

    /**
     * Observes persisted vault state, mapping storage or corruption errors to typed results.
     */
    fun observeState(): Flow<VaultStorageResult<VaultStoredState>> =
        dataStore.data
            .map { prefs -> decodePreferences(prefs) }
            .catch { throwable ->
                if (throwable is CancellationException) throw throwable
                if (throwable is Error) throw throwable
                emit(VaultStorageResult.Err(mapThrowableToError(throwable)))
            }

    /**
     * Reads the current snapshot of persisted vault state.
     */
    suspend fun readState(): VaultStorageResult<VaultStoredState> =
        executeStorageCall {
            val prefs = dataStore.data.first()
            decodePreferences(prefs)
        }

    /**
     * Atomically writes [VaultLifecycleStatus.PROVISIONING], [verifier] metadata,
     * `biometricEnabled = false`, and reset lockout fields in a single DataStore edit.
     *
     * Refuses to overwrite an already [VaultLifecycleStatus.READY] vault or unsupported schema.
     */
    suspend fun beginProvisioning(verifier: PinVerifierRecord): VaultStorageResult<VaultStoredState> {
        if (verifier.algorithm.isBlank() ||
            verifier.iterations <= 0 ||
            verifier.saltBase64.isBlank() ||
            verifier.verifierBase64.isBlank()
        ) {
            return VaultStorageResult.Err(VaultStorageError.INVALID_INPUT)
        }

        return mutex.withLock {
            editSafely { prefs ->
                val current = decodePreferences(prefs)
                when (current) {
                    is VaultStorageResult.Err -> throw StorageAbortException(current.error)
                    is VaultStorageResult.Ok -> {
                        if (current.value.lifecycleStatus == VaultLifecycleStatus.READY) {
                            throw StorageAbortException(VaultStorageError.INVALID_STATE_TRANSITION)
                        }
                    }
                }

                prefs[KEY_SCHEMA_VERSION] = CURRENT_SCHEMA_VERSION
                prefs[KEY_LIFECYCLE_STATUS] = VaultLifecycleStatus.PROVISIONING.name
                prefs[KEY_PIN_ALGORITHM] = verifier.algorithm
                prefs[KEY_PIN_ITERATIONS] = verifier.iterations
                prefs[KEY_PIN_SALT] = verifier.saltBase64
                prefs[KEY_PIN_VERIFIER] = verifier.verifierBase64
                prefs[KEY_BIOMETRIC_ENABLED] = false
                prefs[KEY_FAILED_ATTEMPTS] = 0
                prefs[KEY_LOCK_UNTIL_MS] = 0L
            }
        }
    }

    /**
     * Atomically transitions vault state from [VaultLifecycleStatus.PROVISIONING] to
     * [VaultLifecycleStatus.READY] while preserving the stored PIN verifier.
     */
    suspend fun markReady(): VaultStorageResult<VaultStoredState> =
        mutex.withLock {
            editSafely { prefs ->
                val current = decodePreferences(prefs)
                when (current) {
                    is VaultStorageResult.Err -> throw StorageAbortException(current.error)
                    is VaultStorageResult.Ok -> {
                        val state = current.value
                        if (state.lifecycleStatus != VaultLifecycleStatus.PROVISIONING ||
                            state.pinVerifier == null ||
                            state.hasInconsistentFields
                        ) {
                            throw StorageAbortException(VaultStorageError.INVALID_STATE_TRANSITION)
                        }
                    }
                }

                prefs[KEY_SCHEMA_VERSION] = CURRENT_SCHEMA_VERSION
                prefs[KEY_LIFECYCLE_STATUS] = VaultLifecycleStatus.READY.name
                if (prefs[KEY_BIOMETRIC_ENABLED] == null) {
                    prefs[KEY_BIOMETRIC_ENABLED] = false
                }
                prefs[KEY_FAILED_ATTEMPTS] = 0
                prefs[KEY_LOCK_UNTIL_MS] = 0L
            }
        }

    /**
     * Updates the user preference for biometric unlock when the vault is [VaultLifecycleStatus.READY].
     */
    suspend fun setBiometricEnabled(enabled: Boolean): VaultStorageResult<VaultStoredState> =
        mutex.withLock {
            editSafely { prefs ->
                val current = decodePreferences(prefs)
                when (current) {
                    is VaultStorageResult.Err -> throw StorageAbortException(current.error)
                    is VaultStorageResult.Ok -> {
                        if (current.value.lifecycleStatus != VaultLifecycleStatus.READY) {
                            throw StorageAbortException(VaultStorageError.INVALID_STATE_TRANSITION)
                        }
                    }
                }
                prefs[KEY_BIOMETRIC_ENABLED] = enabled
            }
        }

    /**
     * Atomically persists [failedAttempts] and [lockUntilEpochMs] for PIN attempt rate limiting (SN-33).
     */
    suspend fun updateLockoutState(
        failedAttempts: Int,
        lockUntilEpochMs: Long
    ): VaultStorageResult<VaultStoredState> {
        if (failedAttempts < 0 || lockUntilEpochMs < 0L) {
            return VaultStorageResult.Err(VaultStorageError.INVALID_INPUT)
        }

        return mutex.withLock {
            editSafely { prefs ->
                val current = decodePreferences(prefs)
                when (current) {
                    is VaultStorageResult.Err -> throw StorageAbortException(current.error)
                    is VaultStorageResult.Ok -> {
                        if (current.value.lifecycleStatus != VaultLifecycleStatus.READY) {
                            throw StorageAbortException(VaultStorageError.INVALID_STATE_TRANSITION)
                        }
                    }
                }
                prefs[KEY_FAILED_ATTEMPTS] = failedAttempts
                prefs[KEY_LOCK_UNTIL_MS] = lockUntilEpochMs
            }
        }
    }

    private suspend fun editSafely(
        transform: (MutablePreferences) -> Unit
    ): VaultStorageResult<VaultStoredState> =
        executeStorageCall {
            val updated = dataStore.edit { prefs ->
                transform(prefs)
            }
            decodePreferences(updated)
        }

    private suspend fun <T> executeStorageCall(
        block: suspend () -> VaultStorageResult<T>
    ): VaultStorageResult<T> =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageAbortException) {
            VaultStorageResult.Err(e.error)
        } catch (e: Exception) {
            VaultStorageResult.Err(mapThrowableToError(e))
        }

    private fun decodePreferences(prefs: Preferences): VaultStorageResult<VaultStoredState> {
        val rawVersion = prefs[KEY_SCHEMA_VERSION]
        if (rawVersion != null && rawVersion != CURRENT_SCHEMA_VERSION) {
            return VaultStorageResult.Err(VaultStorageError.CORRUPTED_STATE)
        }

        val rawStatus = prefs[KEY_LIFECYCLE_STATUS]
        val status = if (rawStatus == null) {
            VaultLifecycleStatus.UNINITIALIZED
        } else {
            VaultLifecycleStatus.entries.firstOrNull { it.name == rawStatus }
                ?: return VaultStorageResult.Err(VaultStorageError.CORRUPTED_STATE)
        }

        val algorithm = prefs[KEY_PIN_ALGORITHM]
        val iterations = prefs[KEY_PIN_ITERATIONS]
        val salt = prefs[KEY_PIN_SALT]
        val verifier = prefs[KEY_PIN_VERIFIER]

        val verifierFields = listOf<Any?>(algorithm, iterations, salt, verifier)
        val hasAnyVerifierField = verifierFields.any { it != null }
        val hasAllVerifierFields = verifierFields.all { it != null }

        val pinRecord = if (hasAllVerifierFields) {
            PinVerifierRecord(
                algorithm = algorithm!!,
                iterations = iterations!!,
                saltBase64 = salt!!,
                verifierBase64 = verifier!!
            )
        } else {
            null
        }

        val biometricEnabled = prefs[KEY_BIOMETRIC_ENABLED] ?: false
        val failedAttempts = prefs[KEY_FAILED_ATTEMPTS] ?: 0
        val lockUntilEpochMs = prefs[KEY_LOCK_UNTIL_MS] ?: 0L

        val hasInconsistentFields = when (status) {
            VaultLifecycleStatus.UNINITIALIZED ->
                hasAnyVerifierField ||
                    prefs[KEY_BIOMETRIC_ENABLED] != null ||
                    failedAttempts != 0 ||
                    lockUntilEpochMs != 0L
            VaultLifecycleStatus.PROVISIONING,
            VaultLifecycleStatus.READY ->
                (hasAnyVerifierField && !hasAllVerifierFields) ||
                    failedAttempts < 0 ||
                    lockUntilEpochMs < 0L
        }

        return VaultStorageResult.Ok(
            VaultStoredState(
                schemaVersion = rawVersion ?: CURRENT_SCHEMA_VERSION,
                lifecycleStatus = status,
                pinVerifier = pinRecord,
                biometricEnabled = biometricEnabled,
                failedAttempts = failedAttempts.coerceAtLeast(0),
                lockUntilEpochMs = lockUntilEpochMs.coerceAtLeast(0L),
                hasInconsistentFields = hasInconsistentFields
            )
        )
    }

    private fun mapThrowableToError(throwable: Throwable): VaultStorageError =
        when (throwable) {
            is CorruptionException -> VaultStorageError.CORRUPTED_STATE
            is IOException -> VaultStorageError.IO_ERROR
            else -> VaultStorageError.IO_ERROR
        }

    private class StorageAbortException(val error: VaultStorageError) : RuntimeException()

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        internal val KEY_SCHEMA_VERSION = intPreferencesKey("vault_schema_version")
        internal val KEY_LIFECYCLE_STATUS = stringPreferencesKey("vault_lifecycle_status")
        internal val KEY_PIN_ALGORITHM = stringPreferencesKey("pin_kdf_algorithm")
        internal val KEY_PIN_ITERATIONS = intPreferencesKey("pin_kdf_iterations")
        internal val KEY_PIN_SALT = stringPreferencesKey("pin_salt")
        internal val KEY_PIN_VERIFIER = stringPreferencesKey("pin_verifier")
        internal val KEY_BIOMETRIC_ENABLED = booleanPreferencesKey("biometric_enabled")
        internal val KEY_FAILED_ATTEMPTS = intPreferencesKey("failed_attempts")
        internal val KEY_LOCK_UNTIL_MS = longPreferencesKey("lock_until_ms")
    }
}
