package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.sync.DebugLog
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantStoreTest {

    // =========================================================================
    // 1. Boot & initialization
    // =========================================================================

    @Test
    @DisplayName("config 404 sets disabledError without starting active poll; unclassified poll 404 rechecks config")
    fun config404SetsDisabledErrorAndUnclassifiedPoll404RechecksConfig() = runTest {
        val h = Harness(this)
        coEvery { h.repo.config() } throws httpError(status = 404, errorCode = null, detail = "Not Found")

        h.bootForeground()

        assertEquals(AssistantStore.MODULE_DISABLED_MESSAGE, h.store.state.value.disabledError)
        assertFalse(h.store.state.value.isLoading)
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.polledAttemptId)
        coVerify(exactly = 0) { h.repo.starters() }
        coVerify(exactly = 0) { h.repo.active() }
        h.store.stopAndJoin()

        // Unclassified 404 mid-poll (module unmounted) stops poll and rechecks /config -> disabledError:
        val h2 = Harness(this)
        h2.bootForeground()
        coEvery { h2.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 10L, attemptId = "att-10")
        coEvery { h2.repo.fetchLiveThread(10L) } returns sampleThread(id = 10L, status = "running", attemptId = "att-10")

        h2.store.startThread(message = "Plan next week")
        runCurrent()
        assertEquals(10L, h2.store.state.value.polledThreadId)

        coEvery { h2.repo.fetchLiveThread(10L) } throws httpError(status = 404, errorCode = null, detail = "Not Found")
        coEvery { h2.repo.config() } throws httpError(status = 404, errorCode = null, detail = "Not Found")
        advanceTimeBy(1_000L)
        runCurrent()

        assertNull(h2.store.state.value.polledThreadId)
        assertNull(h2.store.state.value.activeStub)
        assertEquals(AssistantStore.MODULE_DISABLED_MESSAGE, h2.store.state.value.disabledError)
        h2.store.stopAndJoin()
    }

    @Test
    @DisplayName("initialize with running /active adopts live poll and navigates from NEW_THREAD unless viewIntentGeneration moved")
    fun initializeAdoptsActiveTurnAndRespectsViewIntentGeneration() = runTest {
        // Subcase A: viewIntentGeneration unchanged -> navigates NEW_THREAD -> THREAD(T_a)
        val h1 = Harness(this)
        coEvery { h1.repo.active() } returns sampleActiveTurn(threadId = 11L, attemptId = "att-11")
        coEvery { h1.repo.fetchLiveThread(11L) } returns sampleThread(
            id = 11L,
            status = "running",
            attemptId = "att-11",
        )

        h1.bootForeground()

        assertEquals(AssistantView.THREAD, h1.store.state.value.view)
        assertEquals(11L, h1.store.state.value.selectedThreadId)
        assertEquals(11L, h1.store.state.value.polledThreadId)
        assertEquals("att-11", h1.store.state.value.polledAttemptId)
        assertEquals("att-11", h1.store.state.value.activeStub?.attemptId)
        assertEquals(11L, h1.store.state.value.viewingThread?.id)
        assertFalse(h1.store.state.value.isLoading)
        h1.store.stopAndJoin()

        // Subcase B: user taps openHistory() before /active returns -> adopts poll without hijacking HISTORY view
        val h2 = Harness(this)
        val activeGate = CompletableDeferred<ActiveTurnInfoDto?>()
        coEvery { h2.repo.active() } coAnswers { activeGate.await() }
        coEvery { h2.repo.fetchLiveThread(12L) } returns sampleThread(
            id = 12L,
            status = "running",
            attemptId = "att-12",
        )
        h2.stubHistory(listOf(sampleSummary(id = 12L, status = "running")))

        h2.store.start()
        h2.onStart?.invoke()
        runCurrent()
        val initJob = launch { h2.store.initialize() }
        runCurrent()

        h2.store.openHistory()
        runCurrent()
        assertEquals(AssistantView.HISTORY, h2.store.state.value.view)

        activeGate.complete(sampleActiveTurn(threadId = 12L, attemptId = "att-12"))
        initJob.join()
        runCurrent()

        assertEquals(AssistantView.HISTORY, h2.store.state.value.view)
        assertNull(h2.store.state.value.selectedThreadId)
        assertEquals(12L, h2.store.state.value.polledThreadId)
        assertEquals("att-12", h2.store.state.value.polledAttemptId)
        assertEquals("att-12", h2.store.state.value.activeStub?.attemptId)
        h2.store.stopAndJoin()
    }

    @Test
    @DisplayName("sticky ui_prefs restores valid selection, falls back on unavailable provider/model, and selectProvider/selectModel persist prefs & invalidate replay")
    fun stickyUiPrefsValidationPersistenceAndReplayInvalidation() = runTest {
        // 1. Valid sticky provider + model restored
        val h1 = Harness(this)
        coEvery { h1.repo.readUiPrefs() } returns AssistantUiPrefsDto(
            provider = "claude",
            model = "claude-opus-4",
        )
        h1.bootForeground()
        assertEquals("claude", h1.store.state.value.selectedProvider)
        assertEquals("claude-opus-4", h1.store.state.value.selectedModel)
        h1.store.stopAndJoin()

        // 2. Unavailable cached provider falls back to config.defaultProvider & its defaultModel
        val h2 = Harness(this)
        coEvery { h2.repo.readUiPrefs() } returns AssistantUiPrefsDto(
            provider = "codex",
            model = "codex-mini",
        )
        h2.bootForeground()
        assertEquals("agy", h2.store.state.value.selectedProvider)
        assertEquals("gemini-pro", h2.store.state.value.selectedModel)
        h2.store.stopAndJoin()

        // 3. Available cached provider with retired model falls back to provider's defaultModel;
        //    selectProvider / selectModel persist ui_prefs and clear NEW_THREAD pendingReplay
        val h3 = Harness(this)
        coEvery { h3.repo.readUiPrefs() } returns AssistantUiPrefsDto(
            provider = "claude",
            model = "claude-retired-v1",
        )
        h3.bootForeground()
        assertEquals("claude", h3.store.state.value.selectedProvider)
        assertEquals("claude-sonnet-4", h3.store.state.value.selectedModel)

        coEvery { h3.repo.createThreadRaw(any()) } throws httpError(status = 503, errorCode = null, detail = "Unavailable")
        h3.store.startThread(message = "Draft turn", draftRevision = 1L)
        runCurrent()
        assertNotNull(h3.store.awaitPendingReplay())

        // Unavailable provider selection is ignored and preserves current selection:
        h3.store.selectProvider("codex")
        runCurrent()
        assertEquals("claude", h3.store.state.value.selectedProvider)
        assertNotNull(h3.store.awaitPendingReplay())

        // Valid selectProvider clears pendingReplay and persists ui_prefs:
        h3.store.selectProvider("agy")
        runCurrent()
        assertEquals("agy", h3.store.state.value.selectedProvider)
        assertEquals("gemini-pro", h3.store.state.value.selectedModel)
        assertNull(h3.store.awaitPendingReplay())
        coVerify { h3.repo.writeUiPrefs(AssistantUiPrefsDto(provider = "agy", model = "gemini-pro")) }

        // Fail another POST to verify selectModel also invalidates pendingReplay and persists ui_prefs:
        h3.store.startThread(message = "Draft turn", draftRevision = 1L)
        runCurrent()
        assertNotNull(h3.store.awaitPendingReplay())

        h3.store.selectModel("gemini-flash")
        runCurrent()
        assertEquals("gemini-flash", h3.store.state.value.selectedModel)
        assertNull(h3.store.awaitPendingReplay())
        coVerify { h3.repo.writeUiPrefs(AssistantUiPrefsDto(provider = "agy", model = "gemini-flash")) }
        h3.store.stopAndJoin()
    }

    // =========================================================================
    // 2. View navigation & generation isolation
    // =========================================================================

    @Test
    @DisplayName("openNewThread and openHistory advance viewIntentGeneration & openGeneration without touching pollGeneration or pollJob")
    fun openNewThreadAndOpenHistoryKeepActivePollUntouchedAndCancelStaleOpenRead() = runTest {
        val h = Harness(this)
        h.bootForeground()

        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 20L, attemptId = "att-20")
        var pollFetches = 0
        coEvery { h.repo.fetchLiveThread(20L) } coAnswers {
            pollFetches += 1
            sampleThread(id = 20L, status = "running", attemptId = "att-20")
        }

        h.store.startThread(message = "Check threshold pace")
        runCurrent()
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(20L, h.store.state.value.polledThreadId)
        assertEquals(1, pollFetches)

        // Navigate to HISTORY: pollJob continues ticking on the exact same schedule
        h.store.openHistory()
        runCurrent()
        assertEquals(AssistantView.HISTORY, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertNull(h.store.state.value.viewingThread)
        assertEquals(20L, h.store.state.value.polledThreadId)
        assertEquals("att-20", h.store.state.value.polledAttemptId)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, pollFetches)

        // Start an openThread(30) read, then call openNewThread() before it returns -> stale openGeneration dropped
        val open30Gate = CompletableDeferred<OpenThreadReadResult>()
        coEvery { h.repo.openThreadRead(30L) } coAnswers { open30Gate.await() }
        h.store.openThread(30L)
        runCurrent()
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(30L, h.store.state.value.selectedThreadId)

        h.store.openNewThread()
        runCurrent()
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertEquals(20L, h.store.state.value.polledThreadId)

        val detail30 = sampleThread(id = 30L, status = "completed", attemptId = "att-30")
        open30Gate.complete(OpenThreadReadResult.Live(detail30.detail, detail30.raw))
        runCurrent()
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.viewingThread)

        // Background poll 20L still ticks and settles cleanly while user remains on NEW_THREAD
        coEvery { h.repo.fetchLiveThread(20L) } returns sampleThread(id = 20L, status = "completed", attemptId = "att-20")
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.activeStub)
        assertTrue(h.cachedThreads.containsKey(20L))
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("openThread handles Live, offline Cached, unrelated poll U settling mid-open, and direct 404 thread_not_found")
    fun openThreadLiveCachedUnrelatedPollSettlementAndDirect404() = runTest {
        val h = Harness(this)
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 99L, attemptId = "att-99")
        coEvery { h.repo.fetchLiveThread(99L) } returns sampleThread(id = 99L, status = "running", attemptId = "att-99")
        h.bootForeground()
        assertEquals(99L, h.store.state.value.polledThreadId)

        // 1. Offline Cached read sets viewingIsStaleCache = true while keeping unrelated poll 99L untouched
        val cached32 = sampleThread(id = 32L, status = "completed", attemptId = "att-32").detail
        coEvery { h.repo.openThreadRead(32L) } returns OpenThreadReadResult.Cached(cached32)
        h.store.openThread(32L)
        runCurrent()
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(32L, h.store.state.value.selectedThreadId)
        assertEquals(cached32, h.store.state.value.viewingThread)
        assertTrue(h.store.state.value.viewingIsStaleCache)
        assertEquals(99L, h.store.state.value.polledThreadId)

        // 2. openThread(33L) suspended while unrelated poll U (99L) settles terminally:
        //    U caches thread_99 without hijacking 33L, and 33L publishes Live snapshot cleanly
        val open33Gate = CompletableDeferred<OpenThreadReadResult>()
        coEvery { h.repo.openThreadRead(33L) } coAnswers { open33Gate.await() }
        h.store.openThread(33L)
        runCurrent()
        assertEquals(33L, h.store.state.value.selectedThreadId)
        assertNull(h.store.state.value.viewingThread)

        val settled99 = sampleThread(id = 99L, status = "completed", attemptId = "att-99")
        coEvery { h.repo.fetchLiveThread(99L) } returns settled99
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertEquals(settled99.raw, h.cachedThreads[99L])
        assertEquals(33L, h.store.state.value.selectedThreadId)
        assertNull(h.store.state.value.viewingThread)

        val live33 = sampleThread(id = 33L, status = "completed", attemptId = "att-33")
        open33Gate.complete(OpenThreadReadResult.Live(live33.detail, live33.raw))
        runCurrent()
        assertEquals(live33.detail, h.store.state.value.viewingThread)
        assertFalse(h.store.state.value.viewingIsStaleCache)
        assertEquals(live33.raw, h.cachedThreads[33L])

        // 2b. openThread(34L) Live non-terminal while unrelated poll U2 (98L) clears mid-read adopts 34L via fresh tuple
        h.store.openNewThread()
        runCurrent()
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 98L, attemptId = "att-98")
        coEvery { h.repo.fetchLiveThread(98L) } returns sampleThread(id = 98L, status = "running", attemptId = "att-98")
        h.onStart?.invoke()
        runCurrent()
        assertEquals(98L, h.store.state.value.polledThreadId)

        val open34Gate = CompletableDeferred<OpenThreadReadResult>()
        coEvery { h.repo.openThreadRead(34L) } coAnswers { open34Gate.await() }
        h.store.openThread(34L)
        runCurrent()

        coEvery { h.repo.fetchLiveThread(98L) } returns sampleThread(id = 98L, status = "completed", attemptId = "att-98")
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)

        val running34 = sampleThread(id = 34L, status = "running", attemptId = "att-34")
        coEvery { h.repo.fetchLiveThread(34L) } returns sampleThread(id = 34L, status = "completed", attemptId = "att-34")
        open34Gate.complete(OpenThreadReadResult.Live(running34.detail, running34.raw))
        runCurrent()
        assertEquals(34L, h.store.state.value.selectedThreadId)
        assertNull(h.store.state.value.polledThreadId) // Adopted 34L and settled on tick 0
        assertTrue(h.cachedThreads.containsKey(34L))

        // 3. Direct openThread(44L) 404 thread_not_found tombstones 44L, purges cache, redirects, and emits event
        h.cachedThreads[44L] = """{"id":44}"""
        h.stubHistory(
            listOf(
                sampleSummary(id = 33L, status = "completed"),
                sampleSummary(id = 44L, status = "completed"),
            ),
        )
        h.store.openHistory()
        runCurrent()
        assertEquals(listOf(33L, 44L), h.store.state.value.history.map { it.id })

        coEvery { h.repo.openThreadRead(44L) } throws httpError(
            status = 404,
            errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND,
            detail = "Thread not found",
        )

        h.store.openThread(44L)
        runCurrent()

        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertNull(h.store.state.value.viewingThread)
        assertFalse(h.cachedThreads.containsKey(44L))
        assertTrue(44L in h.purgedThreadIds)
        assertEquals(listOf(33L), h.store.state.value.history.map { it.id })
        assertTrue(h.emittedEvents.contains(AssistantEvent.ThreadDeletedRemotely))

        // Re-opening tombstoned 44L short-circuits without hitting openThreadRead again:
        h.emittedEvents.clear()
        h.store.openThread(44L)
        runCurrent()
        coVerify(exactly = 1) { h.repo.openThreadRead(44L) }
        assertTrue(h.emittedEvents.contains(AssistantEvent.ThreadDeletedRemotely))
        h.store.stopAndJoin()
    }

    // =========================================================================
    // 3. Turn launches, mutations, Local Cancel, & PendingReplaySubmission
    // =========================================================================

    @Test
    @DisplayName("SyncingPreTurn -> Posting -> 201 passes sync_note, requests one Coach sync per terminal attemptId, and supports apply/retry/fork/dismiss/delete")
    fun turnLaunchesSyncNoteCoachSyncPerAttemptAndMutations() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val barrierGate = CompletableDeferred<String?>()
        val postGate = CompletableDeferred<TurnAdmissionResponseDto>()
        var capturedCreateJson: String? = null
        var acceptedRevision: Long? = null

        coEvery { h.barrier.run() } coAnswers { barrierGate.await() }
        coEvery { h.repo.createThreadRaw(any()) } coAnswers {
            capturedCreateJson = arg(0)
            postGate.await()
        }
        coEvery { h.repo.fetchLiveThread(50L) } returns sampleThread(
            id = 50L,
            status = "running",
            attemptId = "att-50-1",
            proposalOpen = false,
        )

        h.store.startThread(
            message = "  Move Friday tempo to Thursday  ",
            draftRevision = 4L,
            onAccepted = { acceptedRevision = it },
        )
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.SyncingPreTurn)
        assertEquals(true, h.store.state.value.submission?.canCancelLocally)

        barrierGate.complete("HR telemetry upload offline")
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.Posting)
        assertEquals(false, h.store.state.value.submission?.canCancelLocally)
        assertNotNull(capturedCreateJson)
        assertTrue(capturedCreateJson!!.contains(""""sync_note":"HR telemetry upload offline""""))
        assertTrue(capturedCreateJson!!.contains(""""client_request_id":"req-1""""))
        assertTrue(capturedCreateJson!!.contains(""""message":"Move Friday tempo to Thursday""""))

        postGate.complete(sampleAdmission(threadId = 50L, messageId = 501L, attemptId = "att-50-1"))
        runCurrent()

        assertNull(h.store.state.value.submission)
        assertEquals(4L, acceptedRevision)
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(50L, h.store.state.value.selectedThreadId)
        assertEquals(50L, h.store.state.value.polledThreadId)

        // Terminal poll tick of a read-only message turn with proposalOpen = true
        coEvery { h.repo.fetchLiveThread(50L) } returns sampleThread(
            id = 50L,
            status = "completed",
            attemptId = "att-50-1",
            proposalOpen = true,
            proposalMessageId = 501L,
        )
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertEquals(true, h.store.state.value.viewingThread?.proposalOpen)
        // Every terminal attempt requests one Coach sync, read-only message turns included.
        assertEquals(1, h.coachSyncCalls)

        // Apply proposal via sendMessage(action = ACTION_APPLY) -> terminal apply attempt
        coEvery { h.barrier.run() } returns null
        var capturedApplyJson: String? = null
        coEvery { h.repo.sendMessageRaw(50L, any()) } coAnswers {
            capturedApplyJson = arg(1)
            sampleAdmission(threadId = 50L, messageId = 502L, attemptId = "att-50-apply")
        }
        val mutated50 = sampleThread(
            id = 50L,
            status = "completed",
            attemptId = "att-50-apply",
            action = AssistantStore.ACTION_APPLY,
        )
        coEvery { h.repo.fetchLiveThread(50L) } returns mutated50

        h.store.sendMessage(
            threadId = 50L,
            message = null,
            action = AssistantStore.ACTION_APPLY,
            proposalMessageId = 501L,
            draftRevision = 5L,
        )
        runCurrent()
        assertTrue(capturedApplyJson!!.contains(""""action":"apply""""))
        assertTrue(capturedApplyJson!!.contains(""""proposal_message_id":501"""))
        assertEquals(2, h.coachSyncCalls)

        // Re-opening / re-observing the same terminal attemptId NEVER fires requestCoachSync a second time
        coEvery { h.repo.openThreadRead(50L) } returns OpenThreadReadResult.Live(mutated50.detail, mutated50.raw)
        h.store.openHistory()
        runCurrent()
        h.store.openThread(50L)
        runCurrent()
        assertEquals(2, h.coachSyncCalls)

        // retryTurn + forkThread + dismissProposal + deleteThread
        var capturedRetryJson: String? = null
        coEvery { h.repo.retryTurnRaw(50L, any()) } coAnswers {
            capturedRetryJson = arg(1)
            sampleAdmission(threadId = 50L, messageId = 503L, attemptId = "att-50-retry")
        }
        coEvery { h.repo.fetchLiveThread(50L) } returns sampleThread(
            id = 50L,
            status = "completed",
            attemptId = "att-50-retry",
            proposalOpen = true,
            proposalMessageId = 503L,
        )
        h.store.retryTurn(threadId = 50L, expectedAttemptId = "att-50-failed")
        runCurrent()
        assertTrue(capturedRetryJson!!.contains(""""expected_attempt_id":"att-50-failed""""))
        assertEquals(true, h.store.state.value.viewingThread?.proposalOpen)
        assertEquals(3, h.coachSyncCalls)

        // dismissProposal sets proposalOpen = false and refreshes snapshot
        coEvery { h.repo.dismissProposal(50L, 503L) } returns DismissProposalResponseDto(proposalOpen = false)
        coEvery { h.repo.fetchLiveThread(50L) } returns sampleThread(
            id = 50L,
            status = "completed",
            attemptId = "att-50-retry",
            proposalOpen = false,
        )
        h.store.dismissProposal(threadId = 50L, proposalMessageId = 503L)
        runCurrent()
        assertEquals(false, h.store.state.value.viewingThread?.proposalOpen)

        // forkThread navigates to forked thread 51L
        var capturedForkJson: String? = null
        coEvery { h.repo.forkThreadRaw(50L, any()) } coAnswers {
            capturedForkJson = arg(1)
            sampleAdmission(threadId = 51L, messageId = 511L, attemptId = "att-51")
        }
        coEvery { h.repo.fetchLiveThread(51L) } returns sampleThread(id = 51L, status = "completed", attemptId = "att-51")
        h.store.forkThread(
            sourceThreadId = 50L,
            provider = "claude",
            model = "claude-sonnet-4",
            action = AssistantStore.ACTION_MESSAGE,
            message = "Continue with Claude",
        )
        runCurrent()
        assertTrue(capturedForkJson!!.contains(""""provider":"claude""""))
        assertEquals(51L, h.store.state.value.selectedThreadId)
        assertEquals(4, h.coachSyncCalls)

        // deleteThread(51L) tombstones, purges cache, redirects THREAD(51L) -> NEW_THREAD, and emits ThreadDeleted
        coEvery { h.repo.deleteThread(51L) } returns DeleteThreadResponseDto(deleted = true)
        h.store.deleteThread(51L)
        runCurrent()
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertTrue(51L in h.purgedThreadIds)
        assertTrue(h.emittedEvents.contains(AssistantEvent.ThreadDeleted))
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("each terminal attempt requests exactly one Coach sync whatever its status, across poll, stop response, receipt and snapshot paths")
    fun terminalAttemptRequestsOneCoachSyncAcrossAllObservationPaths() = runTest {
        val h = Harness(this)
        h.bootForeground()
        assertEquals(0, h.coachSyncCalls)

        // 1. A failed message turn observed by the live poll requests one sync.
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 300L, attemptId = "att-300")
        coEvery { h.repo.fetchLiveThread(300L) } returns sampleThread(id = 300L, status = "running", attemptId = "att-300")
        h.store.startThread(message = "Check 2030-01-20")
        runCurrent()
        assertEquals("att-300", h.store.state.value.polledAttemptId)
        assertEquals(0, h.coachSyncCalls)

        val failed300 = sampleThread(
            id = 300L,
            status = "failed",
            attemptId = "att-300",
            errorMessage = "Synthetic failure",
        )
        coEvery { h.repo.fetchLiveThread(300L) } returns failed300
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertEquals(1, h.coachSyncCalls)

        // Seeing "att-300" again via a stop response, its receipt, and a re-opened snapshot never syncs again.
        coEvery { h.repo.stopTurn(300L, "att-300") } returns StopTurnResponseDto("failed", "att-300")
        coEvery { h.repo.fetchAttemptReceipt("att-300") } returns sampleReceipt("att-300", 300L, "failed")
        h.store.stopTurn(300L, "att-300")
        runCurrent()
        coVerify(exactly = 1) { h.repo.stopTurn(300L, "att-300") }
        coEvery { h.repo.openThreadRead(300L) } returns OpenThreadReadResult.Live(failed300.detail, failed300.raw)
        h.store.openHistory()
        runCurrent()
        h.store.openThread(300L)
        runCurrent()
        assertEquals("failed", h.store.state.value.viewingThread?.status)
        assertEquals(1, h.coachSyncCalls)

        // 2. A cancelled turn first observed through the stop response requests one sync.
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 301L, attemptId = "att-301")
        coEvery { h.repo.fetchLiveThread(301L) } returns sampleThread(id = 301L, status = "running", attemptId = "att-301")
        h.store.startThread(message = "Check 2030-01-21")
        runCurrent()
        assertEquals("att-301", h.store.state.value.polledAttemptId)

        val cancelled301 = sampleThread(id = 301L, status = "cancelled", attemptId = "att-301")
        coEvery { h.repo.stopTurn(301L, "att-301") } returns StopTurnResponseDto("cancelled", "att-301")
        coEvery { h.repo.fetchAttemptReceipt("att-301") } returns sampleReceipt("att-301", 301L, "cancelled")
        coEvery { h.repo.fetchLiveThread(301L) } returns cancelled301
        h.store.stopTurn(301L, "att-301")
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertEquals(2, h.coachSyncCalls)

        // Re-opening the cancelled thread and further poll time do not sync "att-301" again.
        coEvery { h.repo.openThreadRead(301L) } returns OpenThreadReadResult.Live(cancelled301.detail, cancelled301.raw)
        h.store.openHistory()
        runCurrent()
        h.store.openThread(301L)
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, h.coachSyncCalls)
        assertTrue(h.emittedEvents.none { it.message.contains("plan", ignoreCase = true) })
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("delayed 201 arriving after viewIntentGeneration moved adopts poll without hijacking view")
    fun delayed201AfterNavigationAdoptsPollWithoutHijackingView() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val postGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { h.repo.createThreadRaw(any()) } coAnswers { postGate.await() }
        coEvery { h.repo.fetchLiveThread(55L) } returns sampleThread(id = 55L, status = "running", attemptId = "att-55")

        h.store.startThread(message = "Review long run")
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.Posting)

        // User navigates to HISTORY while POST is still in flight
        h.store.openHistory()
        runCurrent()
        assertEquals(AssistantView.HISTORY, h.store.state.value.view)

        postGate.complete(sampleAdmission(threadId = 55L, attemptId = "att-55"))
        runCurrent()

        assertEquals(AssistantView.HISTORY, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertEquals(55L, h.store.state.value.polledThreadId)
        assertEquals("att-55", h.store.state.value.polledAttemptId)
        assertEquals("att-55", h.store.state.value.activeStub?.attemptId)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("cancelSubmissionLocally cancels SyncingPreTurn in NEW_THREAD & THREAD and myJob === commandJob protects newer submission")
    fun cancelSubmissionLocallyAndCommandJobOwnerCheck() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // 1. Local cancel in NEW_THREAD during SyncingPreTurn
        val barrier1 = CompletableDeferred<String?>()
        coEvery { h.barrier.run() } coAnswers { barrier1.await() }

        h.store.startThread(message = "First draft", draftRevision = 1L)
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.SyncingPreTurn)

        h.store.cancelSubmissionLocally()
        runCurrent()
        assertNull(h.store.state.value.submission)
        assertNull(h.store.awaitPendingReplay())
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        coVerify(exactly = 0) { h.repo.createThreadRaw(any()) }

        // 2. Local cancel during Posting is ignored (canCancelLocally == false)
        coEvery { h.barrier.run() } returns null
        val postGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { h.repo.createThreadRaw(any()) } coAnswers { postGate.await() }
        coEvery { h.repo.fetchLiveThread(60L) } returns sampleThread(id = 60L, status = "completed", attemptId = "att-60")

        h.store.startThread(message = "Second draft", draftRevision = 2L)
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.Posting)
        h.store.cancelSubmissionLocally()
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.Posting)
        postGate.complete(sampleAdmission(threadId = 60L, attemptId = "att-60"))
        runCurrent()
        assertEquals(60L, h.store.state.value.selectedThreadId)

        // 3. In THREAD: cancelled job1 unwinding finally AFTER newer job2 started never clears job2's submission!
        val firstEntered = CompletableDeferred<Unit>()
        val holdOldFinally = CompletableDeferred<Unit>()
        val secondBarrier = CompletableDeferred<String?>()
        var barrierCalls = 0
        coEvery { h.barrier.run() } coAnswers {
            barrierCalls += 1
            if (barrierCalls == 1) {
                try {
                    firstEntered.complete(Unit)
                    CompletableDeferred<String?>().await()
                } finally {
                    withContext(NonCancellable) {
                        holdOldFinally.await()
                    }
                }
            } else {
                secondBarrier.await()
            }
        }

        h.store.sendMessage(threadId = 60L, message = "Cancelled turn")
        runCurrent()
        assertTrue(firstEntered.isCompleted)
        assertTrue(h.store.state.value.submission is SubmissionPhase.SyncingPreTurn)

        h.store.cancelSubmissionLocally()
        runCurrent()
        assertNull(h.store.state.value.submission)

        // Launch newer submission job2 while job1 is still paused before launchTurnCommand's finally block!
        h.store.sendMessage(threadId = 60L, message = "Replacement turn")
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.SyncingPreTurn)

        // Now let job1 run launchTurnCommand's finally: myJob !== commandJob preserves job2!
        holdOldFinally.complete(Unit)
        runCurrent()
        assertTrue(h.store.state.value.submission is SubmissionPhase.SyncingPreTurn)

        coEvery { h.repo.sendMessageRaw(60L, any()) } returns sampleAdmission(threadId = 60L, attemptId = "att-60-2")
        coEvery { h.repo.fetchLiveThread(60L) } returns sampleThread(id = 60L, status = "completed", attemptId = "att-60-2")
        secondBarrier.complete(null)
        runCurrent()
        assertNull(h.store.state.value.submission)
        coVerify(exactly = 1) { h.repo.sendMessageRaw(60L, match { it.contains("Replacement turn") }) }
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("PendingReplaySubmission retains identical clientRequestId & body on 503/network error, skips barrier on replay, and clears on 422 or invalidation")
    fun pendingReplayLost201IdempotencyAnd422OrEditInvalidation() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val sentBodies = mutableListOf<String>()
        var failCount = 0
        coEvery { h.repo.createThreadRaw(any()) } coAnswers {
            sentBodies += arg<String>(0)
            failCount += 1
            when (failCount) {
                1 -> throw httpError(status = 503, errorCode = null, detail = "Gateway Timeout")
                2 -> throw IOException("Socket dropped")
                else -> sampleAdmission(threadId = 65L, attemptId = "att-65")
            }
        }
        coEvery { h.repo.fetchLiveThread(65L) } returns sampleThread(id = 65L, status = "completed", attemptId = "att-65")

        // Attempt 1: 503 retains pendingReplay with req-1
        h.store.startThread(message = "Build 10k block", draftRevision = 7L)
        runCurrent()
        assertEquals("req-1", h.store.awaitPendingReplay()?.clientRequestId)
        coVerify(exactly = 1) { h.barrier.run() }

        // Attempt 2 (unchanged draft): network error -> skips barrier and replays byte-identical body
        h.store.startThread(message = "Build 10k block", draftRevision = 7L)
        runCurrent()
        assertEquals("req-1", h.store.awaitPendingReplay()?.clientRequestId)
        coVerify(exactly = 1) { h.barrier.run() }
        assertTrue(h.emittedEvents.contains(AssistantEvent.OfflineActionUnavailable))

        // Attempt 3 (unchanged draft): 201 -> skips barrier, replays identical req-1 body, then clears pendingReplay
        h.store.startThread(message = "Build 10k block", draftRevision = 7L)
        runCurrent()
        coVerify(exactly = 1) { h.barrier.run() }
        assertEquals(3, sentBodies.size)
        assertEquals(sentBodies[0], sentBodies[1])
        assertEquals(sentBodies[0], sentBodies[2])
        assertNull(h.store.awaitPendingReplay())

        // Deterministic 422 (validation_error and schema_validation) clears pendingReplay -> next submit gets fresh reqId
        val msgBodies = mutableListOf<String>()
        var msgCall = 0
        coEvery { h.repo.sendMessageRaw(65L, any()) } coAnswers {
            msgBodies += arg<String>(1)
            msgCall += 1
            when (msgCall) {
                1 -> throw httpError(
                    status = 422,
                    errorCode = AssistantHttpException.ERROR_VALIDATION_ERROR,
                    detail = "Empty prompt",
                )
                2 -> throw httpError(
                    status = 422,
                    errorCode = AssistantHttpException.ERROR_SCHEMA_VALIDATION,
                    detail = "Invalid request",
                )
                3 -> throw httpError(status = 503, errorCode = null, detail = "Unavailable")
                else -> sampleAdmission(threadId = 65L, attemptId = "att-65-next")
            }
        }
        coEvery { h.repo.fetchLiveThread(65L) } returns sampleThread(id = 65L, status = "completed", attemptId = "att-65-next")

        h.store.sendMessage(65L, message = "Try 1", draftRevision = 1L)
        runCurrent()
        assertNull(h.store.awaitPendingReplay())

        h.store.sendMessage(65L, message = "Try 1", draftRevision = 1L)
        runCurrent()
        assertNull(h.store.awaitPendingReplay())
        assertNotEquals(msgBodies[0], msgBodies[1])

        // 503 retains replay (req-4), then invalidatePendingReplay() clears it so next submit generates req-5
        h.store.sendMessage(65L, message = "Try 1", draftRevision = 1L)
        runCurrent()
        assertEquals("req-4", h.store.awaitPendingReplay()?.clientRequestId)

        h.store.invalidatePendingReplay()
        runCurrent()
        assertNull(h.store.awaitPendingReplay())

        h.store.sendMessage(65L, message = "Try 1", draftRevision = 1L)
        runCurrent()
        assertTrue(msgBodies.last().contains(""""client_request_id":"req-5""""))
        h.store.stopAndJoin()
    }

    // =========================================================================
    // 4. Critical concurrency & race interleavings (specs/assistant.md §5 a..j)
    // =========================================================================

    @Test
    @DisplayName("§5(a) replayed/delayed 201 after admission.threadId is tombstoned skips poll/stub/navigation and reconciles receipt")
    fun raceA_delayed201ForTombstonedThreadSkipsPollAndNavAndReconcilesReceipt() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val delayed201 = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { h.repo.createThreadRaw(any()) } coAnswers { delayed201.await() }
        coEvery { h.repo.deleteThread(70L) } returns DeleteThreadResponseDto(deleted = true)
        coEvery { h.repo.fetchAttemptReceipt("att-70") } returns sampleReceipt(
            attemptId = "att-70",
            threadId = 70L,
            status = "completed",
        )

        h.store.startThread(message = "Replayed turn on deleted thread")
        runCurrent()

        // Thread 70L is deleted before the delayed/replayed 201 arrives on the client
        h.store.deleteThread(70L)
        runCurrent()
        assertTrue(70L in h.purgedThreadIds)

        delayed201.complete(sampleAdmission(threadId = 70L, attemptId = "att-70"))
        runCurrent()

        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.polledAttemptId)
        assertNull(h.store.state.value.activeStub)
        coVerify(exactly = 0) { h.repo.fetchLiveThread(70L) }
        coVerify(exactly = 1) { h.repo.fetchAttemptReceipt("att-70") }
        assertEquals(1, h.coachSyncCalls)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(b) onForeground & cross-thread replacement (A->B with A selected, A->B with C selected, /active=null) refreshes selectedThreadId even when B clears mid-fetch")
    fun raceB_foregroundAndCrossThreadReplacementRefreshesSelectedThreadEvenWhenUnrelatedPollClearsMidFetch() = runTest {
        val h = Harness(this)
        // Start with poll A (100L) active and selected
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 100L, attemptId = "att-100")
        coEvery { h.repo.fetchLiveThread(100L) } returns sampleThread(id = 100L, status = "running", attemptId = "att-100")
        h.bootForeground()
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(100L, h.store.state.value.selectedThreadId)
        assertEquals("running", h.store.state.value.viewingThread?.status)

        // 1. Cross-thread replacement A (100L) -> B (200L) while A (100L) is selected,
        //    AND B finishes & clears activePoll to null WHILE refreshSelectedUnpolledThread(100L) is suspended!
        h.onStop?.invoke()
        runCurrent()

        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 200L, attemptId = "att-200")
        coEvery { h.repo.fetchAttemptReceipt("att-100") } returns sampleReceipt(
            attemptId = "att-100",
            threadId = 100L,
            status = "completed",
        )
        coEvery { h.repo.fetchLiveThread(200L) } returns sampleThread(id = 200L, status = "running", attemptId = "att-200")
        val refreshAGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { h.repo.fetchLiveThread(100L) } coAnswers { refreshAGate.await() }

        h.onStart?.invoke()
        runCurrent()
        assertEquals(200L, h.store.state.value.polledThreadId)
        assertEquals(100L, h.store.state.value.selectedThreadId)

        // B (200L) finishes terminally and clears activePoll to null while fetchLiveThread(100L) is suspended!
        coEvery { h.repo.fetchLiveThread(200L) } returns sampleThread(id = 200L, status = "completed", attemptId = "att-200")
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.polledAttemptId)

        // Now fetchLiveThread(100L) completes -> snapshot for A STILL publishes via tryPublishUnpolledThreadSnapshot!
        val completedA = sampleThread(id = 100L, status = "completed", attemptId = "att-100", responseMarkdown = "Done A")
        refreshAGate.complete(completedA)
        runCurrent()
        assertEquals(completedA.detail, h.store.state.value.viewingThread)
        assertEquals(completedA.raw, h.cachedThreads[100L])

        // 2. Cross-thread replacement 201L -> 202L while unrelated C (300L) is selected
        val staleC = sampleThread(id = 300L, status = "completed", attemptId = "att-300", responseMarkdown = "Cached C")
        coEvery { h.repo.openThreadRead(300L) } returns OpenThreadReadResult.Cached(staleC.detail)
        h.store.openThread(300L)
        runCurrent()
        assertTrue(h.store.state.value.viewingIsStaleCache)

        // Adopt 201L while C (300L) stays selected
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 201L, attemptId = "att-201")
        coEvery { h.repo.fetchLiveThread(201L) } returns sampleThread(id = 201L, status = "running", attemptId = "att-201")
        val freshC1 = sampleThread(id = 300L, status = "completed", attemptId = "att-300", responseMarkdown = "Fresh C v1")
        coEvery { h.repo.fetchLiveThread(300L) } returns freshC1
        h.onStart?.invoke()
        runCurrent()
        assertEquals(201L, h.store.state.value.polledThreadId)
        assertEquals(300L, h.store.state.value.selectedThreadId)
        assertEquals("Fresh C v1", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        assertFalse(h.store.state.value.viewingIsStaleCache)

        // Now move poll 201L -> 202L on foreground while C (300L) remains selected -> C refreshes again!
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 202L, attemptId = "att-202")
        coEvery { h.repo.fetchAttemptReceipt("att-201") } returns sampleReceipt("att-201", 201L, "completed")
        coEvery { h.repo.fetchLiveThread(202L) } returns sampleThread(id = 202L, status = "completed", attemptId = "att-202")
        val freshC2 = sampleThread(id = 300L, status = "completed", attemptId = "att-300", responseMarkdown = "Fresh C v2")
        coEvery { h.repo.fetchLiveThread(300L) } returns freshC2
        h.onStart?.invoke()
        runCurrent()
        assertEquals("Fresh C v2", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)

        // 3. Foreground onStart with /active == null while C (300L) is selected refreshes C unconditionally
        coEvery { h.repo.active() } returns null
        val freshC3 = sampleThread(id = 300L, status = "completed", attemptId = "att-300", responseMarkdown = "Fresh C idle")
        coEvery { h.repo.fetchLiveThread(300L) } returns freshC3
        h.onStart?.invoke()
        runCurrent()
        assertEquals("Fresh C idle", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(c) superseded poll tick suspended in reconcileAttemptById across same-attempt recheckActivePoll never clears new generation's stub or poll")
    fun raceC_supersededPollTickSuspendedInReconcileAcrossSameAttemptRecheckPreservesNewPoll() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val gen1ReconcileEntered = CompletableDeferred<Unit>()
        val gen1ReconcileRelease = CompletableDeferred<AttemptReceiptDto>()
        val gen2ReconcileRelease = CompletableDeferred<AttemptReceiptDto>()
        var receiptCalls = 0

        try {
            coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 80L, attemptId = "att-80")
            // Server consistently progressed to a superseding running attempt "att-80-next" (monotonic progression!)
            coEvery { h.repo.fetchLiveThread(80L) } returns sampleThread(
                id = 80L,
                status = "running",
                attemptId = "att-80-next",
            )
            coEvery { h.repo.fetchAttemptReceipt("att-80") } coAnswers {
                receiptCalls += 1
                if (receiptCalls == 1) {
                    gen1ReconcileEntered.complete(Unit)
                    withContext(NonCancellable) {
                        gen1ReconcileRelease.await()
                    }
                } else {
                    gen2ReconcileRelease.await()
                }
            }

            h.store.startThread(message = "Test gen isolation")
            runCurrent()
            assertTrue(gen1ReconcileEntered.isCompleted)
            assertEquals(80L, h.store.state.value.polledThreadId)
            assertEquals("att-80", h.store.state.value.polledAttemptId)

            // Same-attempt recheckActivePoll() restarts generation 2 on (80L, "att-80"), which reconciles & adopts "att-80-next"!
            gen2ReconcileRelease.complete(
                sampleReceipt(attemptId = "att-80", threadId = 80L, status = "cancelled"),
            )
            h.store.recheckActivePoll()
            runCurrent()
            assertEquals(80L, h.store.state.value.polledThreadId)
            assertEquals("att-80-next", h.store.state.value.polledAttemptId)
            assertEquals("att-80-next", h.store.state.value.activeStub?.attemptId)

            // Release old generation 1's reconcileAttemptById: old gen sees tuple != (80L, "att-80", gen1) and leaves gen 2 intact!
            gen1ReconcileRelease.complete(
                sampleReceipt(attemptId = "att-80", threadId = 80L, status = "cancelled"),
            )
            runCurrent()

            assertEquals(80L, h.store.state.value.polledThreadId)
            assertEquals("att-80-next", h.store.state.value.polledAttemptId)
            assertEquals("att-80-next", h.store.state.value.activeStub?.attemptId)

            // Verify adopted generation settles cleanly on next tick
            coEvery { h.repo.fetchLiveThread(80L) } returns sampleThread(id = 80L, status = "completed", attemptId = "att-80-next")
            advanceTimeBy(1_000L)
            runCurrent()
            assertNull(h.store.state.value.polledThreadId)
            assertNull(h.store.state.value.activeStub)
        } finally {
            gen1ReconcileRelease.complete(sampleReceipt("att-80", 80L, "cancelled"))
            gen2ReconcileRelease.complete(sampleReceipt("att-80", 80L, "cancelled"))
            h.store.stopAndJoin()
        }
    }

    @Test
    @DisplayName("§5(d) delayed typed 404 on X while newer P_x is polled cancels P_x, clears stub, reconciles P_x, and redirects while preserving unrelated poll B")
    fun raceD_delayedTyped404ClearsNewerSameThreadPollAndPreservesUnrelatedPoll() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // Open X = 85L, start an overlapping dismissProposal(85L) whose 404 arrives AFTER newer P_x ("att-85-new") is polled!
        val initial85 = sampleThread(id = 85L, status = "completed", attemptId = "att-85-old", proposalOpen = true, proposalMessageId = 850L)
        coEvery { h.repo.openThreadRead(85L) } returns OpenThreadReadResult.Live(initial85.detail, initial85.raw)
        h.store.openThread(85L)
        runCurrent()
        // Observing the terminal "att-85-old" requests its one Coach sync.
        assertEquals(1, h.coachSyncCalls)

        val delayed404Gate = CompletableDeferred<DismissProposalResponseDto>()
        coEvery { h.repo.dismissProposal(85L, 850L) } coAnswers { delayed404Gate.await() }
        h.store.dismissProposal(85L, 850L)
        runCurrent()

        // Meanwhile newer attempt P_x ("att-85-new") starts on X = 85L (via sendMessage 201)
        coEvery { h.repo.sendMessageRaw(85L, any()) } returns sampleAdmission(threadId = 85L, attemptId = "att-85-new")
        coEvery { h.repo.fetchLiveThread(85L) } returns sampleThread(id = 85L, status = "running", attemptId = "att-85-new")
        h.store.sendMessage(85L, message = "Newer turn on 85")
        runCurrent()
        assertEquals(85L, h.store.state.value.polledThreadId)
        assertEquals("att-85-new", h.store.state.value.polledAttemptId)
        assertEquals("att-85-new", h.store.state.value.activeStub?.attemptId)

        // Delayed 404 thread_not_found arrives for X = 85L!
        coEvery { h.repo.fetchAttemptReceipt("att-85-new") } returns sampleReceipt(
            attemptId = "att-85-new",
            threadId = 85L,
            status = "cancelled",
        )
        delayed404Gate.completeExceptionally(
            httpError(status = 404, errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND, detail = "Deleted"),
        )
        runCurrent()

        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.polledAttemptId)
        assertNull(h.store.state.value.activeStub)
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        coVerify(exactly = 1) { h.repo.fetchAttemptReceipt("att-85-new") }
        // The reconciled terminal "att-85-new" requests its own Coach sync.
        assertEquals(2, h.coachSyncCalls)

        // Conversely, typed 404 for A = 86L while unrelated poll B = 200L is active preserves B completely!
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 200L, attemptId = "att-200")
        coEvery { h.repo.fetchLiveThread(200L) } returns sampleThread(id = 200L, status = "running", attemptId = "att-200")
        h.store.startThread(message = "Keep B running")
        runCurrent()
        assertEquals(200L, h.store.state.value.polledThreadId)

        coEvery { h.repo.deleteThread(86L) } throws httpError(
            status = 404,
            errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND,
            detail = "Not found",
        )
        h.store.deleteThread(86L)
        runCurrent()

        assertTrue(86L in h.purgedThreadIds)
        assertEquals(200L, h.store.state.value.polledThreadId)
        assertEquals("att-200", h.store.state.value.polledAttemptId)
        assertEquals("att-200", h.store.state.value.activeStub?.attemptId)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(e) terminal poll A suspended in Step-2 cacheAcceptedTerminalThread never clears newer poll C started mid-write")
    fun raceE_terminalPollSuspendedInStep2CacheWriteNeverClearsNewerPoll() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val cacheWriteEntered = CompletableDeferred<Unit>()
        val cacheWriteRelease = CompletableDeferred<Unit>()
        coEvery {
            h.repo.cacheAcceptedTerminalThread(
                90L,
                any(),
                any<suspend () -> Boolean>(),
                any<suspend () -> Set<Long>>(),
            )
        } coAnswers {
            cacheWriteEntered.complete(Unit)
            cacheWriteRelease.await()
            val eligible = arg<suspend () -> Boolean>(2)
            arg<suspend () -> Set<Long>>(3).invoke()
            if (eligible()) h.cachedThreads[90L] = arg(1)
        }

        coEvery { h.repo.createThreadRaw(any()) } returnsMany listOf(
            sampleAdmission(threadId = 90L, attemptId = "att-90"),
            sampleAdmission(threadId = 91L, attemptId = "att-91"),
        )
        coEvery { h.repo.fetchLiveThread(90L) } returns sampleThread(id = 90L, status = "completed", attemptId = "att-90")
        coEvery { h.repo.fetchLiveThread(91L) } returns sampleThread(id = 91L, status = "running", attemptId = "att-91")

        // Launch A (90L): tick 0 settles in Step 1 (releasing poll) and suspends in Step 2 cacheAcceptedTerminalThread!
        h.store.startThread(message = "Turn A")
        runCurrent()
        assertTrue(cacheWriteEntered.isCompleted)
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.polledAttemptId)
        assertNull(h.store.state.value.activeStub)

        // Start newer poll C (91L) while A's Step 2 Room cache write is still suspended
        h.store.startThread(message = "Turn C")
        runCurrent()
        assertEquals(91L, h.store.state.value.polledThreadId)
        assertEquals("att-91", h.store.state.value.polledAttemptId)
        assertEquals("att-91", h.store.state.value.activeStub?.attemptId)

        // Complete A's Step 2 cache write -> A caches 90L and leaves C's poll & stub 100% untouched!
        cacheWriteRelease.complete(Unit)
        runCurrent()

        assertTrue(h.cachedThreads.containsKey(90L))
        assertEquals(91L, h.store.state.value.polledThreadId)
        assertEquals("att-91", h.store.state.value.polledAttemptId)
        assertEquals("att-91", h.store.state.value.activeStub?.attemptId)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(f) delayed 201 probe for A returning typed 404 thread_not_found while B is polled tombstones & redirects A while keeping B intact")
    fun raceF_delayed201ProbeReturningTyped404WhileOtherPollActive() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val initial110 = sampleThread(id = 110L, status = "completed", attemptId = "att-110-0")
        coEvery { h.repo.openThreadRead(110L) } returns OpenThreadReadResult.Live(initial110.detail, initial110.raw)
        h.store.openThread(110L)
        runCurrent()
        assertEquals(110L, h.store.state.value.selectedThreadId)
        // Observing the terminal "att-110-0" requests its one Coach sync.
        assertEquals(1, h.coachSyncCalls)

        // Start sendMessage on A (110L), holding its 201 while B (220L) becomes the active poll
        val delayedA201 = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { h.repo.sendMessageRaw(110L, any()) } coAnswers { delayedA201.await() }
        h.store.sendMessage(110L, message = "Delayed message on A")
        runCurrent()

        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 220L, attemptId = "att-220")
        coEvery { h.repo.fetchLiveThread(220L) } returns sampleThread(id = 220L, status = "running", attemptId = "att-220")
        coEvery { h.repo.fetchLiveThread(110L) } returns initial110
        h.onStart?.invoke()
        runCurrent()
        assertEquals(220L, h.store.state.value.polledThreadId)
        assertEquals(110L, h.store.state.value.selectedThreadId)

        // Now A was deleted remotely before A's delayed 201 arrives; probe gets typed 404 thread_not_found!
        coEvery { h.repo.fetchLiveThread(110L) } throws httpError(
            status = 404,
            errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND,
            detail = "Thread deleted",
        )
        coEvery { h.repo.fetchAttemptReceipt("att-110-1") } returns sampleReceipt(
            attemptId = "att-110-1",
            threadId = 110L,
            status = "completed",
        )

        delayedA201.complete(sampleAdmission(threadId = 110L, attemptId = "att-110-1"))
        runCurrent()

        assertTrue(110L in h.purgedThreadIds)
        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        // The reconciled terminal "att-110-1" requests its own Coach sync.
        assertEquals(2, h.coachSyncCalls)
        assertTrue(h.emittedEvents.contains(AssistantEvent.ThreadDeletedRemotely))
        // Poll B (220L) and B's activeStub remain completely intact:
        assertEquals(220L, h.store.state.value.polledThreadId)
        assertEquals("att-220", h.store.state.value.polledAttemptId)
        assertEquals("att-220", h.store.state.value.activeStub?.attemptId)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(g) newer live poll B adopted before historical A's delayed/replayed 201 arrives reconciles A without evicting B")
    fun raceG_newerLivePollAdoptedBeforeHistoricalDelayed201ReconcilesWithoutEvictingB() = runTest {
        val h = Harness(this)
        h.bootForeground()

        val delayedHistorical201 = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { h.repo.createThreadRaw(any()) } coAnswers { delayedHistorical201.await() }
        h.store.startThread(message = "Historical turn A")
        runCurrent()

        // Newer live poll B (225L) is adopted via foreground /active before A's 201 returns
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 225L, attemptId = "att-225")
        coEvery { h.repo.fetchLiveThread(225L) } returns sampleThread(id = 225L, status = "running", attemptId = "att-225")
        h.onStart?.invoke()
        runCurrent()
        assertEquals(225L, h.store.state.value.polledThreadId)
        assertEquals("att-225", h.store.state.value.polledAttemptId)

        // Historical A (115L) already finished on the server when its delayed 201 arrives
        val terminalA = sampleThread(id = 115L, status = "completed", attemptId = "att-115")
        coEvery { h.repo.fetchLiveThread(115L) } returns terminalA
        coEvery { h.repo.fetchAttemptReceipt("att-115") } returns sampleReceipt(
            attemptId = "att-115",
            threadId = 115L,
            status = "completed",
        )

        delayedHistorical201.complete(sampleAdmission(threadId = 115L, attemptId = "att-115"))
        runCurrent()

        // A's terminal snapshot is cached and receipt side-effects fire once, while B remains the active poll!
        coVerify(exactly = 1) { h.repo.fetchAttemptReceipt("att-115") }
        assertEquals(terminalA.raw, h.cachedThreads[115L])
        assertEquals(1, h.coachSyncCalls)
        assertEquals(225L, h.store.state.value.polledThreadId)
        assertEquals("att-225", h.store.state.value.polledAttemptId)
        assertEquals("att-225", h.store.state.value.activeStub?.attemptId)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(h) same-thread poll C adopted & settled during openThread or post-stopTurn refresh blocks stale pre-C snapshot and triggers openThread one-shot retry when needed")
    fun raceH_sameThreadPollAdoptedAndSettledDuringOpenThreadOrStopTurnRefresh() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // Subcase 1a: openThread(130L) suspended while same-thread poll C is adopted & settled -> stale pre-C blocked!
        val staleOpenGate = CompletableDeferred<OpenThreadReadResult>()
        coEvery { h.repo.openThreadRead(130L) } coAnswers { staleOpenGate.await() }
        h.store.openThread(130L)
        runCurrent()
        assertEquals(130L, h.store.state.value.selectedThreadId)

        val postCSnapshot = sampleThread(
            id = 130L,
            status = "completed",
            attemptId = "att-130-c",
            responseMarkdown = "Post-C authoritative answer",
        )
        coEvery { h.repo.sendMessageRaw(130L, any()) } returns sampleAdmission(threadId = 130L, attemptId = "att-130-c")
        coEvery { h.repo.fetchLiveThread(130L) } returns postCSnapshot
        h.store.sendMessage(130L, message = "Run C")
        runCurrent()
        assertEquals(postCSnapshot.detail, h.store.state.value.viewingThread)
        assertNull(h.store.state.value.polledThreadId)

        val stalePreC = sampleThread(
            id = 130L,
            status = "completed",
            attemptId = "att-130-pre",
            responseMarkdown = "Stale pre-C answer",
        )
        staleOpenGate.complete(OpenThreadReadResult.Live(stalePreC.detail, stalePreC.raw))
        runCurrent()
        assertEquals("Post-C authoritative answer", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        assertEquals(postCSnapshot.raw, h.cachedThreads[130L])

        // Subcase 1b: openThread(131L) with viewingThread == null when revision bumps mid-read performs bounded one-shot retry!
        var open131Calls = 0
        val open131FirstGate = CompletableDeferred<OpenThreadReadResult>()
        val fresh131 = sampleThread(id = 131L, status = "completed", attemptId = "att-131-fresh", responseMarkdown = "Fresh retry 131")
        coEvery { h.repo.openThreadRead(131L) } coAnswers {
            open131Calls += 1
            if (open131Calls == 1) {
                open131FirstGate.await()
            } else {
                OpenThreadReadResult.Live(fresh131.detail, fresh131.raw)
            }
        }
        h.store.openThread(131L)
        runCurrent()
        assertNull(h.store.state.value.viewingThread)

        // Bump threadRevisionByThread[131L] while viewingThread is still null (failed dismiss increments enter+exit rev)
        coEvery { h.repo.dismissProposal(131L, 1L) } throws httpError(status = 503, errorCode = null, detail = "Temp error")
        h.store.dismissProposal(131L, 1L)
        runCurrent()
        assertNull(h.store.state.value.viewingThread)

        val stale131 = sampleThread(id = 131L, status = "completed", attemptId = "att-131-stale", responseMarkdown = "Stale 131")
        open131FirstGate.complete(OpenThreadReadResult.Live(stale131.detail, stale131.raw))
        runCurrent()
        assertEquals(2, open131Calls)
        assertEquals("Fresh retry 131", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)

        // Subcase 2: post-stopTurn(135L) refresh suspended while same-thread poll C is adopted and settles
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 135L, attemptId = "att-135-old")
        coEvery { h.repo.fetchLiveThread(135L) } returns sampleThread(id = 135L, status = "running", attemptId = "att-135-old")
        h.store.startThread(message = "Turn to stop")
        runCurrent()

        coEvery { h.repo.stopTurn(135L, "att-135-old") } returns StopTurnResponseDto("cancelled", "att-135-old")
        coEvery { h.repo.fetchAttemptReceipt("att-135-old") } returns sampleReceipt("att-135-old", 135L, "cancelled")
        val staleStopRefreshGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { h.repo.fetchLiveThread(135L) } coAnswers { staleStopRefreshGate.await() }

        h.store.stopTurn(135L, "att-135-old")
        runCurrent()

        // While post-stop fetchLiveThread(135L) is suspended, turn C on 135L starts and settles!
        val postC135 = sampleThread(id = 135L, status = "completed", attemptId = "att-135-c", responseMarkdown = "C settled on 135")
        coEvery { h.repo.sendMessageRaw(135L, any()) } returns sampleAdmission(threadId = 135L, attemptId = "att-135-c")
        coEvery { h.repo.fetchLiveThread(135L) } returns postC135
        h.store.sendMessage(135L, message = "New turn C on 135")
        runCurrent()
        assertEquals("C settled on 135", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)

        // Stale post-stop snapshot resumes and is blocked by threadRevisionByThread!
        staleStopRefreshGate.complete(
            sampleThread(id = 135L, status = "cancelled", attemptId = "att-135-old", responseMarkdown = "Stale cancelled"),
        )
        runCurrent()
        assertEquals("C settled on 135", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        assertEquals(postC135.raw, h.cachedThreads[135L])
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(i) 201 for A while B is polled + transient probe errors + B settling + unresolvedRecoveryJob ceiling sets isStalledPoll and recheckActivePoll recovers")
    fun raceI_201WhileBusyTransientProbeErrorsRecoveryCeilingStallAndRecheckRecovery() = runTest {
        val h = Harness(this, turnTimeoutSec = 10) // timeoutWindowMs = 10_000 + 15_000 = 25_000ms
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 240L, attemptId = "att-240")
        coEvery { h.repo.fetchLiveThread(240L) } returns sampleThread(id = 240L, status = "running", attemptId = "att-240")
        h.bootForeground()
        assertEquals(240L, h.store.state.value.polledThreadId)

        // Open A (140L) from cache, then receive delayed 201 for A while B (240L) is actively polled
        val cached140 = sampleThread(id = 140L, status = "completed", attemptId = "att-140-prev").detail
        coEvery { h.repo.openThreadRead(140L) } returns OpenThreadReadResult.Cached(cached140)
        h.store.openThread(140L)
        runCurrent()

        coEvery { h.repo.sendMessageRaw(140L, any()) } returns sampleAdmission(threadId = 140L, attemptId = "att-140")
        // Probe for A fails transiently; then B settles while /active and receipt lookups fail continuously!
        coEvery { h.repo.fetchLiveThread(140L) } throws IOException("Transient probe failure")
        coEvery { h.repo.active() } throws IOException("Offline during recovery")
        coEvery { h.repo.fetchAttemptReceipt("att-140") } throws IOException("Offline during receipt")

        h.store.sendMessage(140L, message = "Turn A while B busy")
        runCurrent()
        assertFalse(h.store.state.value.isStalledPoll)

        // At t = 1_000ms, B settles -> clears activePoll and hands off A ("att-140") to unresolvedRecoveryJob
        coEvery { h.repo.fetchLiveThread(240L) } returns sampleThread(id = 240L, status = "completed", attemptId = "att-240")
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertFalse(h.store.state.value.isStalledPoll)
        // B's terminal "att-240" requests its one Coach sync.
        assertEquals(1, h.coachSyncCalls)

        // Advance past unresolvedRecoveryJob's 25_000ms timeout window -> sets isStalledPoll = true!
        advanceTimeBy(30_000L)
        runCurrent()
        assertTrue(h.store.state.value.isStalledPoll)
        assertTrue(h.loggedMessages.any { it.contains("non-evicting 201 probe failed") })
        assertTrue(h.loggedMessages.any { it.contains("unresolved /active failed") })

        // Network recovers: calling recheckActivePoll() clears isStalledPoll, reconciles A, and publishes A!
        val completed140 = sampleThread(
            id = 140L,
            status = "completed",
            attemptId = "att-140",
            responseMarkdown = "Recovered A",
        )
        coEvery { h.repo.active() } returns null
        coEvery { h.repo.fetchAttemptReceipt("att-140") } returns sampleReceipt(
            attemptId = "att-140",
            threadId = 140L,
            status = "completed",
        )
        coEvery { h.repo.fetchLiveThread(140L) } returns completed140

        h.store.recheckActivePoll()
        runCurrent()

        assertFalse(h.store.state.value.isStalledPoll)
        // The recovered terminal "att-140" requests its own Coach sync.
        assertEquals(2, h.coachSyncCalls)
        assertEquals("Recovered A", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        assertFalse(h.store.state.value.viewingIsStaleCache)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("§5(j) mutatingCountByThread overlapping-GET fence blocks pre-mutation poll/read from overwriting post-mutation state")
    fun raceJ_mutatingCountByThreadFenceBlocksOverlappingPollAndRead() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // 1. Live poll tick starting BEFORE stopTurn/dismissProposal enters mutatingCountByThread cannot publish stale snapshot
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 150L, attemptId = "att-150")
        coEvery { h.repo.fetchLiveThread(150L) } returns sampleThread(
            id = 150L,
            status = "running",
            attemptId = "att-150",
            progressStep = "Initial step",
        )
        h.store.startThread(message = "Test mutation fence")
        runCurrent()
        assertEquals("Initial step", h.store.state.value.viewingThread?.messages?.last()?.progressStep)

        val overlappingTickGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { h.repo.fetchLiveThread(150L) } coAnswers { overlappingTickGate.await() }
        advanceTimeBy(1_000L)
        runCurrent() // Poll tick is now suspended inside fetchLiveThread(150L) with pre-mutation revAtFetch!

        val stopMutationGate = CompletableDeferred<StopTurnResponseDto>()
        coEvery { h.repo.stopTurn(150L, "att-150") } coAnswers { stopMutationGate.await() }
        h.store.stopTurn(150L, "att-150")
        runCurrent() // mutatingCountByThread[150L] == 1!

        // Overlapping poll tick completes with a stale pre-stop terminal snapshot while stopTurn is in flight:
        // mutatingCountByThread > 0 rejects it so neither viewingThread, cache, nor poll ownership is touched prematurely!
        val stalePreStop = sampleThread(
            id = 150L,
            status = "completed",
            attemptId = "att-150",
            responseMarkdown = "Stale pre-stop completion",
        )
        overlappingTickGate.complete(stalePreStop)
        runCurrent()
        assertFalse(h.cachedThreads.containsKey(150L))
        assertNotEquals("Stale pre-stop completion", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)

        // Now stopTurn completes and refreshes authoritative cancelled snapshot
        val postStopCancelled = sampleThread(
            id = 150L,
            status = "cancelled",
            attemptId = "att-150",
            errorMessage = "Stopped by user",
        )
        coEvery { h.repo.fetchAttemptReceipt("att-150") } returns sampleReceipt("att-150", 150L, "cancelled")
        coEvery { h.repo.fetchLiveThread(150L) } returns postStopCancelled
        stopMutationGate.complete(StopTurnResponseDto("cancelled", "att-150"))
        runCurrent()

        assertEquals("cancelled", h.store.state.value.viewingThread?.status)
        assertEquals(postStopCancelled.raw, h.cachedThreads[150L])
        assertNull(h.store.state.value.polledThreadId)

        // 2. Unpolled read starting BEFORE dismissProposal enters mutatingCountByThread cannot overwrite post-dismiss state
        val proposal151 = sampleThread(
            id = 151L,
            status = "completed",
            attemptId = "att-151",
            proposalOpen = true,
            proposalMessageId = 1511L,
        )
        coEvery { h.repo.openThreadRead(151L) } returns OpenThreadReadResult.Live(proposal151.detail, proposal151.raw)
        h.store.openThread(151L)
        runCurrent()
        assertEquals(true, h.store.state.value.viewingThread?.proposalOpen)

        val overlappingForegroundFetch = CompletableDeferred<FetchedAssistantThread>()
        val postDismiss151 = sampleThread(
            id = 151L,
            status = "completed",
            attemptId = "att-151",
            proposalOpen = false,
        )
        var fetch151Count = 0
        coEvery { h.repo.fetchLiveThread(151L) } coAnswers {
            fetch151Count += 1
            if (fetch151Count == 1) overlappingForegroundFetch.await() else postDismiss151
        }
        h.onStart?.invoke()
        runCurrent() // Foreground refresh #1 is now suspended with pre-dismiss revAtStart

        val dismissGate = CompletableDeferred<DismissProposalResponseDto>()
        coEvery { h.repo.dismissProposal(151L, 1511L) } coAnswers { dismissGate.await() }
        h.store.dismissProposal(151L, 1511L)
        runCurrent() // mutatingCountByThread[151L] == 1

        // Complete dismissProposal first -> post-mutation revision commits proposalOpen = false
        dismissGate.complete(DismissProposalResponseDto(proposalOpen = false))
        runCurrent()
        assertEquals(false, h.store.state.value.viewingThread?.proposalOpen)

        // Now stale pre-dismiss foreground fetch #1 returns proposalOpen = true -> blocked by revision fence!
        overlappingForegroundFetch.complete(proposal151)
        runCurrent()
        assertEquals(false, h.store.state.value.viewingThread?.proposalOpen)
        assertEquals(postDismiss151.raw, h.cachedThreads[151L])
        h.store.stopAndJoin()
    }

    // =========================================================================
    // 5. stopTurn, 409 branches, and stalled poll deadline
    // =========================================================================

    @Test
    @DisplayName("stopTurn 200 (including after navigating to HISTORY), direct 404, and 409 stop_in_progress across all 3 poll cases")
    fun stopTurn200Direct404And409StopInProgressAllThreePollCases() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // 1. stopTurn 200 completing after navigating away to HISTORY
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 160L, attemptId = "att-160")
        coEvery { h.repo.fetchLiveThread(160L) } returns sampleThread(id = 160L, status = "running", attemptId = "att-160")
        h.store.startThread(message = "Long analysis")
        runCurrent()

        val stop200Gate = CompletableDeferred<StopTurnResponseDto>()
        coEvery { h.repo.stopTurn(160L, "att-160") } coAnswers { stop200Gate.await() }
        coEvery { h.repo.fetchAttemptReceipt("att-160") } returns sampleReceipt("att-160", 160L, "cancelled")
        h.stubHistory(listOf(sampleSummary(id = 160L, status = "cancelled")))

        h.store.stopTurn(160L, "att-160")
        runCurrent()
        h.store.openHistory()
        runCurrent()

        val cancelled160 = sampleThread(id = 160L, status = "cancelled", attemptId = "att-160")
        coEvery { h.repo.fetchLiveThread(160L) } returns cancelled160
        stop200Gate.complete(StopTurnResponseDto("cancelled", "att-160"))
        runCurrent()

        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.activeStub)
        assertEquals(AssistantView.HISTORY, h.store.state.value.view)
        assertEquals(cancelled160.raw, h.cachedThreads[160L])
        assertEquals(1, h.coachSyncCalls)

        // 2. Direct stopTurn 404 thread_not_found
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 161L, attemptId = "att-161")
        coEvery { h.repo.fetchLiveThread(161L) } returns sampleThread(id = 161L, status = "running", attemptId = "att-161")
        h.store.startThread(message = "Soon deleted")
        runCurrent()

        coEvery { h.repo.stopTurn(161L, "att-161") } throws httpError(
            status = 404,
            errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND,
            detail = "Not found",
        )
        coEvery { h.repo.fetchAttemptReceipt("att-161") } returns sampleReceipt("att-161", 161L, "cancelled")
        h.store.stopTurn(161L, "att-161")
        runCurrent()

        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.activeStub)
        assertTrue(161L in h.purgedThreadIds)
        coVerify(exactly = 1) { h.repo.fetchAttemptReceipt("att-161") }
        // The cancelled "att-161" requests its own Coach sync like any terminal attempt.
        assertEquals(2, h.coachSyncCalls)

        // 3a. 409 stop_in_progress Case 1: matching poll active -> keeps poll alive, clears isStalledPoll, restarts tick 0
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 162L, attemptId = "att-162")
        coEvery { h.repo.fetchLiveThread(162L) } throws httpError(status = 503, errorCode = null, detail = "Unavailable")
        h.store.startThread(message = "Stalling turn")
        runCurrent()
        advanceTimeBy(65_000L)
        runCurrent()
        assertTrue(h.store.state.value.isStalledPoll)

        coEvery { h.repo.stopTurn(162L, "att-162") } throws httpError(
            status = 409,
            errorCode = AssistantHttpException.ERROR_STOP_IN_PROGRESS,
            detail = "Stop in progress",
        )
        coEvery { h.repo.fetchLiveThread(162L) } returns sampleThread(id = 162L, status = "running", attemptId = "att-162")
        h.store.stopTurn(162L, "att-162")
        runCurrent()

        assertTrue(h.emittedEvents.contains(AssistantEvent.StopUnconfirmed))
        assertFalse(h.store.state.value.isStalledPoll)
        assertEquals(162L, h.store.state.value.polledThreadId)
        assertEquals("att-162", h.store.state.value.polledAttemptId)

        // Settle 162L so poll becomes idle (polledAttemptId == null) for Case 2
        coEvery { h.repo.fetchLiveThread(162L) } returns sampleThread(id = 162L, status = "cancelled", attemptId = "att-162")
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)

        // 3b. 409 stop_in_progress Case 2: idle (polledAttemptId == null) -> adopts live (163L, "att-163") via recovery
        coEvery { h.repo.stopTurn(163L, "att-163") } throws httpError(
            status = 409,
            errorCode = AssistantHttpException.ERROR_STOP_IN_PROGRESS,
            detail = "Stop in progress",
        )
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 163L, attemptId = "att-163")
        coEvery { h.repo.fetchLiveThread(163L) } returns sampleThread(id = 163L, status = "running", attemptId = "att-163")
        h.store.stopTurn(163L, "att-163")
        runCurrent()
        assertEquals(163L, h.store.state.value.polledThreadId)
        assertEquals("att-163", h.store.state.value.polledAttemptId)

        // 3c. 409 stop_in_progress Case 3: unrelated poll (163L) active when stopping 164L -> reconciles 164L without evicting 163L
        coEvery { h.repo.stopTurn(164L, "att-164") } throws httpError(
            status = 409,
            errorCode = AssistantHttpException.ERROR_STOP_IN_PROGRESS,
            detail = "Stop in progress",
        )
        coEvery { h.repo.fetchAttemptReceipt("att-164") } returns sampleReceipt("att-164", 164L, "cancelled")
        coEvery { h.repo.fetchLiveThread(164L) } returns sampleThread(id = 164L, status = "cancelled", attemptId = "att-164")
        h.coachSyncCalls = 0

        h.store.stopTurn(164L, "att-164")
        runCurrent()

        coVerify(exactly = 1) { h.repo.fetchAttemptReceipt("att-164") }
        assertEquals(1, h.coachSyncCalls)
        assertEquals(163L, h.store.state.value.polledThreadId)
        assertEquals("att-163", h.store.state.value.polledAttemptId)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("409 busy adopts active turn (cross-thread and same-thread after mutatingCount exit) and 409 stale_proposal refreshes live thread or handles 404")
    fun conflict409BusyCrossAndSameThreadAnd409StaleProposalRefreshAnd404() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // 1. Cross-thread 409 busy from NEW_THREAD adopts (170L, "att-170") and navigates
        coEvery { h.repo.createThreadRaw(any()) } throws AssistantHttpException(
            status = 409,
            errorCode = AssistantHttpException.ERROR_BUSY,
            detail = "Another turn is running",
            activeThreadId = 170L,
            activeAttemptId = "att-170",
        )
        coEvery { h.repo.fetchLiveThread(170L) } returns sampleThread(id = 170L, status = "running", attemptId = "att-170")

        h.store.startThread(message = "Blocked by busy turn")
        runCurrent()

        assertTrue(h.emittedEvents.contains(AssistantEvent.AdoptedBusyTurn))
        assertNull(h.store.awaitPendingReplay())
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(170L, h.store.state.value.selectedThreadId)
        assertEquals(170L, h.store.state.value.polledThreadId)
        assertEquals("att-170", h.store.state.value.polledAttemptId)

        // Settle 170L so poll becomes idle while viewing 170L
        coEvery { h.repo.fetchLiveThread(170L) } returns sampleThread(
            id = 170L,
            status = "completed",
            attemptId = "att-170",
            proposalOpen = true,
            proposalMessageId = 1701L,
        )
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)

        // 2. Same-thread 409 busy on sendMessage(170L): mutatingCountByThread[170L] exits BEFORE adoption!
        coEvery { h.repo.sendMessageRaw(170L, any()) } throws AssistantHttpException(
            status = 409,
            errorCode = AssistantHttpException.ERROR_BUSY,
            detail = "Same thread busy from PWA",
            activeThreadId = 170L,
            activeAttemptId = "att-170-pwa",
        )
        coEvery { h.repo.fetchLiveThread(170L) } returns sampleThread(
            id = 170L,
            status = "running",
            attemptId = "att-170-pwa",
        )

        h.store.sendMessage(170L, message = "Concurrent reply")
        runCurrent()

        assertEquals(170L, h.store.state.value.polledThreadId)
        assertEquals("att-170-pwa", h.store.state.value.polledAttemptId)
        assertEquals("att-170-pwa", h.store.state.value.activeStub?.attemptId)
        assertEquals("running", h.store.state.value.viewingThread?.status)

        // Settle 170-pwa
        coEvery { h.repo.fetchLiveThread(170L) } returns sampleThread(
            id = 170L,
            status = "completed",
            attemptId = "att-170-pwa",
            proposalOpen = true,
            proposalMessageId = 1701L,
        )
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)

        // 3. 409 stale_proposal refreshes live thread snapshot
        coEvery { h.repo.sendMessageRaw(170L, any()) } throws httpError(
            status = 409,
            errorCode = AssistantHttpException.ERROR_STALE_PROPOSAL,
            detail = "Proposal already dismissed",
        )
        val refreshed170 = sampleThread(id = 170L, status = "completed", attemptId = "att-170-pwa", proposalOpen = false)
        coEvery { h.repo.fetchLiveThread(170L) } returns refreshed170

        h.store.sendMessage(170L, message = null, action = AssistantStore.ACTION_APPLY, proposalMessageId = 1701L)
        runCurrent()

        assertNull(h.store.awaitPendingReplay())
        assertTrue(h.emittedEvents.contains(AssistantEvent.ErrorNotice("Proposal already dismissed")))
        assertEquals(false, h.store.state.value.viewingThread?.proposalOpen)

        // 4. 409 stale_proposal whose refresh returns 404 thread_not_found routes through handleAuthoritativeThreadDeleted
        coEvery { h.repo.fetchLiveThread(170L) } throws httpError(
            status = 404,
            errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND,
            detail = "Thread deleted",
        )
        h.store.sendMessage(170L, message = null, action = AssistantStore.ACTION_APPLY, proposalMessageId = 1701L)
        runCurrent()

        assertEquals(AssistantView.NEW_THREAD, h.store.state.value.view)
        assertNull(h.store.state.value.selectedThreadId)
        assertTrue(170L in h.purgedThreadIds)
        assertTrue(h.emittedEvents.contains(AssistantEvent.ThreadDeletedRemotely))
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("live poll continuous 503/network failures exceeding 60_000ms deadline transition to isStalledPoll preserving poll & stub, and recheckActivePoll restarts fresh window")
    fun livePollContinuous503Exceeding60sDeadlineSetsStalledAndRecheckRestartsWindow() = runTest {
        // turnTimeoutSec = 45 -> timeoutWindowMs = 45 * 1_000 + 15_000 = 60_000ms
        val h = Harness(this, turnTimeoutSec = 45)
        h.bootForeground()

        var fetchCount = 0
        val fetchTimes = mutableListOf<Long>()
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 190L, attemptId = "att-190")
        coEvery { h.repo.fetchLiveThread(190L) } coAnswers {
            fetchCount += 1
            fetchTimes += testScheduler.currentTime
            throw httpError(status = 503, errorCode = null, detail = "Service Unavailable")
        }

        h.store.startThread(message = "Check marathon readiness")
        runCurrent()
        assertEquals(190L, h.store.state.value.polledThreadId)
        assertEquals("att-190", h.store.state.value.polledAttemptId)
        assertNotNull(h.store.state.value.activeStub)
        assertFalse(h.store.state.value.isStalledPoll)

        // Verify 1s -> 2s -> 4s -> 4s transient backoff cadence: 0ms, 1_000ms, 3_000ms, 7_000ms, 11_000ms
        advanceTimeBy(11_000L)
        runCurrent()
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 11_000L), fetchTimes.take(5))

        // At 55_000ms (< 60_000ms deadline), poll is still active and NOT stalled
        advanceTimeBy(44_000L)
        runCurrent()
        assertFalse(h.store.state.value.isStalledPoll)
        assertEquals(190L, h.store.state.value.polledThreadId)

        // Crossing 60_000ms deadline transitions to isStalledPoll = true, stops loop, and preserves activePoll & activeStub!
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(h.store.state.value.isStalledPoll)
        assertEquals(190L, h.store.state.value.polledThreadId)
        assertEquals("att-190", h.store.state.value.polledAttemptId)
        assertEquals("att-190", h.store.state.value.activeStub?.attemptId)

        val fetchesAtStall = fetchCount
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(fetchesAtStall, fetchCount)

        // recheckActivePoll() resets isStalledPoll = false, starts a fresh 60_000ms window, handles UNKNOWN as non-terminal, then settles!
        var recoveryTick = 0
        coEvery { h.repo.fetchLiveThread(190L) } coAnswers {
            recoveryTick += 1
            if (recoveryTick == 1) {
                sampleThread(id = 190L, status = "future_unknown_status", attemptId = "att-190")
            } else {
                sampleThread(id = 190L, status = "completed", attemptId = "att-190", responseMarkdown = "All set")
            }
        }

        h.store.recheckActivePoll()
        runCurrent()
        assertFalse(h.store.state.value.isStalledPoll)
        assertEquals(190L, h.store.state.value.polledThreadId)
        assertFalse(h.cachedThreads.containsKey(190L)) // UNKNOWN never cached as terminal

        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.polledAttemptId)
        assertNull(h.store.state.value.activeStub)
        assertFalse(h.store.state.value.isStalledPoll)
        assertEquals("All set", h.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        assertTrue(h.cachedThreads.containsKey(190L))
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("deleteThread 200 reconciles released apply attempt, 409 busy -> detail 503 wakes unresolvedRecoveryJob, and stopTurn 200 requests the Coach sync even on receipt 503")
    fun deleteReconcilesReleasedAttemptBusy503WakesRecoveryAndStop200ConsumesResponseOutcome() = runTest {
        val h = Harness(this)
        h.bootForeground()

        // 1. deleteThread 200 while polling an Apply turn reconciles released attemptId via receipt!
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 201L, attemptId = "att-201-apply")
        coEvery { h.repo.fetchLiveThread(201L) } returns sampleThread(id = 201L, status = "running", attemptId = "att-201-apply")
        coEvery { h.repo.deleteThread(201L) } returns DeleteThreadResponseDto(deleted = true)
        coEvery { h.repo.fetchAttemptReceipt("att-201-apply") } returns sampleReceipt(
            attemptId = "att-201-apply",
            threadId = 201L,
            status = "completed",
        )

        h.store.startThread(message = "Apply and delete")
        runCurrent()
        assertEquals(201L, h.store.state.value.polledThreadId)

        h.store.deleteThread(201L)
        runCurrent()

        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.activeStub)
        assertEquals(1, h.coachSyncCalls, "deleteThread 200 must reconcile released apply attempt")
        assertTrue(h.emittedEvents.contains(AssistantEvent.ThreadDeleted))

        // 2. 409 busy followed by detail 503 wakes unresolvedRecoveryJob and settles via receipt without lifecycle flip!
        h.coachSyncCalls = 0
        coEvery { h.repo.createThreadRaw(any()) } throws AssistantHttpException(
            status = 409,
            errorCode = AssistantHttpException.ERROR_BUSY,
            detail = "Remote turn running",
            activeThreadId = 202L,
            activeAttemptId = "att-202-remote",
        )
        coEvery { h.repo.fetchLiveThread(202L) } throws httpError(status = 503, errorCode = null, detail = "Temporary 503")
        coEvery { h.repo.active() } returns null
        var receiptTries = 0
        coEvery { h.repo.fetchAttemptReceipt("att-202-remote") } coAnswers {
            receiptTries += 1
            if (receiptTries == 1) {
                throw httpError(status = 503, errorCode = null, detail = "Receipt 503")
            }
            sampleReceipt(attemptId = "att-202-remote", threadId = 202L, status = "completed")
        }

        h.store.startThread(message = "Trigger busy")
        runCurrent()
        assertNull(h.store.state.value.polledAttemptId)

        // Advance 1s so unresolvedRecoveryJob step 1 retries and settles "att-202-remote"
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, h.coachSyncCalls, "unresolvedRecoveryJob must settle 409 busy attempt after detail 503")

        // 3. stopTurn 200 requests the Coach sync from the terminal StopTurnResponseDto even if the receipt GET fails!
        h.coachSyncCalls = 0
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 203L, attemptId = "att-203-stop")
        coEvery { h.repo.fetchLiveThread(203L) } returns sampleThread(id = 203L, status = "running", attemptId = "att-203-stop")
        h.store.startThread(message = "Stop with partial coach write")
        runCurrent()

        coEvery { h.repo.stopTurn(203L, "att-203-stop") } returns StopTurnResponseDto(
            status = "cancelled",
            attemptId = "att-203-stop",
        )
        coEvery { h.repo.fetchAttemptReceipt("att-203-stop") } throws httpError(status = 503, errorCode = null, detail = "Receipt offline")
        coEvery { h.repo.fetchLiveThread(203L) } throws httpError(status = 503, errorCode = null, detail = "Detail offline")

        h.store.stopTurn(203L, "att-203-stop")
        runCurrent()

        assertEquals(1, h.coachSyncCalls, "stopTurn 200 must request the Coach sync from StopTurnResponseDto immediately")
        assertNull(h.store.state.value.polledThreadId)
        assertNull(h.store.state.value.activeStub)
        h.store.stopAndJoin()
    }

    @Test
    @DisplayName("backgrounding mid-foreground recovery prevents poll restart, openThread on polled thread preserves poll, non-terminal poll bumps rev, hanging request stalls at ceiling, and superseded poll 404 tombstones")
    fun lifecycleFenceOpenPolledThreadNonTerminalRevBumpBudgetClampAndSupersededPoll404() = runTest {
        val h = Harness(this, turnTimeoutSec = 45)
        h.bootForeground()

        // 1. Foreground recovery suspended on /active while onStop fires -> does NOT restart poll in background!
        coEvery { h.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 210L, attemptId = "att-210")
        val tick0Gate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { h.repo.fetchLiveThread(210L) } coAnswers { tick0Gate.await() }

        h.store.startThread(message = "Poll & navigation check")
        runCurrent()
        assertEquals(210L, h.store.state.value.polledThreadId)

        // 2. openNewThread then openThread(210L) while tick 0 is suspended does NOT cancel tick 0 or bump pollGeneration!
        h.store.openNewThread()
        runCurrent()
        h.store.openThread(210L)
        runCurrent()
        assertEquals(AssistantView.THREAD, h.store.state.value.view)
        assertEquals(210L, h.store.state.value.selectedThreadId)

        val progress1 = sampleThread(
            id = 210L,
            status = "running",
            attemptId = "att-210",
            progressStep = "Step 1",
        )
        tick0Gate.complete(progress1)
        runCurrent()
        assertEquals("Step 1", h.store.state.value.viewingThread?.messages?.last()?.progressStep)

        // 3. Non-terminal poll snapshot advances threadRevision so an older suspended conflict refresh cannot overwrite newer progress!
        val staleRefreshGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { h.repo.sendMessageRaw(210L, any()) } throws httpError(
            status = 409,
            errorCode = AssistantHttpException.ERROR_THREAD_ACTIVE,
            detail = "Active",
        )
        var detailCall = 0
        val progress2 = sampleThread(
            id = 210L,
            status = "running",
            attemptId = "att-210",
            progressStep = "Step 2 (newer)",
        )
        coEvery { h.repo.fetchLiveThread(210L) } coAnswers {
            detailCall += 1
            if (detailCall == 1) staleRefreshGate.await() else progress2
        }
        // Trigger conflict refresh (captures rev R and suspends on detailCall == 1)
        h.store.sendMessage(210L, message = "Conflict")
        runCurrent()

        // Poll tick advances by 1s and publishes progress2 (bumping rev R -> R+1)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("Step 2 (newer)", h.store.state.value.viewingThread?.messages?.last()?.progressStep)

        // Now stale conflict refresh returns older progress1 (still running, matching att-210, but rev != R):
        staleRefreshGate.complete(progress1)
        runCurrent()
        assertEquals("Step 2 (newer)", h.store.state.value.viewingThread?.messages?.last()?.progressStep)

        // 4. Backgrounding while foreground /active is in flight prevents background poll restart!
        h.onStop?.invoke()
        runCurrent()
        val fgActiveGate = CompletableDeferred<ActiveTurnInfoDto?>()
        coEvery { h.repo.active() } coAnswers { fgActiveGate.await() }
        h.onStart?.invoke()
        runCurrent()
        h.onStop?.invoke()
        runCurrent()

        var backgroundPolls = 0
        coEvery { h.repo.fetchLiveThread(210L) } coAnswers {
            backgroundPolls += 1
            progress2
        }
        fgActiveGate.complete(sampleActiveTurn(threadId = 210L, attemptId = "att-210"))
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(0, backgroundPolls, "completed /active after onStop must not start polling in background")

        // 5. Resume foreground and verify a hanging network stage is clamped right at the 60_000ms monotonic ceiling!
        coEvery { h.repo.active() } returns sampleActiveTurn(threadId = 210L, attemptId = "att-210")
        val hangingFetch = CompletableDeferred<FetchedAssistantThread>()
        var resumptionCall = 0
        coEvery { h.repo.fetchLiveThread(210L) } coAnswers {
            resumptionCall += 1
            if (resumptionCall == 1) progress2 else hangingFetch.await()
        }
        h.onStart?.invoke()
        runCurrent()
        assertFalse(h.store.state.value.isStalledPoll)

        // Tick 1 starts at +1_000ms and hangs forever; right at +60_000ms window ceiling it stalls without waiting extra timeout!
        try {
            advanceTimeBy(60_000L)
            runCurrent()
            assertTrue(h.store.state.value.isStalledPoll, "hanging poll request must stall at monotonic deadline")
        } finally {
            hangingFetch.cancel()
            h.store.stopAndJoin()
        }

        // 6. Superseded poll generation receiving delayed typed 404 still tombstones thread & clears newer same-thread poll!
        val h2 = Harness(this, turnTimeoutSec = 45)
        h2.bootForeground()
        val superseded404Gate = CompletableDeferred<FetchedAssistantThread>()
        try {
            var call220 = 0
            coEvery { h2.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 220L, attemptId = "att-220-1")
            coEvery { h2.repo.fetchLiveThread(220L) } coAnswers {
                call220 += 1
                if (call220 == 1) {
                    withContext(NonCancellable) { superseded404Gate.await() }
                } else {
                    sampleThread(id = 220L, status = "running", attemptId = "att-220-1")
                }
            }
            coEvery { h2.repo.fetchAttemptReceipt("att-220-1") } returns sampleReceipt("att-220-1", 220L, "cancelled")

            h2.store.startThread(message = "Start 220")
            runCurrent()
            assertEquals(220L, h2.store.state.value.polledThreadId)

            // Advance pollGeneration via recheckActivePoll() while call220 == 1 is still in flight
            h2.store.recheckActivePoll()
            runCurrent()
            assertEquals(220L, h2.store.state.value.polledThreadId)

            // Deliver authoritative 404 to the SUPERSEDED generation 1 call:
            superseded404Gate.completeExceptionally(
                httpError(status = 404, errorCode = AssistantHttpException.ERROR_THREAD_NOT_FOUND, detail = "Gone"),
            )
            runCurrent()

            assertNull(h2.store.state.value.polledThreadId, "superseded poll 404 must clear newer same-thread poll")
            assertTrue(220L in h2.purgedThreadIds)
            assertEquals(AssistantView.NEW_THREAD, h2.store.state.value.view)
        } finally {
            superseded404Gate.cancel()
            h2.store.stopAndJoin()
        }
    }

    @Test
    @DisplayName("transient init retry cancels on backgrounding and runs standard recovery on next foreground; stopTurn 200 terminal refresh survives unrelated poll settlement; sustained UNKNOWN stalls at ceiling")
    fun initRetryLifecycleFenceStop200UnrelatedPollAndSustainedUnknownStall() = runTest {
        // 1. Initial config() 503 -> foreground retry cancelled mid-/active by onStop -> next onStart succeeds & refreshes selectedThreadId!
        val h1 = Harness(this, turnTimeoutSec = 45)
        var configCalls = 0
        coEvery { h1.repo.config() } coAnswers {
            configCalls += 1
            if (configCalls == 1) {
                throw httpError(status = 503, errorCode = null, detail = "Boot 503")
            }
            sampleConfig(turnTimeoutSec = 45)
        }
        h1.store.start()
        h1.onStart?.invoke()
        runCurrent()
        h1.store.initialize()
        runCurrent()
        assertNull(h1.store.state.value.config)

        // User opens cached thread 301L while offline/transient-failed, then backgrounds and foregrounds:
        val stale301 = sampleThread(id = 301L, status = "completed", attemptId = "att-301-cached", responseMarkdown = "Cached v1")
        coEvery { h1.repo.openThreadRead(301L) } returns OpenThreadReadResult.Cached(stale301.detail)
        h1.store.openThread(301L)
        runCurrent()
        assertTrue(h1.store.state.value.viewingIsStaleCache)

        h1.onStop?.invoke()
        runCurrent()

        val retryActiveGate = CompletableDeferred<ActiveTurnInfoDto?>()
        try {
            coEvery { h1.repo.active() } coAnswers { retryActiveGate.await() }
            h1.onStart?.invoke()
            runCurrent()
            // Background BEFORE retryInitialize's /active completes -> cancels retry child job!
            h1.onStop?.invoke()
            runCurrent()
            retryActiveGate.complete(sampleActiveTurn(threadId = 302L, attemptId = "att-302"))
            runCurrent()
            assertNull(h1.store.state.value.polledThreadId, "cancelled background init retry must not install poll")

            // Next foreground retries cleanly, loads config, sees idle /active, and refreshes selectedThreadId 301L live!
            coEvery { h1.repo.active() } returns null
            val live301 = sampleThread(id = 301L, status = "completed", attemptId = "att-301-live", responseMarkdown = "Live v2")
            coEvery { h1.repo.fetchLiveThread(301L) } returns live301
            h1.onStart?.invoke()
            runCurrent()

            assertNotNull(h1.store.state.value.config)
            assertFalse(h1.store.state.value.viewingIsStaleCache)
            assertEquals("Live v2", h1.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        } finally {
            retryActiveGate.cancel()
            h1.store.stopAndJoin()
        }

        // 2. stopTurn(A) 200 whose post-stop fetchLiveThread(A) suspends while unrelated poll B settles STILL publishes A!
        val h2 = Harness(this, turnTimeoutSec = 45)
        h2.bootForeground()
        val runningA = sampleThread(id = 310L, status = "running", attemptId = "att-310")
        coEvery { h2.repo.openThreadRead(310L) } returns OpenThreadReadResult.Cached(runningA.detail)
        h2.store.openThread(310L)
        runCurrent()

        // Unrelated poll B (311L) is adopted on foreground check (canNavigate = false) while user views A (310L):
        coEvery { h2.repo.active() } returns sampleActiveTurn(threadId = 311L, attemptId = "att-311")
        coEvery { h2.repo.fetchLiveThread(311L) } returns sampleThread(id = 311L, status = "running", attemptId = "att-311")
        coEvery { h2.repo.fetchLiveThread(310L) } throws httpError(status = 503, errorCode = null, detail = "Temp 503")
        h2.onStart?.invoke()
        runCurrent()
        assertEquals(310L, h2.store.state.value.selectedThreadId)
        assertEquals(311L, h2.store.state.value.polledThreadId)

        val postStopFetchAGate = CompletableDeferred<FetchedAssistantThread>()
        try {
            coEvery { h2.repo.stopTurn(310L, "att-310") } returns StopTurnResponseDto("cancelled", "att-310")
            coEvery { h2.repo.fetchAttemptReceipt("att-310") } returns sampleReceipt("att-310", 310L, "cancelled")
            coEvery { h2.repo.fetchLiveThread(310L) } coAnswers { postStopFetchAGate.await() }

            h2.store.stopTurn(310L, "att-310")
            runCurrent()

            // Unrelated poll B settles and clears poll tuple BEFORE A's post-stop fetchLiveThread completes!
            coEvery { h2.repo.fetchLiveThread(311L) } returns sampleThread(id = 311L, status = "completed", attemptId = "att-311")
            advanceTimeBy(1_000L)
            runCurrent()
            assertNull(h2.store.state.value.polledThreadId)

            val cancelledA = sampleThread(id = 310L, status = "cancelled", attemptId = "att-310")
            postStopFetchAGate.complete(cancelledA)
            runCurrent()

            assertEquals("cancelled", h2.store.state.value.viewingThread?.status, "post-stop terminal snapshot for A must publish despite B settling")
            assertEquals(cancelledA.raw, h2.cachedThreads[310L])
        } finally {
            postStopFetchAGate.cancel()
            h2.store.stopAndJoin()
        }

        // 3. Continuous TurnStatus.UNKNOWN across full 60_000ms ceiling transitions to isStalledPoll = true while preserving tuple!
        val h3 = Harness(this, turnTimeoutSec = 45)
        h3.bootForeground()
        coEvery { h3.repo.createThreadRaw(any()) } returns sampleAdmission(threadId = 320L, attemptId = "att-320")
        coEvery { h3.repo.fetchLiveThread(320L) } returns sampleThread(
            id = 320L,
            status = "future_unknown_status",
            attemptId = "att-320",
        )
        h3.store.startThread(message = "Sustained unknown status")
        runCurrent()
        assertFalse(h3.store.state.value.isStalledPoll)

        advanceTimeBy(60_000L)
        runCurrent()
        assertTrue(h3.store.state.value.isStalledPoll, "sustained UNKNOWN status must hit monotonic stalled ceiling")
        assertEquals(320L, h3.store.state.value.polledThreadId)
        assertEquals("att-320", h3.store.state.value.polledAttemptId)
        assertNotNull(h3.store.state.value.activeStub)
        h3.store.stopAndJoin()

        // 4. Persistent /starters 503 (`initTransientFailure = true`) still runs foreground recovery to refresh selected stale thread!
        val h4 = Harness(this, turnTimeoutSec = 45)
        coEvery { h4.repo.starters() } throws httpError(status = 503, errorCode = null, detail = "Starters 503")
        h4.store.start()
        h4.onStart?.invoke()
        runCurrent()
        h4.store.initialize()
        runCurrent()

        val stale330 = sampleThread(id = 330L, status = "completed", attemptId = "att-330", responseMarkdown = "Stale v1")
        coEvery { h4.repo.openThreadRead(330L) } returns OpenThreadReadResult.Cached(stale330.detail)
        h4.store.openThread(330L)
        runCurrent()
        assertTrue(h4.store.state.value.viewingIsStaleCache)

        h4.onStop?.invoke()
        runCurrent()
        val live330 = sampleThread(id = 330L, status = "completed", attemptId = "att-330", responseMarkdown = "Live v2 despite starters 503")
        coEvery { h4.repo.fetchLiveThread(330L) } returns live330
        h4.onStart?.invoke()
        runCurrent()

        assertFalse(h4.store.state.value.viewingIsStaleCache)
        assertEquals("Live v2 despite starters 503", h4.store.state.value.viewingThread?.messages?.last()?.responseMarkdown)
        h4.store.stopAndJoin()
    }

    // =========================================================================
    // Reusable Test Harness & Synthetic Fixture Builders (2030-01-* dates only)
    // =========================================================================

    @Test
    @DisplayName("invalidatePendingReplayForNewThread(owner) removes the NewThread replay only when the edited draft built it")
    fun newThreadReplayInvalidationIsScopedToDraftOwner() = runTest {
        val h = Harness(this)
        h.bootForeground()
        coEvery { h.repo.createThreadRaw(any()) } throws IOException("lost 201")

        // Retained starter replay (move-workout): editing ANOTHER starter's draft keeps it.
        h.store.startThread(message = "Move Thu to Sat", starterId = "move-workout", draftRevision = 2L)
        runCurrent()
        val starterReplayId = h.store.awaitPendingReplay()?.clientRequestId
        assertTrue(starterReplayId != null)
        h.store.invalidatePendingReplayForNewThread("workout-feedback")
        runCurrent()
        assertEquals(starterReplayId, h.store.awaitPendingReplay()?.clientRequestId, "Other starter's edit keeps the replay")

        // Editing the free-form draft (null owner) keeps a starter replay.
        h.store.invalidatePendingReplayForNewThread(starterId = null)
        runCurrent()
        assertEquals(starterReplayId, h.store.awaitPendingReplay()?.clientRequestId, "Free-form edit keeps a starter replay")

        // Editing the owning starter's draft removes it.
        h.store.invalidatePendingReplayForNewThread("move-workout")
        runCurrent()
        assertNull(h.store.awaitPendingReplay(), "Owning starter's edit removes the replay")

        // Retained free-form replay: a starter edit keeps it, a free-form edit removes it.
        h.store.startThread(message = "How was this week?", draftRevision = 5L)
        runCurrent()
        val freeFormReplayId = h.store.awaitPendingReplay()?.clientRequestId
        assertTrue(freeFormReplayId != null && freeFormReplayId != starterReplayId)
        h.store.invalidatePendingReplayForNewThread("move-workout")
        runCurrent()
        assertEquals(freeFormReplayId, h.store.awaitPendingReplay()?.clientRequestId, "Starter edit keeps a free-form replay")
        h.store.invalidatePendingReplayForNewThread(starterId = null)
        runCurrent()
        assertNull(h.store.awaitPendingReplay(), "Free-form edit removes the free-form replay")
        h.store.stopAndJoin()
    }

    private class Harness(
        private val scope: TestScope,
        turnTimeoutSec: Int = 45,
    ) {
        val control = StandardTestDispatcher(scope.testScheduler)
        val repo: AssistantRepository = mockk()
        val barrier: PreTurnSyncBarrier = mockk()
        val events = AssistantEvents()
        val emittedEvents = mutableListOf<AssistantEvent>()
        val loggedMessages = mutableListOf<String>()
        val cachedThreads = linkedMapOf<Long, String>()
        val purgedThreadIds = linkedSetOf<Long>()
        var coachSyncCalls = 0
        var clockOffsetMs = 0L
        private var reqSeq = 1

        var onStart: (() -> Unit)? = null
        var onStop: (() -> Unit)? = null

        val debugLog: DebugLog = mockk(relaxed = true)

        val store: AssistantStore

        init {
            every { debugLog.log(any(), any(), any()) } answers {
                loggedMessages += arg<String>(1)
            }
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                events.events.collect { emittedEvents += it }
            }

            coEvery { barrier.run() } returns null
            coEvery { repo.readUiPrefs() } returns null
            coEvery { repo.writeUiPrefs(any()) } returns Unit
            coEvery { repo.config() } returns sampleConfig(turnTimeoutSec = turnTimeoutSec)
            coEvery { repo.starters() } returns sampleStarters()
            coEvery { repo.active() } returns null
            stubHistory(emptyList())
            coEvery {
                repo.cacheAcceptedTerminalThread(any(), any(), any<suspend () -> Boolean>())
            } coAnswers {
                val threadId = arg<Long>(0)
                val rawJson = arg<String>(1)
                val stillEligible = arg<suspend () -> Boolean>(2)
                if (stillEligible()) {
                    cachedThreads[threadId] = rawJson
                }
            }
            coEvery {
                repo.cacheAcceptedTerminalThread(
                    any(),
                    any(),
                    any<suspend () -> Boolean>(),
                    any<suspend () -> Set<Long>>(),
                )
            } coAnswers {
                val threadId = arg<Long>(0)
                val rawJson = arg<String>(1)
                val stillEligible = arg<suspend () -> Boolean>(2)
                arg<suspend () -> Set<Long>>(3).invoke()
                if (stillEligible()) {
                    cachedThreads[threadId] = rawJson
                }
            }
            coEvery {
                repo.purgeDeletedThreadFromCache(any(), any<suspend () -> Set<Long>>())
            } coAnswers {
                val threadId = arg<Long>(0)
                arg<suspend () -> Set<Long>>(1).invoke()
                cachedThreads.remove(threadId)
                purgedThreadIds += threadId
            }
            coEvery { repo.markProposalConsumedInCache(any(), any()) } returns Unit

            every { repo.encodeCreateThread(any()) } answers {
                WellnessJson.encodeToString(CreateThreadRequestDto.serializer(), arg(0))
            }
            every { repo.encodePostMessage(any()) } answers {
                WellnessJson.encodeToString(PostMessageRequestDto.serializer(), arg(0))
            }
            every { repo.encodeRetryTurn(any()) } answers {
                WellnessJson.encodeToString(RetryTurnRequestDto.serializer(), arg(0))
            }
            every { repo.encodeForkThread(any()) } answers {
                WellnessJson.encodeToString(ForkThreadRequestDto.serializer(), arg(0))
            }

            store = AssistantStore(
                repository = repo,
                barrier = barrier,
                events = events,
                debugLog = debugLog,
                requestCoachSync = { coachSyncCalls += 1 },
                scope = scope.backgroundScope,
                controlContext = control,
                elapsedRealtime = { scope.testScheduler.currentTime + clockOffsetMs },
                newClientRequestId = { "req-${reqSeq++}" },
                observeLifecycle = { startCb, stopCb ->
                    onStart = startCb
                    onStop = stopCb
                },
            )
        }

        suspend fun bootForeground() {
            store.start()
            onStart?.invoke()
            scope.runCurrent()
            store.initialize()
            scope.runCurrent()
        }

        fun stubHistory(rows: List<ThreadSummaryDto>) {
            val computeRows: suspend (
                suspend () -> Set<Long>,
                suspend () -> Set<Long>,
                suspend () -> Map<Long, Set<Long>>,
            ) -> List<ThreadSummaryDto> = { deletedFn, keepFn, consumedFn ->
                val deleted = deletedFn()
                keepFn()
                val consumed = consumedFn()
                rows.mapNotNull { row ->
                    if (row.id in deleted) return@mapNotNull null
                    val propId = row.proposalMessageId
                    if (propId != null && consumed[row.id]?.contains(propId) == true) {
                        row.copy(proposalOpen = false, proposalMessageId = null)
                    } else {
                        row
                    }
                }
            }
            coEvery {
                repo.history(
                    any<suspend () -> Set<Long>>(),
                    any<suspend () -> Set<Long>>(),
                    any<suspend () -> Map<Long, Set<Long>>>(),
                )
            } coAnswers {
                computeRows(arg(0), arg(1), arg(2))
            }
            coEvery {
                repo.historyWithProvenance(
                    any<suspend () -> Set<Long>>(),
                    any<suspend () -> Set<Long>>(),
                    any<suspend () -> Map<Long, Set<Long>>>(),
                )
            } coAnswers {
                AssistantHistoryReadResult(
                    rows = computeRows(arg(0), arg(1), arg(2)),
                    isLive = true,
                )
            }
        }
    }
}

private fun sampleConfig(turnTimeoutSec: Int = 45) = AssistantConfigDto(
    defaultProvider = "agy",
    turnTimeoutSec = turnTimeoutSec,
    providers = listOf(
        AssistantProviderDto(
            id = "agy",
            label = "AGY",
            available = true,
            defaultModel = "gemini-pro",
            models = listOf("gemini-pro", "gemini-flash"),
        ),
        AssistantProviderDto(
            id = "claude",
            label = "CLAUDE",
            available = true,
            defaultModel = "claude-sonnet-4",
            models = listOf("claude-sonnet-4", "claude-opus-4"),
        ),
        AssistantProviderDto(
            id = "codex",
            label = "CODEX",
            available = false,
            defaultModel = "codex-mini",
            models = listOf("codex-mini"),
        ),
    ),
)

private fun sampleStarters() = listOf(
    AssistantStarterDto(
        id = "move_workout",
        label = "Move workout",
        description = "Reschedule an upcoming workout",
        requiresInput = true,
        placeholder = "Which session?",
    ),
    AssistantStarterDto(
        id = "progression",
        label = "Progression",
        description = "Review training progression",
        requiresInput = false,
    ),
)

private fun sampleAdmission(
    threadId: Long,
    attemptId: String,
    messageId: Long = threadId * 10 + 1,
    attemptNum: Int = 1,
    status: String = "running",
) = TurnAdmissionResponseDto(
    threadId = threadId,
    messageId = messageId,
    attemptId = attemptId,
    attemptNum = attemptNum,
    startedAt = "2030-01-15T09:00:00Z",
    status = status,
)

private fun sampleActiveTurn(
    threadId: Long,
    attemptId: String,
    messageId: Long = threadId * 10 + 1,
    attemptNum: Int = 1,
    status: String = "running",
    action: String = AssistantStore.ACTION_MESSAGE,
) = ActiveTurnInfoDto(
    threadId = threadId,
    messageId = messageId,
    attemptId = attemptId,
    attemptNum = attemptNum,
    status = status,
    action = action,
    startedAt = "2030-01-15T09:00:00Z",
)

private fun sampleReceipt(
    attemptId: String,
    threadId: Long,
    status: String,
    messageId: Long = threadId * 10 + 1,
) = AttemptReceiptDto(
    attemptId = attemptId,
    threadId = threadId,
    messageId = messageId,
    status = status,
)

private fun sampleSummary(
    id: Long,
    status: String = "completed",
    provider: String = "agy",
    proposalOpen: Boolean = false,
) = ThreadSummaryDto(
    id = id,
    title = "Thread $id",
    provider = provider,
    model = "gemini-pro",
    status = status,
    resumable = true,
    proposalOpen = proposalOpen,
    proposalMessageId = if (proposalOpen) id * 10 + 1 else null,
    createdAt = "2030-01-15T09:00:00Z",
    updatedAt = "2030-01-15T09:05:00Z",
)

private fun sampleThread(
    id: Long,
    status: String,
    attemptId: String,
    action: String = AssistantStore.ACTION_MESSAGE,
    proposalOpen: Boolean = false,
    proposalMessageId: Long? = null,
    responseMarkdown: String? = if (TurnStatus.fromWire(status).isTerminal) "Synthetic response" else null,
    progressStep: String? = if (!TurnStatus.fromWire(status).isTerminal) "Thinking…" else null,
    errorMessage: String? = null,
): FetchedAssistantThread {
    val msgId = proposalMessageId ?: (id * 10 + 1)
    val isTerminal = TurnStatus.fromWire(status).isTerminal
    val detail = ThreadDetailDto(
        id = id,
        title = "Thread $id",
        provider = "agy",
        model = "gemini-pro",
        status = status,
        resumable = true,
        proposalOpen = proposalOpen,
        proposalMessageId = if (proposalOpen) msgId else null,
        createdAt = "2030-01-15T09:00:00Z",
        updatedAt = "2030-01-15T09:05:00Z",
        messages = listOf(
            AssistantMessageDto(
                id = id * 10,
                ordinal = 1,
                role = "user",
                action = action,
                displayText = "Prompt for $id",
                attemptId = attemptId,
                attemptNum = 1,
                status = "completed",
                createdAt = "2030-01-15T09:00:00Z",
                startedAt = "2030-01-15T09:00:00Z",
                completedAt = "2030-01-15T09:00:00Z",
            ),
            AssistantMessageDto(
                id = msgId,
                ordinal = 2,
                role = "assistant",
                action = action,
                displayText = "",
                responseMarkdown = responseMarkdown,
                attemptId = attemptId,
                attemptNum = 1,
                status = status,
                progressStep = progressStep,
                errorMessage = errorMessage,
                createdAt = "2030-01-15T09:00:00Z",
                startedAt = "2030-01-15T09:00:00Z",
                completedAt = if (isTerminal) "2030-01-15T09:05:00Z" else null,
            ),
        ),
    )
    val raw = WellnessJson.encodeToString(ThreadDetailDto.serializer(), detail)
    return FetchedAssistantThread(detail = detail, raw = raw)
}

private fun httpError(
    status: Int,
    errorCode: String?,
    detail: String?,
) = AssistantHttpException(
    status = status,
    errorCode = errorCode,
    detail = detail,
)
