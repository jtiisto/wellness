package dev.jtiisto.wellness.hr

import dev.jtiisto.wellness.core.ble.capture.CaptureStopOutcome
import dev.jtiisto.wellness.core.ble.capture.HrCaptureState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PendingCaptureStopRegistryTest {

    @Test
    @DisplayName("advances generation only when service accepts capture so refused/failed duplicate starts never invalidate a queued stop")
    fun stopClaimAuthorizationRefusedDuplicateStartAndOldServiceDestructionIsolation() = runTest {
        var nowMs = 1_000L
        val state = MutableStateFlow(HrCaptureState(isRunning = false))
        val registry = PendingCaptureStopRegistry(
            captureState = state,
            unacknowledgedTimeoutMs = 5_000L,
            clock = { nowMs },
        )

        assertEquals(CaptureStopOutcome.IDLE, registry.awaitPendingStop())

        // Capture A accepted by HrCaptureService:
        val genA = registry.onServiceCaptureAccepted()
        state.value = HrCaptureState(isRunning = true)
        assertEquals(CaptureStopOutcome.RECORDING_ACTIVE, registry.awaitPendingStop())

        // Stop A registered and queued; duplicate stop coalesces (`shouldDispatch = false`).
        val stopA = registry.beginStop()
        assertTrue(stopA.shouldDispatch)
        val duplicateStop = registry.beginStop()
        assertEquals(stopA.token, duplicateStop.token)
        assertFalse(duplicateStop.shouldDispatch)

        // While Stop A is still queued (before service receives it), a failed startForegroundService
        // dispatch OR a duplicate start intent refused by `lifecycle.claimStart()` / `CaptureStartGate`
        // does NOT call `onServiceCaptureAccepted()` -> Stop A remains 100% valid for Capture A!
        assertNull(registry.claimServiceStop(999L, genA))
        assertEquals(stopA.token, registry.claimServiceStop(stopA.token, genA))

        val waiter = async { registry.awaitPendingStop() }
        runCurrent()
        assertFalse(waiter.isCompleted)

        // Acknowledged teardown is NOT prematurely expired at 6s while service is flushing buffer.
        nowMs += 6_000L
        advanceTimeBy(6_000L)
        runCurrent()
        assertFalse(waiter.isCompleted)

        state.value = HrCaptureState(isRunning = false)
        registry.completeFromService(CaptureStopOutcome.CLOSED, token = stopA.token)
        assertEquals(CaptureStopOutcome.CLOSED, waiter.await())

        // Once Capture B IS accepted by HrCaptureService (`genB`), stale `stopA.token` is refused
        // against `genB`, and old service A's `onDestroy(genA)` cannot resolve Capture B's stop!
        val genB = registry.onServiceCaptureAccepted()
        state.value = HrCaptureState(isRunning = true)
        val stopB = registry.beginStop()
        assertTrue(stopB.shouldDispatch)

        assertNull(registry.claimServiceStop(stopA.token, genB), "stale stop token must not tear down accepted Capture B")
        registry.completeServiceDestroyed(ownedStopToken = stopA.token, ownedCaptureGeneration = genA)

        val waiterB = async { registry.awaitPendingStop() }
        runCurrent()
        assertFalse(waiterB.isCompleted, "old service destruction must not prematurely resolve newer stop")

        assertNotNull(registry.claimServiceStop(stopB.token, genB))
        state.value = HrCaptureState(isRunning = false)
        registry.completeServiceDestroyed(ownedStopToken = stopB.token, ownedCaptureGeneration = genB)
        assertEquals(CaptureStopOutcome.LEFT_OPEN, waiterB.await())
    }

    @Test
    @DisplayName("retains LEFT_OPEN or DISPATCH_FAILED across pre-waiter completion AND when an active waiter is cancelled before resumption")
    fun retainsOutcomeWhenNoWaiterOrWhenWaiterCancelledBeforeResumption() = runTest {
        val state = MutableStateFlow(HrCaptureState(isRunning = true))
        val registry = PendingCaptureStopRegistry(
            captureState = state,
            clock = { 1_000L },
        )

        // 1. Pre-waiter synchronous startService failure -> retained for next barrier!
        val gen = registry.onServiceCaptureAccepted()
        val regFail = registry.beginStop()
        registry.completeDispatchFailed(regFail.token)
        assertEquals(CaptureStopOutcome.DISPATCH_FAILED, registry.awaitPendingStop())
        assertEquals(CaptureStopOutcome.RECORDING_ACTIVE, registry.awaitPendingStop())

        // 2. Active waiter cancelled BEFORE resumption when stop completes LEFT_OPEN -> next barrier STILL observes LEFT_OPEN!
        val regLeftOpen = registry.beginStop()
        assertEquals(regLeftOpen.token, registry.claimServiceStop(regLeftOpen.token, gen))

        val cancelledWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
            registry.awaitPendingStop()
        }
        state.value = HrCaptureState(isRunning = false)
        registry.completeFromService(CaptureStopOutcome.LEFT_OPEN, token = regLeftOpen.token)
        cancelledWaiter.cancel()
        cancelledWaiter.join()

        assertEquals(CaptureStopOutcome.LEFT_OPEN, registry.awaitPendingStop())
        assertEquals(CaptureStopOutcome.IDLE, registry.awaitPendingStop())
    }

    @Test
    @DisplayName("expires unacknowledged stop intents to DISPATCH_FAILED and refuses late service claim after expiry")
    fun expiresUnacknowledgedStopIntentAndRefusesLateClaim() = runTest {
        val state = MutableStateFlow(HrCaptureState(isRunning = true))
        val registry = PendingCaptureStopRegistry(
            captureState = state,
            unacknowledgedTimeoutMs = 5_000L,
            clock = { testScheduler.currentTime },
        )

        val gen = registry.onServiceCaptureAccepted()
        val reg = registry.beginStop()
        assertTrue(reg.shouldDispatch)

        val waiter = async { registry.awaitPendingStop() }
        runCurrent()
        assertFalse(waiter.isCompleted)

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(CaptureStopOutcome.DISPATCH_FAILED, waiter.await())

        assertNull(registry.claimServiceStop(reg.token, gen))
        state.value = HrCaptureState(isRunning = false)
        assertEquals(CaptureStopOutcome.IDLE, registry.awaitPendingStop())
    }
}
