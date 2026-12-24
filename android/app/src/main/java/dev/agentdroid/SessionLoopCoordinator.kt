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
) {
    enum class PauseOrigin {
        NONE,
        LOCAL_HUD_RETRY,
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
        data class NeedsConfirmation(
            val confirmId: String,
            val summary: String,
            val reason: String,
        ) : StepResult()
        data class PausedByCore(val reason: String) : StepResult()
        data class Done(val summary: String) : StepResult()
        object Stopped : StepResult()
        data class RetryableStepError(val message: String, val delayMs: Long) : StepResult()
        data class FatalError(val message: String) : StepResult()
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
        data class FatalError(val message: String) : ExecutionResult()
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
        fun hideConfirmationCard()
        fun resolveConfirmation(confirmId: String, approved: Boolean, expiredByTimer: Boolean): ResolveResult
        fun resumeCore(): Boolean
        fun updateHud(status: String, showActionButton: Boolean = false, actionButtonLabel: String = "Resume")
        fun updateNotification(text: String)
        fun emitStatus(status: String)
        fun onTerminalStop(reason: String)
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

    private var emptyFrameRetries: Int = 0

    fun isStopped(): Boolean = stopped.get()

    fun currentGeometryGeneration(): Long = geometryEventSeq.get()

    fun isGenerationCurrent(expectedGeomSeq: Long): Boolean =
        !stopped.get() && geometryEventSeq.get() == expectedGeomSeq

    fun startInitialLoop(delayMs: Long = 300L) {
        if (stopped.get()) return
        port.submitWorker {
            if (!stopped.get()) {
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
                            scheduleNextStepOnWorker(400L)
                        }
                        is ExecutionResult.AbortedStale -> Unit
                        is ExecutionResult.FatalError -> terminateOnWorker(exec.message)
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
                    scheduleNextStepOnWorker(350L)
                }
                is ResolveResult.RejectedStale -> {
                    port.updateHud("Listening")
                    port.emitStatus("Rejected stale confirmation: ${res.reason}")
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
                PauseOrigin.LOCAL_HUD_RETRY -> {
                    pauseOrigin = PauseOrigin.NONE
                    port.updateHud("Listening", showActionButton = false)
                    port.updateNotification("Listening · Retrying capture")
                    port.emitStatus("Retrying local HUD handoff.")
                    scheduleNextStepOnWorker(150L)
                }
                PauseOrigin.RUST_CORE_PAUSED -> {
                    val ok = port.resumeCore()
                    if (stopped.get()) return@submitWorker
                    if (ok) {
                        pauseOrigin = PauseOrigin.NONE
                        port.updateHud("Listening", showActionButton = false)
                        port.updateNotification("Listening · Resumed")
                        port.emitStatus("Resumed session.")
                        scheduleNextStepOnWorker(250L)
                    } else {
                        terminateOnWorker("Stopped: session cannot resume (step cap or stopped)")
                    }
                }
                PauseOrigin.NONE -> Unit
            }
        }
    }

    fun requestStop(reason: String) {
        if (!stopped.compareAndSet(false, true)) return
        cancelAllTimers()
        activeConfirmId.set(null)
        workerConfirmId = null
        activeConfirmGeomSeq = -1L
        activeScheduleToken.set(0L)
        waitingForConfirm = false
        waitingForVisibility = false
        pauseOrigin = PauseOrigin.NONE
        port.hideConfirmationCard()
        port.onTerminalStop(reason)
    }

    private fun terminateOnWorker(reason: String) {
        requestStop(reason)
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
                port.updateHud("Listening", showActionButton = false)
                port.updateNotification("Listening · Display updated")
                port.emitStatus("Display verified: $reason")
                scheduleNextStepOnWorker(250L)
            }
        } else if (!liveGeom.contentVisible) {
            waitingForVisibility = true
            cancelStepDelayTimerAndClearSlot()
            port.updateHud("Waiting display...", showActionButton = false)
            port.updateNotification("Waiting for display visibility...")
            port.emitStatus("Waiting for display visibility: $reason")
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
            terminateOnWorker("Session stopped: maximum duration budget reached")
            return
        }

        if (!port.isConsentGranted()) {
            terminateOnWorker("Stopped: privacy consent revoked")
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
                        scheduleNextStepOnWorker(400L)
                    }
                    is ExecutionResult.AbortedStale -> Unit
                    is ExecutionResult.FatalError -> terminateOnWorker(exec.message)
                }
            }
            is StepResult.SkipUnchanged -> {
                emptyFrameRetries = 0
                port.updateHud("Listening", showActionButton = false)
                scheduleNextStepOnWorker(350L)
            }
            is StepResult.NoFrameYet -> {
                emptyFrameRetries += 1
                if (emptyFrameRetries > maxEmptyFrameRetries) {
                    terminateOnWorker("Screen capture produced no frames after retry budget")
                    return
                }
                scheduleNextStepOnWorker(250L)
            }
            is StepResult.LocalHudHandoffFailed -> {
                emptyFrameRetries = 0
                pauseOrigin = PauseOrigin.LOCAL_HUD_RETRY
                port.updateHud("HUD Retry", showActionButton = true, actionButtonLabel = "Retry")
                port.updateNotification("Paused locally: ${result.reason}")
                port.emitStatus("HUD retry needed: ${result.reason}")
            }
            is StepResult.NeedsConfirmation -> {
                emptyFrameRetries = 0
                waitingForConfirm = true
                workerConfirmId = result.confirmId
                activeConfirmGeomSeq = geomSeqBeforeStep
                activeConfirmId.set(result.confirmId)
                val displayed = port.showConfirmationCardSync(
                    result.confirmId,
                    result.summary,
                    result.reason,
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
                        terminateOnWorker("Stopped fail-closed: confirmation HUD could not be displayed")
                    }
                    return
                }
                scheduleConfirmTimeoutOnWorker(result.confirmId)
                port.updateNotification("Waiting Confirm: ${result.summary}")
                port.emitStatus("Waiting Confirm: ${result.summary}")
            }
            is StepResult.PausedByCore -> {
                emptyFrameRetries = 0
                pauseOrigin = PauseOrigin.RUST_CORE_PAUSED
                port.updateHud("Paused", showActionButton = true, actionButtonLabel = "Resume")
                port.updateNotification("Paused: ${result.reason}")
                port.emitStatus("Paused: ${result.reason}")
            }
            is StepResult.Done -> {
                emptyFrameRetries = 0
                port.emitStatus("Done: ${result.summary}")
                terminateOnWorker("Done: ${result.summary}")
            }
            is StepResult.Stopped -> {
                terminateOnWorker("Stopped")
            }
            is StepResult.RetryableStepError -> {
                emptyFrameRetries = 0
                port.updateHud("Listening", showActionButton = false)
                port.emitStatus(result.message)
                scheduleNextStepOnWorker(result.delayMs)
            }
            is StepResult.FatalError -> {
                port.emitStatus(result.message)
                terminateOnWorker(result.message)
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
