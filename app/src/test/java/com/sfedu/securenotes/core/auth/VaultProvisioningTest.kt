package com.sfedu.securenotes.core.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.crypto.api.KeyState
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VaultProvisioningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<Job>()

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    private fun createDataStore(fileName: String = "vault_test.preferences_pb"): Pair<DataStore<Preferences>, File> {
        val file = File(tempFolder.root, fileName)
        val job = SupervisorJob()
        activeJobs += job
        val scope = CoroutineScope(Dispatchers.IO + job)
        val ds = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        return ds to file
    }

    private fun createManager(
        dataStore: DataStore<Preferences>,
        keyAdmin: FakeKeyAdministration,
        dataPresence: () -> VaultDataPresence = { VaultDataPresence(false, false, false) }
    ): Pair<VaultProvisioningManager, VaultStateRepository> {
        val repo = VaultStateRepository(dataStore)
        val verifier = PinVerifier(iterations = 1_000)
        val manager = VaultProvisioningManager(
            stateRepository = repo,
            pinVerifier = verifier,
            dataInspector = VaultDataInspector { dataPresence() },
            keyAdministration = keyAdmin,
            ioDispatcher = Dispatchers.IO
        )
        return manager to repo
    }

    @Test
    fun fullFirstLaunchProvisioningWritesProvisioningBeforeKeyInitThenTransitionsToReady() = runBlocking {
        val (ds, _) = createDataStore()
        val keyAdmin = FakeKeyAdministration()
        lateinit var repoRef: VaultStateRepository

        val events = mutableListOf<String>()
        keyAdmin.onInitialize = {
            val stateDuringInit = runBlocking { (repoRef.readState() as VaultStorageResult.Ok).value }
            events += "initialize:${stateDuringInit.lifecycleStatus}:${stateDuringInit.pinVerifier != null}"
        }
        keyAdmin.onInspect = {
            events += "inspect"
        }

        val (manager, repo) = createManager(ds, keyAdmin)
        repoRef = repo

        assertEquals(VaultStartupState.Uninitialized, manager.resolveStartupState())
        assertEquals(0, keyAdmin.initializeCalls)
        assertEquals(1, keyAdmin.inspectCalls)

        val setupResult = manager.setupNewVault("135790", "135790")
        assertTrue(setupResult is VaultSetupResult.Success)
        val readyState = (setupResult as VaultSetupResult.Success).state
        assertEquals(KeyState(1, ProtectionLevel.TRUSTED_ENVIRONMENT), readyState.keyState)
        assertFalse(readyState.biometricEnabled)

        // Verify PROVISIONING + verifier was durable BEFORE initializeNewVault(), followed by inspectExisting()
        assertEquals(listOf("inspect", "inspect", "initialize:PROVISIONING:true", "inspect"), events)
        assertEquals(1, keyAdmin.initializeCalls)

        val persisted = (repo.readState() as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.READY, persisted.lifecycleStatus)
        assertFalse(persisted.biometricEnabled)

        // Next startup enters ReadyLocked without ever calling initializeNewVault()
        assertEquals(readyState, manager.resolveStartupState())
        assertEquals(1, keyAdmin.initializeCalls)

        // Correct & wrong PIN checks work in ReadyLocked
        assertEquals(
            PinVerificationResult.Verified(readyState),
            manager.verifyPin("135790")
        )
        assertEquals(
            PinVerificationResult.WrongPin,
            manager.verifyPin("135791")
        )
        assertEquals(
            PinVerificationResult.InvalidPinFormat,
            manager.verifyPin("12345")
        )
        assertEquals(1, keyAdmin.initializeCalls)
    }

    @Test
    fun setupRejectsInvalidFormatAndMismatchedPinBeforeTouchingStorageOrKeystore() = runBlocking {
        val (ds, _) = createDataStore()
        val keyAdmin = FakeKeyAdministration()
        val (manager, repo) = createManager(ds, keyAdmin)

        assertEquals(VaultSetupResult.InvalidPinFormat, manager.setupNewVault("12345", "12345"))
        assertEquals(VaultSetupResult.InvalidPinFormat, manager.setupNewVault("1234567", "1234567"))
        assertEquals(VaultSetupResult.InvalidPinFormat, manager.setupNewVault("12a456", "12a456"))
        assertEquals(VaultSetupResult.InvalidPinFormat, manager.setupNewVault("", ""))
        assertEquals(VaultSetupResult.InvalidPinFormat, manager.setupNewVault(" 23456", " 23456"))
        assertEquals(VaultSetupResult.PinMismatch, manager.setupNewVault("123456", "654321"))

        assertEquals(0, keyAdmin.initializeCalls)
        val stored = (repo.readState() as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.UNINITIALIZED, stored.lifecycleStatus)
        assertEquals(VaultStartupState.Uninitialized, manager.resolveStartupState())
    }

    @Test
    fun crashAfterProvisioningWithoutKeyEntersRecoveryRequiredWithoutAutoReset() = runBlocking {
        val (ds, _) = createDataStore()
        val keyAdmin = FakeKeyAdministration(
            initializeResult = CryptoResult.Err(CryptoError.KEY_UNAVAILABLE)
        )
        val (manager, repo) = createManager(ds, keyAdmin)

        val failedSetup = manager.setupNewVault("246810", "246810")
        assertEquals(VaultSetupResult.KeyProvisioningFailed(CryptoError.KEY_UNAVAILABLE), failedSetup)

        val storedAfterCrash = (repo.readState() as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.PROVISIONING, storedAfterCrash.lifecycleStatus)

        // Startup must enter RecoveryRequired and NOT call initializeNewVault() automatically
        val startup = manager.resolveStartupState()
        assertEquals(
            VaultStartupState.RecoveryRequired(RecoveryReason.PROVISIONING_INTERRUPTED_KEY_MISSING),
            startup
        )
        assertEquals(1, keyAdmin.initializeCalls)

        // Normal setupNewVault refuses while in RecoveryRequired
        assertEquals(
            VaultSetupResult.NotAllowedInState(startup),
            manager.setupNewVault("246810", "246810")
        )
        assertEquals(1, keyAdmin.initializeCalls)

        // Explicit retry completes setup once Keystore recovers
        keyAdmin.initializeResult = null
        val retryResult = manager.retryInterruptedProvisioning("246810", "246810")
        assertTrue(retryResult is VaultSetupResult.Success)
        assertEquals(2, keyAdmin.initializeCalls)
        assertTrue(manager.resolveStartupState() is VaultStartupState.ReadyLocked)
    }

    @Test
    fun crashAfterProvisioningWithExistingKeyCompletesToReadyWithoutReplacingKey() = runBlocking {
        val (ds, _) = createDataStore()
        val keyAdmin = FakeKeyAdministration()
        val (manager, repo) = createManager(ds, keyAdmin)

        // Simulate durable PROVISIONING + key already created, but crash before markReady()
        val verifier = PinVerifier(iterations = 1_000).createVerifier("909090")
        repo.beginProvisioning(verifier)
        keyAdmin.initializeNewVault()
        val initCountBeforeRestart = keyAdmin.initializeCalls
        assertEquals(1, initCountBeforeRestart)

        val startup = manager.resolveStartupState()
        assertEquals(
            VaultStartupState.ProvisioningKeyExists(KeyState(1, ProtectionLevel.TRUSTED_ENVIRONMENT)),
            startup
        )
        // Must not replace existing key during startup
        assertEquals(initCountBeforeRestart, keyAdmin.initializeCalls)

        // Wrong PIN does not finish READY
        assertEquals(
            VaultCompletionResult.WrongPin,
            manager.completeProvisioningWithExistingKey("111111")
        )
        assertEquals(VaultLifecycleStatus.PROVISIONING, (repo.readState() as VaultStorageResult.Ok).value.lifecycleStatus)

        // Confirming original PIN transitions to READY without calling initializeNewVault() again
        val completion = manager.completeProvisioningWithExistingKey("909090")
        assertTrue(completion is VaultCompletionResult.Success)
        assertEquals(initCountBeforeRestart, keyAdmin.initializeCalls)
        assertTrue(manager.resolveStartupState() is VaultStartupState.ReadyLocked)
    }

    @Test
    fun readyStateWithMissingKeyEntersDegradedAndAllowsPinVerificationWithoutCreatingKey() = runBlocking {
        val (ds, _) = createDataStore()
        val keyAdmin = FakeKeyAdministration()
        val (manager, _) = createManager(ds, keyAdmin)

        assertTrue(manager.setupNewVault("555666", "555666") is VaultSetupResult.Success)
        assertEquals(1, keyAdmin.initializeCalls)

        // Simulate Keystore key loss after READY
        keyAdmin.deleteKeyForTest()

        val startup = manager.resolveStartupState()
        assertEquals(VaultStartupState.Degraded(biometricEnabled = false), startup)
        assertEquals(1, keyAdmin.initializeCalls)

        // Ordinary app access by PIN continues to work in Degraded without regenerating key
        assertEquals(
            PinVerificationResult.Verified(VaultStartupState.Degraded(biometricEnabled = false)),
            manager.verifyPin("555666")
        )
        assertEquals(PinVerificationResult.WrongPin, manager.verifyPin("000000"))
        assertEquals(1, keyAdmin.initializeCalls)
    }

    @Test
    fun uninitializedWithExistingRoomDataOrExistingKeyRefusesFreshSetup() = runBlocking {
        // Case A: DataStore is UNINITIALIZED, Room already has notes/categories
        val (dsA, _) = createDataStore("case_a.preferences_pb")
        val keyAdminA = FakeKeyAdministration()
        val (managerA, _) = createManager(
            dsA,
            keyAdminA,
            dataPresence = { VaultDataPresence(hasAnyNotes = true, hasProtectedNotes = true, hasAnyCategories = false) }
        )

        val stateA = managerA.resolveStartupState()
        assertEquals(
            VaultStartupState.RecoveryRequired(RecoveryReason.DATA_EXISTS_WITHOUT_VAULT_STATE),
            stateA
        )
        assertEquals(VaultSetupResult.NotAllowedInState(stateA), managerA.setupNewVault("123456", "123456"))
        assertEquals(0, keyAdminA.initializeCalls)

        // Case B: DataStore is UNINITIALIZED, Room is empty, but Keystore key already exists
        val (dsB, _) = createDataStore("case_b.preferences_pb")
        val keyAdminB = FakeKeyAdministration(initiallyHasKey = true)
        val (managerB, _) = createManager(dsB, keyAdminB)

        val stateB = managerB.resolveStartupState()
        assertEquals(
            VaultStartupState.RecoveryRequired(RecoveryReason.KEY_EXISTS_WITHOUT_VAULT_STATE),
            stateB
        )
        assertEquals(VaultSetupResult.NotAllowedInState(stateB), managerB.setupNewVault("123456", "123456"))
        assertEquals(0, keyAdminB.initializeCalls)
    }

    @Test
    fun readyWithoutValidVerifierAndKeyUnavailableReturnErrorWithoutCreatingKey() = runBlocking {
        // Ready without valid verifier
        val (ds1, _) = createDataStore("missing_verifier.preferences_pb")
        val keyAdmin1 = FakeKeyAdministration(initiallyHasKey = true)
        val (manager1, _) = createManager(ds1, keyAdmin1)
        ds1.edit { prefs ->
            prefs[VaultStateRepository.KEY_SCHEMA_VERSION] = VaultStateRepository.CURRENT_SCHEMA_VERSION
            prefs[VaultStateRepository.KEY_LIFECYCLE_STATUS] = VaultLifecycleStatus.READY.name
        }

        val err1 = manager1.resolveStartupState()
        assertEquals(VaultStartupState.Error(VaultStartupError.MISSING_OR_INVALID_VERIFIER), err1)
        assertEquals(PinVerificationResult.NotAllowedInState(err1), manager1.verifyPin("123456"))
        assertEquals(0, keyAdmin1.initializeCalls)

        // Ready with valid verifier + KEY_UNAVAILABLE (must NOT become Degraded)
        val (ds2, _) = createDataStore("key_unavailable.preferences_pb")
        val keyAdmin2 = FakeKeyAdministration()
        val (manager2, _) = createManager(ds2, keyAdmin2)
        assertTrue(manager2.setupNewVault("777888", "777888") is VaultSetupResult.Success)

        keyAdmin2.inspectOverride = CryptoResult.Err(CryptoError.KEY_UNAVAILABLE)
        assertEquals(
            VaultStartupState.Error(VaultStartupError.KEY_UNAVAILABLE),
            manager2.resolveStartupState()
        )
        assertEquals(1, keyAdmin2.initializeCalls)
    }

    @Test
    fun corruptedDataStoreFileReportsErrorWithoutAutoReset() = runBlocking {
        val (ds, file) = createDataStore("corrupt.preferences_pb")
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7F))
        val keyAdmin = FakeKeyAdministration()
        val (manager, _) = createManager(ds, keyAdmin)

        val state = manager.resolveStartupState()
        assertEquals(VaultStartupState.Error(VaultStartupError.CORRUPTED_VAULT_STATE), state)
        assertEquals(0, keyAdmin.initializeCalls)
    }

    private class FakeKeyAdministration(
        initiallyHasKey: Boolean = false,
        var initializeResult: CryptoResult<KeyState>? = null,
        var inspectOverride: CryptoResult<KeyState>? = null
    ) : KeyAdministration {
        private var keyExists: Boolean = initiallyHasKey
        private val defaultState = KeyState(keyVersion = 1, protectionLevel = ProtectionLevel.TRUSTED_ENVIRONMENT)

        var initializeCalls = 0
            private set
        var inspectCalls = 0
            private set

        var onInitialize: (() -> Unit)? = null
        var onInspect: (() -> Unit)? = null

        override fun initializeNewVault(): CryptoResult<KeyState> {
            initializeCalls++
            onInitialize?.invoke()
            initializeResult?.let { return it }
            keyExists = true
            return CryptoResult.Ok(defaultState)
        }

        override fun inspectExisting(): CryptoResult<KeyState> {
            inspectCalls++
            onInspect?.invoke()
            inspectOverride?.let { return it }
            return if (keyExists) {
                CryptoResult.Ok(defaultState)
            } else {
                CryptoResult.Err(CryptoError.KEY_MISSING)
            }
        }

        fun deleteKeyForTest() {
            keyExists = false
        }
    }
}
