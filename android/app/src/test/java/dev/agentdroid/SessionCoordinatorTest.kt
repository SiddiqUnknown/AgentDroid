package dev.agentdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic JVM unit tests executing production `SessionLoopCoordinator` logic
 * across all 6 required R3 P1-3 scenarios:
 * 1. Out-of-order geometry events (stale geometryReady=false does not stop recovered session)
 * 2. Rotation / geometry change during HTTP in-flight (discards stale HTTP result & cleans card)
 * 3. Rotation / geometry change during WaitingConfirm (invalidates card/timer, schedules exactly 1 new step)
 * 4. Visibility lost -> recovered (bounded timer armed, cancelled on recovery, single step resumed)
 * 5. Local HUD handoff failure -> local Retry button (does NOT call Rust resume(), recovers cleanly)
 * 6. Stop (cancels timers/cards, prevents any further work or duplicate schedules)
 */
class SessionCoordinatorTest {

    private class FakeTimer(val delayMs: Long, val task: () -> Unit) : SessionLoopCoordinator.Cancellable {
        var cancelled: Boolean = false
        var fired: Boolean = false

        override fun cancel() {
            cancelled = true
        }

        fun fireIfActive() {
            if (!cancelled && !fired) {
                fired = true
                task()
            }
        }
    }

    private class TestPort : SessionLoopCoordinator.Port {
        val workerQueue = ArrayDeque<() -> Unit>()
        val timers = mutableListOf<FakeTimer>()
        val hudUpdates = CopyOnWriteArrayList<Triple<String, Boolean, String>>()
        val confirmShown = CopyOnWriteArrayList<String>()
        val confirmResolved = CopyOnWriteArrayList<Triple<String, Boolean, Boolean>>()
        val hideConfirmCalls = AtomicInteger(0)
        val resumeCoreCalls = AtomicInteger(0)
        val geometryNotifyCalls = AtomicInteger(0)
        val stepCalls = AtomicInteger(0)
        val terminalStops = CopyOnWriteArrayList<String>()

        var consentGranted: Boolean = true
        var durationExceeded: Boolean = false
        var liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        var coreStateOnGeometry = SessionLoopCoordinator.CoreState.LISTENING
        var showConfirmSucceeds: Boolean = true
        var resumeCoreSucceeds: Boolean = true
        var nextStepHandler: () -> SessionLoopCoordinator.StepResult = {
            SessionLoopCoordinator.StepResult.ActionCompletedContinue
        }
        var resolveHandler: (String, Boolean, Boolean) -> SessionLoopCoordinator.ResolveResult = { _, approved, exp ->
            if (approved) SessionLoopCoordinator.ResolveResult.ApprovedAndCompleted
            else SessionLoopCoordinator.ResolveResult.Denied(exp)
        }

        override fun submitWorker(task: () -> Unit): Boolean {
            workerQueue.addLast(task)
            return true
        }

        override fun scheduleTimer(delayMs: Long, task: () -> Unit): SessionLoopCoordinator.Cancellable {
            val t = FakeTimer(delayMs, task)
            timers.add(t)
            return t
        }

        override fun isConsentGranted(): Boolean = consentGranted
        override fun isSessionDurationExceeded(): Boolean = durationExceeded
        override fun readLiveGeometry(): SessionLoopCoordinator.LiveGeometry = liveGeometry

        override fun notifyCoreGeometryChanged(reason: String): SessionLoopCoordinator.CoreState {
            geometryNotifyCalls.incrementAndGet()
            return coreStateOnGeometry
        }

        override fun runSingleStep(): SessionLoopCoordinator.StepResult {
            stepCalls.incrementAndGet()
            return nextStepHandler()
        }

        override fun showConfirmationCardSync(confirmId: String, summary: String, reason: String): Boolean {
            confirmShown.add(confirmId)
            return showConfirmSucceeds
        }

        override fun hideConfirmationCard() {
            hideConfirmCalls.incrementAndGet()
        }

        override fun resolveConfirmation(
            confirmId: String,
            approved: Boolean,
            expiredByTimer: Boolean,
        ): SessionLoopCoordinator.ResolveResult {
            confirmResolved.add(Triple(confirmId, approved, expiredByTimer))
            return resolveHandler(confirmId, approved, expiredByTimer)
        }

        override fun resumeCore(): Boolean {
            resumeCoreCalls.incrementAndGet()
            return resumeCoreSucceeds
        }

        override fun updateHud(status: String, showActionButton: Boolean, actionButtonLabel: String) {
            hudUpdates.add(Triple(status, showActionButton, actionButtonLabel))
        }

        override fun updateNotification(text: String) = Unit
        override fun emitStatus(status: String) = Unit
        override fun onTerminalStop(reason: String) {
            terminalStops.add(reason)
        }

        fun drainWorker() {
            while (workerQueue.isNotEmpty()) {
                workerQueue.removeFirst().invoke()
            }
        }

        fun activeTimers(): List<FakeTimer> = timers.filter { !it.cancelled && !it.fired }
    }

    // 1. Out-of-order geometry events: stale unverified event followed by recovered live geometry
    @Test
    fun scenario1_outOfOrderGeometryEventsDoNotStopAlreadyRecoveredSession() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        // Two rapid geometry events arrive before worker drains:
        // first was unverified (e.g. mid-rotation), second recovered live geometry to verified=true.
        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        coord.onGeometryOrVisibilityChanged("stale-unverified-mid-rotation")
        coord.onGeometryOrVisibilityChanged("recovered-verified-display")

        port.drainWorker()

        assertFalse("Session MUST NOT stop when latest live geometry is verified", coord.isStopped())
        assertEquals(0, port.terminalStops.size)
        // Only the latest geometry event notifies Rust and schedules AT MOST ONE step timer.
        assertEquals(1, port.geometryNotifyCalls.get())
        assertEquals(1, port.activeTimers().size)
    }

    // 2. Rotation during HTTP in-flight: stale NeedsConfirmation discarded and cleaned up
    @Test
    fun scenario2_rotationDuringHttpInFlightDiscardsStaleConfirmAndCleansCard() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        port.nextStepHandler = {
            // While HTTP step is in-flight, a display rotation event arrives!
            coord.onGeometryOrVisibilityChanged("rotated-during-http")
            SessionLoopCoordinator.StepResult.NeedsConfirmation(
                confirmId = "stale-confirm-1",
                summary = "Delete item",
                reason = "Risky",
            )
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertFalse(coord.isStopped())
        assertFalse("Stale HTTP NeedsConfirmation MUST NOT leave coordinator in waitingForConfirm", coord.waitingForConfirm)
        assertEquals("Stale confirm card MUST NOT be displayed", 0, port.confirmShown.size)
        assertTrue(
            "Stale confirm token returned by in-flight HTTP must be denied/cleaned up",
            port.confirmResolved.any { it.first == "stale-confirm-1" && !it.second },
        )
        assertEquals("Exactly one recovery step timer should be scheduled", 1, port.activeTimers().size)
    }

    // 3. Rotation during WaitingConfirm: invalidates card/timer, rejects stale approve, schedules 1 step
    @Test
    fun scenario3_rotationDuringWaitingConfirmInvalidatesCardAndSchedulesExactlyOneStep() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        port.nextStepHandler = {
            SessionLoopCoordinator.StepResult.NeedsConfirmation(
                confirmId = "confirm-rot-1",
                summary = "Send message",
                reason = "Risky send",
            )
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()
        assertTrue(coord.waitingForConfirm)
        assertEquals(listOf("confirm-rot-1"), port.confirmShown)
        assertEquals(1, port.activeTimers().size) // Confirm TTL timer

        // Display rotates cleanly while WaitingConfirm
        coord.onGeometryOrVisibilityChanged("rotation-90")
        port.drainWorker()

        assertFalse(coord.waitingForConfirm)
        assertTrue(port.hideConfirmCalls.get() >= 1)
        // Late user tap on stale confirmation MUST be ignored without calling resolve!
        coord.onConfirmationDecision("confirm-rot-1", approved = true)
        port.drainWorker()
        assertEquals(0, port.confirmResolved.size)

        // Exactly ONE new step timer active (confirm TTL timer was cancelled).
        assertEquals(1, port.activeTimers().size)
        assertEquals(250L, port.activeTimers()[0].delayMs)
    }

    // 4. Visibility lost -> recovered: bounded timer armed, cancelled on recovery, single step resumed
    @Test
    fun scenario4_visibilityLostThenRecoveredArmsTimerThenResumesSingleStep() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port, visibilityRecoveryTimeoutMs = 10_000L)

        // Visibility becomes false
        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = false, geometryVerified = false)
        coord.onGeometryOrVisibilityChanged("occluded")
        port.drainWorker()

        assertTrue(coord.waitingForVisibility)
        assertFalse(coord.isStopped())
        assertEquals(1, port.activeTimers().size)
        assertEquals(10_000L, port.activeTimers()[0].delayMs)

        // Visibility returns and geometry is re-verified
        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        coord.onGeometryOrVisibilityChanged("visibility-restored")
        port.drainWorker()

        assertFalse(coord.waitingForVisibility)
        assertFalse(coord.isStopped())
        assertEquals("Only the single recovery step timer should remain active", 1, port.activeTimers().size)
        assertEquals(250L, port.activeTimers()[0].delayMs)
    }

    // 5. Local HUD handoff failure -> local Retry button (NEVER calls Rust resume())
    @Test
    fun scenario5_localHudHandoffFailureUsesLocalRetryWithoutCallingRustResume() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        var first = true
        port.nextStepHandler = {
            if (first) {
                first = false
                SessionLoopCoordinator.StepResult.LocalHudHandoffFailed("HUD hide timed out")
            } else {
                SessionLoopCoordinator.StepResult.Done("completed after local retry")
            }
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertEquals(SessionLoopCoordinator.PauseOrigin.LOCAL_HUD_RETRY, coord.pauseOrigin)
        assertFalse(coord.isStopped())
        val lastHud = port.hudUpdates.last()
        assertTrue("Action button must be visible for local retry", lastHud.second)
        assertEquals("Retry", lastHud.third)

        // User taps Retry button -> MUST NOT call Rust session.resume()!
        coord.onHudActionButtonPressed()
        port.drainWorker()
        assertEquals("Local HUD retry MUST NOT call Rust session.resume()", 0, port.resumeCoreCalls.get())
        assertEquals(SessionLoopCoordinator.PauseOrigin.NONE, coord.pauseOrigin)
        assertEquals(1, port.activeTimers().size)

        // Fire the single scheduled retry timer -> completes cleanly!
        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertEquals(2, port.stepCalls.get())
        assertTrue(coord.isStopped())
        assertTrue(port.terminalStops.last().contains("completed after local retry"))
    }

    // 6. Stop + no duplicate schedules under concurrent triggers
    @Test
    fun scenario6_stopAndSingleScheduleSlotPreventDuplicateLoops() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        // Attempt to start twice before timer fires -> strictly ONE schedule timer created!
        coord.startInitialLoop(delayMs = 300L)
        coord.startInitialLoop(delayMs = 300L)
        port.drainWorker()
        assertEquals("Single-owner schedule slot must allow at most 1 active timer", 1, port.activeTimers().size)

        // Fire step 1 (ActionCompletedContinue schedules step 2 with 400ms timer).
        val t1 = port.activeTimers()[0]
        t1.fireIfActive()
        port.drainWorker()
        assertEquals(1, port.stepCalls.get())
        assertEquals(1, port.activeTimers().size)
        assertEquals(400L, port.activeTimers()[0].delayMs)

        // Emergency Stop cancels active timer and ignores any further events/clicks.
        val t2 = port.activeTimers()[0]
        coord.requestStop("User tapped Stop")
        assertTrue(coord.isStopped())
        assertTrue("Pending step timer must be cancelled on Stop", t2.cancelled)
        assertEquals(0, port.activeTimers().size)

        // Late timer fire or late geometry/resume callbacks after Stop execute ZERO steps.
        t2.fireIfActive()
        coord.onGeometryOrVisibilityChanged("late-rotation")
        coord.onHudActionButtonPressed()
        port.drainWorker()
        assertEquals(1, port.stepCalls.get())
        assertEquals(1, port.terminalStops.size)
    }
}
