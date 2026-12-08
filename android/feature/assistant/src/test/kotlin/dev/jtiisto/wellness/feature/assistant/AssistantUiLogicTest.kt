package dev.jtiisto.wellness.feature.assistant

import dev.jtiisto.wellness.core.data.assistant.ActiveAttemptStub
import dev.jtiisto.wellness.core.data.assistant.AssistantConfigDto
import dev.jtiisto.wellness.core.data.assistant.AssistantMessageDto
import dev.jtiisto.wellness.core.data.assistant.AssistantProviderDto
import dev.jtiisto.wellness.core.data.assistant.AssistantStarterDto
import dev.jtiisto.wellness.core.data.assistant.AssistantState
import dev.jtiisto.wellness.core.data.assistant.AssistantStore
import dev.jtiisto.wellness.core.data.assistant.AssistantView
import dev.jtiisto.wellness.core.data.assistant.PendingReplayInfo
import dev.jtiisto.wellness.core.data.assistant.ReplayTarget
import dev.jtiisto.wellness.core.data.assistant.SubmissionPhase
import dev.jtiisto.wellness.core.data.assistant.ThreadDetailDto
import dev.jtiisto.wellness.core.data.assistant.ThreadSummaryDto
import dev.jtiisto.wellness.core.data.sync.DebugLog
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantUiLogicTest {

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
            AssistantProviderDto(
                id = "codex",
                label = "Codex",
                available = false,
                defaultModel = null,
                models = emptyList(),
            ),
        ),
    )

    private val starters = listOf(
        AssistantStarterDto(
            id = "move-workout",
            label = "Move workout",
            description = "Shift a planned session",
            requiresInput = true,
            placeholder = "Which session and target day?",
        ),
        AssistantStarterDto(
            id = "workout-feedback",
            label = "Workout feedback",
            description = "Review recent training",
            requiresInput = false,
            placeholder = null,
        ),
        AssistantStarterDto(
            id = "edit-plan",
            label = "Edit plan",
            description = "Adjust mesocycle structure",
            requiresInput = true,
            placeholder = null,
        ),
    )

    private fun readyNewThreadState(): AssistantState = AssistantState(
        view = AssistantView.NEW_THREAD,
        isLoading = false,
        config = config,
        starters = starters,
        selectedProvider = "agy",
        selectedModel = "gemini-4-carbon-high",
    )

    private fun sampleMessage(
        id: Long,
        ordinal: Int,
        role: String,
        status: String = "completed",
        action: String = "message",
        attemptId: String = if (role == "assistant") "attempt-$id" else "",
        displayText: String = if (role == "user") "Prompt $id" else "",
        responseMarkdown: String? = if (role == "assistant" && status == "completed") "Answer $id" else null,
        errorMessage: String? = if (status == "failed") "Turn timed out" else null,
        progressStep: String? = null,
    ): AssistantMessageDto = AssistantMessageDto(
        id = id,
        ordinal = ordinal,
        role = role,
        action = action,
        displayText = displayText,
        responseMarkdown = responseMarkdown,
        attemptId = attemptId,
        attemptNum = 1,
        status = status,
        progressStep = progressStep,
        errorMessage = errorMessage,
        createdAt = "2030-01-15T18:30:00Z",
        startedAt = "2030-01-15T18:30:00Z",
        completedAt = if (status in setOf("completed", "failed", "cancelled")) "2030-01-15T18:31:00Z" else null,
    )

    private fun sampleThread(
        id: Long = 7L,
        provider: String = "agy",
        model: String? = "gemini-4-carbon-high",
        forkedFromId: Long? = null,
        status: String = "completed",
        resumable: Boolean = true,
        proposalOpen: Boolean = false,
        proposalMessageId: Long? = null,
        messages: List<AssistantMessageDto> = listOf(
            sampleMessage(11L, 0, "user"),
            sampleMessage(12L, 1, "assistant"),
        ),
    ): ThreadDetailDto = ThreadDetailDto(
        id = id,
        title = "Move workout",
        provider = provider,
        model = model,
        forkedFromId = forkedFromId,
        status = status,
        resumable = resumable,
        proposalOpen = proposalOpen,
        proposalMessageId = proposalMessageId,
        createdAt = "2030-01-15T18:30:00Z",
        updatedAt = "2030-01-15T18:31:00Z",
        messages = messages,
    )

    @Test
    @DisplayName("AssistantFormat formats 24h turn time, history timestamp, elapsed seconds, and virtual-time elapsedClockFlow")
    fun assistantFormatHandlesValidSkewedCorruptAndElapsedFlow() = runTest {
        val log = mockk<DebugLog>(relaxed = true)
        val utc = ZoneId.of("UTC")

        assertEquals("18:30", AssistantFormat.formatTurnTime("2030-01-15T18:30:45.123Z", utc, log))
        assertEquals("", AssistantFormat.formatTurnTime(null, utc, log))
        assertEquals("", AssistantFormat.formatTurnTime("   ", utc, log))
        assertEquals("", AssistantFormat.formatTurnTime("not-a-date", utc, log))
        verify { log.log("assistant", "unparseable turn timestamp") }

        assertEquals(
            "Jan 15, 2030, 6:30 PM",
            AssistantFormat.formatTimestamp("2030-01-15T18:30:45Z", utc, log),
        )
        assertEquals("", AssistantFormat.formatTimestamp("", utc, log))
        assertEquals("", AssistantFormat.formatTimestamp("corrupt", utc, log))
        verify { log.log("assistant", "unparseable history timestamp") }

        val startedMs = Instant.parse("2030-01-15T18:30:00Z").toEpochMilli()
        assertEquals(45L, AssistantFormat.elapsedSeconds("2030-01-15T18:30:00Z", startedMs + 45_800L, log))
        assertEquals(0L, AssistantFormat.elapsedSeconds("2030-01-15T18:30:00Z", startedMs - 5_000L, log))
        assertEquals(0L, AssistantFormat.elapsedSeconds(null, startedMs, log))
        assertEquals(0L, AssistantFormat.elapsedSeconds("bad", startedMs, log))
        assertEquals(0L, AssistantFormat.elapsedSeconds("+1000000000-01-01T00:00:00Z", startedMs, log))
        verify(atLeast = 1) { log.log("assistant", "unparseable started_at") }

        assertEquals("0s", AssistantFormat.formatElapsed(-10L))
        assertEquals("59s", AssistantFormat.formatElapsed(59L))
        assertEquals("2m 5s", AssistantFormat.formatElapsed(125L))

        // Virtual-time coverage of elapsedClockFlow (`M4-10`):
        val emissions = mutableListOf<String>()
        val job = launch {
            AssistantFormat.elapsedClockFlow(
                startedAt = "2030-01-15T18:30:00Z",
                nowMillis = { startedMs + testScheduler.currentTime },
                tickMs = 1_000L,
            ).take(4).toList(emissions)
        }
        runCurrent()
        advanceTimeBy(65_000L)
        runCurrent()
        job.join()
        assertEquals(listOf("0s", "1s", "2s", "3s"), emissions)
    }

    @Test
    @DisplayName("window height threshold, retained fork replay target resolution, and NEW_THREAD send gating follow spec")
    fun compactWindowProvidersForkReplayResolutionAndNewThreadGating() {
        assertTrue(AssistantUiLogic.isCompactWindow(479))
        assertFalse(AssistantUiLogic.isCompactWindow(480))

        assertEquals(listOf("agy", "claude"), AssistantUiLogic.availableProviders(config).map { it.id })
        assertEquals(listOf("gemini-4-carbon-high", "gemini-4-flash"), AssistantUiLogic.modelsForProvider(config, "agy"))
        assertEquals(
            "claude" to "claude-opus",
            AssistantUiLogic.defaultTargetProviderAndModel(config, sourceProviderId = "agy"),
        )

        val base = readyNewThreadState()
        // Retained lost-201 ForkThread target restores exact non-default provider & model even when an
        // unrelated CreateThread replay was also recorded later (`M4-02`, `M4-R2-01`):
        val retainedForkInfo = PendingReplayInfo(
            clientRequestId = "req-fork-1",
            target = ReplayTarget.ForkThread(
                sourceThreadId = 7L,
                provider = "claude",
                model = "claude-sonnet",
                action = AssistantStore.ACTION_RECOVER,
                proposalMessageId = null,
                expectedAttemptId = "att-fail",
                message = null,
            ),
            draftRevision = 0L,
            stubAction = AssistantStore.ACTION_APPLY,
        )
        val unrelatedCreateInfo = PendingReplayInfo(
            clientRequestId = "req-new-2",
            target = ReplayTarget.CreateThread(
                provider = "agy",
                model = "gemini-4-carbon-high",
                starterId = null,
                message = "Unrelated prompt",
            ),
            draftRevision = 1L,
            stubAction = AssistantStore.ACTION_MESSAGE,
        )
        val withRetainedRecover = base.copy(
            pendingReplays = listOf(retainedForkInfo, unrelatedCreateInfo),
        )
        assertEquals(
            "claude" to "claude-sonnet",
            AssistantUiLogic.resolveInitialForkTarget(
                state = withRetainedRecover,
                sourceThreadId = 7L,
                sourceProviderId = "agy",
                action = AssistantStore.ACTION_RECOVER,
                expectedAttemptId = "att-fail",
            ),
        )
        // Exact modal target has no conflict, whereas a changed recovery target or in-place Retry reports the retained replay:
        assertNull(
            AssistantUiLogic.conflictingReplayForModal(
                state = withRetainedRecover,
                ui = AssistantUiState(),
                modal = AssistantModal.RecoverOnProvider(
                    threadId = 7L,
                    expectedAttemptId = "att-fail",
                    provider = "claude",
                    model = "claude-sonnet",
                ),
            ),
        )
        assertEquals(
            "req-fork-1",
            AssistantUiLogic.conflictingReplayForModal(
                state = withRetainedRecover,
                ui = AssistantUiState(),
                modal = AssistantModal.RecoverOnProvider(
                    threadId = 7L,
                    expectedAttemptId = "att-fail",
                    provider = "agy",
                    model = "gemini-4-carbon-high",
                ),
            )?.clientRequestId,
        )
        assertEquals(
            "req-fork-1",
            AssistantUiLogic.conflictingReplayForRetry(withRetainedRecover, 7L, "att-fail")?.clientRequestId,
        )
        assertTrue(AssistantUiLogic.pendingReplaySummary(retainedForkInfo).contains("CLAUDE"))
        assertTrue(AssistantUiLogic.pendingReplaySummary(unrelatedCreateInfo).contains("new conversation"))

        // M4-R3-01 & M4-R3-11: Two pending Apply requests on different conversations carry distinct summaries and
        // distinct Retry / Discard accessibility labels, and expired entries report expired copy + modal conflict:
        val pendingApplyA = PendingReplayInfo(
            clientRequestId = "req-apply-a",
            target = ReplayTarget.SendMessage(7L, AssistantStore.ACTION_APPLY, 12L, null),
            draftRevision = 0L,
            stubAction = AssistantStore.ACTION_APPLY,
            sourceLabel = "Leg day plan",
        )
        val pendingApplyB = PendingReplayInfo(
            clientRequestId = "req-apply-b",
            target = ReplayTarget.SendMessage(8L, AssistantStore.ACTION_APPLY, 22L, null),
            draftRevision = 0L,
            stubAction = AssistantStore.ACTION_APPLY,
            sourceLabel = "Tempo block",
        )
        assertTrue(AssistantUiLogic.pendingReplaySummary(pendingApplyA).contains("Leg day plan"))
        assertTrue(AssistantUiLogic.pendingReplaySummary(pendingApplyB).contains("Tempo block"))
        assertEquals("Retry unconfirmed apply request, Leg day plan", AssistantUiLogic.pendingReplayRetryDescription(pendingApplyA))
        assertEquals("Retry unconfirmed apply request, Tempo block", AssistantUiLogic.pendingReplayRetryDescription(pendingApplyB))
        assertEquals("Discard unconfirmed apply request, Leg day plan", AssistantUiLogic.pendingReplayDiscardDescription(pendingApplyA))
        assertEquals("Discard unconfirmed apply request, Tempo block", AssistantUiLogic.pendingReplayDiscardDescription(pendingApplyB))
        assertEquals("2 UNCONFIRMED REQUESTS — REVIEW", AssistantUiLogic.pendingReplaysStripLabel(2))

        val expiredRecover = retainedForkInfo.copy(sourceLabel = "Leg day plan", isExpired = true)
        assertTrue(AssistantUiLogic.pendingReplaySummary(expiredRecover).contains("Expired"))
        assertTrue(AssistantUiLogic.pendingReplaySummary(expiredRecover).contains("History"))
        assertEquals(
            "req-fork-1",
            AssistantUiLogic.conflictingReplayForModal(
                state = base.copy(pendingReplays = listOf(expiredRecover)),
                ui = AssistantUiState(),
                modal = AssistantModal.RecoverOnProvider(
                    threadId = 7L,
                    expectedAttemptId = "att-fail",
                    provider = "claude",
                    model = "claude-sonnet",
                ),
            )?.clientRequestId,
        )
        // Mismatched attemptId falls back to default cross-provider target:
        assertEquals(
            "claude" to "claude-opus",
            AssistantUiLogic.resolveInitialForkTarget(
                state = withRetainedRecover,
                sourceThreadId = 7L,
                sourceProviderId = "agy",
                action = AssistantStore.ACTION_RECOVER,
                expectedAttemptId = "other-attempt",
            ),
        )

        val singleProviderCfg = config.copy(providers = listOf(config.providers.first()))
        assertEquals(
            "agy" to "gemini-4-carbon-high",
            AssistantUiLogic.defaultTargetProviderAndModel(singleProviderCfg, sourceProviderId = "agy"),
        )
        assertNull(
            AssistantUiLogic.defaultTargetProviderAndModel(
                config.copy(providers = listOf(config.providers.last())),
                sourceProviderId = "agy",
            ),
        )

        // Free-form composer: launch gate plus a non-blank draft, never a starter.
        assertFalse(AssistantUiLogic.canSendNewThread(base, draftText = "   "))
        assertTrue(AssistantUiLogic.canSendNewThread(base, draftText = "How was this week?"))
        // StarterSheet: optional input sends blank, required input needs text, unknown starter never sends.
        assertTrue(AssistantUiLogic.canSendStarter(base, starterId = "workout-feedback", draftText = ""))
        assertFalse(AssistantUiLogic.canSendStarter(base, starterId = "move-workout", draftText = "  "))
        assertTrue(AssistantUiLogic.canSendStarter(base, starterId = "move-workout", draftText = "Move Thu to Sat"))
        assertFalse(AssistantUiLogic.canSendStarter(base, starterId = "missing-id", draftText = "hello"))
        assertFalse(AssistantUiLogic.canSendStarter(base, starterId = null, draftText = "hello"))

        // Shared launch gate: every guard blocks starter rows, the sheet SEND and the composer SEND alike.
        assertTrue(AssistantUiLogic.canLaunchNewThread(base))
        val blockedStates = listOf(
            base.copy(submission = SubmissionPhase.SyncingPreTurn()),
            base.copy(polledThreadId = 99L, isStalledPoll = false),
            base.copy(selectedProvider = "codex"),
            base.copy(isLoading = true),
            base.copy(disabledError = "Assistant module disabled"),
            base.copy(config = config.copy(providers = config.providers.map { it.copy(available = false) })),
        )
        for (blocked in blockedStates) {
            assertFalse(AssistantUiLogic.canLaunchNewThread(blocked))
            assertFalse(AssistantUiLogic.canSendStarter(blocked, starterId = "workout-feedback", draftText = ""))
            assertFalse(AssistantUiLogic.canSendStarter(blocked, starterId = "move-workout", draftText = "Move Thu to Sat"))
            assertFalse(AssistantUiLogic.canSendNewThread(blocked, draftText = "How was this week?"))
        }
        val stalled = base.copy(polledThreadId = 99L, isStalledPoll = true)
        assertTrue(AssistantUiLogic.canLaunchNewThread(stalled))
        assertTrue(AssistantUiLogic.canSendStarter(stalled, starterId = "workout-feedback", draftText = ""))
        assertTrue(AssistantUiLogic.canSendNewThread(stalled, draftText = "How was this week?"))

        // StarterSheet meta line: provider and model, provider only when the model is null.
        assertEquals("AGY · GEMINI-4-CARBON-HIGH", AssistantUiLogic.starterSheetMeta(base))
        assertEquals("AGY", AssistantUiLogic.starterSheetMeta(base.copy(selectedModel = null)))
        assertEquals("", AssistantUiLogic.starterSheetMeta(base.copy(selectedProvider = null, selectedModel = null)))

        assertEquals("Ask about workouts, trends, or plan adjustments…", AssistantUiLogic.newThreadPlaceholder(null))
        assertEquals("Which session and target day?", AssistantUiLogic.newThreadPlaceholder(starters[0]))
        assertEquals("Optional focus or question for Workout feedback…", AssistantUiLogic.newThreadPlaceholder(starters[1]))
        assertEquals("Add details for Edit plan…", AssistantUiLogic.newThreadPlaceholder(starters[2]))

        assertEquals(
            "Move workout, requires details. Shift a planned session",
            AssistantUiLogic.starterAccessibilityDescription(starters[0]),
        )
        assertEquals(
            "Workout feedback, optional note. Review recent training",
            AssistantUiLogic.starterAccessibilityDescription(starters[1]),
        )
        assertEquals("Delete conversation, Move workout", AssistantUiLogic.deleteConversationDescription("Move workout"))
        assertEquals("Delete conversation", AssistantUiLogic.deleteConversationDescription("   "))
        assertEquals("offline", AssistantUiLogic.headerEyebrow(base.copy(config = null)))
        assertEquals("2 providers", AssistantUiLogic.headerEyebrow(base))
    }

    @Test
    @DisplayName("buildTranscriptItems bridges 201 stubs, gates Retry/Continue on to latest row, and blocks launches during unrelated healthy poll")
    fun transcriptBuilderStubsLatestRowOnlyAndUnrelatedPollGating() {
        val newStub = ActiveAttemptStub(
            threadId = 50L,
            messageId = 101L,
            attemptId = "att-new",
            attemptNum = 1,
            action = AssistantStore.ACTION_MESSAGE,
            displayText = "Progression check",
            startedAt = "2030-01-15T18:30:00Z",
            provider = "claude",
            model = "claude-sonnet",
        )
        val preTickNewState = readyNewThreadState().copy(
            view = AssistantView.THREAD,
            selectedThreadId = 50L,
            viewingThread = null,
            activeStub = newStub,
            polledThreadId = 50L,
            polledAttemptId = "att-new",
        )
        val stubItems = AssistantUiLogic.buildTranscriptItems(preTickNewState)
        assertEquals(2, stubItems.size)
        assertEquals("stub-user-att-new", AssistantUiLogic.transcriptItemKey(stubItems[0]))
        assertEquals("run-att-new", AssistantUiLogic.transcriptItemKey(stubItems[1]))
        assertEquals("att-new", (stubItems[1] as TranscriptItem.RunningAssistantTurn).attemptId)
        assertEquals("CLAUDE · CLAUDE-SONNET", AssistantUiLogic.threadMetaLine(null, newStub))
        assertEquals("", AssistantUiLogic.threadMetaLine(null, null))

        val multiFailedThread = sampleThread(
            status = "failed",
            resumable = true,
            messages = listOf(
                sampleMessage(11L, 0, "user"),
                sampleMessage(12L, 1, "assistant", status = "completed"),
                sampleMessage(13L, 2, "user"),
                sampleMessage(14L, 3, "assistant", status = "failed", attemptId = "old-failed"),
                sampleMessage(15L, 4, "user", action = "apply"),
                sampleMessage(16L, 5, "assistant", status = "failed", action = "apply", attemptId = "latest-failed"),
            ),
        )
        val idleFailedState = readyNewThreadState().copy(
            view = AssistantView.THREAD,
            selectedThreadId = 7L,
            viewingThread = multiFailedThread,
        )
        val items = AssistantUiLogic.buildTranscriptItems(idleFailedState)
        val historicalFailed = items[3] as TranscriptItem.TerminatedAssistantTurn
        assertFalse(historicalFailed.showRetry)
        assertFalse(historicalFailed.showContinueOn)

        val latestFailed = items[5] as TranscriptItem.TerminatedAssistantTurn
        assertTrue(latestFailed.showRetry)
        assertEquals("Retry apply", latestFailed.retryLabel)
        assertTrue(latestFailed.showContinueOn)

        // Unrelated healthy active poll (`polledThreadId = 99L, isStalledPoll = false`) hides recovery launches (`M4-07`),
        // and stalled poll (`isStalledPoll = true`) re-enables them:
        val blockedByOtherPoll = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(polledThreadId = 99L, isStalledPoll = false),
        ).last() as TranscriptItem.TerminatedAssistantTurn
        assertFalse(blockedByOtherPoll.showRetry)
        assertFalse(blockedByOtherPoll.showContinueOn)

        val unblockedWhenStalled = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(polledThreadId = 99L, isStalledPoll = true),
        ).last() as TranscriptItem.TerminatedAssistantTurn
        assertTrue(unblockedWhenStalled.showRetry)
        assertTrue(unblockedWhenStalled.showContinueOn)

        // In-place retryTurn 201 stub replaces tail row:
        val retryStub = ActiveAttemptStub(
            threadId = 7L,
            messageId = 16L,
            attemptId = "retried-attempt",
            attemptNum = 2,
            action = AssistantStore.ACTION_APPLY,
            displayText = "Retrying turn…",
            startedAt = "2030-01-15T18:45:00Z",
        )
        val retryingItems = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(
                activeStub = retryStub,
                polledThreadId = 7L,
                polledAttemptId = "retried-attempt",
            ),
        )
        assertEquals(6, retryingItems.size)
        assertEquals("run-retried-attempt", AssistantUiLogic.transcriptItemKey(retryingItems[5]))
        assertEquals("retried-attempt", (retryingItems[5] as TranscriptItem.RunningAssistantTurn).attemptId)

        // Live running row after tick-0 carries the EXACT SAME `run-retried-attempt` key as the optimistic stub (`M4-R2-06`):
        val liveRetryingThread = multiFailedThread.copy(
            status = "running",
            messages = multiFailedThread.messages.dropLast(1) +
                sampleMessage(16L, 5, "assistant", status = "running", action = "apply", attemptId = "retried-attempt"),
        )
        val liveRetryingItems = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(
                viewingThread = liveRetryingThread,
                polledThreadId = 7L,
                polledAttemptId = "retried-attempt",
            ),
        )
        assertEquals("run-retried-attempt", AssistantUiLogic.transcriptItemKey(liveRetryingItems[5]))

        // Turn-1 unresumable failure still allows Retry; Turn-2+ unresumable hides Retry:
        val turn1Unresumable = sampleThread(
            status = "failed",
            resumable = false,
            messages = listOf(
                sampleMessage(1L, 0, "user"),
                sampleMessage(2L, 1, "assistant", status = "failed", attemptId = "t1-fail"),
            ),
        )
        val turn1Tail = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(viewingThread = turn1Unresumable),
        ).last() as TranscriptItem.TerminatedAssistantTurn
        assertTrue(turn1Tail.showRetry)
        assertTrue(turn1Tail.showContinueOn)

        val turn2Tail = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(viewingThread = multiFailedThread.copy(resumable = false)),
        ).last() as TranscriptItem.TerminatedAssistantTurn
        assertFalse(turn2Tail.showRetry)
        assertTrue(turn2Tail.showContinueOn)

        val cachedRunning = sampleThread(
            status = "running",
            messages = listOf(
                sampleMessage(1L, 0, "user"),
                sampleMessage(2L, 1, "assistant", status = "running"),
            ),
        )
        val cachedItems = AssistantUiLogic.buildTranscriptItems(
            idleFailedState.copy(viewingThread = cachedRunning, viewingIsStaleCache = true),
        )
        assertTrue(cachedItems.last() is TranscriptItem.StaleCachedPendingTurn)
    }

    @Test
    @DisplayName("composerMode and TranscriptScrollTracker cover proposal, compact, healthy-poll, direct failed-to-running Retry, intermediate missing row, and cancelled scroll retry")
    fun composerModeAndScrollAnchoringMatrix() = runTest {
        val proposalThread = sampleThread(
            proposalOpen = true,
            proposalMessageId = 12L,
            resumable = true,
        )
        val base = readyNewThreadState().copy(
            view = AssistantView.THREAD,
            selectedThreadId = 7L,
            viewingThread = proposalThread,
        )

        assertEquals(
            ComposerMode.Proposal(
                threadId = 7L,
                proposalMessageId = 12L,
                isCompact = false,
                showSameThreadControls = true,
                canApplyOnOtherProvider = true,
                canLaunchTurns = true,
            ),
            AssistantUiLogic.composerMode(base, isCompactWindow = false),
        )
        // Unrelated healthy poll disables launch buttons (`canLaunchTurns = false`) while keeping Proposal strip for Cancel:
        assertEquals(
            ComposerMode.Proposal(
                threadId = 7L,
                proposalMessageId = 12L,
                isCompact = true,
                showSameThreadControls = true,
                canApplyOnOtherProvider = true,
                canLaunchTurns = false,
            ),
            AssistantUiLogic.composerMode(base.copy(polledThreadId = 99L, isStalledPoll = false), isCompactWindow = true),
        )

        val unresumableProposal = base.copy(viewingThread = proposalThread.copy(resumable = false))
        assertEquals(
            ComposerMode.Proposal(
                threadId = 7L,
                proposalMessageId = 12L,
                isCompact = false,
                showSameThreadControls = false,
                canApplyOnOtherProvider = true,
                canLaunchTurns = true,
            ),
            AssistantUiLogic.composerMode(unresumableProposal, isCompactWindow = false),
        )

        val plainResumable = base.copy(viewingThread = sampleThread(proposalOpen = false, resumable = true))
        assertEquals(
            ComposerMode.ReplyOnly(threadId = 7L, isCompact = false, canLaunchTurns = true),
            AssistantUiLogic.composerMode(plainResumable, isCompactWindow = false),
        )
        assertEquals(
            ComposerMode.Hidden,
            AssistantUiLogic.composerMode(
                plainResumable.copy(viewingThread = sampleThread(proposalOpen = false, resumable = false)),
                isCompactWindow = false,
            ),
        )
        assertEquals(
            ComposerMode.Hidden,
            AssistantUiLogic.composerMode(base.copy(viewingIsStaleCache = true), isCompactWindow = false),
        )

        // Stateful TranscriptScrollTracker (`M4-R2-06` & `M4-R2-07`):
        val tracker = TranscriptScrollTracker()
        // 1. Loading frame (`itemCount == 0`) waits for first non-empty frame:
        assertNull(tracker.consumeScrollTarget(threadId = 7L, itemCount = 0, admittedAttemptId = null))
        // 2. First non-empty cached open (`itemCount = 4`) anchors ONCE to `lastIndex = 3`:
        assertEquals(3, tracker.consumeScrollTarget(threadId = 7L, itemCount = 4, admittedAttemptId = null))
        // 3. Cached-to-live expansion (`itemCount = 4 -> 8`) while user is scrolled up WITHOUT local admission preserves position:
        assertNull(tracker.consumeScrollTarget(threadId = 7L, itemCount = 8, admittedAttemptId = null))
        // 4. Direct failed-to-running in-place Retry (`itemCount = 8 -> 8`, skipping stub render!) anchors to `lastIndex = 7`:
        val afterDirectRetryState = base.copy(
            lastAdmittedAttemptByThread = mapOf(7L to "att-retry-fast"),
        )
        val admittedOn7 = AssistantUiLogic.admittedAttemptIdForThread(afterDirectRetryState, 7L)
        assertEquals("att-retry-fast", admittedOn7)
        assertEquals(7, tracker.consumeScrollTarget(threadId = 7L, itemCount = 8, admittedAttemptId = admittedOn7))
        // 5. Subsequent poll ticks and completion of `"att-retry-fast"` preserve manual reading position:
        assertNull(tracker.consumeScrollTarget(threadId = 7L, itemCount = 8, admittedAttemptId = admittedOn7))
        // 6. Intermediate state where `lastAdmittedAttemptByThread` has `"att-not-rendered-yet"` while the row is NOT
        //    yet present in `transcriptItems` (`M4-R3-09`) MUST return `null` from `visibleAdmittedAttemptId` so the
        //    anchor is NOT prematurely consumed on the old last row:
        val oldItemsOnly = AssistantUiLogic.buildTranscriptItems(base)
        val intermediateState = base.copy(
            lastAdmittedAttemptByThread = mapOf(7L to "att-not-rendered-yet"),
        )
        assertNull(AssistantUiLogic.visibleAdmittedAttemptId(intermediateState, 7L, oldItemsOnly))
        assertNull(tracker.consumeScrollTarget(threadId = 7L, itemCount = oldItemsOnly.size, admittedAttemptId = null))

        // Once the row with `"att-not-rendered-yet"` IS present in `transcriptItems`, `visibleAdmittedAttemptId` exposes it:
        val itemsWithAdmittedRow = AssistantUiLogic.buildTranscriptItems(
            intermediateState.copy(
                activeStub = ActiveAttemptStub(
                    threadId = 7L,
                    messageId = 99L,
                    attemptId = "att-not-rendered-yet",
                    attemptNum = 1,
                    action = AssistantStore.ACTION_MESSAGE,
                    displayText = "Follow up",
                    startedAt = "2030-01-15T18:50:00Z",
                ),
            ),
        )
        val visibleAdmitted = AssistantUiLogic.visibleAdmittedAttemptId(intermediateState, 7L, itemsWithAdmittedRow)
        assertEquals("att-not-rendered-yet", visibleAdmitted)

        // 7. `runPendingScroll` marks the anchor handled ONLY AFTER `scrollToIndex` completes without cancellation (`M4-R3-09`):
        val scrolledTargets = mutableListOf<Int>()
        var cancelFirstScroll = true
        try {
            tracker.runPendingScroll(
                threadId = 7L,
                itemCount = itemsWithAdmittedRow.size,
                visibleAdmittedAttemptId = visibleAdmitted,
            ) { idx ->
                if (cancelFirstScroll) {
                    cancelFirstScroll = false
                    throw CancellationException("layout interrupted by item-count change")
                }
                scrolledTargets += idx
            }
        } catch (_: CancellationException) {
            // Expected on interrupted first layout pass.
        }
        assertEquals("att-retry-fast", tracker.anchoredAttemptId, "Cancelled scroll must NOT mark new attempt anchored")

        // Next layout pass retries and marks `"att-not-rendered-yet"` anchored upon completion:
        tracker.runPendingScroll(
            threadId = 7L,
            itemCount = itemsWithAdmittedRow.size,
            visibleAdmittedAttemptId = visibleAdmitted,
        ) { idx ->
            scrolledTargets += idx
        }
        assertEquals(listOf(itemsWithAdmittedRow.lastIndex), scrolledTargets)
        assertEquals("att-not-rendered-yet", tracker.anchoredAttemptId)

        // 8. Opening another thread `8L` anchors once to `8L`'s bottom, and leaving `THREAD` resets tracker:
        assertEquals(1, tracker.consumeScrollTarget(threadId = 8L, itemCount = 2, admittedAttemptId = "att-8"))
        assertNull(tracker.consumeScrollTarget(threadId = 8L, itemCount = 2, admittedAttemptId = "att-8"))
        assertNull(tracker.consumeScrollTarget(threadId = null, itemCount = 0, admittedAttemptId = null))
    }

    @Test
    @DisplayName("stopDialogCopy, stop-action upgrade, canDeleteHistoryThread, and reconcileUiState enforce exact modal invariants")
    fun copyLabelsHistoryDeleteAndStopUpgradeReconciliation() {
        val applyStop = AssistantUiLogic.stopDialogCopy(AssistantStore.ACTION_APPLY)
        assertEquals("Stop applying changes?", applyStop.title)
        assertTrue(applyStop.body.contains("partially updated"))
        val msgStop = AssistantUiLogic.stopDialogCopy(AssistantStore.ACTION_MESSAGE)
        assertEquals("Stop current turn?", msgStop.title)

        assertEquals("YOU · 18:30 · APPLY", AssistantUiLogic.userTurnEyebrow("apply", "18:30"))
        assertEquals("ASSISTANT · 18:31", AssistantUiLogic.assistantTurnEyebrow("completed", "18:31"))
        assertEquals("FAILED · 18:31", AssistantUiLogic.assistantTurnEyebrow("failed", "18:31"))
        assertEquals("CANCELLED", AssistantUiLogic.assistantTurnEyebrow("cancelled", ""))
        assertEquals(
            "AGY · GEMINI-4-CARBON-HIGH · FORKED",
            AssistantUiLogic.threadMetaLine(sampleThread(forkedFromId = 3L)),
        )

        val summary7 = ThreadSummaryDto(
            id = 7L,
            title = "Run",
            provider = "agy",
            status = "completed",
            resumable = true,
            proposalOpen = false,
            createdAt = "2030-01-15T18:30:00Z",
            updatedAt = "2030-01-15T18:30:00Z",
        )
        assertEquals(7L, AssistantUiLogic.historyRowKey(summary7))
        val historyBase = readyNewThreadState().copy(
            view = AssistantView.HISTORY,
            history = listOf(summary7),
        )
        assertTrue(AssistantUiLogic.canDeleteHistoryThread(historyBase, 7L))
        assertFalse(
            AssistantUiLogic.canDeleteHistoryThread(historyBase.copy(polledThreadId = 7L), 7L),
            "Locally polled thread must hide Delete even if cached summary status is still completed",
        )
        assertFalse(
            AssistantUiLogic.canDeleteHistoryThread(
                historyBase.copy(
                    activeStub = ActiveAttemptStub(7L, 1L, "att", 1, "message", "Hi", "2030-01-15T18:30:00Z"),
                ),
                7L,
            ),
        )

        // Open stop dialog upgrades from `"message"` to `"apply"` when live snapshot arrives for that attempt (`M4-03`):
        val liveApplyRunning = readyNewThreadState().copy(
            view = AssistantView.THREAD,
            selectedThreadId = 7L,
            polledThreadId = 7L,
            polledAttemptId = "att-apply-live",
            viewingThread = sampleThread(
                status = "running",
                messages = listOf(
                    sampleMessage(1L, 0, "user", action = "apply"),
                    sampleMessage(2L, 1, "assistant", status = "running", action = "apply", attemptId = "att-apply-live"),
                ),
            ),
        )
        val upgradedStop = AssistantUiLogic.reconcileUiState(
            AssistantUiState(
                stopConfirmation = StopConfirmationState(threadId = 7L, attemptId = "att-apply-live", action = "message"),
            ),
            liveApplyRunning,
        )
        assertEquals(AssistantStore.ACTION_APPLY, upgradedStop.stopConfirmation?.action)

        // Superseding proposal (`proposalMessageId = 18L`) auto-closes ApplyOnProvider captured for `12L`:
        val proposalState = readyNewThreadState().copy(
            view = AssistantView.THREAD,
            selectedThreadId = 7L,
            viewingThread = sampleThread(proposalOpen = true, proposalMessageId = 12L),
        )
        val openApplyModal = AssistantUiState(
            activeModal = AssistantModal.ApplyOnProvider(
                threadId = 7L,
                capturedProposalMessageId = 12L,
                provider = "claude",
                model = "claude-opus",
            ),
        )
        val superseded = proposalState.copy(
            viewingThread = sampleThread(proposalOpen = true, proposalMessageId = 18L),
        )
        assertNull(AssistantUiLogic.reconcileUiState(openApplyModal, superseded).activeModal)
    }

    @Test
    @DisplayName("reconcileUiState closes the StarterSheet when its starter leaves, the view leaves NEW_THREAD, or launch controls disable, and never drops a kept starter draft")
    fun starterSheetReconciliation() {
        val base = readyNewThreadState()
        val drafts = mapOf(
            "move-workout" to DraftState(text = "Move Thu to Sat", revision = 2L),
            "workout-feedback" to DraftState(text = "Focus on squats", revision = 1L),
        )
        val open = AssistantUiState(openStarterId = "move-workout", starterDrafts = drafts)

        // Still valid: unchanged instance.
        assertTrue(AssistantUiLogic.reconcileUiState(open, base) === open)
        // A stalled poll re-enables launch controls, so the sheet stays.
        assertEquals("move-workout", AssistantUiLogic.reconcileUiState(open, base.copy(polledThreadId = 9L, isStalledPoll = true)).openStarterId)

        val closingStates = listOf(
            base.copy(starters = starters.filterNot { it.id == "move-workout" }),
            base.copy(starters = emptyList()),
            base.copy(view = AssistantView.HISTORY),
            base.copy(view = AssistantView.THREAD, selectedThreadId = 7L),
            base.copy(submission = SubmissionPhase.SyncingPreTurn()),
            base.copy(polledThreadId = 9L, isStalledPoll = false),
            base.copy(config = config.copy(providers = config.providers.map { it.copy(available = false) })),
            base.copy(isLoading = true),
        )
        for (closing in closingStates) {
            val next = AssistantUiLogic.reconcileUiState(open, closing)
            assertNull(next.openStarterId)
            assertEquals(drafts, next.starterDrafts, "Closing the sheet never deletes a kept starter draft")
        }

        assertEquals(DraftState(), AssistantUiState().draftForStarter("edit-plan"))
        assertEquals(drafts["move-workout"], open.draftForStarter("move-workout"))
    }
}
