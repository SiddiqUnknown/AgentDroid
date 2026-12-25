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
 * across all 8 scenarios (6 original R3 + 2 new pre-side-effect generation gate scenarios).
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
        val sideEffectsExecuted = CopyOnWriteArrayList<Pair<String, Long>>()
        val hideConfirmCalls = AtomicInteger(0)
        val resumeCoreCalls = AtomicInteger(0)
        val geometryNotifyCalls = AtomicInteger(0)
        val stepCalls = AtomicInteger(0)
        val terminalStops = CopyOnWriteArrayList<String>()
        val pauseDiags = CopyOnWriteArrayList<LocalDiagnostic>()
        val endDiags = CopyOnWriteArrayList<LocalDiagnostic>()
        val phaseChanges = CopyOnWriteArrayList<Pair<SessionUiPhase, String>>()
        val doneSummaries = CopyOnWriteArrayList<String>()
        val confirmRiskCategories = CopyOnWriteArrayList<String>()

        var consentGranted: Boolean = true
        var durationExceeded: Boolean = false
        var liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        var coreStateOnGeometry = SessionLoopCoordinator.CoreState.LISTENING
        var showConfirmSucceeds: Boolean = true
        var resumeCoreSucceeds: Boolean = true
        var nextStepHandler: () -> SessionLoopCoordinator.StepResult = {
            SessionLoopCoordinator.StepResult.ReadyToExecute("act-1", "payload")
        }
        var executeHandler: (String, Any?, Long) -> SessionLoopCoordinator.ExecutionResult = { id, _, seq ->
            sideEffectsExecuted.add(id to seq)
            SessionLoopCoordinator.ExecutionResult.CompletedContinue
        }
        var resolveHandler: (String, Boolean, Boolean) -> SessionLoopCoordinator.ResolveResult = { id, approved, exp ->
            if (approved) SessionLoopCoordinator.ResolveResult.ApprovedReadyToExecute(id, "approved-payload")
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

        override fun executeAndReportAction(
            actionId: String,
            payload: Any?,
            expectedGeomSeq: Long,
        ): SessionLoopCoordinator.ExecutionResult = executeHandler(actionId, payload, expectedGeomSeq)

        override fun showConfirmationCardSync(confirmId: String, summary: String, reason: String): Boolean {
            confirmShown.add(confirmId)
            return showConfirmSucceeds
        }

        override fun showConfirmationCardSync(
            confirmId: String,
            summary: String,
            reason: String,
            riskCategory: String,
        ): Boolean {
            confirmRiskCategories.add(riskCategory)
            return showConfirmationCardSync(confirmId, summary, reason)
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

        override fun recordPauseDiagnostic(diagnostic: LocalDiagnostic) {
            pauseDiags.add(diagnostic)
        }

        override fun recordEndDiagnostic(diagnostic: LocalDiagnostic) {
            endDiags.add(diagnostic)
        }

        override fun onSessionPhaseChanged(phase: SessionUiPhase, statusText: String) {
            phaseChanges.add(phase to statusText)
        }

        override fun onSessionDoneSummary(summary: String) {
            doneSummaries.add(summary)
        }

        fun drainWorker() {
            while (workerQueue.isNotEmpty()) {
                workerQueue.removeFirst().invoke()
            }
        }

        fun activeTimers(): List<FakeTimer> = timers.filter { !it.cancelled && !it.fired }
    }

    @Test
    fun scenario1_outOfOrderGeometryEventsDoNotStopAlreadyRecoveredSession() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        coord.onGeometryOrVisibilityChanged("stale-unverified-mid-rotation")
        coord.onGeometryOrVisibilityChanged("recovered-verified-display")

        port.drainWorker()

        assertFalse("Session MUST NOT stop when latest live geometry is verified", coord.isStopped())
        assertEquals(0, port.terminalStops.size)
        assertEquals(1, port.geometryNotifyCalls.get())
        assertEquals(1, port.activeTimers().size)
    }

    @Test
    fun scenario2_rotationDuringHttpInFlightDiscardsStaleConfirmAndCleansCard() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        port.nextStepHandler = {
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
        assertFalse(coord.waitingForConfirm)
        assertEquals(0, port.confirmShown.size)
        assertTrue(port.confirmResolved.any { it.first == "stale-confirm-1" && !it.second })
        assertEquals(1, port.activeTimers().size)
        assertEquals(0, port.sideEffectsExecuted.size)
    }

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
        assertEquals(1, port.activeTimers().size)

        coord.onGeometryOrVisibilityChanged("rotation-90")
        port.drainWorker()

        assertFalse(coord.waitingForConfirm)
        assertTrue(port.hideConfirmCalls.get() >= 1)
        coord.onConfirmationDecision("confirm-rot-1", approved = true)
        port.drainWorker()
        assertEquals(0, port.confirmResolved.size)
        assertEquals(0, port.sideEffectsExecuted.size)

        assertEquals(1, port.activeTimers().size)
        assertEquals(250L, port.activeTimers()[0].delayMs)
    }

    @Test
    fun scenario4_visibilityLostThenRecoveredArmsTimerThenResumesSingleStep() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port, visibilityRecoveryTimeoutMs = 10_000L)

        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = false, geometryVerified = false)
        coord.onGeometryOrVisibilityChanged("occluded")
        port.drainWorker()

        assertTrue(coord.waitingForVisibility)
        assertFalse(coord.isStopped())
        assertEquals(1, port.activeTimers().size)
        assertEquals(10_000L, port.activeTimers()[0].delayMs)

        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        coord.onGeometryOrVisibilityChanged("visibility-restored")
        port.drainWorker()

        assertFalse(coord.waitingForVisibility)
        assertFalse(coord.isStopped())
        assertEquals(1, port.activeTimers().size)
        assertEquals(250L, port.activeTimers()[0].delayMs)
    }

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
        assertTrue(lastHud.second)
        assertEquals("Retry", lastHud.third)

        coord.onHudActionButtonPressed()
        port.drainWorker()
        assertEquals(0, port.resumeCoreCalls.get())
        assertEquals(SessionLoopCoordinator.PauseOrigin.NONE, coord.pauseOrigin)
        assertEquals(1, port.activeTimers().size)

        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertEquals(2, port.stepCalls.get())
        assertTrue(coord.isStopped())
        assertTrue(port.terminalStops.last().startsWith("STOP:DONE"))
        assertEquals(DiagCode.DONE, coord.lastEndDiagnostic?.code)
    }

    @Test
    fun scenario6_stopAndSingleScheduleSlotPreventDuplicateLoops() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        coord.startInitialLoop(delayMs = 300L)
        coord.startInitialLoop(delayMs = 300L)
        port.drainWorker()
        assertEquals(1, port.activeTimers().size)

        val t1 = port.activeTimers()[0]
        t1.fireIfActive()
        port.drainWorker()
        assertEquals(1, port.stepCalls.get())
        assertEquals(1, port.sideEffectsExecuted.size)
        assertEquals(1, port.activeTimers().size)
        assertEquals(400L, port.activeTimers()[0].delayMs)

        val t2 = port.activeTimers()[0]
        coord.requestStop("User tapped Stop")
        assertTrue(coord.isStopped())
        assertTrue(t2.cancelled)
        assertEquals(0, port.activeTimers().size)

        t2.fireIfActive()
        coord.onGeometryOrVisibilityChanged("late-rotation")
        coord.onHudActionButtonPressed()
        port.drainWorker()
        assertEquals(1, port.stepCalls.get())
        assertEquals(1, port.sideEffectsExecuted.size)
        assertEquals(1, port.terminalStops.size)
    }

    @Test
    fun scenario7_generationChangeBeforeSideEffectOnNormalActionBlocksExecution() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        port.nextStepHandler = {
            // Simulate rotation/visibility event arriving right as runSingleStep returns ReadyToExecute.
            coord.onGeometryOrVisibilityChanged("rotated-before-dispatch")
            SessionLoopCoordinator.StepResult.ReadyToExecute("act-stale-normal", "payload")
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertFalse(coord.isStopped())
        assertEquals(
            "Normal action MUST execute ZERO side effects when generation changed before dispatch",
            0,
            port.sideEffectsExecuted.size,
        )
        assertEquals(1, port.geometryNotifyCalls.get())
        assertEquals(1, port.activeTimers().size)
    }

    @Test
    fun scenario8_generationChangeAndStaleCallbackPostConfirmBlockSideEffects() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)

        port.nextStepHandler = {
            SessionLoopCoordinator.StepResult.NeedsConfirmation(
                confirmId = "cfm-live-1",
                summary = "Delete Fixture Item",
                reason = "Risky",
            )
        }
        port.resolveHandler = { id, approved, exp ->
            // Simulate rotation/visibility changing while Rust resolve() is running!
            coord.onGeometryOrVisibilityChanged("rotated-during-resolve")
            if (approved) SessionLoopCoordinator.ResolveResult.ApprovedReadyToExecute(id, "payload")
            else SessionLoopCoordinator.ResolveResult.Denied(exp)
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()
        assertTrue(coord.waitingForConfirm)

        // Wrong/stale confirmId MUST be rejected before resolveConfirmation() is even invoked.
        coord.onConfirmationDecision("cfm-old-wrong", approved = true)
        port.drainWorker()
        assertEquals(0, port.confirmResolved.size)
        assertEquals(0, port.sideEffectsExecuted.size)

        // Matching confirmId hits rotation during resolve -> ZERO side effects executed!
        coord.onConfirmationDecision("cfm-live-1", approved = true)
        port.drainWorker()
        assertEquals(1, port.confirmResolved.size)
        assertEquals(
            "Approved confirmation MUST execute ZERO side effects when generation changed during resolve",
            0,
            port.sideEffectsExecuted.size,
        )
        assertEquals(1, port.geometryNotifyCalls.get())
        assertEquals(1, port.activeTimers().size)
    }

    @Test
    fun scenario9_transientFocusRetryRecoversToFixtureActionWithoutRepeatingActionOrStaleFrame() {
        val port = TestPort()
        var now = 1_000L
        val coord = SessionLoopCoordinator(
            port,
            maxFocusTransitionRetries = 4,
            focusTransitionRetryDelayMs = 200L,
            maxFocusTransitionWindowMs = 2_000L,
            clockMs = { now },
        )
        val seq = AtomicInteger(0)
        port.nextStepHandler = {
            when (seq.incrementAndGet()) {
                1 -> SessionLoopCoordinator.StepResult.TransientFocusRetry(
                    LocalDiagnostic(DiagPhase.PRE, DiagCode.PKG_SELF),
                )
                2 -> SessionLoopCoordinator.StepResult.TransientFocusRetry(
                    LocalDiagnostic(DiagPhase.PRE, DiagCode.WIN_ZERO_APP),
                )
                3 -> SessionLoopCoordinator.StepResult.ReadyToExecute("tap-open-profile", "profile")
                else -> SessionLoopCoordinator.StepResult.Done("ok")
            }
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()
        assertEquals(1, port.stepCalls.get())
        assertEquals(0, port.sideEffectsExecuted.size)
        assertEquals(1, port.activeTimers().size)

        now += 200L
        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertEquals(2, port.stepCalls.get())
        assertEquals(0, port.sideEffectsExecuted.size)

        now += 200L
        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertEquals(3, port.stepCalls.get())
        assertEquals(1, port.sideEffectsExecuted.size)
        assertEquals("tap-open-profile", port.sideEffectsExecuted[0].first)

        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertTrue(coord.isStopped())
        assertEquals(1, port.sideEffectsExecuted.size)
        assertEquals(0, port.resumeCoreCalls.get())
        assertEquals(DiagCode.DONE, coord.lastEndDiagnostic?.code)
    }

    @Test
    fun scenario10_transientFocusRetryExhaustedFailsClosedToLocalRetryWithoutRustResume() {
        val port = TestPort()
        var now = 0L
        val coord = SessionLoopCoordinator(
            port,
            maxFocusTransitionRetries = 2,
            focusTransitionRetryDelayMs = 200L,
            maxFocusTransitionWindowMs = 2_000L,
            clockMs = { now },
        )
        port.nextStepHandler = {
            SessionLoopCoordinator.StepResult.TransientFocusRetry(
                LocalDiagnostic(DiagPhase.PRE, DiagCode.WIN_ZERO_APP),
            )
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker() // retry 1
        now += 200L
        port.activeTimers()[0].fireIfActive()
        port.drainWorker() // retry 2
        now += 200L
        port.activeTimers()[0].fireIfActive()
        port.drainWorker() // exhausted -> pause locally

        assertEquals(3, port.stepCalls.get())
        assertEquals(SessionLoopCoordinator.PauseOrigin.LOCAL_OBSERVATION_PAUSED, coord.pauseOrigin)
        assertEquals(DiagCode.WIN_ZERO_APP, coord.lastPauseDiagnostic?.code)
        assertEquals("Retry", port.hudUpdates.last().third)
        assertTrue(port.hudUpdates.last().second)
        assertEquals(0, port.sideEffectsExecuted.size)

        coord.onHudActionButtonPressed()
        port.drainWorker()
        assertEquals(0, port.resumeCoreCalls.get())
    }

    @Test
    fun scenario11_protectedWindowNeverRetriedAndFailsClosedImmediately() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port, maxFocusTransitionRetries = 5)
        port.nextStepHandler = {
            SessionLoopCoordinator.StepResult.TransientFocusRetry(
                LocalDiagnostic(DiagPhase.POST, DiagCode.PROT_CRED),
            )
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertEquals(1, port.stepCalls.get())
        assertEquals(0, port.activeTimers().size)
        assertEquals(SessionLoopCoordinator.PauseOrigin.LOCAL_OBSERVATION_PAUSED, coord.pauseOrigin)
        assertEquals(DiagCode.PROT_CRED, coord.lastPauseDiagnostic?.code)
        assertEquals(0, port.sideEffectsExecuted.size)
    }

    @Test
    fun scenario12_stopDuringFocusRetryTerminatesAndPreservesLastPauseAndEndReason() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port, maxFocusTransitionRetries = 1, focusTransitionRetryDelayMs = 200L)
        val stepSeq = AtomicInteger(0)
        port.nextStepHandler = {
            when (stepSeq.incrementAndGet()) {
                1 -> SessionLoopCoordinator.StepResult.LocalPaused(
                    LocalDiagnostic(DiagPhase.PRE, DiagCode.WIN_EMPTY),
                )
                else -> SessionLoopCoordinator.StepResult.TransientFocusRetry(
                    LocalDiagnostic(DiagPhase.PRE, DiagCode.WIN_ZERO_APP),
                )
            }
        }

        // First trigger a local pause so lastPauseDiagnostic is recorded.
        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()
        assertEquals(DiagCode.WIN_EMPTY, coord.lastPauseDiagnostic?.code)

        // Retry locally into a transient focus-retry timer, then Stop mid-retry.
        coord.onHudActionButtonPressed()
        port.drainWorker()
        assertEquals(1, port.activeTimers().size)
        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertEquals(2, port.stepCalls.get())
        assertEquals(1, port.activeTimers().size)
        val pendingTimer = port.activeTimers()[0]

        coord.requestStop("Stopped via volume key", LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_VOL))
        assertTrue(coord.isStopped())
        assertTrue(pendingTimer.cancelled)
        pendingTimer.fireIfActive()
        port.drainWorker()
        assertEquals(2, port.stepCalls.get())
        assertEquals(DiagCode.WIN_EMPTY, coord.lastPauseDiagnostic?.code)
        assertEquals(DiagCode.USER_STOP_VOL, coord.lastEndDiagnostic?.code)
        assertEquals(1, port.pauseDiags.size)
        assertEquals(1, port.endDiags.size)
    }

    @Test
    fun scenario13_localPauseSecureDarkEmitsExplicitPausedPhase() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)
        port.nextStepHandler = {
            SessionLoopCoordinator.StepResult.LocalPaused(
                LocalDiagnostic(DiagPhase.PRE, DiagCode.PROT_SECURE_DARK),
            )
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertEquals(SessionLoopCoordinator.PauseOrigin.LOCAL_OBSERVATION_PAUSED, coord.pauseOrigin)
        assertFalse(port.phaseChanges.isEmpty())
        assertEquals(SessionUiPhase.PAUSED, port.phaseChanges.last().first)
        assertTrue(port.phaseChanges.last().second.contains("PRE:PROT_SECURE_DARK"))
    }

    @Test
    fun scenario14_postConfirmTransitionsExitWaitingConfirmExplicitlyToActive() {
        // Approved path
        val portApproved = TestPort()
        val coordApproved = SessionLoopCoordinator(portApproved)
        var step = 0
        portApproved.nextStepHandler = {
            step += 1
            if (step == 1) {
                SessionLoopCoordinator.StepResult.NeedsConfirmation(
                    confirmId = "cfm-1",
                    summary = "Tap Hapus",
                    reason = "Matched destructive_action",
                    riskCategory = "destructive_action",
                )
            } else {
                SessionLoopCoordinator.StepResult.SkipUnchanged
            }
        }
        coordApproved.startInitialLoop(delayMs = 0L)
        portApproved.drainWorker()
        assertEquals(listOf("destructive_action"), portApproved.confirmRiskCategories)
        assertEquals(SessionUiPhase.WAITING_CONFIRM, portApproved.phaseChanges.last().first)

        coordApproved.onConfirmationDecision("cfm-1", approved = true)
        portApproved.drainWorker()
        assertEquals(SessionUiPhase.ACTIVE, portApproved.phaseChanges.last().first)
        assertEquals(1, portApproved.sideEffectsExecuted.size)

        // Denied path
        val portDenied = TestPort()
        val coordDenied = SessionLoopCoordinator(portDenied)
        portDenied.nextStepHandler = {
            SessionLoopCoordinator.StepResult.NeedsConfirmation("cfm-2", "Tap Kirim", "send_or_submit", "send_or_submit")
        }
        coordDenied.startInitialLoop(delayMs = 0L)
        portDenied.drainWorker()
        assertEquals(SessionUiPhase.WAITING_CONFIRM, portDenied.phaseChanges.last().first)
        coordDenied.onConfirmationDecision("cfm-2", approved = false)
        portDenied.drainWorker()
        assertEquals(SessionUiPhase.ACTIVE, portDenied.phaseChanges.last().first)

        // RejectedStale path
        val portStale = TestPort()
        val coordStale = SessionLoopCoordinator(portStale)
        portStale.nextStepHandler = {
            SessionLoopCoordinator.StepResult.NeedsConfirmation("cfm-3", "Tap Bayar", "payment_or_purchase", "payment_or_purchase")
        }
        portStale.resolveHandler = { _, _, _ -> SessionLoopCoordinator.ResolveResult.RejectedStale("bounds shifted") }
        coordStale.startInitialLoop(delayMs = 0L)
        portStale.drainWorker()
        coordStale.onConfirmationDecision("cfm-3", approved = true)
        portStale.drainWorker()
        assertEquals(SessionUiPhase.ACTIVE, portStale.phaseChanges.last().first)
    }

    @Test
    fun scenario15_doneSummaryIsPassedVolatilyWithoutLeakingIntoDiagnostics() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port)
        val answer = "Versi Android terdeteksi 14 (data hasil tugas)."
        port.nextStepHandler = { SessionLoopCoordinator.StepResult.Done(answer) }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertTrue(coord.isStopped())
        assertEquals(listOf(answer), port.doneSummaries)
        assertEquals(SessionUiPhase.IDLE, port.phaseChanges.last().first)
        assertEquals(1, port.endDiags.size)
        assertEquals(DiagCode.DONE, port.endDiags.first().code)
        assertFalse(port.endDiags.first().formatSummaryLine().contains(answer))
    }

    @Test
    fun scenario16_failedConfirmationDisplayFailsClosedWithoutEnteringWaitingConfirm() {
        val port = TestPort()
        port.showConfirmSucceeds = false
        val coord = SessionLoopCoordinator(port)
        port.nextStepHandler = {
            SessionLoopCoordinator.StepResult.NeedsConfirmation("cfm-fail", "Tap Hapus", "destructive_action", "destructive_action")
        }

        coord.startInitialLoop(delayMs = 0L)
        port.drainWorker()

        assertTrue(coord.isStopped())
        assertFalse(coord.waitingForConfirm)
        assertEquals(0, port.sideEffectsExecuted.size)
        assertEquals(DiagCode.CONF_HUD_FAIL, port.endDiags.last().code)
        assertEquals(SessionUiPhase.IDLE, port.phaseChanges.last().first)
        assertEquals(listOf(Triple("cfm-fail", false, false)), port.confirmResolved)
    }

    @Test
    fun scenario17_transientUnverifiedGeometryWaitsThenResumesOrTimesOutFailClosed() {
        val port = TestPort()
        val coord = SessionLoopCoordinator(port, visibilityRecoveryTimeoutMs = 10_000L)

        // Mid-rotation: contentVisible=true while geometryVerified=false -> wait, do NOT instant-kill.
        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = false)
        coord.onGeometryOrVisibilityChanged("mid-rotation-resize")
        port.drainWorker()

        assertFalse("Must wait for geometry settle instead of killing immediately", coord.isStopped())
        assertTrue(coord.waitingForVisibility)
        assertEquals(1, port.activeTimers().size)
        assertEquals(10_000L, port.activeTimers()[0].delayMs)

        // Geometry recovers -> cancels timeout and schedules a single next step.
        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = true)
        coord.onGeometryOrVisibilityChanged("rotation-settled")
        port.drainWorker()

        assertFalse(coord.isStopped())
        assertFalse(coord.waitingForVisibility)
        assertEquals(1, port.activeTimers().size)
        assertEquals(250L, port.activeTimers()[0].delayMs)

        // If geometry stays unverified past timeout -> still fails closed.
        port.liveGeometry = SessionLoopCoordinator.LiveGeometry(contentVisible = true, geometryVerified = false)
        coord.onGeometryOrVisibilityChanged("stuck-unverified")
        port.drainWorker()
        assertEquals(1, port.activeTimers().size)
        port.activeTimers()[0].fireIfActive()
        port.drainWorker()
        assertTrue(coord.isStopped())
        assertEquals(1, port.terminalStops.size)
    }

    @Test
    fun scenario18_hudPillPlacementAdaptsBetweenPortraitBottomAndLandscapeTopAndClamps() {
        val portrait = Hud.computePillPlacement(
            safeWidth = 1080,
            safeHeight = 2300,
            topInset = 90,
            bottomInset = 70,
            defaultPillWidthPx = 840,
            pillHeightPx = 156,
            edgePadPx = 24,
            defaultPortraitBottomOffsetPx = 286,
            savedPortraitX = 9999,
            savedPortraitY = 286,
            hasSavedLandscape = false,
            savedLandscapeX = 0,
            savedLandscapeY = 0,
        )
        assertFalse(portrait.isLandscape)
        assertEquals(android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL, portrait.gravity)
        assertEquals(96, portrait.x)
        assertEquals(286, portrait.y)

        // Landscape: switches to TOP, ignores large portrait Y (286/1800), clamps within height.
        val landscapeDefault = Hud.computePillPlacement(
            safeWidth = 2300,
            safeHeight = 1020,
            topInset = 32,
            bottomInset = 0,
            defaultPillWidthPx = 840,
            pillHeightPx = 156,
            edgePadPx = 24,
            defaultPortraitBottomOffsetPx = 286,
            savedPortraitX = 96,
            savedPortraitY = 1800,
            hasSavedLandscape = false,
            savedLandscapeX = 0,
            savedLandscapeY = 0,
        )
        assertTrue(landscapeDefault.isLandscape)
        assertEquals(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, landscapeDefault.gravity)
        assertEquals(0, landscapeDefault.x)
        assertEquals(56, landscapeDefault.y)

        val landscapeClamped = Hud.computePillPlacement(
            safeWidth = 2300,
            safeHeight = 1020,
            topInset = 32,
            bottomInset = 0,
            defaultPillWidthPx = 840,
            pillHeightPx = 156,
            edgePadPx = 24,
            defaultPortraitBottomOffsetPx = 286,
            savedPortraitX = 0,
            savedPortraitY = 1800,
            hasSavedLandscape = true,
            savedLandscapeX = -5000,
            savedLandscapeY = 5000,
        )
        assertTrue(landscapeClamped.isLandscape)
        assertEquals(-706, landscapeClamped.x)
        assertEquals(840, landscapeClamped.y)
    }
}
