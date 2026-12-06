package com.sfedu.securenotes.core.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.sfedu.securenotes.core.session.PendingBodySave
import com.sfedu.securenotes.domain.auth.AppAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import java.util.UUID

class AccessGateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<Job>()

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    private fun createDataStore(): DataStore<Preferences> {
        val file = File(tempFolder.root, "access_gate_${UUID.randomUUID()}.preferences_pb")
        val job = SupervisorJob()
        activeJobs += job
        return PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { file }
        )
    }

    private suspend fun createSessionManager(
        pin: String = "135790",
        biometricEnabled: Boolean = false
    ): SessionManager {
        val repo = VaultStateRepository(createDataStore())
        val verifier = PinVerifier(iterations = 1_000)
        assertTrue(repo.beginProvisioning(verifier.createVerifier(pin)) is VaultStorageResult.Ok)
        assertTrue(repo.markReady() is VaultStorageResult.Ok)
        if (biometricEnabled) {
            assertTrue(repo.setBiometricEnabled(true) is VaultStorageResult.Ok)
        }
        return SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo
        )
    }

    @Test
    fun requireAppUnlockedReflectsLockedUnlockedAndLockingStates() = runBlocking {
        val sessionManager = createSessionManager()
        val gate = AccessGateImpl(sessionManager)

        assertEquals(AppAccessResult.Locked, gate.requireAppUnlocked())

        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)
        assertEquals(AppAccessResult.Unlocked, gate.requireAppUnlocked())

        val snapshot = PendingBodySave(
            noteId = UUID.randomUUID(),
            editorId = UUID.randomUUID(),
            sessionEpoch = sessionManager.currentEpoch,
            expectedRevision = 1L,
            editorVersion = 1L,
            markdown = "unsaved",
            isProtected = false
        )
        sessionManager.beginBackgroundLocking(snapshot)
        assertEquals(AppAccessResult.Locked, gate.requireAppUnlocked())

        sessionManager.completeBackgroundLocking()
        assertEquals(AppAccessResult.Locked, gate.requireAppUnlocked())
    }

    @Test
    fun reauthenticateForProtectedDeniesWhenLockedWithoutInvokingPrompt() = runBlocking {
        val sessionManager = createSessionManager()
        var promptInvoked = false
        val gate = AccessGateImpl(sessionManager) { _, _ ->
            promptInvoked = true
            ReauthOutcome.Pin("135790".toCharArray())
        }

        val result = gate.reauthenticateForProtected(UUID.randomUUID(), ProtectedAction.OPEN)
        assertEquals(ProtectedAccessResult.Denied, result)
        assertFalse(promptInvoked)
    }

    @Test
    fun reauthenticateForProtectedHandlesPinBiometricCancelAndDeny() = runBlocking {
        val sessionManager = createSessionManager(pin = "654321", biometricEnabled = true)
        assertTrue(sessionManager.unlockWithPin("654321") is SessionUnlockResult.Unlocked)
        val noteId = UUID.randomUUID()

        var nextOutcome: () -> ReauthOutcome = { ReauthOutcome.Cancelled }
        val gate = AccessGateImpl(sessionManager) { _, _ -> nextOutcome() }

        assertEquals(
            ProtectedAccessResult.Cancelled,
            gate.reauthenticateForProtected(noteId, ProtectedAction.OPEN)
        )

        nextOutcome = { ReauthOutcome.Denied }
        assertEquals(
            ProtectedAccessResult.Denied,
            gate.reauthenticateForProtected(noteId, ProtectedAction.DELETE_NOTE)
        )

        nextOutcome = { ReauthOutcome.Pin("000000".toCharArray()) }
        assertEquals(
            ProtectedAccessResult.Denied,
            gate.reauthenticateForProtected(noteId, ProtectedAction.OPEN)
        )

        val pinBuffer = "654321".toCharArray()
        nextOutcome = { ReauthOutcome.Pin(pinBuffer) }
        val grantedFromPin = gate.reauthenticateForProtected(noteId, ProtectedAction.OPEN)
        assertTrue(grantedFromPin is ProtectedAccessResult.Granted)
        assertTrue(pinBuffer.all { it == '\u0000' })
        assertTrue(
            sessionManager.consumeActionToken(
                (grantedFromPin as ProtectedAccessResult.Granted).token,
                noteId,
                ProtectedAction.OPEN
            )
        )

        nextOutcome = { ReauthOutcome.BiometricSuccess }
        val grantedFromBio = gate.reauthenticateForProtected(noteId, ProtectedAction.DISABLE_PROTECTION)
        assertTrue(grantedFromBio is ProtectedAccessResult.Granted)
        assertTrue(
            sessionManager.consumeActionToken(
                (grantedFromBio as ProtectedAccessResult.Granted).token,
                noteId,
                ProtectedAction.DISABLE_PROTECTION
            )
        )
    }

    @Test
    fun reauthenticateForProtectedRejectsGrantIfAppLocksMidPrompt() = runBlocking {
        val sessionManager = createSessionManager(pin = "135790")
        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)

        val promptEntered = CompletableDeferred<Unit>()
        val proceedPrompt = CompletableDeferred<Unit>()
        val gate = AccessGateImpl(sessionManager) { _, _ ->
            promptEntered.complete(Unit)
            proceedPrompt.await()
            ReauthOutcome.Pin("135790".toCharArray())
        }

        val deferredResult = async {
            gate.reauthenticateForProtected(UUID.randomUUID(), ProtectedAction.OPEN)
        }
        promptEntered.await()
        sessionManager.lock()
        // Even if unlocked into a new epoch before prompt finishes, the epoch check rejects the stale prompt
        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)
        proceedPrompt.complete(Unit)

        assertEquals(ProtectedAccessResult.Denied, deferredResult.await())
    }

    @Test
    fun defaultAccessGateFailsClosedWhenNoReauthPromptIsRegistered() = runBlocking {
        val sessionManager = createSessionManager(pin = "135790")
        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)
        val gate = AccessGateImpl(sessionManager)

        assertEquals(AppAccessResult.Unlocked, gate.requireAppUnlocked())
        assertEquals(
            ProtectedAccessResult.Denied,
            gate.reauthenticateForProtected(UUID.randomUUID(), ProtectedAction.OPEN)
        )
    }
}
