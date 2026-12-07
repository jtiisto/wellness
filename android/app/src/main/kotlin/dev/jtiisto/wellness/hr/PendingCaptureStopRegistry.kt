package dev.jtiisto.wellness.hr

import android.os.SystemClock
import dev.jtiisto.wellness.core.ble.capture.CaptureStopOutcome
import dev.jtiisto.wellness.core.ble.capture.HrCaptureState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates an in-flight `HrCaptureController.stop()` dispatch with
 * `HrCaptureService` teardown so `PreTurnSyncBarrier` can await a session stop
 * triggered right before opening Assistant (`specs/assistant.md` §2).
 *
 * Pure JVM logic — capture generation advances **only** when `HrCaptureService`
 * actually accepts a new capture run ([onServiceCaptureAccepted]), so a refused
 * duplicate start or failed `startForegroundService` dispatch never invalidates
 * a queued stop for an active capture.
 */
class PendingCaptureStopRegistry(
    private val captureState: StateFlow<HrCaptureState>,
    private val unacknowledgedTimeoutMs: Long = DEFAULT_UNACKNOWLEDGED_TIMEOUT_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    data class StopRegistration(
        val token: Long,
        val shouldDispatch: Boolean,
    )

    private data class RetainedOutcome(
        val token: Long,
        val generation: Long,
        val outcome: CaptureStopOutcome,
    )

    private val lock = Any()
    private var captureGeneration = 0L
    private var currentToken = 0L
    private var pendingToken = 0L
    private var pendingGeneration = 0L
    private var pendingRegisteredAtMs = 0L
    private var pendingAcknowledged = false
    private var pendingDeferred: CompletableDeferred<CaptureStopOutcome>? = null
    private var unconsumedOutcome: RetainedOutcome? = null

    /**
     * Advance capture generation **only** when `HrCaptureService` actually claims
     * and accepts a new capture session, clearing any retained prior stop outcome
     * and superseding unacknowledged stops from previous generations.
     */
    fun onServiceCaptureAccepted(): Long {
        var superseded: CompletableDeferred<CaptureStopOutcome>? = null
        val gen = synchronized(lock) {
            val nextGen = ++captureGeneration
            unconsumedOutcome = null
            if (pendingDeferred != null && !pendingAcknowledged) {
                superseded = pendingDeferred
                pendingDeferred = null
            }
            nextGen
        }
        superseded?.complete(CaptureStopOutcome.RECORDING_ACTIVE)
        return gen
    }

    /**
     * Register a pending stop **before** `context.startService(stopIntent)` so a
     * barrier caller racing intent delivery observes the deferred, while
     * duplicate `stop()` taps coalesce onto the in-flight operation (`shouldDispatch = false`).
     */
    fun beginStop(): StopRegistration {
        var expiredDeferred: CompletableDeferred<CaptureStopOutcome>? = null
        val registration = synchronized(lock) {
            expiredDeferred = expireUnacknowledgedLocked()
            val existing = pendingDeferred
            if (existing != null && !existing.isCompleted && pendingGeneration == captureGeneration) {
                StopRegistration(token = pendingToken, shouldDispatch = false)
            } else {
                val token = ++currentToken
                pendingToken = token
                pendingGeneration = captureGeneration
                pendingRegisteredAtMs = clock()
                pendingAcknowledged = false
                pendingDeferred = CompletableDeferred()
                unconsumedOutcome = null
                StopRegistration(token = token, shouldDispatch = true)
            }
        }
        expiredDeferred?.complete(CaptureStopOutcome.DISPATCH_FAILED)
        return registration
    }

    /**
     * Authorize and acknowledge an `ACTION_STOP` intent delivered to `HrCaptureService`
     * whose active session owns [serviceCaptureGeneration] (or `null` when the
     * service has no active capture).
     */
    fun claimServiceStop(
        stopToken: Long?,
        serviceCaptureGeneration: Long? = null,
    ): Long? {
        var expiredDeferred: CompletableDeferred<CaptureStopOutcome>? = null
        val claimed = synchronized(lock) {
            expiredDeferred = expireUnacknowledgedLocked()
            val targetGen = serviceCaptureGeneration ?: captureGeneration
            if (stopToken == null) {
                if (pendingDeferred != null && pendingGeneration == targetGen) {
                    pendingAcknowledged = true
                    pendingToken
                } else {
                    val token = ++currentToken
                    pendingToken = token
                    pendingGeneration = targetGen
                    pendingRegisteredAtMs = clock()
                    pendingAcknowledged = true
                    pendingDeferred = CompletableDeferred()
                    token
                }
            } else if (
                pendingDeferred != null &&
                pendingToken == stopToken &&
                pendingGeneration == targetGen
            ) {
                pendingAcknowledged = true
                stopToken
            } else {
                null
            }
        }
        expiredDeferred?.complete(CaptureStopOutcome.DISPATCH_FAILED)
        return claimed
    }

    /** Complete the stop registered at [token] when `startService` failed or returned null. */
    fun completeDispatchFailed(token: Long) {
        completeToken(token = token, outcome = CaptureStopOutcome.DISPATCH_FAILED)
    }

    /** Complete the stop authorized for [token] from `HrCaptureService` teardown. */
    fun completeFromService(outcome: CaptureStopOutcome, token: Long?) {
        if (token == null) return
        completeToken(token = token, outcome = outcome)
    }

    /**
     * Complete emergency `Service.onDestroy()` teardown strictly for the stop or
     * capture generation owned by the destroyed service instance — never for a
     * newer stop registered against a subsequent capture generation.
     */
    fun completeServiceDestroyed(ownedStopToken: Long?, ownedCaptureGeneration: Long?) {
        val deferred = synchronized(lock) {
            val matchesOwnedStop = ownedStopToken != null && pendingToken == ownedStopToken
            val matchesOwnedGen = ownedCaptureGeneration != null && pendingGeneration == ownedCaptureGeneration
            if (pendingDeferred != null && (matchesOwnedStop || matchesOwnedGen)) {
                unconsumedOutcome = RetainedOutcome(
                    token = pendingToken,
                    generation = pendingGeneration,
                    outcome = CaptureStopOutcome.LEFT_OPEN,
                )
                pendingDeferred.also { pendingDeferred = null }
            } else {
                null
            }
        }
        deferred?.complete(CaptureStopOutcome.LEFT_OPEN)
    }

    /**
     * Complete with [outcome] only when no capture is currently running (e.g.,
     * a stop intent arrived when the service was already idle).
     */
    fun completeIfNotRunning(outcome: CaptureStopOutcome, token: Long?) {
        if (captureState.value.isRunning) return
        completeFromService(outcome = outcome, token = token)
    }

    suspend fun awaitPendingStop(): CaptureStopOutcome {
        var expiredDeferred: CompletableDeferred<CaptureStopOutcome>? = null
        var activeSnapshot: PendingWaitSnapshot? = null
        var immediateOutcome: CaptureStopOutcome? = null

        synchronized(lock) {
            expiredDeferred = expireUnacknowledgedLocked()
            val deferred = pendingDeferred
            if (deferred != null) {
                val remainingAckMs = if (pendingAcknowledged) {
                    null
                } else {
                    (unacknowledgedTimeoutMs - (clock() - pendingRegisteredAtMs)).coerceAtLeast(1L)
                }
                activeSnapshot = PendingWaitSnapshot(
                    token = pendingToken,
                    deferred = deferred,
                    remainingAckMs = remainingAckMs,
                )
            } else {
                val retained = unconsumedOutcome
                if (retained != null && retained.generation == captureGeneration) {
                    unconsumedOutcome = null
                    immediateOutcome = if (!captureState.value.isRunning || retained.outcome == CaptureStopOutcome.DISPATCH_FAILED) {
                        retained.outcome
                    } else {
                        CaptureStopOutcome.RECORDING_ACTIVE
                    }
                } else {
                    unconsumedOutcome = null
                    immediateOutcome = if (captureState.value.isRunning) {
                        CaptureStopOutcome.RECORDING_ACTIVE
                    } else {
                        CaptureStopOutcome.IDLE
                    }
                }
            }
        }

        expiredDeferred?.complete(CaptureStopOutcome.DISPATCH_FAILED)
        immediateOutcome?.let { return it }

        val snapshot = activeSnapshot!!
        val ackBudgetMs = snapshot.remainingAckMs
        if (ackBudgetMs != null) {
            val withinAck = withTimeoutOrNull(ackBudgetMs) { snapshot.deferred.await() }
            if (withinAck != null) {
                consumeRetainedOutcome(snapshot.token)
                return withinAck
            }

            val timedOutUnacked = synchronized(lock) {
                if (pendingToken == snapshot.token && !pendingAcknowledged && pendingDeferred === snapshot.deferred) {
                    pendingDeferred = null
                    unconsumedOutcome = RetainedOutcome(
                        token = snapshot.token,
                        generation = pendingGeneration,
                        outcome = CaptureStopOutcome.DISPATCH_FAILED,
                    )
                    snapshot.deferred
                } else {
                    null
                }
            }
            if (timedOutUnacked != null) {
                timedOutUnacked.complete(CaptureStopOutcome.DISPATCH_FAILED)
                consumeRetainedOutcome(snapshot.token)
                return CaptureStopOutcome.DISPATCH_FAILED
            }
        }

        val outcome = snapshot.deferred.await()
        consumeRetainedOutcome(snapshot.token)
        return outcome
    }

    private fun consumeRetainedOutcome(token: Long) {
        synchronized(lock) {
            if (unconsumedOutcome?.token == token) {
                unconsumedOutcome = null
            }
        }
    }

    private fun completeToken(token: Long, outcome: CaptureStopOutcome) {
        val deferred = synchronized(lock) {
            if (pendingDeferred != null && pendingToken == token) {
                unconsumedOutcome = RetainedOutcome(
                    token = token,
                    generation = pendingGeneration,
                    outcome = outcome,
                )
                pendingDeferred.also { pendingDeferred = null }
            } else {
                null
            }
        }
        deferred?.complete(outcome)
    }

    private fun expireUnacknowledgedLocked(): CompletableDeferred<CaptureStopOutcome>? {
        val deferred = pendingDeferred ?: return null
        if (deferred.isCompleted || pendingAcknowledged) return null
        if (clock() - pendingRegisteredAtMs < unacknowledgedTimeoutMs) return null
        pendingDeferred = null
        unconsumedOutcome = RetainedOutcome(
            token = pendingToken,
            generation = pendingGeneration,
            outcome = CaptureStopOutcome.DISPATCH_FAILED,
        )
        return deferred
    }

    private data class PendingWaitSnapshot(
        val token: Long,
        val deferred: CompletableDeferred<CaptureStopOutcome>,
        val remainingAckMs: Long?,
    )

    companion object {
        const val DEFAULT_UNACKNOWLEDGED_TIMEOUT_MS = 5_000L
    }
}
