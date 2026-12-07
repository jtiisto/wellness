package dev.jtiisto.wellness.core.data.assistant

import dev.jtiisto.wellness.core.ble.capture.CaptureStopOutcome
import dev.jtiisto.wellness.core.ble.capture.HrCaptureController
import dev.jtiisto.wellness.core.data.sync.FlushOutcome
import dev.jtiisto.wellness.core.data.sync.SyncScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Result of running the three-branch concurrent pre-turn sync barrier before an
 * Assistant turn launch (`specs/assistant.md` §2).
 */
data class PreTurnSyncReport(
    val coach: PreTurnSyncBarrier.ModuleBranchResult,
    val journal: PreTurnSyncBarrier.ModuleBranchResult,
    val hr: PreTurnSyncBarrier.HrBranchResult,
    val syncNote: String?,
)

/**
 * Concurrently flushes dirty Coach, Journal, and HR data before an Assistant
 * turn so the server's local SQLite databases reflect recent device logs.
 *
 * Each branch has its own independent [branchTimeoutMs] (`8_000ms`) with **no
 * outer timeout**, so an `8s` HR stop timeout retains already-completed Coach
 * and Journal `FLUSHED`/`CLEAN` outcomes verbatim. Caller cancellation (local
 * `CANCEL` during `SyncingPreTurn` or `AssistantStore.stopAndJoin()`) rethrows
 * [CancellationException] immediately without cancelling app-owned upload jobs.
 */
class PreTurnSyncBarrier(
    private val coachScheduler: SyncScheduler,
    private val coachIdle: suspend () -> Unit,
    private val journalScheduler: SyncScheduler,
    private val journalIdle: suspend () -> Unit,
    private val hrCaptureController: HrCaptureController,
    private val hrCaptureQuiesce: suspend () -> Unit,
    private val hrScheduler: SyncScheduler,
    private val hrSyncQuiesce: suspend () -> Unit,
    private val branchTimeoutMs: Long = DEFAULT_BRANCH_TIMEOUT_MS,
    private val coachWithLock: (suspend (suspend () -> Boolean) -> Boolean)? = null,
    private val journalWithLock: (suspend (suspend () -> Boolean) -> Boolean)? = null,
    private val hrWithLock: (suspend (suspend () -> Boolean) -> Boolean)? = null,
) {

    sealed interface ModuleBranchResult {
        data class Completed(val outcome: FlushOutcome) : ModuleBranchResult
        data object TimedOut : ModuleBranchResult
        data class Failed(val errorName: String) : ModuleBranchResult
    }

    sealed interface HrBranchResult {
        data class Completed(
            val stopOutcome: CaptureStopOutcome,
            val flushOutcome: FlushOutcome,
        ) : HrBranchResult
        data object TimedOut : HrBranchResult
        data class Failed(val errorName: String) : HrBranchResult
    }

    /** Convenience entry returning only the optional wire `sync_note` (`<= 1,000` chars). */
    suspend fun run(): String? = runDetailed().syncNote

    suspend fun runDetailed(): PreTurnSyncReport = coroutineScope {
        val coachDeferred = async {
            runModuleBranch(coachScheduler, coachIdle, coachWithLock)
        }
        val journalDeferred = async {
            runModuleBranch(journalScheduler, journalIdle, journalWithLock)
        }
        val hrDeferred = async {
            runHrBranch()
        }

        val coach = coachDeferred.await()
        val journal = journalDeferred.await()
        val hr = hrDeferred.await()
        PreTurnSyncReport(
            coach = coach,
            journal = journal,
            hr = hr,
            syncNote = formatSyncNote(coach, journal, hr),
        )
    }

    private suspend fun runModuleBranch(
        scheduler: SyncScheduler,
        awaitIdle: suspend () -> Unit,
        withLock: (suspend (suspend () -> Boolean) -> Boolean)?,
    ): ModuleBranchResult = try {
        withTimeoutOrNull(branchTimeoutMs) {
            val outcome = if (withLock != null) {
                scheduler.awaitFlushIfNeededWithLock(withLock)
            } else {
                scheduler.awaitFlushIfNeeded(awaitIdle)
            }
            ModuleBranchResult.Completed(outcome)
        } ?: ModuleBranchResult.TimedOut
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        ModuleBranchResult.Failed(t::class.simpleName ?: "error")
    }

    private suspend fun runHrBranch(): HrBranchResult = try {
        withTimeoutOrNull(branchTimeoutMs) {
            val stopOutcome = hrCaptureController.awaitPendingStop()
            hrCaptureQuiesce()
            val flushOutcome = if (hrWithLock != null) {
                hrScheduler.awaitFlushIfNeededWithLock(hrWithLock)
            } else {
                hrScheduler.awaitFlushIfNeeded(hrSyncQuiesce)
            }
            hrSyncQuiesce()
            HrBranchResult.Completed(stopOutcome = stopOutcome, flushOutcome = flushOutcome)
        } ?: HrBranchResult.TimedOut
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        HrBranchResult.Failed(t::class.simpleName ?: "error")
    }

    companion object {
        const val DEFAULT_BRANCH_TIMEOUT_MS = 8_000L
        const val MAX_SYNC_NOTE_CHARS = 1_000

        internal fun formatSyncNote(
            coach: ModuleBranchResult,
            journal: ModuleBranchResult,
            hr: HrBranchResult,
        ): String? {
            val parts = buildList {
                describeModule("Coach", coach)?.let(::add)
                describeModule("Journal", journal)?.let(::add)
                describeHr(hr)?.let(::add)
            }
            if (parts.isEmpty()) return null
            return parts.joinToString(separator = "; ").take(MAX_SYNC_NOTE_CHARS)
        }

        private fun describeModule(label: String, result: ModuleBranchResult): String? = when (result) {
            is ModuleBranchResult.Completed -> when (result.outcome) {
                FlushOutcome.CLEAN, FlushOutcome.FLUSHED -> null
                FlushOutcome.OFFLINE -> "$label sync offline (local edits not yet uploaded)"
                FlushOutcome.DIRTY_REMAINING -> "$label sync incomplete (unsynced local edits remain)"
                FlushOutcome.STOPPED -> "$label sync stopped"
            }
            ModuleBranchResult.TimedOut -> "$label sync timed out before turn launch"
            is ModuleBranchResult.Failed -> "$label sync failed (${result.errorName})"
        }

        private fun describeHr(result: HrBranchResult): String? = when (result) {
            is HrBranchResult.Completed -> {
                val notes = buildList {
                    when (result.stopOutcome) {
                        CaptureStopOutcome.IDLE, CaptureStopOutcome.CLOSED -> Unit
                        CaptureStopOutcome.RECORDING_ACTIVE -> add("HR strap capture is still actively recording")
                        CaptureStopOutcome.LEFT_OPEN -> add("HR capture session stop left final buffer open")
                        CaptureStopOutcome.DISPATCH_FAILED -> add("HR capture stop intent could not be dispatched")
                    }
                    when (result.flushOutcome) {
                        FlushOutcome.CLEAN, FlushOutcome.FLUSHED -> Unit
                        FlushOutcome.OFFLINE -> add("HR telemetry upload offline")
                        FlushOutcome.DIRTY_REMAINING -> add("HR telemetry upload incomplete")
                        FlushOutcome.STOPPED -> add("HR telemetry scheduler stopped")
                    }
                }
                notes.takeIf { it.isNotEmpty() }?.joinToString(", ")
            }
            HrBranchResult.TimedOut -> "HR capture/telemetry sync timed out before turn launch"
            is HrBranchResult.Failed -> "HR capture/telemetry sync failed (${result.errorName})"
        }
    }
}
