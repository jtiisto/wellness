package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.ble.capture.CaptureStopOutcome
import dev.jtiisto.wellness.core.ble.capture.HrCaptureController
import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.network.ServerConfig
import dev.jtiisto.wellness.core.data.network.buildHttpClient
import dev.jtiisto.wellness.core.data.sync.DebugLog
import dev.jtiisto.wellness.core.data.sync.FlushOutcome
import dev.jtiisto.wellness.core.data.sync.ServerSessionClosedException
import dev.jtiisto.wellness.core.data.sync.ServerSessionGate
import dev.jtiisto.wellness.core.data.sync.SyncResult
import dev.jtiisto.wellness.core.data.sync.SyncScheduler
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.mockk
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@OptIn(ExperimentalCoroutinesApi::class)
class PreTurnSyncBarrierTest {

    @AfterEach
    fun resetMainDispatcher() = Dispatchers.resetMain()

    // ---- 1. Clean baseline -------------------------------------------------

    @Test
    @DisplayName("all clean branches return CLEAN + IDLE with null syncNote and zero uploads")
    fun allBranchesCleanReturnsCleanAndNullSyncNote() = barrierTest {
        val coach = ModuleHarness(this, "coach")
        val journal = ModuleHarness(this, "journal")
        val hr = ModuleHarness(this, "hr")
        val capture = FakeHrCaptureController(outcome = CaptureStopOutcome.IDLE)

        val barrier = buildBarrier(coach, journal, hr, capture)
        val report = barrier.runDetailed()

        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.CLEAN), report.coach)
        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.CLEAN), report.journal)
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(
                stopOutcome = CaptureStopOutcome.IDLE,
                flushOutcome = FlushOutcome.CLEAN,
            ),
            report.hr,
        )
        assertNull(report.syncNote)
        assertNull(barrier.run())
        assertEquals(emptyList<Long>(), coach.syncStarts)
        assertEquals(emptyList<Long>(), journal.syncStarts)
        assertEquals(emptyList<Long>(), hr.syncStarts)
    }

    // ---- 2. Concurrent execution & independent per-branch 8s timeout -------

    @Test
    @DisplayName("stalled 9s HR stop times out at 8s while retaining 1s Coach and Journal FLUSHED outcomes")
    fun concurrentTimeoutRetainsCompletedCoachAndJournalAndReportsOnlyHr() = barrierTest {
        val coach = ModuleHarness(this, "coach").apply {
            dirty = true
            flushDurationMs = 1_000L
        }
        val journal = ModuleHarness(this, "journal").apply {
            dirty = true
            flushDurationMs = 1_000L
        }
        val hr = ModuleHarness(this, "hr")
        val capture = FakeHrCaptureController(
            delayMs = 9_000L,
            outcome = CaptureStopOutcome.CLOSED,
        )

        val barrier = buildBarrier(coach, journal, hr, capture)
        val deferred = async { barrier.runDetailed() }

        // Coach and Journal launch concurrently at t=0 and finish together at t=1_000ms.
        advanceTimeBy(7_999L)
        runCurrent()
        assertEquals(listOf(0L), coach.syncStarts)
        assertEquals(listOf(1_000L), coach.syncEnds)
        assertEquals(listOf(0L), journal.syncStarts)
        assertEquals(listOf(1_000L), journal.syncEnds)
        assertFalse(deferred.isCompleted, "HR branch has not hit its 8_000ms timeout yet")

        // At t=8_000ms, HR's independent branch timeout fires without discarding siblings.
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(deferred.isCompleted, "barrier must complete at 8_000ms without an outer delay")
        assertEquals(8_000L, currentTime)

        val report = deferred.await()
        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.FLUSHED), report.coach)
        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.FLUSHED), report.journal)
        assertEquals(PreTurnSyncBarrier.HrBranchResult.TimedOut, report.hr)

        val note = requireNotNull(report.syncNote)
        assertEquals("HR capture/telemetry sync timed out before turn launch", note)
        assertTrue(note.contains("HR", ignoreCase = true))
        assertFalse(note.contains("coach", ignoreCase = true))
        assertFalse(note.contains("journal", ignoreCase = true))
        assertTrue(note.length <= PreTurnSyncBarrier.MAX_SYNC_NOTE_CHARS)
    }

    @Test
    @DisplayName("a timed-out module branch reports only that module and syncNote is capped at 1,000 chars")
    fun moduleTimeoutAndSyncNoteLengthCeiling() = barrierTest {
        val coach = ModuleHarness(this, "coach").apply {
            dirty = true
            flushDurationMs = 9_500L
        }
        val journal = ModuleHarness(this, "journal")
        val hr = ModuleHarness(this, "hr")
        val capture = FakeHrCaptureController(outcome = CaptureStopOutcome.IDLE)

        val barrier = buildBarrier(coach, journal, hr, capture)
        val report = barrier.runDetailed()

        assertEquals(8_000L, currentTime)
        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.TimedOut, report.coach)
        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.CLEAN), journalOutcome(report))
        assertEquals("Coach sync timed out before turn launch", report.syncNote)

        val oversized = PreTurnSyncBarrier.formatSyncNote(
            coach = PreTurnSyncBarrier.ModuleBranchResult.Failed("E".repeat(600)),
            journal = PreTurnSyncBarrier.ModuleBranchResult.Failed("F".repeat(600)),
            hr = PreTurnSyncBarrier.HrBranchResult.Failed("G".repeat(600)),
        )
        assertNotNull(oversized)
        assertEquals(PreTurnSyncBarrier.MAX_SYNC_NOTE_CHARS, oversized!!.length)
    }

    @Test
    @DisplayName("non-cancellation exceptions in module or HR branches isolate into Failed results without aborting clean siblings")
    fun nonCancellationFailuresIsolatePerBranch() = barrierTest {
        val coach = ModuleHarness(this, "coach").apply {
            externalSyncing = true
            externalIdleAction = { throw IllegalStateException("store exploded") }
        }
        val journal = ModuleHarness(this, "journal").apply {
            dirty = true
            flushDurationMs = 200L
        }
        val hr = ModuleHarness(this, "hr")
        val capture = FakeHrCaptureController(outcome = CaptureStopOutcome.IDLE)

        val report = buildBarrier(
            coach = coach,
            journal = journal,
            hr = hr,
            capture = capture,
            hrCaptureQuiesce = { throw IllegalArgumentException("quiesce exploded") },
        ).runDetailed()

        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Failed("IllegalStateException"), report.coach)
        assertEquals(PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.FLUSHED), report.journal)
        assertEquals(PreTurnSyncBarrier.HrBranchResult.Failed("IllegalArgumentException"), report.hr)
        assertEquals(
            "Coach sync failed (IllegalStateException); " +
                "HR capture/telemetry sync failed (IllegalArgumentException)",
            report.syncNote,
        )
    }

    // ---- 3. HR sequential pipeline & stop outcomes -------------------------

    @Test
    @DisplayName("HR branch executes awaitPendingStop -> hrCaptureQuiesce -> awaitFlushIfNeeded(hrSyncQuiesce) -> hrSyncQuiesce")
    fun hrBranchRunsStrictSequentialPipeline() = barrierTest {
        val timeline = mutableListOf<String>()
        val coach = ModuleHarness(this, "coach")
        val journal = ModuleHarness(this, "journal")
        val hr = ModuleHarness(this, "hr").apply {
            flushDurationMs = 300L
            onFlushEnter = { timeline += "hrFlush:enter@$currentTime" }
            onFlushExit = { timeline += "hrFlush:exit@$currentTime" }
        }
        val capture = object : HrCaptureController {
            override fun canStart(): Boolean = true
            override fun start(
                address: String,
                name: String?,
                workoutDate: String?,
                workoutSessionId: Long?,
            ): Boolean = true

            override fun stop() = Unit

            override suspend fun awaitPendingStop(): CaptureStopOutcome {
                timeline += "awaitPendingStop:enter@$currentTime"
                delay(200L)
                timeline += "awaitPendingStop:exit@$currentTime"
                return CaptureStopOutcome.CLOSED
            }
        }

        val barrier = PreTurnSyncBarrier(
            coachScheduler = coach.scheduler,
            coachIdle = coach.awaitIdle,
            journalScheduler = journal.scheduler,
            journalIdle = journal.awaitIdle,
            hrCaptureController = capture,
            hrCaptureQuiesce = {
                timeline += "hrCaptureQuiesce:enter@$currentTime"
                delay(150L)
                // Buffered samples flushed to Room during capture quiescence become dirty here
                // and an external HR sync flight is still winding down.
                hr.dirty = true
                hr.externalSyncing = true
                timeline += "hrCaptureQuiesce:exit@$currentTime"
            },
            hrScheduler = hr.scheduler,
            hrSyncQuiesce = {
                timeline += "hrSyncQuiesce:enter@$currentTime"
                if (hr.externalSyncing) {
                    delay(100L)
                    hr.externalSyncing = false
                }
                timeline += "hrSyncQuiesce:exit@$currentTime"
            },
        )

        val report = barrier.runDetailed()

        assertEquals(
            listOf(
                "awaitPendingStop:enter@0",
                "awaitPendingStop:exit@200",
                "hrCaptureQuiesce:enter@200",
                "hrCaptureQuiesce:exit@350",
                "hrSyncQuiesce:enter@350",
                "hrSyncQuiesce:exit@450",
                "hrFlush:enter@450",
                "hrFlush:exit@750",
                "hrSyncQuiesce:enter@750",
                "hrSyncQuiesce:exit@750",
                "hrSyncQuiesce:enter@750",
                "hrSyncQuiesce:exit@750",
            ),
            timeline,
        )
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(
                stopOutcome = CaptureStopOutcome.CLOSED,
                flushOutcome = FlushOutcome.FLUSHED,
            ),
            report.hr,
        )
        assertNull(report.syncNote)
    }

    @Test
    @DisplayName("LEFT_OPEN and DISPATCH_FAILED emit sync_note even when CLEAN; CLOSED + FLUSHED is silent; RECORDING_ACTIVE notes active strap")
    fun hrStopOutcomesFormatExpectedSyncNotes() = barrierTest {
        suspend fun runWithHr(
            stopOutcome: CaptureStopOutcome,
            hrDirty: Boolean,
            keepDirtyAfterFlush: Boolean = false,
        ): PreTurnSyncReport {
            val coach = ModuleHarness(this, "coach")
            val journal = ModuleHarness(this, "journal")
            val hr = ModuleHarness(this, "hr").apply {
                dirty = hrDirty
                clearDirtyOnSuccess = !keepDirtyAfterFlush
            }
            val capture = FakeHrCaptureController(outcome = stopOutcome)
            return buildBarrier(coach, journal, hr, capture).runDetailed()
        }

        val leftOpenClean = runWithHr(CaptureStopOutcome.LEFT_OPEN, hrDirty = false)
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(CaptureStopOutcome.LEFT_OPEN, FlushOutcome.CLEAN),
            leftOpenClean.hr,
        )
        assertEquals("HR capture session stop left final buffer open", leftOpenClean.syncNote)

        val dispatchFailedClean = runWithHr(CaptureStopOutcome.DISPATCH_FAILED, hrDirty = false)
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(CaptureStopOutcome.DISPATCH_FAILED, FlushOutcome.CLEAN),
            dispatchFailedClean.hr,
        )
        assertEquals("HR capture stop intent could not be dispatched", dispatchFailedClean.syncNote)

        val closedFlushed = runWithHr(CaptureStopOutcome.CLOSED, hrDirty = true)
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(CaptureStopOutcome.CLOSED, FlushOutcome.FLUSHED),
            closedFlushed.hr,
        )
        assertNull(closedFlushed.syncNote)

        val recordingActiveFlushed = runWithHr(CaptureStopOutcome.RECORDING_ACTIVE, hrDirty = true)
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(CaptureStopOutcome.RECORDING_ACTIVE, FlushOutcome.FLUSHED),
            recordingActiveFlushed.hr,
        )
        assertEquals("HR strap capture is still actively recording", recordingActiveFlushed.syncNote)

        val leftOpenAndDirty = runWithHr(
            CaptureStopOutcome.LEFT_OPEN,
            hrDirty = true,
            keepDirtyAfterFlush = true,
        )
        assertEquals(
            "HR capture session stop left final buffer open, HR telemetry upload incomplete",
            leftOpenAndDirty.syncNote,
        )
    }

    // ---- 4. Local caller cancellation vs app-owned upload flights ----------

    @Test
    @DisplayName("cancelling barrier.run() mid-flight rethrows CancellationException immediately while SyncScheduler flight finishes")
    fun callerCancellationRethrowsImmediatelyWhileUploadFlightCompletes() = barrierTest {
        val coach = ModuleHarness(this, "coach").apply {
            dirty = true
            flushDurationMs = 3_000L
        }
        val journal = ModuleHarness(this, "journal")
        val hr = ModuleHarness(this, "hr")
        val capture = FakeHrCaptureController(outcome = CaptureStopOutcome.IDLE)
        val barrier = buildBarrier(coach, journal, hr, capture)

        var caughtCancellation: CancellationException? = null
        var cancelledAtTime: Long? = null
        val callerJob = launch {
            try {
                barrier.run()
            } catch (ce: CancellationException) {
                caughtCancellation = ce
                cancelledAtTime = currentTime
                throw ce
            }
        }

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(0L), coach.syncStarts)
        assertTrue(coach.syncEnds.isEmpty(), "upload must still be mid-flight at 500ms")

        callerJob.cancel(CancellationException("local cancel during SyncingPreTurn"))
        runCurrent()

        assertTrue(callerJob.isCancelled)
        assertTrue(callerJob.isCompleted)
        assertNotNull(caughtCancellation)
        assertEquals(500L, cancelledAtTime, "caller must unwind at the exact cancellation instant")
        assertFalse(coach.syncWasCancelled, "app-owned SyncScheduler upload must never be cancelled")
        assertTrue(coach.syncEnds.isEmpty(), "upload is still running on app scope at 500ms")

        // Advance remaining 2_500ms: the app-owned upload completes and clears dirty rows.
        advanceTimeBy(2_500L)
        runCurrent()
        assertEquals(listOf(3_000L), coach.syncEnds)
        assertFalse(coach.syncWasCancelled)
        assertFalse(coach.dirty)
    }

    // ---- 5. External ForceSync flight & FlushOutcome matrix ----------------

    @Test
    @DisplayName("awaitFlushIfNeeded awaits external ForceSync that clears dirty data and returns CLEAN without redundant upload")
    fun externalForceSyncClearingDirtyReturnsCleanWithoutRedundantUpload() = barrierTest {
        val coach = ModuleHarness(this, "coach").apply {
            dirty = true
            externalSyncing = true
            externalIdleAction = {
                delay(1_200L)
                dirty = false
                externalSyncing = false
            }
        }

        val outcome = coach.scheduler.awaitFlushIfNeeded(coach.awaitIdle)

        assertEquals(FlushOutcome.CLEAN, outcome)
        assertEquals(1_200L, currentTime)
        assertEquals(1, coach.externalIdleCalls)
        assertEquals(emptyList<Long>(), coach.syncStarts, "must not launch a redundant upload after ForceSync")
    }

    @Test
    @DisplayName("awaitFlushIfNeeded flushes when dirty remains after external sync and covers DIRTY_REMAINING, OFFLINE, and STOPPED")
    fun externalForceSyncAndFlushOutcomeMatrix() = barrierTest {
        // 1. Dirty remains after external ForceSync -> launches one scheduler upload -> FLUSHED.
        val residualDirty = ModuleHarness(this, "coach").apply {
            dirty = true
            externalSyncing = true
            flushDurationMs = 400L
            externalIdleAction = {
                delay(600L)
                externalSyncing = false
                // dirty stays true (e.g. local edit arrived while ForceSync was running)
            }
        }
        assertEquals(FlushOutcome.FLUSHED, residualDirty.scheduler.awaitFlushIfNeeded(residualDirty.awaitIdle))
        assertEquals(listOf(600L), residualDirty.syncStarts)
        assertEquals(listOf(1_000L), residualDirty.syncEnds)

        // 2. Upload fails and leaves dirty rows while online -> DIRTY_REMAINING.
        val dirtyRemaining = ModuleHarness(this, "coach").apply {
            dirty = true
            clearDirtyOnSuccess = false
            syncResultFactory = { SyncResult(success = false, error = IOException("502")) }
        }
        // 3. Offline with dirty rows -> OFFLINE without calling syncFn.
        val offlineDirty = ModuleHarness(this, "journal").apply {
            dirty = true
            online = false
        }
        // 4. Stopped scheduler -> STOPPED.
        val stoppedHr = ModuleHarness(this, "hr").apply {
            dirty = true
        }
        stoppedHr.scheduler.stop()
        runCurrent()

        val report = buildBarrier(
            coach = dirtyRemaining,
            journal = offlineDirty,
            hr = stoppedHr,
            capture = FakeHrCaptureController(outcome = CaptureStopOutcome.IDLE),
        ).runDetailed()

        assertEquals(
            PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.DIRTY_REMAINING),
            report.coach,
        )
        assertEquals(
            PreTurnSyncBarrier.ModuleBranchResult.Completed(FlushOutcome.OFFLINE),
            report.journal,
        )
        assertEquals(
            PreTurnSyncBarrier.HrBranchResult.Completed(CaptureStopOutcome.IDLE, FlushOutcome.STOPPED),
            report.hr,
        )
        assertEquals(emptyList<Long>(), offlineDirty.syncStarts)
        assertEquals(emptyList<Long>(), stoppedHr.syncStarts)
        assertEquals(
            "Coach sync incomplete (unsynced local edits remain); " +
                "Journal sync offline (local edits not yet uploaded); " +
                "HR telemetry scheduler stopped",
            report.syncNote,
        )
    }

    @Test
    @DisplayName("an already in-flight scheduler upload is awaited via flightWaiters without starting a duplicate upload")
    fun alreadyInFlightSchedulerUploadIsAwaitedOnce() = barrierTest {
        val coach = ModuleHarness(this, "coach").apply {
            dirty = true
            flushDurationMs = 1_500L
        }
        coach.scheduler.requestSync()
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(0L), coach.syncStarts)

        val outcome = coach.scheduler.awaitFlushIfNeeded()

        assertEquals(FlushOutcome.CLEAN, outcome)
        assertEquals(1_500L, currentTime)
        assertEquals(listOf(0L), coach.syncStarts)
        assertEquals(listOf(1_500L), coach.syncEnds)
    }

    // ---- 6. ServerSessionGate dispatch fence on all 7 AssistantApi mutations

    @Test
    @DisplayName("gate.markClosed() blocks all 7 AssistantApi mutations with ServerSessionClosedException and 0 HTTP requests")
    fun markClosedBlocksAllSevenAssistantMutationsBeforeKtor() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<HttpRequestData>())
        val gate = ServerSessionGate()
        gate.markClosed()

        val api = buildAssistantApi(gate) { request ->
            requests += request
            respond(
                content = ADMISSION_JSON,
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        assertThrows<ServerSessionClosedException> {
            api.createThread(
                CreateThreadRequestDto(
                    clientRequestId = "req-create-1",
                    provider = "agy",
                    message = "Plan check for 2030-01-16",
                ),
            )
        }
        assertThrows<ServerSessionClosedException> {
            api.sendMessage(
                threadId = 42L,
                request = PostMessageRequestDto(
                    clientRequestId = "req-msg-1",
                    action = "message",
                    message = "Move 2030-01-16 session to 2030-01-18",
                ),
            )
        }
        assertThrows<ServerSessionClosedException> {
            api.stopTurn(
                threadId = 42L,
                request = StopTurnRequestDto(attemptId = "22222222-3333-4444-8555-666666666660"),
            )
        }
        assertThrows<ServerSessionClosedException> {
            api.retryTurn(
                threadId = 42L,
                request = RetryTurnRequestDto(
                    clientRequestId = "req-retry-1",
                    expectedAttemptId = "22222222-3333-4444-8555-666666666660",
                ),
            )
        }
        assertThrows<ServerSessionClosedException> {
            api.forkThread(
                threadId = 42L,
                request = ForkThreadRequestDto(
                    clientRequestId = "req-fork-1",
                    provider = "claude",
                    action = "message",
                    message = "Continue 2030-01-16 plan on alternate provider",
                ),
            )
        }
        assertThrows<ServerSessionClosedException> {
            api.dismissProposal(
                threadId = 42L,
                request = DismissProposalRequestDto(proposalMessageId = 12L),
            )
        }
        assertThrows<ServerSessionClosedException> {
            api.deleteThread(threadId = 42L)
        }

        assertEquals(0, requests.size, "no HTTP request may enter Ktor after markClosed()")
        assertEquals(0, gate.dispatchCount)
    }

    @Test
    @DisplayName("awaitDispatchesDrained() suspends while an AssistantApi mutation is inside MockEngine and completes immediately once it finishes")
    fun awaitDispatchesDrainedWaitsForInFlightMutationAndCompletesImmediately() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<HttpRequestData>())
        val enteredEngine = CompletableDeferred<Unit>()
        val releaseEngine = CompletableDeferred<Unit>()
        val drained = AtomicBoolean(false)
        val gate = ServerSessionGate()

        val api = buildAssistantApi(gate) { request ->
            requests += request
            enteredEngine.complete(Unit)
            releaseEngine.await()
            respond(
                content = ADMISSION_JSON,
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val inFlightMutation = async {
            api.sendMessage(
                threadId = 7L,
                request = PostMessageRequestDto(
                    clientRequestId = "req-inflight-1",
                    action = "message",
                    message = "Check 2030-01-19 slot",
                ),
            )
        }
        enteredEngine.await()
        assertEquals(1, gate.dispatchCount)
        assertEquals(1, requests.size)

        val drainJob = launch {
            gate.awaitDispatchesDrained()
            drained.set(true)
        }
        runCurrent()

        assertFalse(gate.isOpen, "awaitDispatchesDrained must mark the gate closed immediately")
        assertFalse(drained.get(), "awaitDispatchesDrained must suspend while MockEngine is still in flight")
        assertFalse(drainJob.isCompleted)

        // Any new mutation attempted while draining is refused before touching Ktor.
        assertThrows<ServerSessionClosedException> {
            api.deleteThread(threadId = 7L)
        }
        assertEquals(1, requests.size)

        releaseEngine.complete(Unit)
        val admission = inFlightMutation.await()
        drainJob.join()

        assertEquals(7L, admission.threadId)
        assertEquals("22222222-3333-4444-8555-666666666660", admission.attemptId)
        assertTrue(drained.get())
        assertEquals(0, gate.dispatchCount)
    }

    @Test
    @DisplayName("cancelling an in-flight AssistantApi mutation releases its dispatch ticket so awaitDispatchesDrained() finishes")
    fun cancelledInFlightMutationReleasesDispatchTicket() = runTest {
        val enteredEngine = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<Unit>()
        val drained = AtomicBoolean(false)
        val gate = ServerSessionGate()

        val api = buildAssistantApi(gate) {
            enteredEngine.complete(Unit)
            neverCompletes.await()
            respond(
                content = ADMISSION_JSON,
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val mutationJob = launch {
            api.createThread(CreateThreadRequestDto(message = "Review 2030-01-15 session"))
        }
        enteredEngine.await()
        assertEquals(1, gate.dispatchCount)

        gate.markClosed()
        val drainJob = launch {
            gate.awaitDispatchesDrained()
            drained.set(true)
        }
        runCurrent()
        assertFalse(drained.get())

        mutationJob.cancel()
        mutationJob.join()
        drainJob.join()

        assertTrue(drained.get())
        assertEquals(0, gate.dispatchCount)
    }

    @Test
    @DisplayName("awaitFlushIfNeeded awaits a real store Mutex held before isSyncing flips and propagates dirty-probe failures or pre-flight cancellation")
    fun externalMutexQuiescenceDirtyProbeFailureAndPreFlightCancellation() = barrierTest {
        // 1. Worker holds store Mutex BEFORE setting externalSyncing = true: barrier still waits out the mutex!
        val storeMutex = Mutex()
        var workerFinished = false
        val coach = ModuleHarness(this, "coach").apply {
            dirty = false
            externalSyncing = false
            externalIdleAction = { storeMutex.withLock { } }
        }
        storeMutex.lock()
        val workerJob = launch {
            try {
                delay(1_200L)
                workerFinished = true
            } finally {
                storeMutex.unlock()
            }
        }
        val flushDeferred = async { coach.scheduler.awaitFlushIfNeeded(coach.awaitIdle) }
        runCurrent()
        assertFalse(flushDeferred.isCompleted, "must wait on storeMutex even while isSyncing is false")

        advanceTimeBy(1_200L)
        runCurrent()
        assertTrue(workerFinished)
        assertEquals(FlushOutcome.CLEAN, flushDeferred.await())
        workerJob.join()

        // 2. Pre-flight cancellation while waiting on an external mutex cancels immediately without queueing an upload!
        val lockedMutex = Mutex()
        lockedMutex.lock()
        val cancelTarget = ModuleHarness(this, "journal").apply {
            dirty = true
            externalIdleAction = { lockedMutex.withLock { } }
        }
        val waitingFlush = launch {
            cancelTarget.scheduler.awaitFlushIfNeeded(cancelTarget.awaitIdle)
        }
        runCurrent()
        waitingFlush.cancel()
        waitingFlush.join()
        lockedMutex.unlock()
        runCurrent()
        assertEquals(0, cancelTarget.syncStarts.size, "cancelled pre-flight wait must not launch an upload later")

        // 3. Propagating dirty probe: a Room error in hasDirtyData surfaces as Failed(...) in PreTurnSyncBarrier!
        val brokenScheduler = SyncScheduler(
            scope = backgroundScope,
            name = "broken-coach",
            syncFn = { SyncResult(success = true) },
            isSyncing = { false },
            hasDirtyData = { throw IllegalStateException("room corrupt") },
            isOnline = { true },
            isNetworkError = { false },
            debugLog = mockk(relaxed = true),
        )
        val cleanJournal = ModuleHarness(this, "journal")
        val cleanHr = ModuleHarness(this, "hr")
        val capture = object : HrCaptureController {
            override fun canStart(): Boolean = false
            override fun start(address: String, name: String?, workoutDate: String?, workoutSessionId: Long?): Boolean = false
            override fun stop() = Unit
        }
        val barrier = PreTurnSyncBarrier(
            coachScheduler = brokenScheduler,
            coachIdle = {},
            journalScheduler = cleanJournal.scheduler,
            journalIdle = cleanJournal.awaitIdle,
            hrCaptureController = capture,
            hrCaptureQuiesce = {},
            hrScheduler = cleanHr.scheduler,
            hrSyncQuiesce = cleanHr.awaitIdle,
        )
        val report = barrier.runDetailed()
        assertEquals(
            PreTurnSyncBarrier.ModuleBranchResult.Failed("IllegalStateException"),
            report.coach,
        )
        assertTrue(report.syncNote?.contains("Coach sync failed (IllegalStateException)") == true)
    }

    @Test
    @DisplayName("mutation coroutine paused right before withDispatchTicket throws ServerSessionClosedException when gate.markClosed() lands before resumption")
    fun pausedBeforeDispatchBoundaryThrowsWhenGateClosesBeforeEntry() = runTest {
        val requests = Collections.synchronizedList(mutableListOf<HttpRequestData>())
        val pausedAtBoundary = CompletableDeferred<Unit>()
        val releaseToDispatch = CompletableDeferred<Unit>()
        val gate = ServerSessionGate()
        val api = buildAssistantApi(gate) { request ->
            requests += request
            respond(
                content = ADMISSION_JSON,
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        supervisorScope {
            val caller = async {
                pausedAtBoundary.complete(Unit)
                releaseToDispatch.await()
                api.sendMessage(
                    threadId = 42L,
                    request = PostMessageRequestDto(
                        clientRequestId = "req-boundary-1",
                        action = "message",
                        message = "Check 2030-01-20 recovery",
                    ),
                )
            }
            pausedAtBoundary.await()
            // Server switch closes admission while caller is suspended right before AssistantApi entry:
            gate.markClosed()
            releaseToDispatch.complete(Unit)

            assertThrows<ServerSessionClosedException> { caller.await() }
        }
        assertEquals(0, requests.size, "post-close resumption must never enter Ktor")
        assertEquals(0, gate.dispatchCount)
    }

    @Test
    @DisplayName("awaitFlushIfNeededWithLock holds store Mutex across clean dirty probe and admits flights atomically on Main")
    fun quiescentLockSerializesProbeAgainstConcurrentWorkerAndAdmitsAtomicallyOnMain() = barrierTest {
        val storeMutex = Mutex()
        val probeEntered = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        var workerEnteredMutex = false
        var dirtyFlag = false

        val scheduler = SyncScheduler(
            scope = backgroundScope,
            name = "locked-coach",
            syncFn = { SyncResult(success = true) },
            isSyncing = { false }, // stays false even when worker requests storeMutex!
            hasDirtyData = {
                probeEntered.complete(Unit)
                releaseProbe.await()
                dirtyFlag
            },
            isOnline = { true },
            isNetworkError = { false },
            debugLog = mockk(relaxed = true),
        )

        val flushCall = async {
            scheduler.awaitFlushIfNeededWithLock { probe ->
                storeMutex.withLock { probe() }
            }
        }
        probeEntered.await()

        // While hasDirtyData() is suspended, an external Worker attempts to take storeMutex (with isSyncing = false):
        val worker = launch {
            storeMutex.withLock {
                workerEnteredMutex = true
                dirtyFlag = true
            }
        }
        runCurrent()
        assertFalse(workerEnteredMutex, "worker must queue behind storeMutex while clean dirty probe is in flight")

        releaseProbe.complete(Unit)
        assertEquals(FlushOutcome.CLEAN, flushCall.await())
        worker.join()
        assertTrue(workerEnteredMutex)

        // 2. Dirty probe where requestSync() claims syncInFlight while the probe holds storeMutex:
        //    awaitQuiescentAndProbeDirty revalidates syncInFlight, awaits the competing flight, and returns CLEAN!
        val dirtyMutex = Mutex()
        val dirtyProbeEntered = CompletableDeferred<Unit>()
        val releaseDirtyProbe = CompletableDeferred<Unit>()
        var dirtyState = true
        var syncRuns = 0
        lateinit var competingScheduler: SyncScheduler
        competingScheduler = SyncScheduler(
            scope = backgroundScope,
            name = "competing-coach",
            syncFn = {
                dirtyMutex.withLock {
                    syncRuns += 1
                    delay(500L)
                    dirtyState = false
                    SyncResult(success = true)
                }
            },
            isSyncing = { false },
            hasDirtyData = {
                if (!dirtyProbeEntered.isCompleted) {
                    dirtyProbeEntered.complete(Unit)
                    releaseDirtyProbe.await()
                }
                dirtyState
            },
            isOnline = { true },
            isNetworkError = { false },
            debugLog = mockk(relaxed = true),
        )

        val competingBarrierFlush = async {
            competingScheduler.awaitFlushIfNeededWithLock { probe ->
                dirtyMutex.withLock { probe() }
            }
        }
        dirtyProbeEntered.await()
        // Competing scheduler flight claims syncInFlight and queues on dirtyMutex while probe is suspended:
        competingScheduler.requestSync()
        runCurrent()
        releaseDirtyProbe.complete(Unit)

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(FlushOutcome.CLEAN, competingBarrierFlush.await())
        assertEquals(1, syncRuns)
    }

    // ---- Test helpers ------------------------------------------------------

    private fun barrierTest(body: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        body()
    }

    private fun journalOutcome(report: PreTurnSyncReport): PreTurnSyncBarrier.ModuleBranchResult =
        report.journal

    private fun buildBarrier(
        coach: ModuleHarness,
        journal: ModuleHarness,
        hr: ModuleHarness,
        capture: HrCaptureController,
        hrCaptureQuiesce: suspend () -> Unit = {},
        branchTimeoutMs: Long = PreTurnSyncBarrier.DEFAULT_BRANCH_TIMEOUT_MS,
    ): PreTurnSyncBarrier = PreTurnSyncBarrier(
        coachScheduler = coach.scheduler,
        coachIdle = coach.awaitIdle,
        journalScheduler = journal.scheduler,
        journalIdle = journal.awaitIdle,
        hrCaptureController = capture,
        hrCaptureQuiesce = hrCaptureQuiesce,
        hrScheduler = hr.scheduler,
        hrSyncQuiesce = hr.awaitIdle,
        branchTimeoutMs = branchTimeoutMs,
    )

    private fun buildAssistantApi(
        gate: ServerSessionGate,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): AssistantApi {
        val config = ServerConfig(BASE_URL)
        val debugLog = mockk<DebugLog>(relaxed = true)
        val engine = MockEngine { request -> handler(request) }
        val client = buildHttpClient(engine, config, WellnessJson, debugLog)
        return AssistantApi(
            client = client,
            config = config,
            session = gate,
            json = WellnessJson,
            debugLog = debugLog,
        )
    }

    private class FakeHrCaptureController(
        private val delayMs: Long = 0L,
        private val outcome: CaptureStopOutcome = CaptureStopOutcome.IDLE,
    ) : HrCaptureController {
        override fun canStart(): Boolean = true

        override fun start(
            address: String,
            name: String?,
            workoutDate: String?,
            workoutSessionId: Long?,
        ): Boolean = true

        override fun stop() = Unit

        override suspend fun awaitPendingStop(): CaptureStopOutcome {
            if (delayMs > 0L) delay(delayMs)
            return outcome
        }
    }

    private class ModuleHarness(
        private val scope: TestScope,
        name: String,
    ) {
        var online: Boolean = true
        var dirty: Boolean = false
        var externalSyncing: Boolean = false
        var flushDurationMs: Long = 0L
        var clearDirtyOnSuccess: Boolean = true
        var syncWasCancelled: Boolean = false
        var externalIdleCalls: Int = 0

        var externalIdleAction: (suspend () -> Unit)? = null
        var onFlushEnter: (() -> Unit)? = null
        var onFlushExit: (() -> Unit)? = null
        var syncResultFactory: () -> SyncResult = { SyncResult(success = true) }

        val syncStarts = mutableListOf<Long>()
        val syncEnds = mutableListOf<Long>()

        val awaitIdle: suspend () -> Unit = {
            externalIdleCalls++
            val action = externalIdleAction
            if (action != null) {
                action()
            } else {
                externalSyncing = false
            }
        }

        val scheduler: SyncScheduler = SyncScheduler(
            scope = scope.backgroundScope,
            name = name,
            syncFn = ::executeSync,
            isSyncing = { externalSyncing },
            hasDirtyData = { dirty },
            isOnline = { online },
            isNetworkError = { it is IOException },
            debugLog = mockk(relaxed = true),
        )

        private suspend fun executeSync(): SyncResult {
            syncStarts += scope.currentTime
            onFlushEnter?.invoke()
            try {
                if (flushDurationMs > 0L) delay(flushDurationMs)
                val result = syncResultFactory()
                if (result.success && clearDirtyOnSuccess) {
                    dirty = false
                }
                return result
            } catch (ce: CancellationException) {
                syncWasCancelled = true
                throw ce
            } finally {
                onFlushExit?.invoke()
                syncEnds += scope.currentTime
            }
        }
    }

    private companion object {
        const val BASE_URL = "http://fixture.invalid/wellness"

        const val ADMISSION_JSON =
            """{"thread_id":7,"message_id":12,"attempt_id":"22222222-3333-4444-8555-666666666660",""" +
                """"attempt_num":1,"started_at":"2030-01-15T18:30:00Z","status":"pending"}"""
    }
}
