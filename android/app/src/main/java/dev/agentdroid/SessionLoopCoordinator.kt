package dev.agentdroid

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic, single-worker session loop coordinator used directly by `SessionService`
 * and exercised in JVM unit tests (`SessionCoordinatorTest`).
 *
 * Guarantees:
 * - Strict separation between local HUD/handoff retry (`PauseOrigin.LOCAL_HUD_RETRY`) and
 *   Rust `AgentState::Paused` (`PauseOrigin.RUST_CORE_PAUSED`) so local HUD failures never
 *   invoke `session.resume()`.
 * - All UI/card/timer/state transitions serialized on a single worker thread.
 * - Planning/confirmation resolution is strictly separated from side-effect dispatch so
 *   `geometryEventSeq` and `stopped` are ALWAYS checked immediately before ANY side effect runs
 *   on both normal actions and post-Confirm paths.
 * - Monotonic geometry event generation + live geometry inspection so out-of-order
 *   `geometryReady=false` callbacks cannot stop an already-recovered session.
 * - Single-owner schedule token (`activeScheduleToken`) preventing double-release and
 *   duplicate scheduled loops.
 */
class SessionLoopCoordinator(
    private val port: Port,
    private val confirmTtlMs: Long = 30_000L,
    private val visibilityRecoveryTimeoutMs: Long = 10_000L,
    private val maxEmptyFrameRetries: Int = 20,
    private val maxFocusTransitionRetries: Int = 6,
    private val focusTransitionRetryDelayMs: Long = 250L,
    private val maxFocusTransitionWindowMs: Long = 2_500L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    enum class PauseOrigin {
        NONE,
        LOCAL_HUD_RETRY,
        LOCAL_OBSERVATION_PAUSED,
        RUST_CORE_PAUSED,
    }

    enum class CoreState {
        LISTENING,
        PAUSED,
        WAITING_CONFIRM,
        STOPPED,
    }

    data class LiveGeometry(
        val contentVisible: Boolean,
        val geometryVerified: Boolean,
    )

    interface Cancellable {
        fun cancel()
    }

    sealed class StepResult {
        data class ReadyToExecute(val actionId: String, val payload: Any?) : StepResult()
        object SkipUnchanged : StepResult()
        object NoFrameYet : StepResult()
        data class LocalHudHandoffFailed(val reason: String) : StepResult()
        data class TransientFocusRetry(val diagnostic: LocalDiagnostic) : StepResult()
        data class LocalPaused(val diagnostic: LocalDiagnostic) : StepResult()
        data class NeedsConfirmation(
            val confirmId: String,
            val summary: String,
            val reason: String,
            val riskCategory: String = "",
        ) : StepResult()
        data class PausedByCore(
            val reason: String,
            val diagnostic: LocalDiagnostic? = null,
        ) : StepResult()
        data class Done(
            val summary: String,
            val diagnostic: LocalDiagnostic? = null,
        ) : StepResult()
        object Stopped : StepResult()
        data class RetryableStepError(val message: String, val delayMs: Long) : StepResult()
        data class FatalError(
            val message: String,
            val diagnostic: LocalDiagnostic? = null,
        ) : StepResult()
    }

    sealed class ResolveResult {
        data class ApprovedReadyToExecute(val actionId: String, val payload: Any?) : ResolveResult()
        data class Denied(val expiredByTimer: Boolean) : ResolveResult()
        data class RejectedStale(val reason: String) : ResolveResult()
        data class FatalError(val message: String) : ResolveResult()
    }

    sealed class ExecutionResult {
        object CompletedContinue : ExecutionResult()
        object AbortedStale : ExecutionResult()
        data class FatalError(
            val message: String,
            val diagnostic: LocalDiagnostic? = null,
        ) : ExecutionResult()
    }

    interface Port {
        fun submitWorker(task: () -> Unit): Boolean
        fun scheduleTimer(delayMs: Long, task: () -> Unit): Cancellable?
        fun isConsentGranted(): Boolean
        fun isSessionDurationExceeded(): Boolean
        fun readLiveGeometry(): LiveGeometry
        fun notifyCoreGeometryChanged(reason: String): CoreState
        fun runSingleStep(): StepResult
        fun executeAndReportAction(actionId: String, payload: Any?, expectedGeomSeq: Long): ExecutionResult
        fun showConfirmationCardSync(confirmId: String, summary: String, reason: String): Boolean
        fun showConfirmationCardSync(
            confirmId: String,
            summary: String,
            reason: String,
            riskCategory: String,
        ): Boolean = showConfirmationCardSync(confirmId, summary, reason)
        fun hideConfirmationCard()
        fun resolveConfirmation(confirmId: String, approved: Boolean, expiredByTimer: Boolean): ResolveResult
        fun resumeCore(): Boolean
        fun updateHud(status: String, showActionButton: Boolean = false, actionButtonLabel: String = "Resume")
        fun updateNotification(text: String)
        fun emitStatus(status: String)
        fun onTerminalStop(reason: String)
        fun onSessionPhaseChanged(phase: SessionUiPhase, statusText: String) = Unit
        fun onSessionDoneSummary(summary: String) = Unit
        fun recordPauseDiagnostic(diagnostic: LocalDiagnostic) = Unit
        fun recordEndDiagnostic(diagnostic: LocalDiagnostic) = Unit
    }

    private val stopped = AtomicBoolean(false)
    private val geometryEventSeq = AtomicLong(0L)
    private val scheduleSeq = AtomicLong(0L)
    private val activeScheduleToken = AtomicLong(0L)
    private val activeConfirmId = AtomicReference<String?>(null)
    private val confirmTimer = AtomicReference<Cancellable?>(null)
    private val visibilityTimer = AtomicReference<Cancellable?>(null)
    private val stepDelayTimer = AtomicReference<Cancellable?>(null)

    // Worker-owned state (only mutated on the serialized worker or during terminal stop).
    @Volatile
    var pauseOrigin: PauseOrigin = PauseOrigin.NONE
        private set

    @Volatile
    var waitingForConfirm: Boolean = false
        private set

    @Volatile
    var waitingForVisibility: Boolean = false
        private set

    @Volatile
    private var workerConfirmId: String? = null

    @Volatile
    private var activeConfirmGeomSeq: Long = -1L

    @Volatile
    var lastPauseDiagnostic: LocalDiagnostic? = null
        private set

    @Volatile
    var lastEndDiagnostic: LocalDiagnostic? = null
        private set

    private var emptyFrameRetries: Int = 0
    private var focusRetryCount: Int = 0
    private var focusRetryWindowStartMs: Long = -1L

    fun isStopped(): Boolean = stopped.get()

    fun currentGeometryGeneration(): Long = geometryEventSeq.get()

    fun isGenerationCurrent(expectedGeomSeq: Long): Boolean =
        !stopped.get() && geometryEventSeq.get() == expectedGeomSeq

    fun startInitialLoop(delayMs: Long = 300L) {
        if (stopped.get()) return
        port.submitWorker {
            if (!stopped.get()) {
                resetFocusRetryBudget()
                scheduleNextStepOnWorker(delayMs)
            }
        }
    }

    fun onGeometryOrVisibilityChanged(reason: String) {
        if (stopped.get()) return
        val eventSeq = geometryEventSeq.incrementAndGet()
        // Immediately disarm confirm timer/token before worker finishes any in-flight HTTP call.
        cancelConfirmTimer()
        activeConfirmId.set(null)
        port.hideConfirmationCard()

        port.submitWorker {
            handleGeometryOnWorker(eventSeq, reason)
        }
    }

    fun onConfirmationDecision(confirmId: String, approved: Boolean, expiredByTimer: Boolean = false) {
        if (stopped.get()) return
        cancelConfirmTimer()
        activeConfirmId.compareAndSet(confirmId, null)

        port.submitWorker {
            if (stopped.get()) return@submitWorker
            if (!port.isConsentGranted()) {
                terminateOnWorker("Stopped: privacy consent revoked")
                return@submitWorker
            }
            val expectedSeq = activeConfirmGeomSeq
            if (!waitingForConfirm ||
                expectedSeq < 0L ||
                workerConfirmId != confirmId ||
                geometryEventSeq.get() != expectedSeq
            ) {
                // Stale click/timer callback after geometry change, consume, or stop.
                return@submitWorker
            }

            waitingForConfirm = false
            workerConfirmId = null
            activeConfirmGeomSeq = -1L

            val res = port.resolveConfirmation(confirmId, approved, expiredByTimer)

            // Check generation & stop BEFORE dispatching any approved OS side effect!
            if (stopped.get() || geometryEventSeq.get() != expectedSeq) {
                return@submitWorker
            }

            when (res) {
                is ResolveResult.ApprovedReadyToExecute -> {
                    port.onSessionPhaseChanged(
                        SessionUiPhase.ACTIVE,
                        "Menjalankan tindakan terkonfirmasi...",
                    )
                    val exec = port.executeAndReportAction(
                        res.actionId,
                        res.payload,
                        expectedGeomSeq = expectedSeq,
                    )
                    if (stopped.get() || geometryEventSeq.get() != expectedSeq) {
                        return@submitWorker
                    }
                    when (exec) {
                        is ExecutionResult.CompletedContinue -> {
                            port.updateHud("Listening")
                            port.updateNotification("Listening · Tap Stop or Volume key to abort")
                            port.emitStatus("Aktif · Mendengarkan")
                            port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, "Aktif · Mendengarkan")
                            scheduleNextStepOnWorker(400L)
                        }
                        is ExecutionResult.AbortedStale -> Unit
                        is ExecutionResult.FatalError -> terminateOnWorker(exec.message, exec.diagnostic)
                    }
                }
                is ResolveResult.Denied -> {
                    port.updateHud("Listening")
                    val msg = if (res.expiredByTimer) {
                        "Confirmation timed out; action cancelled."
                    } else {
                        "Action cancelled by user; continuing."
                    }
                    port.emitStatus(msg)
                    port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, msg)
                    scheduleNextStepOnWorker(350L)
                }
                is ResolveResult.RejectedStale -> {
                    port.updateHud("Listening")
                    val msg = "Rejected stale confirmation: ${res.reason}"
                    port.emitStatus(msg)
                    port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, msg)
                    scheduleNextStepOnWorker(350L)
                }
                is ResolveResult.FatalError -> {
                    terminateOnWorker(res.message)
                }
            }
        }
    }

    /**
     * Handles the HUD action button: locally retries when paused due to a local HUD/handoff
     * failure (WITHOUT calling Rust `session.resume()`), or invokes `session.resume()` ONLY
     * when Rust itself is in `AgentState::Paused`.
     */
    fun onHudActionButtonPressed() {
        if (stopped.get()) return
        port.submitWorker {
            if (stopped.get()) return@submitWorker
            if (!port.isConsentGranted()) {
                terminateOnWorker("Stopped: privacy consent revoked")
                return@submitWorker
            }
            when (pauseOrigin) {
                PauseOrigin.LOCAL_HUD_RETRY,
                PauseOrigin.LOCAL_OBSERVATION_PAUSED,
                -> {
                    pauseOrigin = PauseOrigin.NONE
                    resetFocusRetryBudget()
                    port.updateHud("Listening", showActionButton = false)
                    port.updateNotification("Listening · Retrying observation")
                    port.emitStatus("Retrying local check.")
                    port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, "Retrying local check.")
                    scheduleNextStepOnWorker(150L)
                }
                PauseOrigin.RUST_CORE_PAUSED -> {
                    val ok = port.resumeCore()
                    if (stopped.get()) return@submitWorker
                    if (ok) {
                        pauseOrigin = PauseOrigin.NONE
                        resetFocusRetryBudget()
                        port.updateHud("Listening", showActionButton = false)
                        port.updateNotification("Listening · Resumed")
                        port.emitStatus("Resumed session.")
                        port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, "Resumed session.")
                        scheduleNextStepOnWorker(250L)
                    } else {
                        terminateOnWorker(
                            "Stopped: session cannot resume",
                            LocalDiagnostic(DiagPhase.STOP, DiagCode.RESUME_UNAVAIL),
                        )
                    }
                }
                PauseOrigin.NONE -> Unit
            }
        }
    }

    fun requestStop(reason: String, endDiag: LocalDiagnostic? = null) {
        if (!stopped.compareAndSet(false, true)) return
        cancelAllTimers()
        activeConfirmId.set(null)
        workerConfirmId = null
        activeConfirmGeomSeq = -1L
        activeScheduleToken.set(0L)
        waitingForConfirm = false
        waitingForVisibility = false
        pauseOrigin = PauseOrigin.NONE
        resetFocusRetryBudget()
        if (endDiag != null) {
            lastEndDiagnostic = endDiag
            port.recordEndDiagnostic(endDiag)
        }
        port.hideConfirmationCard()
        port.onSessionPhaseChanged(SessionUiPhase.IDLE, reason)
        port.onTerminalStop(reason)
    }

    private fun terminateOnWorker(reason: String, endDiag: LocalDiagnostic? = null) {
        requestStop(reason, endDiag)
    }

    private fun resetFocusRetryBudget() {
        focusRetryCount = 0
        focusRetryWindowStartMs = -1L
    }

    private fun pauseLocallyOnWorker(origin: PauseOrigin, diag: LocalDiagnostic) {
        emptyFrameRetries = 0
        resetFocusRetryBudget()
        pauseOrigin = origin
        lastPauseDiagnostic = diag
        port.recordPauseDiagnostic(diag)
        port.updateHud(diag.formatHudLabel("Paused"), showActionButton = true, actionButtonLabel = "Retry")
        port.updateNotification(diag.formatNotification())
        val summary = diag.formatSummaryLine()
        port.emitStatus(summary)
        port.onSessionPhaseChanged(SessionUiPhase.PAUSED, summary)
    }

    private fun handleGeometryOnWorker(eventSeq: Long, reason: String) {
        if (stopped.get()) return

        // Always clear pending confirmation state on geometry transitions.
        cancelConfirmTimer()
        activeConfirmId.set(null)
        workerConfirmId = null
        activeConfirmGeomSeq = -1L
        waitingForConfirm = false
        port.hideConfirmationCard()

        // If a newer geometry event is already queued, skip intermediate recovery decisions
        // so an older out-of-order `geometryReady=false` cannot stop a recovered session.
        if (eventSeq < geometryEventSeq.get()) {
            return
        }

        val newState = port.notifyCoreGeometryChanged(reason)
        if (stopped.get() || newState == CoreState.STOPPED) {
            terminateOnWorker("Session stopped during geometry change")
            return
        }

        // Decide strictly from LIVE geometry (never a stale callback boolean).
        val liveGeom = port.readLiveGeometry()
        if (liveGeom.contentVisible && liveGeom.geometryVerified) {
            cancelVisibilityTimer()
            waitingForVisibility = false
            if (pauseOrigin == PauseOrigin.NONE && newState == CoreState.LISTENING) {
                val msg = "Display verified: $reason"
                port.updateHud("Listening", showActionButton = false)
                port.updateNotification("Listening · Display updated")
                port.emitStatus(msg)
                port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, msg)
                scheduleNextStepOnWorker(250L)
            }
        } else if (!liveGeom.contentVisible) {
            val msg = "Waiting for display visibility: $reason"
            waitingForVisibility = true
            cancelStepDelayTimerAndClearSlot()
            port.updateHud("Waiting display...", showActionButton = false)
            port.updateNotification("Waiting for display visibility...")
            port.emitStatus(msg)
            port.onSessionPhaseChanged(SessionUiPhase.PAUSED, msg)
            scheduleVisibilityTimeoutOnWorker(reason)
        } else {
            terminateOnWorker("Stopped fail-closed: capture geometry unverified ($reason)")
        }
    }

    private fun scheduleNextStepOnWorker(delayMs: Long) {
        if (stopped.get() ||
            pauseOrigin != PauseOrigin.NONE ||
            waitingForConfirm ||
            waitingForVisibility
        ) {
            return
        }

        val token = scheduleSeq.incrementAndGet()
        if (!activeScheduleToken.compareAndSet(0L, token)) {
            return
        }

        val launch = {
            val posted = port.submitWorker {
                executeScheduledTokenOnWorker(token)
            }
            if (!posted) {
                activeScheduleToken.compareAndSet(token, 0L)
            }
        }

        if (delayMs <= 0L) {
            launch()
        } else {
            val handle = port.scheduleTimer(delayMs) {
                if (!stopped.get() && activeScheduleToken.get() == token) {
                    launch()
                }
            }
            if (handle == null) {
                activeScheduleToken.compareAndSet(token, 0L)
            } else {
                stepDelayTimer.getAndSet(handle)?.cancel()
            }
        }
    }

    private fun executeScheduledTokenOnWorker(token: Long) {
        if (!activeScheduleToken.compareAndSet(token, 0L)) {
            return
        }
        runOneStepOnWorker()
    }

    private fun runOneStepOnWorker() {
        if (stopped.get() ||
            pauseOrigin != PauseOrigin.NONE ||
            waitingForConfirm ||
            waitingForVisibility
        ) {
            return
        }

        if (port.isSessionDurationExceeded()) {
            val diag = LocalDiagnostic(DiagPhase.STOP, DiagCode.BUDGET_DURATION)
            terminateOnWorker(diag.formatNotification(), diag)
            return
        }

        if (!port.isConsentGranted()) {
            val diag = LocalDiagnostic(DiagPhase.STOP, DiagCode.CONSENT_REVOKED)
            terminateOnWorker(diag.formatNotification(), diag)
            return
        }

        val liveBefore = port.readLiveGeometry()
        if (!liveBefore.contentVisible || !liveBefore.geometryVerified) {
            val seq = geometryEventSeq.incrementAndGet()
            handleGeometryOnWorker(seq, "Capture geometry/visibility unverified before step")
            return
        }

        val geomSeqBeforeStep = geometryEventSeq.get()
        val result = port.runSingleStep()
        if (stopped.get()) return

        // If geometry/visibility changed while HTTP/capture was in-flight, discard stale outcome
        // BEFORE executing any side effect or displaying any confirmation card!
        if (geometryEventSeq.get() != geomSeqBeforeStep) {
            if (result is StepResult.NeedsConfirmation) {
                port.hideConfirmationCard()
                try {
                    port.resolveConfirmation(result.confirmId, approved = false, expiredByTimer = false)
                } catch (_: Exception) {
                }
            }
            return
        }

        when (result) {
            is StepResult.ReadyToExecute -> {
                emptyFrameRetries = 0
                resetFocusRetryBudget()
                val exec = port.executeAndReportAction(
                    result.actionId,
                    result.payload,
                    expectedGeomSeq = geomSeqBeforeStep,
                )
                if (stopped.get() || geometryEventSeq.get() != geomSeqBeforeStep) {
                    return
                }
                when (exec) {
                    is ExecutionResult.CompletedContinue -> {
                        port.updateHud("Listening", showActionButton = false)
                        port.updateNotification("Listening · Tap Stop or Volume key to abort")
                        port.onSessionPhaseChanged(SessionUiPhase.ACTIVE, "Aktif · Mendengarkan")
                        scheduleNextStepOnWorker(400L)
                    }
                    is ExecutionResult.AbortedStale -> Unit
                    is ExecutionResult.FatalError -> terminateOnWorker(exec.message, exec.diagnostic)
                }
            }
            is StepResult.SkipUnchanged -> {
                emptyFrameRetries = 0
                resetFocusRetryBudget()
                port.updateHud("Listening", showActionButton = false)
                scheduleNextStepOnWorker(350L)
            }
            is StepResult.NoFrameYet -> {
                emptyFrameRetries += 1
                if (emptyFrameRetries > maxEmptyFrameRetries) {
                    val diag = LocalDiagnostic(DiagPhase.STOP, DiagCode.NO_FRAME)
                    terminateOnWorker(diag.formatNotification(), diag)
                    return
                }
                scheduleNextStepOnWorker(250L)
            }
            is StepResult.LocalHudHandoffFailed -> {
                val diag = LocalDiagnostic(DiagPhase.CAP, DiagCode.HUD_HANDOFF)
                pauseLocallyOnWorker(PauseOrigin.LOCAL_HUD_RETRY, diag)
            }
            is StepResult.LocalPaused -> {
                val origin = if (result.diagnostic.code == DiagCode.HUD_HANDOFF) {
                    PauseOrigin.LOCAL_HUD_RETRY
                } else {
                    PauseOrigin.LOCAL_OBSERVATION_PAUSED
                }
                pauseLocallyOnWorker(origin, result.diagnostic)
            }
            is StepResult.TransientFocusRetry -> {
                emptyFrameRetries = 0
                val diag = result.diagnostic
                // Safety invariant: protected or non-transient reasons MUST NEVER be retried.
                if (diag.code.isProtected || !diag.code.isTransientFocus) {
                    pauseLocallyOnWorker(PauseOrigin.LOCAL_OBSERVATION_PAUSED, diag)
                    return
                }
                val nowMs = clockMs()
                if (focusRetryWindowStartMs < 0L) {
                    focusRetryWindowStartMs = nowMs
                }
                focusRetryCount += 1
                val withinWindow = (nowMs - focusRetryWindowStartMs) < maxFocusTransitionWindowMs
                if (focusRetryCount <= maxFocusTransitionRetries && withinWindow) {
                    port.updateHud(
                        "Waiting focus ($focusRetryCount/$maxFocusTransitionRetries)",
                        showActionButton = false,
                    )
                    port.updateNotification(
                        "${diag.formatCompact()} · Waiting focus ($focusRetryCount/$maxFocusTransitionRetries)",
                    )
                    scheduleNextStepOnWorker(focusTransitionRetryDelayMs)
                } else {
                    pauseLocallyOnWorker(PauseOrigin.LOCAL_OBSERVATION_PAUSED, diag)
                }
            }
            is StepResult.NeedsConfirmation -> {
                emptyFrameRetries = 0
                resetFocusRetryBudget()
                waitingForConfirm = true
                workerConfirmId = result.confirmId
                activeConfirmGeomSeq = geomSeqBeforeStep
                activeConfirmId.set(result.confirmId)
                val displayed = port.showConfirmationCardSync(
                    result.confirmId,
                    result.summary,
                    result.reason,
                    result.riskCategory,
                )
                if (!displayed || geometryEventSeq.get() != geomSeqBeforeStep || stopped.get()) {
                    waitingForConfirm = false
                    workerConfirmId = null
                    activeConfirmGeomSeq = -1L
                    activeConfirmId.set(null)
                    port.hideConfirmationCard()
                    try {
                        port.resolveConfirmation(result.confirmId, approved = false, expiredByTimer = false)
                    } catch (_: Exception) {
                    }
                    if (!displayed && !stopped.get() && geometryEventSeq.get() == geomSeqBeforeStep) {
                        val diag = LocalDiagnostic(DiagPhase.STOP, DiagCode.CONF_HUD_FAIL)
                        terminateOnWorker(diag.formatNotification(), diag)
                    }
                    return
                }
                scheduleConfirmTimeoutOnWorker(result.confirmId)
                val confirmMsg = "Waiting Confirm: ${result.summary}"
                port.updateNotification(confirmMsg)
                port.emitStatus(confirmMsg)
                port.onSessionPhaseChanged(SessionUiPhase.WAITING_CONFIRM, "Menunggu konfirmasi tindakan berisiko")
            }
            is StepResult.PausedByCore -> {
                emptyFrameRetries = 0
                resetFocusRetryBudget()
                pauseOrigin = PauseOrigin.RUST_CORE_PAUSED
                val diag = result.diagnostic ?: LocalDiagnostic.fromCoreReason(result.reason)
                lastPauseDiagnostic = diag
                port.recordPauseDiagnostic(diag)
                port.updateHud(
                    diag.formatHudLabel("Paused"),
                    showActionButton = true,
                    actionButtonLabel = "Resume",
                )
                port.updateNotification(diag.formatNotification())
                val summary = diag.formatSummaryLine()
                port.emitStatus(summary)
                port.onSessionPhaseChanged(SessionUiPhase.PAUSED, summary)
            }
            is StepResult.Done -> {
                emptyFrameRetries = 0
                resetFocusRetryBudget()
                // Store Done summary strictly via volatile callback (never logged or persisted).
                port.onSessionDoneSummary(result.summary)
                val diag = result.diagnostic ?: LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE)
                port.emitStatus(diag.formatSummaryLine())
                terminateOnWorker(diag.formatNotification(), diag)
            }
            is StepResult.Stopped -> {
                terminateOnWorker("Stopped")
            }
            is StepResult.RetryableStepError -> {
                emptyFrameRetries = 0
                resetFocusRetryBudget()
                port.updateHud("Listening", showActionButton = false)
                port.emitStatus(result.message)
                scheduleNextStepOnWorker(result.delayMs)
            }
            is StepResult.FatalError -> {
                resetFocusRetryBudget()
                port.emitStatus(result.message)
                terminateOnWorker(result.message, result.diagnostic)
            }
        }
    }

    private fun scheduleConfirmTimeoutOnWorker(confirmId: String) {
        cancelConfirmTimer()
        val handle = port.scheduleTimer(confirmTtlMs) {
            if (!stopped.get() && activeConfirmId.compareAndSet(confirmId, null)) {
                port.hideConfirmationCard()
                onConfirmationDecision(confirmId, approved = false, expiredByTimer = true)
            }
        }
        confirmTimer.set(handle)
    }

    private fun scheduleVisibilityTimeoutOnWorker(reason: String) {
        cancelVisibilityTimer()
        val handle = port.scheduleTimer(visibilityRecoveryTimeoutMs) {
            if (!stopped.get()) {
                port.submitWorker {
                    if (!stopped.get() && waitingForVisibility) {
                        terminateOnWorker("Stopped: captured content did not recover visibility ($reason)")
                    }
                }
            }
        }
        visibilityTimer.set(handle)
    }

    private fun cancelConfirmTimer() {
        confirmTimer.getAndSet(null)?.cancel()
    }

    private fun cancelVisibilityTimer() {
        visibilityTimer.getAndSet(null)?.cancel()
    }

    private fun cancelStepDelayTimerAndClearSlot() {
        stepDelayTimer.getAndSet(null)?.cancel()
        activeScheduleToken.set(0L)
    }

    private fun cancelAllTimers() {
        cancelConfirmTimer()
        cancelVisibilityTimer()
        stepDelayTimer.getAndSet(null)?.cancel()
    }
}
