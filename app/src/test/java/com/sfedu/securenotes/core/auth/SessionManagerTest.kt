package com.sfedu.securenotes.core.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.sfedu.securenotes.core.session.BackgroundBodySaver
import com.sfedu.securenotes.core.session.BackgroundSavePermit
import com.sfedu.securenotes.core.session.PendingBodySave
import com.sfedu.securenotes.domain.auth.ProtectedAccessResult
import com.sfedu.securenotes.domain.auth.ProtectedAction
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class SessionManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<Job>()

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    private fun createDataStore(name: String = "session_test.preferences_pb"): DataStore<Preferences> {
        val file = File(tempFolder.root, name)
        val job = SupervisorJob()
        activeJobs += job
        return PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { file }
        )
    }

    private suspend fun createReadyVault(
        pin: String = "135790",
        biometricEnabled: Boolean = false
    ): Pair<VaultStateRepository, PinVerifier> {
        val ds = createDataStore(name = "vault_${UUID.randomUUID()}.preferences_pb")
        val repo = VaultStateRepository(ds)
        val verifier = PinVerifier(iterations = 1_000)
        val record = verifier.createVerifier(pin)
        assertTrue(repo.beginProvisioning(record) is VaultStorageResult.Ok)
        assertTrue(repo.markReady() is VaultStorageResult.Ok)
        if (biometricEnabled) {
            assertTrue(repo.setBiometricEnabled(true) is VaultStorageResult.Ok)
        }
        return repo to verifier
    }

    private class FakeClock(var elapsed: Long = 1_000L) : MonotonicClock {
        override fun elapsedMs(): Long = elapsed
        fun advanceBy(deltaMs: Long) {
            elapsed += deltaMs
        }
    }

    @Test
    fun startsLockedAndUnlocksWithValidPinOrEnabledBiometric() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "246810", biometricEnabled = false)
        val clock = FakeClock()
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            monotonicClock = clock
        )

        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertEquals(0L, sessionManager.currentEpoch)
        assertFalse(sessionManager.isUnlocked())
        assertEquals(SessionSnapshot(SessionState.LOCKED, 0L), sessionManager.sessionSnapshot.value)

        assertEquals(SessionUnlockResult.InvalidPinFormat, sessionManager.unlockWithPin("123"))
        assertEquals(SessionUnlockResult.WrongPin, sessionManager.unlockWithPin("111111"))
        assertEquals(SessionUnlockResult.BiometricNotEnabled, sessionManager.unlockWithBiometric())
        assertFalse(sessionManager.isUnlocked())

        val unlockResult = sessionManager.unlockWithPin("246810")
        assertEquals(SessionUnlockResult.Unlocked(0L), unlockResult)
        assertTrue(sessionManager.isUnlocked())
        assertEquals(SessionState.UNLOCKED, sessionManager.currentState)
        assertEquals(SessionSnapshot(SessionState.UNLOCKED, 0L), sessionManager.sessionSnapshot.value)

        sessionManager.lock()
        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertEquals(1L, sessionManager.currentEpoch)

        assertTrue(repo.setBiometricEnabled(true) is VaultStorageResult.Ok)
        assertEquals(SessionUnlockResult.Unlocked(1L), sessionManager.unlockWithBiometric())
        assertTrue(sessionManager.isUnlocked())
    }

    @Test
    fun unlockFailsWhenVaultIsNotReady() = runBlocking {
        val ds = createDataStore(name = "uninit.preferences_pb")
        val repo = VaultStateRepository(ds)
        val verifier = PinVerifier(iterations = 1_000)
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo
        )

        assertEquals(SessionUnlockResult.VaultNotReady, sessionManager.unlockWithPin("135790"))
        assertEquals(SessionUnlockResult.VaultNotReady, sessionManager.unlockWithBiometric())
        assertFalse(sessionManager.isUnlocked())
    }

    @Test
    fun actionTokensRequireUnlockedSessionAndValidCredentialsAndAreActionAndNoteScoped() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "135790", biometricEnabled = false)
        val clock = FakeClock()
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            monotonicClock = clock
        )
        val noteA = UUID.randomUUID()
        val noteB = UUID.randomUUID()

        assertEquals(
            ProtectedAccessResult.Denied,
            sessionManager.reauthenticateWithPin(noteA, ProtectedAction.OPEN, "135790")
        )

        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)

        assertEquals(
            ProtectedAccessResult.Denied,
            sessionManager.reauthenticateWithPin(noteA, ProtectedAction.OPEN, "000000")
        )
        assertEquals(
            ProtectedAccessResult.Denied,
            sessionManager.reauthenticateWithBiometric(noteA, ProtectedAction.OPEN)
        )

        val openGranted = sessionManager.reauthenticateWithPin(noteA, ProtectedAction.OPEN, "135790")
        assertTrue(openGranted is ProtectedAccessResult.Granted)
        val openToken = (openGranted as ProtectedAccessResult.Granted).token
        assertFalse(openToken.toString().contains(openToken.handleId.toString()))

        // Wrong action or wrong note must be rejected
        assertFalse(sessionManager.consumeActionToken(openToken, noteA, ProtectedAction.DELETE_NOTE))
        assertFalse(sessionManager.consumeActionToken(openToken, noteA, ProtectedAction.DISABLE_PROTECTION))
        assertFalse(sessionManager.consumeActionToken(openToken, noteB, ProtectedAction.OPEN))

        // Consuming once for the right action/note succeeds; second consumption fails
        assertTrue(sessionManager.consumeActionToken(openToken, noteA, ProtectedAction.OPEN))
        assertFalse(sessionManager.consumeActionToken(openToken, noteA, ProtectedAction.OPEN))

        // DELETE_NOTE and DISABLE_PROTECTION tokens are independent and single-use
        val deleteToken = (sessionManager.reauthenticateWithPin(
            noteA, ProtectedAction.DELETE_NOTE, "135790"
        ) as ProtectedAccessResult.Granted).token
        val disableToken = (sessionManager.reauthenticateWithPin(
            noteA, ProtectedAction.DISABLE_PROTECTION, "135790"
        ) as ProtectedAccessResult.Granted).token

        assertFalse(sessionManager.consumeActionToken(deleteToken, noteA, ProtectedAction.DISABLE_PROTECTION))
        assertNull(sessionManager.consumeOpenTokenAndIssueLease(deleteToken, noteA))
        assertTrue(sessionManager.consumeActionToken(deleteToken, noteA, ProtectedAction.DELETE_NOTE))
        assertFalse(sessionManager.consumeActionToken(deleteToken, noteA, ProtectedAction.DELETE_NOTE))

        assertFalse(sessionManager.consumeActionToken(disableToken, noteA, ProtectedAction.DELETE_NOTE))
        assertTrue(sessionManager.consumeActionToken(disableToken, noteA, ProtectedAction.DISABLE_PROTECTION))
        assertFalse(sessionManager.consumeActionToken(disableToken, noteA, ProtectedAction.DISABLE_PROTECTION))
    }

    @Test
    fun actionTokensExpireAtThirtySeconds() = runBlocking {
        assertEquals(30_000L, SessionManager.MAX_ACTION_TOKEN_TTL_MS)
        val (repo, verifier) = createReadyVault(pin = "135790")
        val clock = FakeClock(elapsed = 5_000L)
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            monotonicClock = clock
        )
        val noteId = UUID.randomUUID()

        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)

        val tokenNearLimit = (sessionManager.reauthenticateWithPin(
            noteId, ProtectedAction.DELETE_NOTE, "135790"
        ) as ProtectedAccessResult.Granted).token

        clock.advanceBy(29_999L)
        assertTrue(sessionManager.consumeActionToken(tokenNearLimit, noteId, ProtectedAction.DELETE_NOTE))

        val tokenExpired = (sessionManager.reauthenticateWithPin(
            noteId, ProtectedAction.OPEN, "135790"
        ) as ProtectedAccessResult.Granted).token

        clock.advanceBy(30_000L)
        assertNull(sessionManager.consumeOpenTokenAndIssueLease(tokenExpired, noteId))
        assertFalse(sessionManager.consumeActionToken(tokenExpired, noteId, ProtectedAction.OPEN))
    }

    @Test
    fun protectedEditLeaseRequiresOpenTokenAndRevokesOnNoteChangeOrLock() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "135790")
        val clock = FakeClock()
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            monotonicClock = clock
        )
        val noteA = UUID.randomUUID()
        val noteB = UUID.randomUUID()
        val editorA = UUID.randomUUID()
        val editorB = UUID.randomUUID()

        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)

        // Cannot issue lease from a DELETE_NOTE token
        val deleteToken = (sessionManager.reauthenticateWithPin(
            noteA, ProtectedAction.DELETE_NOTE, "135790"
        ) as ProtectedAccessResult.Granted).token
        assertNull(sessionManager.consumeOpenTokenAndIssueLease(deleteToken, noteA, editorA))

        // Issue lease for noteA with OPEN token
        val openTokenA = (sessionManager.reauthenticateWithPin(
            noteA, ProtectedAction.OPEN, "135790"
        ) as ProtectedAccessResult.Granted).token
        val leaseA = sessionManager.consumeOpenTokenAndIssueLease(openTokenA, noteA, editorA)
        assertNotNull(leaseA)
        leaseA!!
        assertFalse(leaseA.toString().contains(leaseA.handleId.toString()))

        // OPEN token was consumed when issuing leaseA
        assertNull(sessionManager.consumeOpenTokenAndIssueLease(openTokenA, noteA, editorA))

        assertTrue(sessionManager.isEditLeaseValid(leaseA, noteA, editorA))
        assertTrue(sessionManager.isEditLeaseValid(leaseA, noteA))
        assertFalse(sessionManager.isEditLeaseValid(leaseA, noteB, editorA))
        assertFalse(sessionManager.isEditLeaseValid(leaseA, noteA, editorB))
        assertEquals(0L, sessionManager.tryAdmitProtectedLeaseCommit(leaseA, noteA, editorA))

        // Navigating to the same note keeps leaseA; navigating to noteB revokes leaseA
        sessionManager.onActiveNoteChanged(noteA)
        assertTrue(sessionManager.isEditLeaseValid(leaseA, noteA, editorA))
        sessionManager.onActiveNoteChanged(noteB)
        assertFalse(sessionManager.isEditLeaseValid(leaseA, noteA, editorA))
        assertNull(sessionManager.tryAdmitProtectedLeaseCommit(leaseA, noteA, editorA))

        // Opening noteB revokes any previous lease automatically
        val openTokenA2 = (sessionManager.reauthenticateWithPin(
            noteA, ProtectedAction.OPEN, "135790"
        ) as ProtectedAccessResult.Granted).token
        val leaseA2 = sessionManager.consumeOpenTokenAndIssueLease(openTokenA2, noteA, editorA)!!
        val openTokenB = (sessionManager.reauthenticateWithPin(
            noteB, ProtectedAction.OPEN, "135790"
        ) as ProtectedAccessResult.Granted).token
        val leaseB = sessionManager.consumeOpenTokenAndIssueLease(openTokenB, noteB, editorB)!!

        assertFalse(sessionManager.isEditLeaseValid(leaseA2, noteA, editorA))
        assertTrue(sessionManager.isEditLeaseValid(leaseB, noteB, editorB))

        // Locking revokes active lease and increments epoch; old lease stays invalid after re-unlock
        sessionManager.lock()
        assertFalse(sessionManager.isEditLeaseValid(leaseB, noteB, editorB))
        assertEquals(1L, sessionManager.currentEpoch)

        assertEquals(SessionUnlockResult.Unlocked(1L), sessionManager.unlockWithPin("135790"))
        assertFalse(sessionManager.isEditLeaseValid(leaseB, noteB, editorB))
        assertNull(sessionManager.tryAdmitProtectedLeaseCommit(leaseB, noteB, editorB))
    }

    @Test
    fun lockIncrementsEpochAndInvalidatesUnconsumedTokensFromPreviousSession() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "135790")
        val clock = FakeClock()
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            monotonicClock = clock
        )
        val noteId = UUID.randomUUID()

        assertEquals(SessionUnlockResult.Unlocked(0L), sessionManager.unlockWithPin("135790"))
        assertEquals(0L, sessionManager.tryAdmitUnlockedCommit(0L))

        val oldToken = (sessionManager.reauthenticateWithPin(
            noteId, ProtectedAction.DELETE_NOTE, "135790"
        ) as ProtectedAccessResult.Granted).token

        sessionManager.lock()
        assertEquals(1L, sessionManager.currentEpoch)
        assertNull(sessionManager.tryAdmitUnlockedCommit())
        assertFalse(sessionManager.consumeActionToken(oldToken, noteId, ProtectedAction.DELETE_NOTE))

        assertEquals(SessionUnlockResult.Unlocked(1L), sessionManager.unlockWithPin("135790"))
        assertNull(sessionManager.tryAdmitUnlockedCommit(0L))
        assertEquals(1L, sessionManager.tryAdmitUnlockedCommit(1L))
        assertFalse(sessionManager.consumeActionToken(oldToken, noteId, ProtectedAction.DELETE_NOTE))
    }

    @Test
    fun backgroundLockingIssuesSinglePermitEnforcesSnapshotAndFifteenHundredMsLimit() = runBlocking {
        assertEquals(1_500L, SessionManager.BACKGROUND_FLUSH_TIMEOUT_MS)
        val (repo, verifier) = createReadyVault(pin = "135790")
        val clock = FakeClock(elapsed = 10_000L)
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            monotonicClock = clock
        )
        val noteId = UUID.randomUUID()
        val editorId = UUID.randomUUID()

        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)
        val openToken = (sessionManager.reauthenticateWithPin(
            noteId, ProtectedAction.OPEN, "135790"
        ) as ProtectedAccessResult.Granted).token
        val lease = sessionManager.consumeOpenTokenAndIssueLease(openToken, noteId, editorId)!!
        val unconsumedDeleteToken = (sessionManager.reauthenticateWithPin(
            noteId, ProtectedAction.DELETE_NOTE, "135790"
        ) as ProtectedAccessResult.Granted).token

        val snapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = sessionManager.currentEpoch,
            expectedRevision = 3L,
            editorVersion = 7L,
            markdown = "Secret unsaved text",
            isProtected = true
        )
        assertFalse(snapshot.toString().contains("Secret unsaved text"))

        val permit = sessionManager.beginBackgroundLocking(snapshot)
        assertNotNull(permit)
        permit!!
        assertFalse(permit.toString().contains(permit.handleId.toString()))

        // Immediately upon LOCKING: not unlocked, lease & action tokens rejected, no second permit
        assertEquals(SessionState.LOCKING, sessionManager.currentState)
        assertEquals(0L, sessionManager.currentEpoch)
        assertFalse(sessionManager.isUnlocked())
        assertNull(sessionManager.tryAdmitUnlockedCommit())
        assertFalse(sessionManager.isEditLeaseValid(lease, noteId, editorId))
        assertFalse(sessionManager.consumeActionToken(unconsumedDeleteToken, noteId, ProtectedAction.DELETE_NOTE))
        assertEquals(
            ProtectedAccessResult.Denied,
            sessionManager.reauthenticateWithPin(noteId, ProtectedAction.OPEN, "135790")
        )
        assertNull(sessionManager.beginBackgroundLocking(snapshot))

        // Modified/tampered snapshot is rejected
        val tamperedSnapshot = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = 0L,
            expectedRevision = 3L,
            editorVersion = 8L,
            markdown = "Tampered",
            isProtected = true
        )
        assertFalse(sessionManager.tryConsumeBackgroundSavePermit(tamperedSnapshot, permit))

        // Valid consumption before 1500 ms succeeds once, then rejects reuse
        clock.advanceBy(1_499L)
        assertTrue(sessionManager.tryConsumeBackgroundSavePermit(snapshot, permit))
        assertFalse(sessionManager.tryConsumeBackgroundSavePermit(snapshot, permit))

        sessionManager.completeBackgroundLocking()
        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertEquals(1L, sessionManager.currentEpoch)

        // Second session: test hard expiration at exactly 1500 ms
        assertEquals(SessionUnlockResult.Unlocked(1L), sessionManager.unlockWithPin("135790"))
        val snapshot2 = PendingBodySave(
            noteId = noteId,
            editorId = editorId,
            sessionEpoch = 1L,
            expectedRevision = 4L,
            editorVersion = 9L,
            markdown = "Another dirty edit",
            isProtected = false
        )
        val permit2 = sessionManager.beginBackgroundLocking(snapshot2)!!
        clock.advanceBy(1_500L)
        assertFalse(sessionManager.tryConsumeBackgroundSavePermit(snapshot2, permit2))
        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertEquals(2L, sessionManager.currentEpoch)

        // Stale snapshot from previous epoch does not receive a permit
        assertEquals(SessionUnlockResult.Unlocked(2L), sessionManager.unlockWithPin("135790"))
        val stalePermit = sessionManager.beginBackgroundLocking(snapshot2)
        assertNull(stalePermit)
        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertEquals(3L, sessionManager.currentEpoch)
    }

    @Test
    fun lockOnBackgroundHandlesCompletionErrorAndTimeout() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "135790")
        val noteId = UUID.randomUUID()
        val editorId = UUID.randomUUID()

        // 1. Successful flush within timeout
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            backgroundFlushTimeoutMs = 500L
        )
        assertEquals(SessionUnlockResult.Unlocked(0L), sessionManager.unlockWithPin("135790"))
        val snap1 = PendingBodySave(noteId, editorId, 0L, 1L, 1L, "hello", true)
        var capturedPermit: BackgroundSavePermit? = null
        val successResult = sessionManager.lockOnBackground(
            pendingSave = snap1,
            backgroundBodySaver = object : BackgroundBodySaver {
                override suspend fun flushLastPendingBody(
                    snapshot: PendingBodySave,
                    permit: BackgroundSavePermit
                ): AppResult<Long> {
                    capturedPermit = permit
                    assertEquals(SessionState.LOCKING, sessionManager.currentState)
                    assertTrue(sessionManager.tryConsumeBackgroundSavePermit(snapshot, permit))
                    return AppResult.Success(2L)
                }
            }
        )
        assertEquals(BackgroundFlushResult.Completed(AppResult.Success(2L)), successResult)
        assertEquals(SessionState.LOCKED, sessionManager.currentState)
        assertEquals(1L, sessionManager.currentEpoch)
        assertFalse(sessionManager.tryConsumeBackgroundSavePermit(snap1, capturedPermit!!))

        // 2. Timeout cancels slow flush, transitions to LOCKED, and blocks late commit checkpoint
        assertEquals(SessionUnlockResult.Unlocked(1L), sessionManager.unlockWithPin("135790"))
        val snap2 = PendingBodySave(noteId, editorId, 1L, 2L, 2L, "slow", true)
        lateinit var latePermit: BackgroundSavePermit
        val lateAdmitted = CompletableDeferred<Boolean>()
        val timeoutManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo,
            backgroundFlushTimeoutMs = 80L
        )
        assertEquals(SessionUnlockResult.Unlocked(0L), timeoutManager.unlockWithPin("135790"))
        val snapTimeout = PendingBodySave(noteId, editorId, 0L, 2L, 2L, "slow", true)
        val timeoutResult = timeoutManager.lockOnBackground(
            pendingSave = snapTimeout,
            backgroundBodySaver = object : BackgroundBodySaver {
                override suspend fun flushLastPendingBody(
                    snapshot: PendingBodySave,
                    permit: BackgroundSavePermit
                ): AppResult<Long> {
                    latePermit = permit
                    delay(300L)
                    lateAdmitted.complete(timeoutManager.tryConsumeBackgroundSavePermit(snapshot, permit))
                    return AppResult.Success(3L)
                }
            }
        )
        assertEquals(BackgroundFlushResult.TimedOut, timeoutResult)
        assertEquals(SessionState.LOCKED, timeoutManager.currentState)
        assertEquals(1L, timeoutManager.currentEpoch)
        assertFalse(timeoutManager.tryConsumeBackgroundSavePermit(snapTimeout, latePermit))
        assertFalse(lateAdmitted.isCompleted) // cancelled by timeout

        // 3. Exception during flush still transitions cleanly to LOCKED
        assertEquals(SessionUnlockResult.Unlocked(1L), timeoutManager.unlockWithPin("135790"))
        val snapErr = PendingBodySave(noteId, editorId, 1L, 3L, 3L, "boom", false)
        val errResult = timeoutManager.lockOnBackground(
            pendingSave = snapErr,
            backgroundBodySaver = object : BackgroundBodySaver {
                override suspend fun flushLastPendingBody(
                    snapshot: PendingBodySave,
                    permit: BackgroundSavePermit
                ): AppResult<Long> {
                    throw IllegalStateException("disk full")
                }
            }
        )
        assertEquals(
            BackgroundFlushResult.Completed(AppResult.Failure(AppFailure.INTERNAL_ERROR)),
            errResult
        )
        assertEquals(SessionState.LOCKED, timeoutManager.currentState)
        assertEquals(2L, timeoutManager.currentEpoch)
    }

    @Test
    fun concurrentTokenConsumptionAllowsOnlyOneWinner() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "135790")
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo
        )
        val noteId = UUID.randomUUID()
        assertTrue(sessionManager.unlockWithPin("135790") is SessionUnlockResult.Unlocked)

        val token = (sessionManager.reauthenticateWithPin(
            noteId, ProtectedAction.DELETE_NOTE, "135790"
        ) as ProtectedAccessResult.Granted).token

        val startLatch = CountDownLatch(1)
        val jobs = (1..16).map {
            async(Dispatchers.Default) {
                startLatch.await()
                sessionManager.consumeActionToken(token, noteId, ProtectedAction.DELETE_NOTE)
            }
        }
        startLatch.countDown()
        val results = jobs.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(15, results.count { !it })
    }

    @Test
    fun checkpointAndRevokeRaceNeverDoubleAdmitsOrCommitsAfterLock() = runBlocking {
        val (repo, verifier) = createReadyVault(pin = "135790")
        val sessionManager = SessionManager(
            pinVerifier = verifier,
            vaultStateRepository = repo
        )
        val noteId = UUID.randomUUID()
        val editorId = UUID.randomUUID()

        repeat(25) {
            val unlock = sessionManager.unlockWithPin("135790") as SessionUnlockResult.Unlocked
            val snapshot = PendingBodySave(
                noteId = noteId,
                editorId = editorId,
                sessionEpoch = unlock.sessionEpoch,
                expectedRevision = 1L,
                editorVersion = 1L,
                markdown = "race-$it",
                isProtected = true
            )
            val permit = sessionManager.beginBackgroundLocking(snapshot)!!
            val gate = CountDownLatch(1)
            val admittedCount = AtomicInteger(0)

            val consumer = launch(Dispatchers.Default) {
                gate.await()
                if (sessionManager.tryConsumeBackgroundSavePermit(snapshot, permit)) {
                    admittedCount.incrementAndGet()
                }
            }
            val locker = launch(Dispatchers.Default) {
                gate.await()
                sessionManager.lock()
            }
            gate.countDown()
            consumer.join()
            locker.join()

            assertEquals(SessionState.LOCKED, sessionManager.currentState)
            assertNotEquals(unlock.sessionEpoch, sessionManager.currentEpoch)
            assertTrue(admittedCount.get() <= 1)
            // After lock() has definitely completed, checkpoint must always refuse
            assertFalse(sessionManager.tryConsumeBackgroundSavePermit(snapshot, permit))
        }
    }
}
