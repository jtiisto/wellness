package dev.jtiisto.wellness.feature.assistant

import dev.jtiisto.wellness.core.data.WellnessJson
import dev.jtiisto.wellness.core.data.assistant.AssistantConfigDto
import dev.jtiisto.wellness.core.data.assistant.AssistantEvents
import dev.jtiisto.wellness.core.data.assistant.AssistantHistoryReadResult
import dev.jtiisto.wellness.core.data.assistant.AssistantHttpException
import dev.jtiisto.wellness.core.data.assistant.AssistantMessageDto
import dev.jtiisto.wellness.core.data.assistant.AssistantProviderDto
import dev.jtiisto.wellness.core.data.assistant.AssistantRepository
import dev.jtiisto.wellness.core.data.assistant.AssistantStarterDto
import dev.jtiisto.wellness.core.data.assistant.AssistantStore
import dev.jtiisto.wellness.core.data.assistant.AssistantView
import dev.jtiisto.wellness.core.data.assistant.AttemptReceiptDto
import dev.jtiisto.wellness.core.data.assistant.CreateThreadRequestDto
import dev.jtiisto.wellness.core.data.assistant.DismissProposalResponseDto
import dev.jtiisto.wellness.core.data.assistant.FetchedAssistantThread
import dev.jtiisto.wellness.core.data.assistant.ForkThreadRequestDto
import dev.jtiisto.wellness.core.data.assistant.OpenThreadReadResult
import dev.jtiisto.wellness.core.data.assistant.PostMessageRequestDto
import dev.jtiisto.wellness.core.data.assistant.PreTurnSyncBarrier
import dev.jtiisto.wellness.core.data.assistant.RetryTurnRequestDto
import dev.jtiisto.wellness.core.data.assistant.StopTurnResponseDto
import dev.jtiisto.wellness.core.data.assistant.SubmissionPhase
import dev.jtiisto.wellness.core.data.assistant.ThreadDetailDto
import dev.jtiisto.wellness.core.data.assistant.ThreadSummaryDto
import dev.jtiisto.wellness.core.data.assistant.TurnAdmissionResponseDto
import dev.jtiisto.wellness.core.data.sync.DebugLog
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantViewModelTest {

    private val repository = mockk<AssistantRepository>(relaxed = true)
    private val barrier = mockk<PreTurnSyncBarrier>()
    private val events = AssistantEvents()
    private val debugLog = mockk<DebugLog>(relaxed = true)

    private val config = AssistantConfigDto(
        defaultProvider = "agy",
        turnTimeoutSec = 360,
        providers = listOf(
            AssistantProviderDto(
                id = "agy",
                label = "AGY",
                available = true,
                defaultModel = "gemini-4-carbon-high",
                models = listOf("gemini-4-carbon-high", "gemini-4-flash"),
            ),
            AssistantProviderDto(
                id = "claude",
                label = "Claude",
                available = true,
                defaultModel = "claude-opus",
                models = listOf("claude-opus", "claude-sonnet"),
            ),
        ),
    )

    private val starters = listOf(
        AssistantStarterDto(
            id = "move-workout",
            label = "Move workout",
            description = "Shift a planned session",
            requiresInput = true,
        ),
        AssistantStarterDto(
            id = "workout-feedback",
            label = "Workout feedback",
            description = "Review recent training",
            requiresInput = false,
        ),
    )

    private var clockOffsetMs: Long = 0L

    @AfterEach
    fun resetMainDispatcher() {
        clockOffsetMs = 0L
        Dispatchers.resetMain()
    }

    private fun message(
        id: Long,
        ordinal: Int,
        role: String,
        status: String = "completed",
        action: String = "message",
        attemptId: String = if (role == "assistant") "attempt-$id" else "",
    ): AssistantMessageDto = AssistantMessageDto(
        id = id,
        ordinal = ordinal,
        role = role,
        action = action,
        displayText = if (role == "user") "Prompt $id" else "",
        responseMarkdown = if (role == "assistant" && status == "completed") "Response $id" else null,
        attemptId = attemptId,
        attemptNum = 1,
        status = status,
        errorMessage = if (status == "failed") "Provider timeout" else null,
        createdAt = "2030-01-15T18:30:00Z",
        startedAt = "2030-01-15T18:30:00Z",
        completedAt = if (status == "running") null else "2030-01-15T18:31:00Z",
    )

    private fun threadDetail(
        id: Long = 7L,
        provider: String = "agy",
        model: String? = "gemini-4-carbon-high",
        status: String = "completed",
        resumable: Boolean = true,
        proposalOpen: Boolean = false,
        proposalMessageId: Long? = null,
        messages: List<AssistantMessageDto> = listOf(
            message(11L, 0, "user"),
            message(12L, 1, "assistant"),
        ),
    ): ThreadDetailDto = ThreadDetailDto(
        id = id,
        title = "Move workout",
        provider = provider,
        model = model,
        status = status,
        resumable = resumable,
        proposalOpen = proposalOpen,
        proposalMessageId = proposalMessageId,
        createdAt = "2030-01-15T18:30:00Z",
        updatedAt = "2030-01-15T18:31:00Z",
        messages = messages,
    )

    private fun TestScope.createHarness(
        harnessConfig: AssistantConfigDto = config,
        initialActiveFailures: Int = 0,
    ): Pair<AssistantStore, AssistantViewModel> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val reqCounter = AtomicInteger(1)

        every { repository.encodeCreateThread(any()) } answers {
            WellnessJson.encodeToString(CreateThreadRequestDto.serializer(), firstArg())
        }
        every { repository.encodePostMessage(any()) } answers {
            WellnessJson.encodeToString(PostMessageRequestDto.serializer(), firstArg())
        }
        every { repository.encodeRetryTurn(any()) } answers {
            WellnessJson.encodeToString(RetryTurnRequestDto.serializer(), firstArg())
        }
        every { repository.encodeForkThread(any()) } answers {
            WellnessJson.encodeToString(ForkThreadRequestDto.serializer(), firstArg())
        }

        coEvery { repository.config() } returns harnessConfig
        coEvery { repository.starters() } returns starters
        coEvery { repository.readUiPrefs() } returns null
        var activeFailuresLeft = initialActiveFailures
        coEvery { repository.active() } answers {
            if (activeFailuresLeft > 0) {
                activeFailuresLeft -= 1
                throw IOException("transient /active failure")
            }
            null
        }
        coEvery {
            repository.history(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } returns emptyList()
        coEvery {
            repository.historyWithProvenance(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } coAnswers {
            val rows = repository.history(
                firstArg<suspend () -> Set<Long>>(),
                secondArg<suspend () -> Set<Long>>(),
                thirdArg<suspend () -> Map<Long, Set<Long>>>(),
            )
            AssistantHistoryReadResult(rows = rows, isLive = true)
        }
        coEvery { repository.fetchAttemptReceipt(any()) } answers {
            AttemptReceiptDto(
                attemptId = firstArg(),
                threadId = 7L,
                messageId = 99L,
                status = "completed",
            )
        }
        coEvery { barrier.run() } returns null

        val store = AssistantStore(
            repository = repository,
            barrier = barrier,
            events = events,
            debugLog = debugLog,
            scope = backgroundScope,
            controlContext = dispatcher,
            elapsedRealtime = { testScheduler.currentTime + clockOffsetMs },
            newClientRequestId = { "00000000-0000-4000-8000-%012d".format(reqCounter.getAndIncrement()) },
            observeLifecycle = { _, _ -> },
        )
        store.onForeground()
        val vm = AssistantViewModel(store = store, zone = ZoneId.of("UTC"))
        vm.initialize()
        runCurrent()
        return store to vm
    }

    @Test
    @DisplayName("NEW_THREAD SyncingPreTurn local Cancel preserves the starter draft and the free-form draft; late 201 preserves newer draftRevision")
    fun newThreadLocalCancelAndDraftRevisionPreservation() = runTest {
        val (_, vm) = createHarness()

        val barrierGate = CompletableDeferred<String?>()
        coEvery { barrier.run() } coAnswers { barrierGate.await() }

        vm.onNewThreadDraftChanged("Free-form thought kept aside")
        vm.openStarterSheet("move-workout")
        assertEquals("move-workout", vm.ui.value.openStarterId)
        vm.onStarterDraftChanged("move-workout", "Move Thursday strength to Saturday")
        vm.submitStarter("move-workout")
        runCurrent()

        assertNull(vm.ui.value.openStarterId, "SEND closes the StarterSheet before the barrier runs")
        assertTrue(vm.state.value.submission is SubmissionPhase.SyncingPreTurn)
        vm.cancelSubmissionLocally()
        runCurrent()

        assertNull(vm.state.value.submission)
        assertEquals(AssistantView.NEW_THREAD, vm.state.value.view)
        assertEquals("Move Thursday strength to Saturday", vm.ui.value.draftForStarter("move-workout").text)
        assertEquals("Free-form thought kept aside", vm.ui.value.newThreadDraft.text)
        coVerify(exactly = 0) { repository.createThreadRaw(any()) }
        // Reopening the starter restores its kept draft:
        vm.openStarterSheet("move-workout")
        assertEquals("move-workout", vm.ui.value.openStarterId)
        assertEquals("Move Thursday strength to Saturday", vm.ui.value.draftForStarter("move-workout").text)

        // Block at Posting and mutate the starter draft before 201 returns -> newer draftRevision survives!
        coEvery { barrier.run() } returns null
        val postGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { repository.createThreadRaw(any()) } coAnswers { postGate.await() }
        coEvery { repository.fetchLiveThread(42L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 42L),
            raw = "{}",
        )

        vm.submitStarter("move-workout")
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.Posting)

        vm.onStarterDraftChanged("move-workout", "Edited follow-up thought")
        postGate.complete(
            TurnAdmissionResponseDto(
                threadId = 42L,
                messageId = 100L,
                attemptId = "att-42",
                attemptNum = 1,
                startedAt = "2030-01-15T18:35:00Z",
                status = "pending",
            ),
        )
        runCurrent()

        assertEquals("Edited follow-up thought", vm.ui.value.draftForStarter("move-workout").text)
        assertEquals("Free-form thought kept aside", vm.ui.value.newThreadDraft.text)
    }

    @Test
    @DisplayName("Free-form NEW_THREAD send: local Cancel keeps the draft, late 201 preserves newer draftRevision, body never carries starter_id")
    fun freeFormLocalCancelAndDraftRevisionPreservation() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()

        val barrierGate = CompletableDeferred<String?>()
        coEvery { barrier.run() } coAnswers { barrierGate.await() }

        vm.onStarterDraftChanged("workout-feedback", "Starter note kept aside")
        vm.onNewThreadDraftChanged("   ")
        vm.submitNewThread()
        runCurrent()
        assertNull(vm.state.value.submission, "Blank free-form draft never sends")

        vm.onNewThreadDraftChanged("How was this week?")
        vm.submitNewThread()
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.SyncingPreTurn)
        vm.cancelSubmissionLocally()
        runCurrent()
        assertNull(vm.state.value.submission)
        assertEquals("How was this week?", vm.ui.value.newThreadDraft.text)
        coVerify(exactly = 0) { repository.createThreadRaw(any()) }

        coEvery { barrier.run() } returns null
        val postGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { repository.createThreadRaw(any()) } coAnswers {
            bodies += WellnessJson.decodeFromString(CreateThreadRequestDto.serializer(), firstArg())
            postGate.await()
        }
        coEvery { repository.fetchLiveThread(43L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 43L),
            raw = "{}",
        )
        vm.submitNewThread()
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.Posting)
        vm.onNewThreadDraftChanged("Edited free-form thought")
        postGate.complete(
            TurnAdmissionResponseDto(
                threadId = 43L,
                messageId = 101L,
                attemptId = "att-43",
                attemptNum = 1,
                startedAt = "2030-01-15T18:36:00Z",
                status = "pending",
            ),
        )
        runCurrent()

        assertEquals(1, bodies.size)
        assertNull(bodies.single().starterId, "A free-form send never carries starter_id")
        assertEquals("How was this week?", bodies.single().message)
        assertEquals("Edited free-form thought", vm.ui.value.newThreadDraft.text)
        assertEquals("Starter note kept aside", vm.ui.value.draftForStarter("workout-feedback").text)
    }

    @Test
    @DisplayName("M4-01 & M4-05 regression: proposal callbacks bound to proposal A never approve or dismiss proposal B, and mid-barrier proposal replacement aborts fresh POST")
    fun proposalRenderedIdentityFencingAndMidBarrierInvalidation() = runTest {
        val (_, vm) = createHarness()
        val postedBodies = mutableListOf<PostMessageRequestDto>()

        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 12L),
            raw = "{}",
        )
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 12L),
            raw = "{}",
        )
        coEvery { repository.sendMessageRaw(7L, any()) } coAnswers {
            postedBodies += WellnessJson.decodeFromString(PostMessageRequestDto.serializer(), secondArg())
            TurnAdmissionResponseDto(
                threadId = 7L,
                messageId = 20L,
                attemptId = "att-apply",
                attemptNum = 1,
                startedAt = "2030-01-15T18:40:00Z",
                status = "pending",
            )
        }
        coEvery { repository.dismissProposal(7L, any()) } returns DismissProposalResponseDto(proposalOpen = false)

        vm.openThread(7L)
        runCurrent()

        // Capture callbacks rendered while proposal A (`12L`) was displayed, then publish proposal B (`19L`) BEFORE recomposition:
        val renderedApplyA = { vm.applyProposalInline(threadId = 7L, expectedProposalMessageId = 12L) }
        val renderedOpenApplyOnA = { vm.openApplyOnSheet(threadId = 7L, expectedProposalMessageId = 12L) }
        val renderedOpenCompactA = { vm.openCompactApplyDialog(threadId = 7L, expectedProposalMessageId = 12L) }
        val renderedCancelA = { vm.cancelProposal(threadId = 7L, expectedProposalMessageId = 12L) }

        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 19L),
            raw = "{}",
        )
        vm.openThread(7L)
        runCurrent()
        assertEquals(19L, vm.state.value.viewingThread?.proposalMessageId)

        // Invoking proposal A's stale callbacks must NOT approve, open sheets for, or dismiss proposal B (`19L`):
        renderedApplyA()
        renderedOpenApplyOnA()
        renderedOpenCompactA()
        renderedCancelA()
        runCurrent()
        assertTrue(postedBodies.isEmpty(), "Stale callback for proposal 12L must never submit proposal 19L")
        assertNull(vm.ui.value.activeModal)
        coVerify(exactly = 0) { repository.dismissProposal(any(), any()) }

        // Mid-barrier invalidation (`M4-05`): start inline Apply for `19L`, pause inside barrier, refresh proposal to `25L` -> aborts fresh POST!
        val barrierGate = CompletableDeferred<String?>()
        coEvery { barrier.run() } coAnswers { barrierGate.await() }
        vm.applyProposalInline(7L, 19L)
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.SyncingPreTurn)

        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 25L),
            raw = "{}",
        )
        vm.openThread(7L)
        runCurrent()
        barrierGate.complete(null)
        runCurrent()
        assertTrue(postedBodies.isEmpty(), "Control-dispatcher post-barrier recheck must abort fresh POST when proposal 19L was superseded by 25L")

        // Exact match (`25L`) succeeds across inline Apply, then subsequent proposals `26L` (CompactApply) and `27L` (Cancel):
        coEvery { barrier.run() } returns null
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 26L),
            raw = "{}",
        )
        vm.applyProposalInline(7L, 25L)
        runCurrent()
        assertEquals(1, postedBodies.size)
        assertEquals(25L, postedBodies.single().proposalMessageId)
        assertNull(postedBodies.single().message)

        postedBodies.clear()
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 27L),
            raw = "{}",
        )
        vm.openCompactApplyDialog(7L, 26L)
        val compactApplyModal = vm.ui.value.activeModal as AssistantModal.CompactApply
        vm.onThreadDraftChanged(7L, "Keep deadlifts at RPE 7")
        vm.dismissModal()
        assertEquals("Keep deadlifts at RPE 7", vm.ui.value.draftForThread(7L).text)

        vm.openCompactApplyDialog(7L, 26L)
        vm.confirmModal(compactApplyModal)
        runCurrent()
        assertEquals(26L, postedBodies.single().proposalMessageId)
        assertEquals("Keep deadlifts at RPE 7", postedBodies.single().message)
        assertEquals("", vm.ui.value.draftForThread(7L).text)

        vm.onThreadDraftChanged(7L, "Ask follow-up question instead")
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = false, proposalMessageId = null),
            raw = "{}",
        )
        vm.cancelProposal(7L, 27L)
        runCurrent()
        coVerify(exactly = 1) { repository.dismissProposal(7L, 27L) }
        assertEquals("Ask follow-up question instead", vm.ui.value.draftForThread(7L).text)

        postedBodies.clear()
        vm.openCompactReplyDialog(7L)
        val replyModal = vm.ui.value.activeModal as AssistantModal.CompactReply
        vm.confirmModal(replyModal)
        runCurrent()
        assertEquals("message", postedBodies.single().action)
        assertEquals("Ask follow-up question instead", postedBodies.single().message)
    }

    @Test
    @DisplayName("M4-02, M4-03, & M4-06 regression: lost-201 fork(recover) on non-default target replays identical request ID, recovered Apply shows partial-write Stop warning pre-tick-0, and fork(apply) clears source proposal")
    fun lost201ForkRecoverReplayPreTick0ApplyStopWarningAndSourceProposalConsumption() = runTest {
        val (_, vm) = createHarness()
        val rawForkPayloads = mutableListOf<String>()

        // Failed Apply turn on thread 9L:
        val failedApplyDetail = threadDetail(
            id = 9L,
            status = "failed",
            messages = listOf(
                message(1L, 0, "user", action = "apply"),
                message(2L, 1, "assistant", status = "failed", action = "apply", attemptId = "failed-apply-att"),
            ),
        )
        coEvery { repository.openThreadRead(9L) } returns OpenThreadReadResult.Live(failedApplyDetail, "{}")
        coEvery { repository.fetchLiveThread(9L) } returns FetchedAssistantThread(failedApplyDetail, "{}")

        vm.openThread(9L)
        runCurrent()

        // 1. Lost-201 on non-default target (`claude` / `claude-sonnet`):
        var failFirstNetwork = true
        val tick0Gate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.forkThreadRaw(9L, any()) } coAnswers {
            val rawBody = secondArg<String>()
            rawForkPayloads += rawBody
            if (failFirstNetwork) {
                failFirstNetwork = false
                throw IOException("socket dropped after server committed 201")
            }
            TurnAdmissionResponseDto(
                threadId = 90L,
                messageId = 400L,
                attemptId = "att-rec-apply",
                attemptNum = 1,
                startedAt = "2030-01-15T18:56:00Z",
                status = "pending",
            )
        }
        coEvery { repository.fetchLiveThread(90L) } coAnswers { tick0Gate.await() }

        vm.openRecoverOnSheet(9L, "failed-apply-att")
        // Switch away from default `claude-opus` to `claude-sonnet`:
        vm.selectModalModel("claude-sonnet")
        val firstModal = vm.ui.value.activeModal!!
        vm.confirmModal(firstModal)
        runCurrent()
        assertEquals(1, rawForkPayloads.size)

        // Reopen RecoverOnProvider sheet -> MUST restore `claude` + `claude-sonnet` automatically,
        // and browsing `agy` -> `claude` + `claude-sonnet` before confirming MUST NOT wipe pendingReplay (`M4-02`)!
        vm.openRecoverOnSheet(9L, "failed-apply-att")
        val restoredModal = vm.ui.value.activeModal as AssistantModal.RecoverOnProvider
        assertEquals("claude", restoredModal.provider)
        assertEquals("claude-sonnet", restoredModal.model)

        vm.selectModalProvider("agy")
        vm.selectModalProvider("claude")
        vm.selectModalModel("claude-sonnet")
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()

        assertEquals(2, rawForkPayloads.size)
        assertEquals(
            rawForkPayloads[0],
            rawForkPayloads[1],
            "Second POST after lost 201 must reuse the exact encoded JSON body and client_request_id",
        )

        // 2. While tick-0 GET on thread 90L is still blocked, verify pre-tick-0 stub carries:
        //    - target provider/model (`claude` / `claude-sonnet`, `M4-13`)
        //    - inherited `action = "apply"` so tapping Stop shows `"Stop applying changes?"` partial-write warning (`M4-03`)!
        val preTickStub = vm.state.value.activeStub!!
        assertEquals(AssistantStore.ACTION_APPLY, preTickStub.action)
        assertEquals("claude", preTickStub.provider)
        assertEquals("claude-sonnet", preTickStub.model)

        val preTickRunningItem = AssistantUiLogic.buildTranscriptItems(vm.state.value)
            .filterIsInstance<TranscriptItem.RunningAssistantTurn>()
            .single()
        vm.askStopTurn(preTickRunningItem.threadId, preTickRunningItem.attemptId, preTickRunningItem.action)
        assertEquals(
            "Stop applying changes?",
            AssistantUiLogic.stopDialogCopy(vm.ui.value.stopConfirmation!!.action).title,
        )
        vm.dismissStopTurn()

        // Complete tick-0 with terminal snapshot for 90L:
        tick0Gate.complete(
            FetchedAssistantThread(
                detail = threadDetail(id = 90L, provider = "claude", model = "claude-sonnet"),
                raw = "{}",
            ),
        )
        runCurrent()
        assertEquals("Stop applying changes?", AssistantUiLogic.stopDialogCopy(AssistantStore.ACTION_APPLY).title)

        // 3. `fork(action = "apply")` synchronously clears consumed proposal on source thread 7L (`M4-06`):
        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 12L),
            raw = "{}",
        )
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = false, proposalMessageId = null),
            raw = "{}",
        )
        val forkApplyPostGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { repository.forkThreadRaw(7L, any()) } coAnswers { forkApplyPostGate.await() }
        coEvery { repository.fetchLiveThread(91L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 91L, provider = "claude", model = "claude-opus"),
            raw = "{}",
        )

        vm.openThread(7L)
        runCurrent()
        vm.openApplyOnSheet(7L, 12L)
        val applyOnModal = vm.ui.value.activeModal!!
        vm.confirmModal(applyOnModal)
        runCurrent()

        // User navigates to History while POST is in flight, then 201 arrives -> source thread 7L's proposal 12L is cleared!
        vm.openHistory()
        runCurrent()
        forkApplyPostGate.complete(
            TurnAdmissionResponseDto(
                threadId = 91L,
                messageId = 410L,
                attemptId = "att-91",
                attemptNum = 1,
                startedAt = "2030-01-15T19:00:00Z",
                status = "pending",
            ),
        )
        runCurrent()

        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = false, proposalMessageId = null),
            raw = "{}",
        )
        vm.openThread(7L)
        runCurrent()
        assertFalse(vm.state.value.viewingThread!!.proposalOpen)
        assertNull(vm.state.value.viewingThread!!.proposalMessageId)
    }

    @Test
    @DisplayName("M4-04 & M4-07 regression: History delete blocks locally active threads and confirmDeleteThread revalidates, while healthy unrelated poll blocks Thread launches")
    fun historyDeleteActiveGuardAndUnrelatedPollThreadLaunchGuard() = runTest {
        val (_, vm) = createHarness()

        // Start an active turn on thread 55L (keep tick-0 pending so polledThreadId == 55L):
        val pollGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.createThreadRaw(any()) } returns TurnAdmissionResponseDto(
            threadId = 55L,
            messageId = 200L,
            attemptId = "att-running",
            attemptNum = 1,
            startedAt = "2030-01-15T19:00:00Z",
            status = "pending",
        )
        coEvery { repository.fetchLiveThread(55L) } coAnswers { pollGate.await() }

        vm.openStarterSheet("workout-feedback")
        vm.submitStarter("workout-feedback")
        runCurrent()
        assertEquals(55L, vm.state.value.polledThreadId)

        // Open terminal thread 7L while 55L has a healthy active poll -> thread launch actions on 7L MUST be blocked (`M4-07`):
        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 12L),
            raw = "{}",
        )
        vm.openThread(7L)
        runCurrent()
        vm.onThreadDraftChanged(7L, "Try launching while 55L runs")
        vm.sendReply(7L)
        vm.applyProposalInline(7L, 12L)
        vm.openContinueOnSheet(7L)
        vm.openApplyOnSheet(7L, 12L)
        runCurrent()
        assertNull(vm.ui.value.activeModal)
        coVerify(exactly = 0) { repository.sendMessageRaw(any(), any()) }

        // Navigate to History where cached summary for 55L still says "completed" -> askDeleteThread(55L) is rejected because 55L is polled (`M4-04`)!
        coEvery {
            repository.history(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } returns listOf(
            ThreadSummaryDto(
                id = 55L,
                title = "Workout feedback",
                provider = "agy",
                status = "completed",
                resumable = true,
                proposalOpen = false,
                createdAt = "2030-01-15T19:00:00Z",
                updatedAt = "2030-01-15T19:00:00Z",
            ),
            ThreadSummaryDto(
                id = 7L,
                title = "Move workout",
                provider = "agy",
                status = "completed",
                resumable = true,
                proposalOpen = false,
                createdAt = "2030-01-15T18:30:00Z",
                updatedAt = "2030-01-15T18:31:00Z",
            ),
        )
        vm.openHistory()
        runCurrent()
        vm.askDeleteThread(55L)
        assertNull(vm.ui.value.confirmDeleteThreadId, "Locally polled thread 55L must never open Delete confirmation")

        // Settle 55L via Stop, then delete 7L cleanly:
        vm.openPolledThread()
        runCurrent()
        coEvery { repository.stopTurn(55L, "att-running") } returns StopTurnResponseDto(
            status = "cancelled",
            attemptId = "att-running",
        )
        pollGate.complete(
            FetchedAssistantThread(
                detail = threadDetail(id = 55L, status = "cancelled"),
                raw = "{}",
            ),
        )
        vm.askStopTurn(55L, "att-running", AssistantStore.ACTION_MESSAGE)
        val stopState = vm.ui.value.stopConfirmation!!
        vm.confirmStopTurn(stopState)
        runCurrent()

        vm.openHistory()
        runCurrent()
        vm.askDeleteThread(7L)
        assertEquals(7L, vm.ui.value.confirmDeleteThreadId)
        vm.confirmDeleteThread(expectedThreadId = 999L)
        runCurrent()
        coVerify(exactly = 0) { repository.deleteThread(any()) }

        vm.askDeleteThread(7L)
        vm.confirmDeleteThread(expectedThreadId = 7L)
        runCurrent()
        coVerify(exactly = 1) { repository.deleteThread(7L) }
    }

    @Test
    @DisplayName("M4-R2-01 regression: lost-201 write-capable recovery survives unrelated edits, New Thread selectors/submissions, and same-provider tap while blocking changed recovery target")
    fun lost201WriteCapableRecoverySurvivesUnrelatedEditsSubmissionsSameProviderTapAndBlocksChangedTarget() = runTest {
        val (_, vm) = createHarness()
        val forkBodiesOnA = mutableListOf<String>()

        val failedApplyOnA = threadDetail(
            id = 9L,
            status = "failed",
            messages = listOf(
                message(1L, 0, "user", action = "apply"),
                message(2L, 1, "assistant", status = "failed", action = "apply", attemptId = "att-apply-fail"),
            ),
        )
        val idleThreadB = threadDetail(id = 10L, status = "completed")
        coEvery { repository.openThreadRead(9L) } returns OpenThreadReadResult.Live(failedApplyOnA, "{}")
        coEvery { repository.openThreadRead(10L) } returns OpenThreadReadResult.Live(idleThreadB, "{}")
        coEvery { repository.fetchLiveThread(90L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 90L, provider = "claude", model = "claude-sonnet"),
            raw = "{}",
        )

        var dropFirstForkResponse = true
        coEvery { repository.forkThreadRaw(9L, any()) } coAnswers {
            val raw = secondArg<String>()
            forkBodiesOnA += raw
            if (dropFirstForkResponse) {
                dropFirstForkResponse = false
                throw IOException("lost 201 after server accepted recovery")
            }
            TurnAdmissionResponseDto(
                threadId = 90L,
                messageId = 501L,
                attemptId = "att-recovered-90",
                attemptNum = 1,
                startedAt = "2030-01-15T19:10:00Z",
                status = "pending",
            )
        }
        // Unrelated New Thread submission fails offline so it exercises the NewThread replay slot concurrently:
        coEvery { repository.createThreadRaw(any()) } throws IOException("offline new thread")

        // 1. Recover failed Apply on thread A (`9L`) using non-default `claude` / `claude-sonnet`, losing the 201:
        vm.openThread(9L)
        runCurrent()
        vm.openRecoverOnSheet(9L, "att-apply-fail")
        vm.selectModalModel("claude-sonnet")
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()
        assertEquals(1, forkBodiesOnA.size)

        // 2. Perform unrelated draft edit on thread B (`10L`), edit New Thread draft, change New Thread provider/starter,
        //    AND attempt an unrelated New Thread submission -> MUST NOT discard A's retained recovery!
        vm.openThread(10L)
        runCurrent()
        vm.onThreadDraftChanged(10L, "Unrelated note on thread B")
        vm.openNewThread()
        runCurrent()
        vm.selectProvider("claude")
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Unrelated new thread draft")
        vm.submitStarter("move-workout")
        runCurrent()
        // Edit the submitted starter draft again (clears only NewThread replay, preserving A's recovery replay!):
        vm.onStarterDraftChanged("move-workout", "Changed new thread draft")
        runCurrent()

        // 3. Return to thread A (`9L`), reopen RecoverOnProvider -> restores `claude` / `claude-sonnet`.
        vm.openThread(9L)
        runCurrent()
        vm.openRecoverOnSheet(9L, "att-apply-fail")
        val reopened = vm.ui.value.activeModal as AssistantModal.RecoverOnProvider
        assertEquals("claude", reopened.provider)
        assertEquals("claude-sonnet", reopened.model)

        // 4. Tapping the ALREADY-SELECTED provider (`claude`) MUST preserve `claude-sonnet`!
        vm.selectModalProvider("claude")
        val afterSameProviderTap = vm.ui.value.activeModal as AssistantModal.RecoverOnProvider
        assertEquals("claude", afterSameProviderTap.provider)
        assertEquals("claude-sonnet", afterSameProviderTap.model)

        // 5. Attempting to confirm a CHANGED recovery target (`agy`) or in-place Retry while ambiguous MUST be blocked!
        vm.selectModalProvider("agy")
        val changedModal = vm.ui.value.activeModal!!
        vm.confirmModal(changedModal)
        vm.retryLatestTurn(9L, "att-apply-fail")
        runCurrent()
        assertEquals(1, forkBodiesOnA.size, "Changed recovery target must be blocked until ambiguous request is resolved")
        coVerify(exactly = 0) { repository.retryTurnRaw(any(), any()) }

        // 6. Switching back to the retained target (`claude` -> `claude-sonnet`, + same-provider tap) replays the EXACT body & ID!
        vm.selectModalProvider("claude")
        vm.selectModalModel("claude-sonnet")
        vm.selectModalProvider("claude")
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()

        assertEquals(2, forkBodiesOnA.size)
        assertEquals(forkBodiesOnA[0], forkBodiesOnA[1])
        assertEquals("Unrelated note on thread B", vm.ui.value.draftForThread(10L).text)
    }

    @Test
    @DisplayName("M4-R2-02 regression: explicit retryPendingReplay replays lost sendMessage(apply) and fork(apply) across consumed proposal, changed thread, and unrelated healthy poll")
    fun explicitPendingReplayRetryBypassesFreshGuardsAfterProposalConsumptionNavigationAndHealthyPoll() = runTest {
        val (_, vm) = createHarness()
        val applyMsgBodies = mutableListOf<String>()
        val forkApplyBodies = mutableListOf<String>()

        // Part A: Lost `201` on `sendMessage(apply)` on thread 7L with draft `"Keep squats"`:
        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 12L),
            raw = "{}",
        )
        coEvery { repository.openThreadRead(8L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 8L, proposalOpen = false),
            raw = "{}",
        )
        var failFirstSendApply = true
        coEvery { repository.sendMessageRaw(7L, any()) } coAnswers {
            applyMsgBodies += secondArg<String>()
            if (failFirstSendApply) {
                failFirstSendApply = false
                throw IOException("lost sendMessage(apply) 201")
            }
            TurnAdmissionResponseDto(
                threadId = 7L,
                messageId = 30L,
                attemptId = "att-7-apply",
                attemptNum = 1,
                startedAt = "2030-01-15T19:20:00Z",
                status = "pending",
            )
        }
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = false, proposalMessageId = null),
            raw = "{}",
        )

        vm.openThread(7L)
        runCurrent()
        vm.onThreadDraftChanged(7L, "Keep squats")
        vm.applyProposalInline(7L, 12L)
        runCurrent()
        assertEquals(1, applyMsgBodies.size)
        val retainedSendId = vm.state.value.pendingReplays.single().clientRequestId

        // Server refresh shows proposal 12L already consumed (removing ProposalComposer Apply button!),
        // user navigates to thread 8L (editing 8L's draft), AND an unrelated healthy poll 99L is active!
        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = false, proposalMessageId = null),
            raw = "{}",
        )
        vm.openThread(7L)
        runCurrent()
        assertEquals(ComposerMode.ReplyOnly(threadId = 7L, isCompact = false, canLaunchTurns = true), AssistantUiLogic.composerMode(vm.state.value, isCompactWindow = false))

        val poll99Gate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.createThreadRaw(any()) } returns TurnAdmissionResponseDto(
            threadId = 99L,
            messageId = 900L,
            attemptId = "att-99-healthy",
            attemptNum = 1,
            startedAt = "2030-01-15T19:21:00Z",
            status = "pending",
        )
        coEvery { repository.fetchLiveThread(99L) } coAnswers { poll99Gate.await() }
        vm.openNewThread()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        vm.submitStarter("workout-feedback")
        runCurrent()
        assertEquals(99L, vm.state.value.polledThreadId)

        vm.openThread(8L)
        runCurrent()
        vm.onThreadDraftChanged(8L, "Draft on 8L stays untouched")

        // Explicit `retryPendingReplay(retainedSendId)` still dispatches the exact retained body without re-running barrier,
        // and clears ONLY thread 7L's draft because its revision still matches!
        val barrierCallsBeforeReplay = mutableListOf<Unit>()
        coEvery { barrier.run() } answers {
            barrierCallsBeforeReplay += Unit
            null
        }
        vm.retryPendingReplay(retainedSendId)
        runCurrent()

        assertTrue(barrierCallsBeforeReplay.isEmpty(), "Exact replay must not re-run PreTurnSyncBarrier")
        assertEquals(2, applyMsgBodies.size)
        assertEquals(applyMsgBodies[0], applyMsgBodies[1])
        assertEquals("", vm.ui.value.draftForThread(7L).text, "Original draft on 7L must clear on matching revision")
        assertEquals("Draft on 8L stays untouched", vm.ui.value.draftForThread(8L).text)

        // Settle poll 99L:
        poll99Gate.complete(FetchedAssistantThread(threadDetail(id = 99L), "{}"))
        runCurrent()

        // Part B: Lost `201` on `fork(apply)` on thread 15L (`claude` / `claude-sonnet`), then draft on 15L is edited
        //         before `retryPendingReplay` succeeds -> exact body replays AND newer draft on 15L is preserved!
        coEvery { repository.openThreadRead(15L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 15L, proposalOpen = true, proposalMessageId = 44L),
            raw = "{}",
        )
        coEvery { repository.fetchLiveThread(15L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 15L, proposalOpen = false, proposalMessageId = null),
            raw = "{}",
        )
        coEvery { repository.fetchLiveThread(115L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 115L, provider = "claude", model = "claude-sonnet"),
            raw = "{}",
        )
        var failFirstForkApply = true
        coEvery { repository.forkThreadRaw(15L, any()) } coAnswers {
            forkApplyBodies += secondArg<String>()
            if (failFirstForkApply) {
                failFirstForkApply = false
                throw IOException("lost fork(apply) 201")
            }
            TurnAdmissionResponseDto(
                threadId = 115L,
                messageId = 515L,
                attemptId = "att-115",
                attemptNum = 1,
                startedAt = "2030-01-15T19:25:00Z",
                status = "pending",
            )
        }

        vm.openThread(15L)
        runCurrent()
        vm.onThreadDraftChanged(15L, "Original fork apply comment")
        vm.openApplyOnSheet(15L, 44L)
        vm.selectModalModel("claude-sonnet")
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()
        assertEquals(1, forkApplyBodies.size)
        val retainedForkApplyId = vm.state.value.pendingReplays.single().clientRequestId

        // Edit 15L's draft after the lost 201, then explicitly retry the retained fork(apply) request:
        vm.onThreadDraftChanged(15L, "Follow-up note typed after lost 201")
        runCurrent()
        vm.retryPendingReplay(retainedForkApplyId)
        runCurrent()

        assertEquals(2, forkApplyBodies.size)
        assertEquals(forkApplyBodies[0], forkApplyBodies[1])
        assertEquals(115L, vm.state.value.selectedThreadId)
        assertEquals(
            "Follow-up note typed after lost 201",
            vm.ui.value.draftForThread(15L).text,
            "Newer draft revision on 15L must survive acceptance of the earlier retained request",
        )
    }

    @Test
    @DisplayName("M4-R2-03 regression: navigation before queued recovery dispatch preserves Apply stub action, and stale read-only Stop confirmation keeps upgraded Apply dialog open")
    fun recoveredApplyCapturesSourceActionAcrossNavigationAndStaleStopConfirmKeepsUpgradedDialogOpen() = runTest {
        val (store, vm) = createHarness()

        val failedApply = threadDetail(
            id = 9L,
            status = "failed",
            messages = listOf(
                message(1L, 0, "user", action = "apply"),
                message(2L, 1, "assistant", status = "failed", action = "apply", attemptId = "att-src-apply"),
            ),
        )
        val otherThread = threadDetail(id = 10L, status = "completed")
        coEvery { repository.openThreadRead(9L) } returns OpenThreadReadResult.Live(failedApply, "{}")
        coEvery { repository.openThreadRead(10L) } returns OpenThreadReadResult.Live(otherThread, "{}")

        val tick0Gate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.forkThreadRaw(9L, any()) } returns TurnAdmissionResponseDto(
            threadId = 92L,
            messageId = 402L,
            attemptId = "att-fork-92",
            attemptNum = 1,
            startedAt = "2030-01-15T19:30:00Z",
            status = "pending",
        )
        coEvery { repository.fetchLiveThread(92L) } coAnswers { tick0Gate.await() }

        // 1. Open RecoverOnProvider on thread 9L, confirm AND navigate to thread 10L BEFORE `runCurrent()` dispatches queued tasks!
        vm.openThread(9L)
        runCurrent()
        vm.openRecoverOnSheet(9L, "att-src-apply")
        val modal = vm.ui.value.activeModal as AssistantModal.RecoverOnProvider
        assertEquals(AssistantStore.ACTION_APPLY, modal.sourceAction)

        vm.openThread(10L)
        // Even if `viewingThread` changed before `forkThread` ran, `modal.sourceAction` was captured at sheet open:
        store.forkThread(
            sourceThreadId = modal.threadId,
            provider = modal.provider,
            model = modal.model,
            action = AssistantStore.ACTION_RECOVER,
            expectedAttemptId = modal.expectedAttemptId,
            knownSourceAction = modal.sourceAction,
            validateKnownState = true,
        )
        runCurrent()
        assertEquals(AssistantStore.ACTION_APPLY, vm.state.value.activeStub?.action)

        // 2. Open a genuine read-only Stop dialog (`action = "message"`) BEFORE tick 0 on thread `94L`,
        //    then let tick 0 publish `action = "apply"` (`M4-R2-03`, `M4-R3-08`):
        val tick0Gate94 = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.stopTurn(92L, "att-fork-92") } returns StopTurnResponseDto(
            status = "cancelled",
            attemptId = "att-fork-92",
        )
        tick0Gate.complete(FetchedAssistantThread(threadDetail(id = 92L, status = "cancelled"), "{}"))
        store.stopTurn(92L, "att-fork-92")
        runCurrent()

        coEvery { repository.createThreadRaw(any()) } returns TurnAdmissionResponseDto(
            threadId = 94L,
            messageId = 404L,
            attemptId = "att-94",
            attemptNum = 1,
            startedAt = "2030-01-15T19:31:00Z",
            status = "pending",
        )
        val secondTickGate94 = CompletableDeferred<FetchedAssistantThread>()
        var tick94Count = 0
        val liveApply94 = threadDetail(
            id = 94L,
            status = "running",
            messages = listOf(
                message(1L, 0, "user", action = "apply"),
                message(2L, 1, "assistant", status = "running", action = "apply", attemptId = "att-94"),
            ),
        )
        coEvery { repository.fetchLiveThread(94L) } coAnswers {
            tick94Count += 1
            if (tick94Count == 1) tick0Gate94.await() else secondTickGate94.await()
        }
        vm.openNewThread()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        vm.submitStarter("workout-feedback")
        runCurrent()
        assertEquals(AssistantStore.ACTION_MESSAGE, vm.state.value.activeStub?.action)

        // Open read-only Stop dialog BEFORE tick 0 arrives:
        vm.askStopTurn(94L, "att-94", AssistantStore.ACTION_MESSAGE)
        val savedReadOnlyStop94 = vm.ui.value.stopConfirmation!!
        assertEquals(AssistantStore.ACTION_MESSAGE, savedReadOnlyStop94.action)

        // Exercise the queued-dispatch gap (`M4-R3-08`): complete tick0Gate94 (`action = "apply"`) AND invoke
        // `confirmStopTurn(savedReadOnlyStop94)` BEFORE `runCurrent()` so tick 0 publishes on `controlContext`
        // right ahead of `store.stopTurn`!
        tick0Gate94.complete(FetchedAssistantThread(liveApply94, "{}"))
        vm.confirmStopTurn(savedReadOnlyStop94)
        runCurrent()

        coVerify(exactly = 0) { repository.stopTurn(94L, any()) }
        assertEquals(
            StopConfirmationState(threadId = 94L, attemptId = "att-94", action = AssistantStore.ACTION_APPLY),
            vm.ui.value.stopConfirmation,
            "Cross-dispatcher action upgrade must abort read-only /stop and keep upgraded partial-write Stop dialog open",
        )

        // Also invoking the stale saved read-only confirmation after upgrade keeps the upgraded dialog open:
        vm.confirmStopTurn(savedReadOnlyStop94)
        runCurrent()
        coVerify(exactly = 0) { repository.stopTurn(94L, any()) }
        assertEquals(AssistantStore.ACTION_APPLY, vm.ui.value.stopConfirmation?.action)

        // Confirming the upgraded `"apply"` Stop dialog dispatches `/stop` cleanly:
        coEvery { repository.stopTurn(94L, "att-94") } returns StopTurnResponseDto(
            status = "cancelled",
            attemptId = "att-94",
        )
        secondTickGate94.complete(FetchedAssistantThread(liveApply94.copy(status = "cancelled"), "{}"))
        vm.confirmStopTurn(vm.ui.value.stopConfirmation!!)
        runCurrent()
        assertNull(vm.ui.value.stopConfirmation)
        coVerify(exactly = 1) { repository.stopTurn(94L, "att-94") }
    }

    @Test
    @DisplayName("M4-R2-04 & M4-R2-05 regression: fork(apply) refreshes unselected source with fork tick-0 blocked, fences pre-admission History, and preserves source/delete facts across navigation")
    fun forkApplyRefreshesUnselectedSourcePreservingForkPollAndFencesPreAdmissionHistoryAndControlRechecks() = runTest {
        val (store, vm) = createHarness()

        // 1. Normal fork(apply) navigation (`7L -> 91L`) with fork tick-0 blocked:
        //    MUST fetch live source thread `7L` even though `91L` is selected & polled, preserving `(91L, "att-91")` poll!
        coEvery { repository.openThreadRead(7L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 7L, proposalOpen = true, proposalMessageId = 12L),
            raw = """{"id":7,"proposal_open":true,"proposal_message_id":12}""",
        )
        coEvery { repository.fetchLiveThread(7L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 7L, proposalOpen = false, proposalMessageId = null),
            raw = """{"id":7,"proposal_open":false}""",
        )
        val fork91Tick0Gate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.forkThreadRaw(7L, any()) } returns TurnAdmissionResponseDto(
            threadId = 91L,
            messageId = 410L,
            attemptId = "att-91",
            attemptNum = 1,
            startedAt = "2030-01-15T19:40:00Z",
            status = "pending",
        )
        coEvery { repository.fetchLiveThread(91L) } coAnswers { fork91Tick0Gate.await() }

        vm.openThread(7L)
        runCurrent()
        vm.openApplyOnSheet(7L, 12L)
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()

        assertEquals(91L, vm.state.value.selectedThreadId)
        assertEquals(91L, vm.state.value.polledThreadId)
        assertEquals("att-91", vm.state.value.polledAttemptId)
        coVerify(atLeast = 1) { repository.fetchLiveThread(7L) }
        coVerify(atLeast = 1) { repository.markProposalConsumedInCache(7L, 12L) }

        fork91Tick0Gate.complete(
            FetchedAssistantThread(
                detail = threadDetail(id = 91L, provider = "claude", model = "claude-opus"),
                raw = "{}",
            ),
        )
        runCurrent()

        // 2. Reselect source `17L` before `201` AND release a pre-admission `GET /threads` History response AFTER `201`:
        //    - Local invalidation synchronously clears `viewingThread.proposalOpen` on `17L` WITHOUT reopening `17L`,
        //    - Pre-admission History response still carrying `proposalOpen = true, proposalMessageId = 55L` is stripped!
        coEvery { repository.openThreadRead(17L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 17L, proposalOpen = true, proposalMessageId = 55L),
            raw = "{}",
        )
        val source17RefreshGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.fetchLiveThread(17L) } coAnswers { source17RefreshGate.await() }
        val fork17PostGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { repository.forkThreadRaw(17L, any()) } coAnswers { fork17PostGate.await() }
        val fork93Tick0Gate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.fetchLiveThread(93L) } coAnswers { fork93Tick0Gate.await() }

        val preAdmissionHistoryGate = CompletableDeferred<List<ThreadSummaryDto>>()
        coEvery {
            repository.history(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } coAnswers {
            // Simulate raw pre-admission server rows returned before repository-internal map or right before commit:
            preAdmissionHistoryGate.await()
        }

        // Start a pre-admission History GET first, then open `17L`, launch `fork(apply)`, and reselect `17L` BEFORE `201` lands:
        vm.openHistory()
        runCurrent()
        vm.openThread(17L)
        runCurrent()
        vm.openApplyOnSheet(17L, 55L)
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.Posting)

        // Reselect `17L` while `forkThreadRaw` is in flight (bumping `viewIntentGeneration` while keeping `viewingThread` on `17L`):
        vm.openThread(17L)
        runCurrent()
        assertTrue(vm.state.value.viewingThread!!.proposalOpen)
        assertEquals(55L, vm.state.value.viewingThread!!.proposalMessageId)

        // Complete `201` while `source17RefreshGate` is STILL blocked -> local invalidation alone must clear `viewingThread`!
        fork17PostGate.complete(
            TurnAdmissionResponseDto(
                threadId = 93L,
                messageId = 413L,
                attemptId = "att-93",
                attemptNum = 1,
                startedAt = "2030-01-15T19:45:00Z",
                status = "pending",
            ),
        )
        runCurrent()
        assertEquals(17L, vm.state.value.selectedThreadId)
        assertFalse(vm.state.value.viewingThread!!.proposalOpen, "Synchronous local invalidation must clear viewingThread.proposalOpen")
        assertNull(vm.state.value.viewingThread!!.proposalMessageId)

        // Release the pre-admission History response carrying stale `proposalMessageId = 55L` (plus thread 18L with proposal 88L):
        preAdmissionHistoryGate.complete(
            listOf(
                ThreadSummaryDto(
                    id = 17L,
                    title = "Source 17",
                    provider = "agy",
                    status = "completed",
                    resumable = true,
                    proposalOpen = true,
                    proposalMessageId = 55L,
                    createdAt = "2030-01-15T19:40:00Z",
                    updatedAt = "2030-01-15T19:41:00Z",
                ),
                ThreadSummaryDto(
                    id = 18L,
                    title = "Other 18",
                    provider = "agy",
                    status = "completed",
                    resumable = true,
                    proposalOpen = true,
                    proposalMessageId = 88L,
                    createdAt = "2030-01-15T19:40:00Z",
                    updatedAt = "2030-01-15T19:41:00Z",
                ),
            ),
        )
        source17RefreshGate.complete(
            FetchedAssistantThread(
                detail = threadDetail(id = 17L, proposalOpen = false, proposalMessageId = null),
                raw = "{}",
            ),
        )
        fork93Tick0Gate.complete(
            FetchedAssistantThread(
                detail = threadDetail(id = 93L, provider = "claude", model = "claude-opus"),
                raw = "{}",
            ),
        )
        runCurrent()

        val hist17 = vm.state.value.history.first { it.id == 17L }
        assertFalse(hist17.proposalOpen, "Pre-admission History response must not restore consumed proposal 55L")
        assertNull(hist17.proposalMessageId)
        val hist18 = vm.state.value.history.first { it.id == 18L }
        assertTrue(hist18.proposalOpen)
        assertEquals(88L, hist18.proposalMessageId)

        // 3. `M4-R2-05`: Confirm Apply on proposal `88L` on thread `18L`, replace `88L -> 99L` during pre-sync,
        //    THEN navigate to History before `barrier.run()` finishes -> `knownFactsByThread` STILL aborts the fresh POST!
        val posted18 = mutableListOf<String>()
        coEvery { repository.openThreadRead(18L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 18L, proposalOpen = true, proposalMessageId = 88L),
            raw = "{}",
        )
        coEvery { repository.sendMessageRaw(18L, any()) } coAnswers {
            posted18 += secondArg<String>()
            TurnAdmissionResponseDto(18L, 600L, "att-18", 1, "2030-01-15T19:50:00Z", "pending")
        }
        vm.openThread(18L)
        runCurrent()

        val barrier18Gate = CompletableDeferred<String?>()
        coEvery { barrier.run() } coAnswers { barrier18Gate.await() }
        vm.applyProposalInline(18L, 88L)
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.SyncingPreTurn)

        // Refresh replaces proposal `88L` with `99L`, then user navigates to `HISTORY` (`viewingThread = null`) before barrier finishes:
        coEvery { repository.openThreadRead(18L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 18L, proposalOpen = true, proposalMessageId = 99L),
            raw = "{}",
        )
        vm.openThread(18L)
        runCurrent()
        coEvery {
            repository.history(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } returns listOf(hist18.copy(proposalMessageId = 99L))
        vm.openHistory()
        runCurrent()
        assertNull(vm.state.value.viewingThread)

        barrier18Gate.complete(null)
        runCurrent()
        assertTrue(posted18.isEmpty(), "Retained knownFactsByThread must abort stale proposal POST even after navigating to History")

        // 4. Guarded `deleteThread(validateKnownState = true)` requires `view == HISTORY` and a present terminal History row on controlContext:
        store.deleteThread(threadId = 999L, validateKnownState = true)
        runCurrent()
        coVerify(exactly = 0) { repository.deleteThread(999L) }

        vm.openNewThread()
        runCurrent()
        store.deleteThread(threadId = 18L, validateKnownState = true)
        runCurrent()
        coVerify(exactly = 0) { repository.deleteThread(18L) }
    }

    @Test
    @DisplayName("M4-R3-01..04 & M4-R3-07..11 regression: replay expiry, in-flight Discard reservation, fork replay across source deletion, live History contradiction, and fenced refresh facts")
    fun round3ReplayExpiryInFlightDiscardProtectionSourceDeletionLiveHistoryContradictionAndFencedRefreshFacts() = runTest {
        val (store, vm) = createHarness()

        // 1. `M4-R3-02` + `M4-R3-01`: Lost `201` on `fork(recover)` of failed Apply on thread `21L`:
        val failedApply21 = threadDetail(
            id = 21L,
            status = "failed",
            messages = listOf(
                message(1L, 0, "user", action = "apply"),
                message(2L, 1, "assistant", status = "failed", action = "apply", attemptId = "att-21-fail"),
            ),
        ).copy(title = "Leg day plan")
        coEvery { repository.openThreadRead(21L) } returns OpenThreadReadResult.Live(failedApply21, "{}")

        var fork21Call = 0
        val secondReplayGate = CompletableDeferred<TurnAdmissionResponseDto>()
        coEvery { repository.forkThreadRaw(21L, any()) } coAnswers {
            fork21Call += 1
            if (fork21Call == 1) throw IOException("first lost 201")
            secondReplayGate.await()
        }

        vm.openThread(21L)
        runCurrent()
        vm.openRecoverOnSheet(21L, "att-21-fail")
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()
        assertEquals(1, fork21Call)
        val replay21Id = vm.state.value.pendingReplays.single().clientRequestId
        assertEquals("Leg day plan", vm.state.value.pendingReplays.single().sourceLabel)

        // Start explicit `retryPendingReplay` (enters suspended POST #2), queue `discardPendingReplay` for the SAME ID,
        // and then fail POST #2 with a second lost response -> entry MUST remain reserved & fenced (`M4-R3-02`)!
        vm.retryPendingReplay(replay21Id)
        runCurrent()
        assertEquals(2, fork21Call)
        vm.discardPendingReplay(replay21Id)
        runCurrent()
        secondReplayGate.completeExceptionally(IOException("second lost 201"))
        runCurrent()

        assertEquals(1, vm.state.value.pendingReplays.size, "Queued Discard during in-flight Retry must not remove replay fence")
        assertEquals(replay21Id, vm.state.value.pendingReplays.single().clientRequestId)

        // Advance monotonic clock past `REPLAY_MAX_AGE_MS` (23h < server 24h dedup window, `M4-R3-01`):
        // NEITHER `retryPendingReplay` NOR implicit `confirmModal` may POST after expiry, and changed target stays fenced!
        clockOffsetMs += AssistantStore.REPLAY_MAX_AGE_MS + 1_000L
        vm.retryPendingReplay(replay21Id)
        runCurrent()
        assertEquals(2, fork21Call, "Expired replay must not POST via explicit retryPendingReplay")
        assertTrue(vm.state.value.pendingReplays.single().isExpired)

        vm.openRecoverOnSheet(21L, "att-21-fail")
        val expiredModal = vm.ui.value.activeModal!!
        assertEquals(
            replay21Id,
            AssistantUiLogic.conflictingReplayForModal(vm.state.value, vm.ui.value, expiredModal)?.clientRequestId,
        )
        vm.confirmModal(expiredModal)
        store.forkThread(
            sourceThreadId = 21L,
            provider = "claude",
            model = "claude-opus",
            action = AssistantStore.ACTION_RECOVER,
            expectedAttemptId = "att-21-fail",
        )
        runCurrent()
        assertEquals(2, fork21Call, "Expired replay must not POST via implicit launch path either")

        // Explicit Discard after checking History resolves the expired fence:
        vm.dismissModal()
        vm.discardPendingReplay(replay21Id)
        runCurrent()
        assertTrue(vm.state.value.pendingReplays.isEmpty())

        // 2. `M4-R3-07`: Lost `201` on `fork(apply)` from source `30L`, followed by deleting `30L` in History ->
        //    retained fork replay survives source tombstone and `retryPendingReplay` resolves independent fork `130L`!
        val prop30 = threadDetail(id = 30L, proposalOpen = true, proposalMessageId = 31L).copy(title = "Tempo block")
        coEvery { repository.openThreadRead(30L) } returns OpenThreadReadResult.Live(prop30, "{}")
        var failFirstFork30 = true
        val fork30Payloads = mutableListOf<String>()
        coEvery { repository.forkThreadRaw(30L, any()) } coAnswers {
            fork30Payloads += secondArg<String>()
            if (failFirstFork30) {
                failFirstFork30 = false
                throw IOException("lost fork(apply) 201 on 30L")
            }
            TurnAdmissionResponseDto(130L, 700L, "att-130", 1, "2030-01-15T20:00:00Z", "pending")
        }
        coEvery { repository.fetchLiveThread(130L) } returns FetchedAssistantThread(
            detail = threadDetail(id = 130L, provider = "claude", model = "claude-opus"),
            raw = "{}",
        )

        vm.openThread(30L)
        runCurrent()
        vm.openApplyOnSheet(30L, 31L)
        vm.confirmModal(vm.ui.value.activeModal!!)
        runCurrent()
        val fork30ReplayId = vm.state.value.pendingReplays.single().clientRequestId

        coEvery {
            repository.history(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } returns listOf(
            ThreadSummaryDto(
                id = 30L,
                title = "Tempo block",
                provider = "agy",
                status = "completed",
                resumable = true,
                proposalOpen = false,
                createdAt = "2030-01-15T19:55:00Z",
                updatedAt = "2030-01-15T19:56:00Z",
            ),
        )
        vm.openHistory()
        runCurrent()
        vm.askDeleteThread(30L)
        vm.confirmDeleteThread(30L)
        runCurrent()
        coVerify(exactly = 1) { repository.deleteThread(30L) }
        assertEquals(
            fork30ReplayId,
            vm.state.value.pendingReplays.singleOrNull()?.clientRequestId,
            "Dispatched ForkThread replay must survive source thread deletion within the replay window",
        )

        vm.retryPendingReplay(fork30ReplayId)
        runCurrent()
        assertEquals(2, fork30Payloads.size)
        assertEquals(fork30Payloads[0], fork30Payloads[1])
        assertEquals(130L, vm.state.value.selectedThreadId)

        // 3. `M4-R3-03`: Fresh Apply on `40L` paused in barrier, then ONLY a live `History` response reports `40L`'s
        //    proposal closed (without ever reopening `40L`'s detail!) -> aborts the stale Apply POST!
        val posted40 = mutableListOf<String>()
        coEvery { repository.openThreadRead(40L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 40L, proposalOpen = true, proposalMessageId = 77L),
            raw = "{}",
        )
        coEvery { repository.sendMessageRaw(40L, any()) } coAnswers {
            posted40 += secondArg<String>()
            TurnAdmissionResponseDto(40L, 800L, "att-40", 1, "2030-01-15T20:05:00Z", "pending")
        }
        vm.openThread(40L)
        runCurrent()

        val barrier40Gate = CompletableDeferred<String?>()
        coEvery { barrier.run() } coAnswers { barrier40Gate.await() }
        vm.applyProposalInline(40L, 77L)
        runCurrent()

        coEvery {
            repository.historyWithProvenance(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } returns AssistantHistoryReadResult(
            rows = listOf(
                ThreadSummaryDto(
                    id = 40L,
                    title = "Proposal closed remotely",
                    provider = "agy",
                    status = "completed",
                    resumable = true,
                    proposalOpen = false,
                    proposalMessageId = null,
                    createdAt = "2030-01-15T20:00:00Z",
                    updatedAt = "2030-01-15T20:04:00Z",
                ),
            ),
            isLive = true,
        )
        vm.openHistory()
        runCurrent()
        barrier40Gate.complete(null)
        runCurrent()
        assertTrue(posted40.isEmpty(), "Live History summary contradicting proposal 77L must abort fresh Apply POST")

        // 4. `M4-R3-04`: A delayed running source GET rejected by revision fence (with failed follow-up GET) must NOT
        //    overwrite newer terminal `knownFactsByThread`, so guarded `deleteThread` in History still succeeds:
        coEvery { barrier.run() } returns null
        coEvery { repository.openThreadRead(50L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 50L, proposalOpen = true, proposalMessageId = 90L),
            raw = "{}",
        )
        val delayedSource50Gate = CompletableDeferred<FetchedAssistantThread>()
        var fetch50Call = 0
        coEvery { repository.fetchLiveThread(50L) } coAnswers {
            fetch50Call += 1
            if (fetch50Call == 1) delayedSource50Gate.await() else throw IOException("follow-up GET offline")
        }
        coEvery { repository.dismissProposal(50L, 90L) } returns DismissProposalResponseDto(proposalOpen = false)

        vm.openThread(50L)
        runCurrent()
        // Dismissing proposal 90L starts `refreshUnpolledThreadSnapshot(50L)` (suspended at `delayedSource50Gate`):
        vm.cancelProposal(50L, 90L)
        runCurrent()
        assertEquals(1, fetch50Call)

        // Newer terminal detail commits on `50L`, advancing `50L`'s revision:
        coEvery { repository.openThreadRead(50L) } returns OpenThreadReadResult.Live(
            detail = threadDetail(id = 50L, status = "completed", proposalOpen = false),
            raw = "{}",
        )
        vm.openThread(50L)
        runCurrent()

        // Delayed older GET returns a stale `"running"` snapshot (rejected by revision fence) and its retry GET fails offline:
        delayedSource50Gate.complete(
            FetchedAssistantThread(
                detail = threadDetail(
                    id = 50L,
                    status = "running",
                    messages = listOf(
                        message(1L, 0, "user"),
                        message(2L, 1, "assistant", status = "running", attemptId = "att-stale-run"),
                    ),
                ),
                raw = "{}",
            ),
        )
        runCurrent()

        // Navigate to History (offline cached `isLive = false` so History doesn't rewrite facts either) -> `deleteThread(50L)` MUST succeed!
        coEvery {
            repository.historyWithProvenance(
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Set<Long>>(),
                any<suspend () -> Map<Long, Set<Long>>>(),
            )
        } returns AssistantHistoryReadResult(
            rows = listOf(
                ThreadSummaryDto(
                    id = 50L,
                    title = "Terminal 50",
                    provider = "agy",
                    status = "completed",
                    resumable = true,
                    proposalOpen = false,
                    createdAt = "2030-01-15T20:10:00Z",
                    updatedAt = "2030-01-15T20:11:00Z",
                ),
            ),
            isLive = false,
        )
        vm.openHistory()
        runCurrent()
        vm.askDeleteThread(50L)
        vm.confirmDeleteThread(50L)
        runCurrent()
        coVerify(exactly = 1) { repository.deleteThread(50L) }
    }

    // ---- StarterSheet (`specs/assistant.md` v21, §4.2) -----------------------

    private fun admission(threadId: Long, attemptId: String) = TurnAdmissionResponseDto(
        threadId = threadId,
        messageId = threadId * 10L,
        attemptId = attemptId,
        attemptNum = 1,
        startedAt = "2030-01-16T09:00:00Z",
        status = "pending",
    )

    private fun captureCreateBodies(
        bodies: MutableList<CreateThreadRequestDto>,
        rawBodies: MutableList<String> = mutableListOf(),
        respond: suspend (Int) -> TurnAdmissionResponseDto,
    ) {
        coEvery { repository.createThreadRaw(any()) } coAnswers {
            val raw = firstArg<String>()
            rawBodies += raw
            bodies += WellnessJson.decodeFromString(CreateThreadRequestDto.serializer(), raw)
            respond(bodies.size)
        }
    }

    @Test
    @DisplayName("StarterSheet open is refused while a turn runs, while submitting, off NEW_THREAD, and for an unknown starter")
    fun starterSheetOpenRefusedWhileLaunchControlsDisabled() = runTest {
        val (_, vm) = createHarness()

        vm.openStarterSheet("missing-id")
        assertNull(vm.ui.value.openStarterId)

        // A healthy running turn blocks the sheet:
        val pollGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.createThreadRaw(any()) } returns admission(60L, "att-60")
        coEvery { repository.fetchLiveThread(60L) } coAnswers { pollGate.await() }
        vm.onNewThreadDraftChanged("Start a turn")
        vm.submitNewThread()
        runCurrent()
        assertEquals(60L, vm.state.value.polledThreadId)
        vm.openNewThread()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        assertNull(vm.ui.value.openStarterId, "Open is refused while a turn runs")
        vm.submitStarter("workout-feedback")
        runCurrent()
        coVerify(exactly = 1) { repository.createThreadRaw(any()) }

        pollGate.complete(FetchedAssistantThread(threadDetail(id = 60L), "{}"))
        runCurrent()
        assertNull(vm.state.value.polledThreadId)

        // Submission in flight blocks the sheet:
        val barrierGate = CompletableDeferred<String?>()
        coEvery { barrier.run() } coAnswers { barrierGate.await() }
        vm.openNewThread()
        runCurrent()
        vm.onNewThreadDraftChanged("Another turn")
        vm.submitNewThread()
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.SyncingPreTurn)
        vm.openStarterSheet("workout-feedback")
        assertNull(vm.ui.value.openStarterId, "Open is refused while submitting")
        vm.cancelSubmissionLocally()
        runCurrent()

        // Off NEW_THREAD the sheet never opens:
        vm.openHistory()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        assertNull(vm.ui.value.openStarterId)
        vm.openNewThread()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        assertEquals("workout-feedback", vm.ui.value.openStarterId)
        vm.dismissStarterSheet("workout-feedback")
        vm.dismissStarterSheet("workout-feedback")
        assertNull(vm.ui.value.openStarterId)
    }

    @Test
    @DisplayName("StarterSheet open is refused when no provider is available")
    fun starterSheetOpenRefusedWithNoProvider() = runTest {
        val (_, vm) = createHarness(
            harnessConfig = config.copy(providers = config.providers.map { it.copy(available = false) }),
        )
        assertTrue(AssistantUiLogic.availableProviders(vm.state.value.config).isEmpty())

        vm.openStarterSheet("workout-feedback")
        assertNull(vm.ui.value.openStarterId)
        vm.submitStarter("workout-feedback")
        runCurrent()
        coVerify(exactly = 0) { repository.createThreadRaw(any()) }
    }

    @Test
    @DisplayName("StarterSheet POST /threads body per starter type: required input, optional with text, optional blank omits message")
    fun starterSheetPostBodies() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()
        val rawBodies = mutableListOf<String>()
        captureCreateBodies(bodies, rawBodies) { n -> admission(70L + n, "att-${70 + n}") }
        coEvery { repository.fetchLiveThread(any()) } answers {
            FetchedAssistantThread(threadDetail(id = firstArg()), "{}")
        }
        vm.selectProvider("claude")
        vm.selectModel("claude-sonnet")
        runCurrent()

        // Required input: SEND refused while blank, then sends trimmed text.
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "   ")
        vm.submitStarter("move-workout")
        runCurrent()
        assertTrue(bodies.isEmpty(), "Required-input starter never sends blank")
        assertEquals("move-workout", vm.ui.value.openStarterId, "A refused SEND leaves the sheet open")
        vm.onStarterDraftChanged("move-workout", "  Move Thu to Sat  ")
        vm.submitStarter("move-workout")
        runCurrent()
        assertNull(vm.ui.value.openStarterId)
        assertEquals("move-workout", bodies[0].starterId)
        assertEquals("Move Thu to Sat", bodies[0].message)
        assertEquals("claude", bodies[0].provider)
        assertEquals("claude-sonnet", bodies[0].model)

        // Optional input with text:
        vm.openNewThread()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        vm.onStarterDraftChanged("workout-feedback", " Focus on squats ")
        vm.submitStarter("workout-feedback")
        runCurrent()
        assertEquals("workout-feedback", bodies[1].starterId)
        assertEquals("Focus on squats", bodies[1].message)

        // Optional input blank: message omitted from the wire body.
        vm.openNewThread()
        runCurrent()
        vm.openStarterSheet("workout-feedback")
        vm.onStarterDraftChanged("workout-feedback", "   ")
        vm.submitStarter("workout-feedback")
        runCurrent()
        assertEquals(3, bodies.size)
        assertEquals("workout-feedback", bodies[2].starterId)
        assertNull(bodies[2].message)
        // The raw string handed to POST /threads, not a re-encoded DTO:
        assertEquals(3, rawBodies.size)
        assertTrue(rawBodies[2].contains("\"starter_id\":\"workout-feedback\""), rawBodies[2])
        assertFalse(rawBodies[2].contains("\"message\""), "Blank optional text is omitted, never null: ${rawBodies[2]}")
        assertTrue(rawBodies[1].contains("\"message\":\"Focus on squats\""), rawBodies[1])
    }

    @Test
    @DisplayName("StarterSheet 201 clears only the submitted starter's draft; free-form and other starters' drafts stay")
    fun starterSheet201ClearsOnlyThatDraft() = runTest {
        val (_, vm) = createHarness()
        coEvery { repository.createThreadRaw(any()) } returns admission(80L, "att-80")
        coEvery { repository.fetchLiveThread(80L) } returns FetchedAssistantThread(threadDetail(id = 80L), "{}")

        vm.onNewThreadDraftChanged("Free-form draft")
        vm.onStarterDraftChanged("workout-feedback", "Feedback note")
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        vm.submitStarter("move-workout")
        runCurrent()

        coVerify(exactly = 1) { repository.createThreadRaw(any()) }
        assertEquals("", vm.ui.value.draftForStarter("move-workout").text)
        assertEquals("Feedback note", vm.ui.value.draftForStarter("workout-feedback").text)
        assertEquals("Free-form draft", vm.ui.value.newThreadDraft.text)
    }

    @Test
    @DisplayName("StarterSheet 422, 409 busy and network errors keep the starter draft; BACK keeps it and reopening restores it")
    fun starterSheetErrorsAndBackKeepDraft() = runTest {
        val (_, vm) = createHarness()

        // BACK keeps the text:
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        vm.dismissStarterSheet("move-workout")
        assertNull(vm.ui.value.openStarterId)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)
        vm.openStarterSheet("move-workout")
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)

        // 422:
        coEvery { repository.createThreadRaw(any()) } throws AssistantHttpException(
            status = 422,
            errorCode = null,
            detail = "Invalid starter",
        )
        vm.submitStarter("move-workout")
        runCurrent()
        coVerify(exactly = 1) { repository.createThreadRaw(any()) }
        assertNull(vm.state.value.submission)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)

        // Network error:
        coEvery { repository.createThreadRaw(any()) } throws IOException("offline")
        vm.openStarterSheet("move-workout")
        vm.submitStarter("move-workout")
        runCurrent()
        coVerify(exactly = 2) { repository.createThreadRaw(any()) }
        assertNull(vm.state.value.submission)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)

        // 409 busy (adopts the other turn):
        val busyGate = CompletableDeferred<FetchedAssistantThread>()
        coEvery { repository.fetchLiveThread(170L) } coAnswers { busyGate.await() }
        coEvery { repository.createThreadRaw(any()) } throws AssistantHttpException(
            status = 409,
            errorCode = AssistantHttpException.ERROR_BUSY,
            detail = "Another turn is running",
            activeThreadId = 170L,
            activeAttemptId = "att-170",
        )
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Fri to Sun")
        vm.submitStarter("move-workout")
        runCurrent()
        coVerify(exactly = 3) { repository.createThreadRaw(any()) }
        assertNull(vm.state.value.submission)
        assertEquals("Move Fri to Sun", vm.ui.value.draftForStarter("move-workout").text)
    }

    @Test
    @DisplayName("StarterSheet lost 201: resending the unchanged draft reuses the client request id; a free-form edit does not drop the starter replay")
    fun starterSheetLost201ResendReusesRequestId() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()
        captureCreateBodies(bodies) { n ->
            if (n == 1) throw IOException("lost 201") else admission(90L, "att-90")
        }
        coEvery { repository.fetchLiveThread(90L) } returns FetchedAssistantThread(threadDetail(id = 90L), "{}")

        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        vm.submitStarter("move-workout")
        runCurrent()
        assertEquals(1, bodies.size)
        val retained = vm.state.value.pendingReplays.single()
        assertEquals(bodies[0].clientRequestId, retained.clientRequestId)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)

        // Editing the free-form draft leaves the starter's retained replay alone:
        vm.onNewThreadDraftChanged("Unrelated free-form text")
        runCurrent()
        assertEquals(retained.clientRequestId, vm.state.value.pendingReplays.single().clientRequestId)

        vm.openStarterSheet("move-workout")
        vm.submitStarter("move-workout")
        runCurrent()

        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1], "Resend replays the exact body with the same client_request_id")
        assertEquals("", vm.ui.value.draftForStarter("move-workout").text)
        assertEquals("Unrelated free-form text", vm.ui.value.newThreadDraft.text)
        assertTrue(vm.state.value.pendingReplays.isEmpty())
    }

    @Test
    @DisplayName("StarterSheet lost 201 retried via retryPendingReplay keeps a draft edited before the replayed 201 lands (revision rule)")
    fun starterSheetReplayAfterEditKeepsEdit() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()
        val replayGate = CompletableDeferred<TurnAdmissionResponseDto>()
        captureCreateBodies(bodies) { n ->
            if (n == 1) throw IOException("lost 201") else replayGate.await()
        }
        coEvery { repository.fetchLiveThread(91L) } returns FetchedAssistantThread(threadDetail(id = 91L), "{}")

        vm.openStarterSheet("workout-feedback")
        vm.onStarterDraftChanged("workout-feedback", "Focus on squats")
        vm.submitStarter("workout-feedback")
        runCurrent()
        val retainedId = vm.state.value.pendingReplays.single().clientRequestId

        vm.retryPendingReplay(retainedId)
        runCurrent()
        assertTrue(vm.state.value.submission is SubmissionPhase.Posting)
        vm.onStarterDraftChanged("workout-feedback", "Focus on deadlifts")
        replayGate.complete(admission(91L, "att-91"))
        runCurrent()

        // The replayed 201 was accepted: the store navigated to THREAD(91) and the replay is gone.
        assertEquals(AssistantView.THREAD, vm.state.value.view)
        assertEquals(91L, vm.state.value.selectedThreadId)
        assertTrue(vm.state.value.pendingReplays.isEmpty())
        assertEquals(2, bodies.size)
        assertEquals(retainedId, bodies[1].clientRequestId)
        assertEquals("Focus on squats", bodies[1].message)
        assertEquals("Focus on deadlifts", vm.ui.value.draftForStarter("workout-feedback").text)
    }

    @Test
    @DisplayName("StarterSheet closes itself when its starter leaves starters and keeps that starter's draft")
    fun starterSheetClosesWhenStarterRemoved() = runTest {
        // First init leaves a transient failure so a foreground retry reloads starters.
        val (_, vm) = createHarness(initialActiveFailures = 1)
        assertFalse(vm.state.value.isLoading)
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        assertEquals("move-workout", vm.ui.value.openStarterId)

        coEvery { repository.starters() } returns starters.filterNot { it.id == "move-workout" }
        vm.retryLoad()
        runCurrent()

        assertFalse(vm.state.value.isLoading)
        assertEquals(listOf("workout-feedback"), vm.state.value.starters.map { it.id })
        assertNull(vm.ui.value.openStarterId)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)
        vm.openStarterSheet("move-workout")
        assertNull(vm.ui.value.openStarterId, "A starter no longer offered cannot be reopened")
        vm.submitStarter("move-workout")
        runCurrent()
        coVerify(exactly = 0) { repository.createThreadRaw(any()) }
    }

    @Test
    @DisplayName("StarterSheet callbacks carry the rendered sheet's id: a late submit or dismiss for X never acts on the open sheet Y")
    fun starterSheetCallbacksFencedByRenderedId() = runTest {
        val (_, vm) = createHarness()
        vm.onStarterDraftChanged("workout-feedback", "Focus on squats")
        vm.openStarterSheet("workout-feedback")
        vm.dismissStarterSheet("workout-feedback")
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")

        vm.submitStarter("workout-feedback")
        runCurrent()
        coVerify(exactly = 0) { repository.createThreadRaw(any()) }
        assertNull(vm.state.value.submission)
        assertEquals("move-workout", vm.ui.value.openStarterId)

        vm.dismissStarterSheet("workout-feedback")
        assertEquals("move-workout", vm.ui.value.openStarterId)
        assertEquals("Focus on squats", vm.ui.value.draftForStarter("workout-feedback").text)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)
    }

    @Test
    @DisplayName("StarterSheet explicit retryPendingReplay with the draft unchanged reuses the request id and its 201 clears only that starter's draft")
    fun starterSheetExplicitRetryUnchangedDraft() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()
        val rawBodies = mutableListOf<String>()
        captureCreateBodies(bodies, rawBodies) { n ->
            if (n == 1) throw IOException("lost 201") else admission(92L, "att-92")
        }
        coEvery { repository.fetchLiveThread(92L) } returns FetchedAssistantThread(threadDetail(id = 92L), "{}")

        vm.onNewThreadDraftChanged("Free-form draft")
        vm.onStarterDraftChanged("workout-feedback", "Focus on squats")
        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        vm.submitStarter("move-workout")
        runCurrent()
        val retainedId = vm.state.value.pendingReplays.single().clientRequestId
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)

        vm.retryPendingReplay(retainedId)
        runCurrent()

        assertEquals(2, bodies.size)
        assertEquals(rawBodies[0], rawBodies[1], "Explicit retry replays the exact raw body")
        assertEquals(retainedId, bodies[1].clientRequestId)
        assertEquals(92L, vm.state.value.selectedThreadId)
        assertTrue(vm.state.value.pendingReplays.isEmpty())
        assertEquals("", vm.ui.value.draftForStarter("move-workout").text)
        assertEquals("Focus on squats", vm.ui.value.draftForStarter("workout-feedback").text)
        assertEquals("Free-form draft", vm.ui.value.newThreadDraft.text)
    }

    @Test
    @DisplayName("StarterSheet: with X's lost-201 replay retained, sending starter Y uses a fresh request id and Y's body, and Y's 201 clears only Y's draft")
    fun starterSheetOtherStarterSendWhileReplayRetained() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()
        captureCreateBodies(bodies) { n ->
            if (n == 1) throw IOException("lost 201") else admission(93L, "att-93")
        }
        coEvery { repository.fetchLiveThread(93L) } returns FetchedAssistantThread(threadDetail(id = 93L), "{}")

        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        vm.submitStarter("move-workout")
        runCurrent()
        val retainedId = vm.state.value.pendingReplays.single().clientRequestId

        vm.openStarterSheet("workout-feedback")
        vm.onStarterDraftChanged("workout-feedback", "Focus on squats")
        runCurrent()
        assertEquals(retainedId, vm.state.value.pendingReplays.single().clientRequestId, "Editing Y keeps X's replay")
        vm.submitStarter("workout-feedback")
        runCurrent()

        assertEquals(2, bodies.size)
        assertTrue(bodies[1].clientRequestId != retainedId, "Y goes out with a fresh client_request_id")
        assertEquals("workout-feedback", bodies[1].starterId)
        assertEquals("Focus on squats", bodies[1].message)
        assertEquals(93L, vm.state.value.selectedThreadId)
        assertEquals("", vm.ui.value.draftForStarter("workout-feedback").text)
        assertEquals("Move Thu to Sat", vm.ui.value.draftForStarter("move-workout").text)
    }

    @Test
    @DisplayName("StarterSheet: with X's lost-201 replay retained, a provider-only change and then a model-only change each drop the slot, and the unchanged resend goes out fresh on the new target")
    fun starterSheetResendAfterProviderChangeIsFresh() = runTest {
        val (_, vm) = createHarness()
        val bodies = mutableListOf<CreateThreadRequestDto>()
        captureCreateBodies(bodies) { n ->
            if (n <= 2) throw IOException("lost 201 #$n") else admission(94L, "att-94")
        }
        coEvery { repository.fetchLiveThread(94L) } returns FetchedAssistantThread(threadDetail(id = 94L), "{}")

        vm.openStarterSheet("move-workout")
        vm.onStarterDraftChanged("move-workout", "Move Thu to Sat")
        vm.submitStarter("move-workout")
        runCurrent()
        val firstRetainedId = vm.state.value.pendingReplays.single().clientRequestId
        assertEquals("agy", bodies[0].provider)
        assertEquals("gemini-4-carbon-high", bodies[0].model)

        // Phase 1: provider-only change (agy -> claude, model resolved by the store).
        vm.selectProvider("claude")
        runCurrent()
        assertTrue(vm.state.value.pendingReplays.isEmpty(), "A provider change drops the retained NewThread replay")
        val resolvedModel = vm.state.value.selectedModel
        vm.openStarterSheet("move-workout")
        vm.submitStarter("move-workout")
        runCurrent()

        assertEquals(2, bodies.size)
        assertTrue(bodies[1].clientRequestId != firstRetainedId, "A changed provider never reuses the retained id")
        assertEquals("claude", bodies[1].provider)
        assertEquals(resolvedModel, bodies[1].model)
        assertEquals("move-workout", bodies[1].starterId)
        assertEquals("Move Thu to Sat", bodies[1].message)
        val secondRetainedId = vm.state.value.pendingReplays.single().clientRequestId
        assertEquals(bodies[1].clientRequestId, secondRetainedId)

        // Phase 2: model-only change on the same provider.
        assertTrue(resolvedModel != "claude-sonnet")
        vm.selectModel("claude-sonnet")
        runCurrent()
        assertTrue(vm.state.value.pendingReplays.isEmpty(), "A model change drops the retained NewThread replay")
        vm.openStarterSheet("move-workout")
        vm.submitStarter("move-workout")
        runCurrent()

        assertEquals(3, bodies.size)
        assertTrue(bodies[2].clientRequestId != secondRetainedId, "A changed model never reuses the retained id")
        assertTrue(bodies[2].clientRequestId != firstRetainedId)
        assertEquals("claude", bodies[2].provider)
        assertEquals("claude-sonnet", bodies[2].model)
        assertEquals("move-workout", bodies[2].starterId)
        assertEquals("Move Thu to Sat", bodies[2].message)
        assertTrue(vm.state.value.pendingReplays.isEmpty())
        assertEquals("", vm.ui.value.draftForStarter("move-workout").text)
    }
}
