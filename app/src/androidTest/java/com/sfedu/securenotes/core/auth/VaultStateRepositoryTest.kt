package com.sfedu.securenotes.core.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sfedu.securenotes.core.database.AppDatabase
import com.sfedu.securenotes.crypto.api.CryptoError
import com.sfedu.securenotes.crypto.api.CryptoResult
import com.sfedu.securenotes.crypto.api.KeyAdministration
import com.sfedu.securenotes.crypto.api.KeyState
import com.sfedu.securenotes.crypto.api.ProtectionLevel
import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.data.local.NoteEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VaultStateRepositoryTest {

    private lateinit var testDir: File
    private val activeJobs = mutableListOf<Job>()

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        testDir = File(context.filesDir, "vault_state_repo_test_${UUID.randomUUID()}")
        assertTrue(testDir.mkdirs())
    }

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
        testDir.deleteRecursively()
        Unit
    }

    private fun openDataStore(file: File): Pair<DataStore<Preferences>, Job> {
        val job = SupervisorJob()
        activeJobs += job
        val scope = CoroutineScope(Dispatchers.IO + job)
        val ds = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        return ds to job
    }

    @Test
    fun persistsProvisioningAndReadyAcrossDataStoreRestartWithoutStoringPlaintextPin() = runBlocking {
        val storeFile = File(testDir, "vault_state.preferences_pb")
        val rawPin = "847291"
        val pinVerifier = PinVerifier(iterations = 1_000)
        val verifierRecord = pinVerifier.createVerifier(rawPin)

        // First DataStore instance: initial read -> UNINITIALIZED -> PROVISIONING
        val (ds1, job1) = openDataStore(storeFile)
        val repo1 = VaultStateRepository(ds1)

        val initial = (repo1.readState() as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.UNINITIALIZED, initial.lifecycleStatus)
        assertNull(initial.pinVerifier)
        assertFalse(initial.biometricEnabled)
        assertEquals(0, initial.failedAttempts)
        assertEquals(0L, initial.lockUntilEpochMs)

        val provState = (repo1.beginProvisioning(verifierRecord) as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.PROVISIONING, provState.lifecycleStatus)
        assertEquals(verifierRecord, provState.pinVerifier)
        assertFalse(provState.biometricEnabled)

        // Close first DataStore instance to simulate process/DataStore restart
        job1.cancelAndJoin()
        activeJobs.remove(job1)

        // Second DataStore instance on the same file: verify PROVISIONING persisted, then transition to READY
        val (ds2, job2) = openDataStore(storeFile)
        val repo2 = VaultStateRepository(ds2)

        val reloadedProv = (repo2.readState() as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.PROVISIONING, reloadedProv.lifecycleStatus)
        assertEquals(verifierRecord, reloadedProv.pinVerifier)

        val readyState = (repo2.markReady() as VaultStorageResult.Ok).value
        assertEquals(VaultLifecycleStatus.READY, readyState.lifecycleStatus)
        assertFalse(readyState.biometricEnabled)

        // Cannot overwrite READY back to PROVISIONING
        val overwriteAttempt = repo2.beginProvisioning(pinVerifier.createVerifier("111111"))
        assertEquals(
            VaultStorageResult.Err(VaultStorageError.INVALID_STATE_TRANSITION),
            overwriteAttempt
        )

        // Update biometric & lockout fields for SN-31/SN-33 readiness
        repo2.setBiometricEnabled(true)
        repo2.updateLockoutState(failedAttempts = 3, lockUntilEpochMs = 123_456L)

        job2.cancelAndJoin()
        activeJobs.remove(job2)

        // Third DataStore instance: verify READY state and all metadata survived restart
        val (ds3, _) = openDataStore(storeFile)
        val repo3 = VaultStateRepository(ds3)
        val finalState = (repo3.readState() as VaultStorageResult.Ok).value

        assertEquals(VaultLifecycleStatus.READY, finalState.lifecycleStatus)
        assertEquals(VaultStateRepository.CURRENT_SCHEMA_VERSION, finalState.schemaVersion)
        assertTrue(finalState.biometricEnabled)
        assertEquals(3, finalState.failedAttempts)
        assertEquals(123_456L, finalState.lockUntilEpochMs)

        val storedRecord = finalState.pinVerifier
        assertNotNull(storedRecord)
        assertEquals(verifierRecord, storedRecord)
        assertTrue(pinVerifier.verify(rawPin, storedRecord!!))
        assertFalse(pinVerifier.verify("000000", storedRecord))

        // Verify .preferences_pb file exists on disk and contains NO plaintext PIN
        assertTrue(storeFile.exists())
        val rawBytes = storeFile.readBytes()
        val utf8Text = String(rawBytes, StandardCharsets.UTF_8)
        val utf16LeText = String(rawBytes, StandardCharsets.UTF_16LE)
        val utf16BeText = String(rawBytes, StandardCharsets.UTF_16BE)

        assertFalse("Plaintext PIN leaked into UTF-8 DataStore file", utf8Text.contains(rawPin))
        assertFalse("Plaintext PIN leaked into UTF-16LE DataStore file", utf16LeText.contains(rawPin))
        assertFalse("Plaintext PIN leaked into UTF-16BE DataStore file", utf16BeText.contains(rawPin))
        assertTrue(utf8Text.contains(verifierRecord.saltBase64))
        assertTrue(utf8Text.contains(verifierRecord.verifierBase64))
    }

    @Test
    fun corruptedPreferencesFileReturnsCorruptedStateWithoutSilentReset() = runBlocking {
        val storeFile = File(testDir, "corrupted_vault_state.preferences_pb")
        storeFile.writeBytes(byteArrayOf(0x00, 0x7F, 0x12, 0x34, 0x56))

        val (ds, _) = openDataStore(storeFile)
        val repo = VaultStateRepository(ds)

        val result = repo.readState()
        assertEquals(VaultStorageResult.Err(VaultStorageError.CORRUPTED_STATE), result)
    }

    @Test
    fun roomDaoInspectorDetectsExistingDataWhenVaultIsUninitialized() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val storeFile = File(testDir, "room_check.preferences_pb")
            val (ds, _) = openDataStore(storeFile)
            val repo = VaultStateRepository(ds)
            val keyAdmin = object : KeyAdministration {
                override fun initializeNewVault(): CryptoResult<KeyState> =
                    CryptoResult.Ok(KeyState(1, ProtectionLevel.SOFTWARE))
                override fun inspectExisting(): CryptoResult<KeyState> =
                    CryptoResult.Err(CryptoError.KEY_MISSING)
            }
            val manager = VaultProvisioningManager(
                stateRepository = repo,
                pinVerifier = PinVerifier(iterations = 1_000),
                noteDao = db.noteDao(),
                categoryDao = db.categoryDao(),
                keyAdministration = keyAdmin
            )

            assertEquals(VaultStartupState.Uninitialized, manager.resolveStartupState())

            val catId = UUID.randomUUID()
            db.categoryDao().insert(CategoryEntity(id = catId, name = "Existing", createdAt = 1L))
            assertEquals(
                VaultStartupState.RecoveryRequired(RecoveryReason.DATA_EXISTS_WITHOUT_VAULT_STATE),
                manager.resolveStartupState()
            )

            db.categoryDao().deleteCategoryRow(catId)
            db.noteDao().insert(
                NoteEntity(
                    id = UUID.randomUUID(),
                    title = "Orphan Note",
                    plainContent = "Body",
                    encryptedContent = null,
                    isProtected = false,
                    categoryId = null,
                    createdAt = 1L,
                    updatedAt = 1L
                )
            )
            assertEquals(
                VaultStartupState.RecoveryRequired(RecoveryReason.DATA_EXISTS_WITHOUT_VAULT_STATE),
                manager.resolveStartupState()
            )
        } finally {
            db.close()
        }
    }
}
