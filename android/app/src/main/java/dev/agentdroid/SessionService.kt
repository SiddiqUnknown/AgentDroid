package dev.agentdroid

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import dev.agentdroid.uniffi.ActionExecutionResult
import dev.agentdroid.uniffi.ActionTargetBinding
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.AgentState
import dev.agentdroid.uniffi.ConfirmationRequest
import dev.agentdroid.uniffi.ResolveOutcome
import dev.agentdroid.uniffi.Session
import dev.agentdroid.uniffi.SessionConfig
import dev.agentdroid.uniffi.StepFrameStatus
import dev.agentdroid.uniffi.StepOutcome
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SessionService : Service() {

    /**
     * Per-session isolated controller with monotonic generation. Fast Stop -> Start creates a new
     * controller so old callbacks/workers can never touch the new session.
     */
    private class SessionController(
        val generation: Long,
        val session: Session,
        val hud: Hud,
        val screenCapture: ScreenCapture,
        val worker: ExecutorService,
        val timer: ScheduledExecutorService,
    ) {
        val stopped = AtomicBoolean(false)
        val pendingStopDiag = AtomicReference<LocalDiagnostic?>(null)
        // Volatile RAM-only Done summary from provider; never logged, persisted, or shown on HUD.
        val pendingDoneSummary = AtomicReference<String?>(null)
        val startedAtElapsedMs: Long = SystemClock.elapsedRealtime()
        lateinit var coordinator: SessionLoopCoordinator

        fun isStopped(): Boolean = stopped.get()

        fun stopAndTeardown(endDiag: LocalDiagnostic? = null) {
            if (!stopped.compareAndSet(false, true)) return
            if (endDiag != null) {
                pendingStopDiag.compareAndSet(null, endDiag)
            }
            if (::coordinator.isInitialized) {
                coordinator.requestStop(
                    endDiag?.formatNotification() ?: "Stopped",
                    endDiag,
                )
            }
            try {
                session.stop()
            } catch (_: Exception) {
            }
            screenCapture.markStopping()
            hud.hideConfirmation()
            hud.dismiss()
            worker.shutdownNow()
            timer.shutdownNow()

            Thread(
                {
                    try {
                        screenCapture.close()
                    } catch (_: Exception) {
                    }
                    try {
                        session.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        session.close()
                    } catch (_: Exception) {
                    }
                },
                "AgentDroid-Teardown-$generation",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    private val generationSeq = AtomicLong(0L)
    private val activeControllerRef = AtomicReference<SessionController?>(null)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef.set(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val rawCode = intent.getStringExtra(EXTRA_STOP_CODE).orEmpty()
                val code = DiagCode.values().find { it.name == rawCode } ?: DiagCode.USER_STOP_NOTIF
                stopActiveSession(LocalDiagnostic(DiagPhase.STOP, code))
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val projectionData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                val command = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                val model = intent.getStringExtra(EXTRA_MODEL)?.trim().orEmpty()
                    .ifEmpty { KeyStoreVault.loadModel(this) }
                val maxSteps = intent.getIntExtra(EXTRA_MAX_STEPS, KeyStoreVault.loadMaxSteps(this))

                if (resultCode != Activity.RESULT_OK || projectionData == null || command.isEmpty()) {
                    recordStartFailure(DiagCode.START_FAILED, "Cannot start: missing MediaProjection permission or command.")
                    stopServiceCleanly()
                    return START_NOT_STICKY
                }
                if (maxSteps < KeyStoreVault.MIN_MAX_STEPS || maxSteps > KeyStoreVault.MAX_MAX_STEPS) {
                    recordStartFailure(DiagCode.START_FAILED, "Cannot start: invalid max_steps ($maxSteps).")
                    stopServiceCleanly()
                    return START_NOT_STICKY
                }

                // Android 14 STRICT requirement: call startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection().
                startInFlight.set(true)
                publishUiSnapshot(
                    SessionUiSnapshot(
                        phase = SessionUiPhase.ACTIVE,
                        statusText = "Memulai sesi...",
                        transientDoneSummary = null,
                    ),
                )
                try {
                    val notif = buildNotification("Starting session...")
                    startForeground(
                        NOTIFICATION_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    )
                } catch (_: Exception) {
                    recordStartFailure(DiagCode.START_FAILED, "startForeground failed.")
                    stopServiceCleanly()
                    return START_NOT_STICKY
                }

                beginSession(resultCode, projectionData, command, model, maxSteps)
                return START_NOT_STICKY
            }
            else -> {
                stopServiceCleanly()
                return START_NOT_STICKY
            }
        }
    }

    private fun isCurrent(controller: SessionController): Boolean =
        !controller.isStopped() && activeControllerRef.get() === controller

    private fun beginSession(
        resultCode: Int,
        projectionData: Intent,
        command: String,
        model: String,
        maxSteps: Int,
    ) {
        activeControllerRef.getAndSet(null)?.stopAndTeardown()

        if (!KeyStoreVault.isConsentGranted(this)) {
            recordStartFailure(DiagCode.CONSENT_REVOKED, "Explicit privacy consent is required before starting.")
            stopServiceCleanly()
            return
        }

        val apiKey = if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            ""
        } else {
            val loaded = KeyStoreVault.loadApiKey(this)
            if (loaded.isNullOrBlank()) {
                recordStartFailure(DiagCode.START_FAILED, "No Gemini API key stored in Android Keystore.")
                stopServiceCleanly()
                return
            }
            loaded
        }

        if (!AgentAccessibilityService.isConnected()) {
            recordStartFailure(DiagCode.A11Y_DISCONNECTED, "Accessibility Service is not enabled.")
            stopServiceCleanly()
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpm.getMediaProjection(resultCode, projectionData)
        } catch (_: Exception) {
            recordStartFailure(DiagCode.PROJ_REVOKED, "MediaProjection initialization failed.")
            stopServiceCleanly()
            return
        }

        if (projection == null) {
            recordStartFailure(DiagCode.PROJ_REVOKED, "MediaProjection returned null.")
            stopServiceCleanly()
            return
        }

        val gen = generationSeq.incrementAndGet()
        val rustSession = try {
            SessionFactory.createSession(
                config = SessionConfig(
                    model = model,
                    maxSteps = maxSteps.toUInt(),
                    stepTimeoutMs = 25_000uL,
                    appPackage = packageName,
                    consentGranted = true,
                    confirmTtlMs = CONFIRM_TTL_MS.toULong(),
                    maxSessionDurationMs = MAX_SESSION_DURATION_MS.toULong(),
                ),
                apiKey = apiKey,
            )
        } catch (_: Exception) {
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            recordStartFailure(DiagCode.START_FAILED, "Failed to initialize Rust session.")
            stopServiceCleanly()
            return
        }

        try {
            rustSession.start(command)
        } catch (_: Exception) {
            try {
                rustSession.stop()
                rustSession.close()
            } catch (_: Exception) {
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            recordStartFailure(DiagCode.START_FAILED, "Failed to start session.")
            stopServiceCleanly()
            return
        }

        val controllerHolder = AtomicReference<SessionController?>(null)

        val overlay = Hud(
            context = this,
            onStopRequested = {
                controllerHolder.get()?.let {
                    stopController(it, LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_HUD))
                }
            },
            onResumeRequested = {
                controllerHolder.get()?.let { c ->
                    if (isCurrent(c)) c.coordinator.onHudActionButtonPressed()
                }
            },
            onConfirmationDecision = { confirmId, approved ->
                controllerHolder.get()?.let { c ->
                    if (isCurrent(c)) c.coordinator.onConfirmationDecision(confirmId, approved)
                }
            },
            onBoundsChanged = { rect ->
                val c = controllerHolder.get()
                if (c != null && isCurrent(c)) {
                    try {
                        c.session.setHudBounds(rect)
                    } catch (_: Exception) {
                    }
                }
            },
        )

        if (!overlay.show("Listening")) {
            overlay.dismiss()
            try {
                rustSession.stop()
                rustSession.close()
            } catch (_: Exception) {
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            recordStartFailure(DiagCode.HUD_HANDOFF, "Failed to display HUD overlay (check overlay permission).")
            stopServiceCleanly()
            return
        }

        val capture = ScreenCapture(
            context = this,
            mediaProjection = projection,
            onProjectionRevoked = { _ ->
                controllerHolder.get()?.let {
                    stopController(it, LocalDiagnostic(DiagPhase.STOP, DiagCode.PROJ_REVOKED))
                }
            },
            onGeometryChanged = { reason, _ ->
                controllerHolder.get()?.let { c ->
                    if (isCurrent(c)) c.coordinator.onGeometryOrVisibilityChanged(reason)
                }
            },
        )

        try {
            capture.start()
        } catch (_: Exception) {
            capture.close()
            overlay.dismiss()
            try {
                rustSession.stop()
                rustSession.close()
            } catch (_: Exception) {
            }
            recordStartFailure(DiagCode.START_FAILED, "Failed to start ScreenCapture.")
            stopServiceCleanly()
            return
        }

        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AgentDroid-Loop-$gen").apply { isDaemon = true }
        }
        val timer = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AgentDroid-Timer-$gen").apply { isDaemon = true }
        }

        val controller = SessionController(
            generation = gen,
            session = rustSession,
            hud = overlay,
            screenCapture = capture,
            worker = exec,
            timer = timer,
        )
        controller.coordinator = buildCoordinator(controller)
        controllerHolder.set(controller)
        if (!startInFlight.compareAndSet(true, false)) {
            controller.stopAndTeardown()
            stopServiceCleanly()
            return
        }
        activeControllerRef.set(controller)

        recordPauseDiag(this, "None (current session)")
        recordEndDiag(this, "Running")
        publishUiSnapshot(
            SessionUiSnapshot(
                phase = SessionUiPhase.ACTIVE,
                statusText = "Aktif · Mendengarkan (${SessionFactory.MODE_LABEL}, maks $maxSteps langkah)",
                transientDoneSummary = null,
            ),
        )
        updateNotification(controller, "Listening · Tap Stop or Volume key to abort")
        controller.coordinator.startInitialLoop(delayMs = 300L)
    }

    private fun buildCoordinator(controller: SessionController): SessionLoopCoordinator {
        return SessionLoopCoordinator(
            port = object : SessionLoopCoordinator.Port {
                override fun submitWorker(task: () -> Unit): Boolean {
                    if (!isCurrent(controller)) return false
                    return try {
                        controller.worker.execute {
                            if (isCurrent(controller)) task()
                        }
                        true
                    } catch (_: Exception) {
                        false
                    }
                }

                override fun scheduleTimer(delayMs: Long, task: () -> Unit): SessionLoopCoordinator.Cancellable? {
                    if (!isCurrent(controller)) return null
                    return try {
                        val future = controller.timer.schedule(
                            {
                                if (isCurrent(controller)) task()
                            },
                            delayMs,
                            TimeUnit.MILLISECONDS,
                        )
                        object : SessionLoopCoordinator.Cancellable {
                            override fun cancel() {
                                future.cancel(false)
                            }
                        }
                    } catch (_: Exception) {
                        null
                    }
                }

                override fun isConsentGranted(): Boolean = KeyStoreVault.isConsentGranted(this@SessionService)

                override fun isSessionDurationExceeded(): Boolean =
                    SystemClock.elapsedRealtime() - controller.startedAtElapsedMs >= MAX_SESSION_DURATION_MS

                override fun readLiveGeometry(): SessionLoopCoordinator.LiveGeometry {
                    val g = controller.screenCapture.currentGeometry()
                    return SessionLoopCoordinator.LiveGeometry(
                        contentVisible = g.contentVisible,
                        geometryVerified = g.geometryVerified,
                    )
                }

                override fun notifyCoreGeometryChanged(reason: String): SessionLoopCoordinator.CoreState {
                    val bounds = controller.hud.refreshBoundsSync()
                    val st = try {
                        controller.session.setHudBounds(bounds)
                        controller.session.notifyGeometryChanged(reason)
                    } catch (_: Exception) {
                        AgentState.Stopped
                    }
                    return mapCoreState(st)
                }

                override fun runSingleStep(): SessionLoopCoordinator.StepResult =
                    executeSingleStepOnWorker(controller)

                override fun executeAndReportAction(
                    actionId: String,
                    payload: Any?,
                    expectedGeomSeq: Long,
                ): SessionLoopCoordinator.ExecutionResult {
                    val p = payload as? PendingActionPayload
                        ?: return SessionLoopCoordinator.ExecutionResult.FatalError("Missing action payload")
                    val a11y = AgentAccessibilityService.current()
                        ?: return SessionLoopCoordinator.ExecutionResult.FatalError("Accessibility Service disconnected")
                    return executeAndReportOnWorker(controller, a11y, actionId, p.action, p.target, expectedGeomSeq)
                }

                override fun showConfirmationCardSync(
                    confirmId: String,
                    summary: String,
                    reason: String,
                ): Boolean = showConfirmationCardSync(confirmId, summary, reason, "")

                override fun showConfirmationCardSync(
                    confirmId: String,
                    summary: String,
                    reason: String,
                    riskCategory: String,
                ): Boolean {
                    return controller.hud.showConfirmationSync(
                        ConfirmationRequest(
                            confirmId = confirmId,
                            actionId = "",
                            summary = summary,
                            reason = reason,
                            riskCategory = riskCategory,
                        ),
                    )
                }

                override fun hideConfirmationCard() {
                    controller.hud.hideConfirmation()
                }

                override fun resolveConfirmation(
                    confirmId: String,
                    approved: Boolean,
                    expiredByTimer: Boolean,
                ): SessionLoopCoordinator.ResolveResult =
                    resolveConfirmationOnWorker(controller, confirmId, approved, expiredByTimer)

                override fun resumeCore(): Boolean {
                    return try {
                        controller.session.resume()
                        true
                    } catch (_: Exception) {
                        false
                    }
                }

                override fun updateHud(
                    status: String,
                    showActionButton: Boolean,
                    actionButtonLabel: String,
                ) {
                    controller.hud.updateStatus(
                        status = status,
                        showResume = showActionButton,
                        resumeButtonLabel = actionButtonLabel,
                    )
                }

                override fun updateNotification(text: String) {
                    this@SessionService.updateNotification(controller, text)
                }

                override fun emitStatus(status: String) {
                    Companion.emitStatus(status)
                }

                override fun onSessionPhaseChanged(phase: SessionUiPhase, statusText: String) {
                    if (!isCurrent(controller)) return
                    val doneSummary = if (phase == SessionUiPhase.IDLE &&
                        controller.pendingStopDiag.get()?.code == DiagCode.DONE
                    ) {
                        controller.pendingDoneSummary.get()
                    } else {
                        null
                    }
                    publishUiSnapshot(
                        SessionUiSnapshot(
                            phase = phase,
                            statusText = statusText,
                            transientDoneSummary = doneSummary,
                        ),
                    )
                }

                override fun onSessionDoneSummary(summary: String) {
                    if (!isCurrent(controller)) return
                    controller.pendingDoneSummary.set(summary.trim().take(MAX_TRANSIENT_DONE_CHARS).ifBlank { null })
                }

                override fun onTerminalStop(reason: String) {
                    val diag = controller.pendingStopDiag.get()
                        ?: controller.coordinator.lastEndDiagnostic
                        ?: LocalDiagnostic(DiagPhase.STOP, DiagCode.SERVICE_DESTROYED)
                    stopController(controller, diag, reason)
                }

                override fun recordPauseDiagnostic(diagnostic: LocalDiagnostic) {
                    recordPauseDiag(this@SessionService, diagnostic.formatSummaryLine())
                }

                override fun recordEndDiagnostic(diagnostic: LocalDiagnostic) {
                    controller.pendingStopDiag.set(diagnostic)
                    recordEndDiag(this@SessionService, diagnostic.formatSummaryLine())
                }
            },
            confirmTtlMs = CONFIRM_TTL_MS,
            visibilityRecoveryTimeoutMs = VISIBILITY_RECOVERY_TIMEOUT_MS,
            maxEmptyFrameRetries = MAX_EMPTY_FRAME_RETRIES,
        )
    }

    private fun recordStartFailure(code: DiagCode, fallbackMessage: String) {
        startInFlight.set(false)
        val diag = LocalDiagnostic(DiagPhase.STOP, code)
        recordEndDiag(this, diag.formatSummaryLine())
        publishUiSnapshot(
            SessionUiSnapshot(
                phase = SessionUiPhase.IDLE,
                statusText = "${diag.formatCompact()} · $fallbackMessage",
                transientDoneSummary = null,
            ),
        )
    }

    private fun mapFrameStatus(status: StepFrameStatus): DiagFrameStatus = when (status) {
        StepFrameStatus.NONE -> DiagFrameStatus.NONE
        StepFrameStatus.OK -> DiagFrameStatus.OK
        StepFrameStatus.EMPTY_ALPHA -> DiagFrameStatus.EMPTY_ALPHA
        StepFrameStatus.WHOLE_DARK -> DiagFrameStatus.WHOLE_DARK
        StepFrameStatus.INTERIOR_DARK -> DiagFrameStatus.INTERIOR_DARK
        StepFrameStatus.CROPPED -> DiagFrameStatus.CROPPED
        StepFrameStatus.INSUFF_AREA -> DiagFrameStatus.INSUFF_AREA
        StepFrameStatus.DARK_CONTENT -> DiagFrameStatus.DARK_CONTENT
        StepFrameStatus.DISPLAY_MISMATCH -> DiagFrameStatus.DISP_MISMATCH
        StepFrameStatus.STALE_PROVENANCE -> DiagFrameStatus.STALE_PROV
    }

    private fun readCoreStepMetrics(controller: SessionController): Pair<Int?, DiagFrameStatus?> {
        return try {
            val count = controller.session.lastPrunedNodeCount().toInt()
            val status = mapFrameStatus(controller.session.lastFrameStatus())
            count to status
        } catch (_: Exception) {
            null to null
        }
    }

    private fun mapCoreState(state: AgentState): SessionLoopCoordinator.CoreState = when (state) {
        is AgentState.Listening, is AgentState.Thinking, is AgentState.Acting, is AgentState.Idle ->
            SessionLoopCoordinator.CoreState.LISTENING
        is AgentState.Paused -> SessionLoopCoordinator.CoreState.PAUSED
        is AgentState.WaitingConfirm -> SessionLoopCoordinator.CoreState.WAITING_CONFIRM
        is AgentState.Stopped -> SessionLoopCoordinator.CoreState.STOPPED
    }

    private fun executeSingleStepOnWorker(controller: SessionController): SessionLoopCoordinator.StepResult {
        if (!isCurrent(controller)) return SessionLoopCoordinator.StepResult.Stopped

        val a11y = AgentAccessibilityService.current()
            ?: run {
                val diag = LocalDiagnostic(DiagPhase.PRE, DiagCode.A11Y_DISCONNECTED)
                return SessionLoopCoordinator.StepResult.LocalPaused(diag)
            }

        val freshHudBounds = controller.hud.refreshBoundsSync()
        try {
            controller.session.setHudBounds(freshHudBounds)
        } catch (_: Exception) {
        }

        val geomBefore = controller.screenCapture.currentGeometry()
        if (!geomBefore.contentVisible || !geomBefore.geometryVerified) {
            return SessionLoopCoordinator.StepResult.NoFrameYet
        }

        val preObs = a11y.observeWindowReadiness(
            expectedDisplayId = geomBefore.displayId,
            displayHeightPx = geomBefore.height,
        )
        if (preObs.code != DiagCode.OK) {
            val diag = LocalDiagnostic(DiagPhase.PRE, preObs.code, preObs.capabilities, preObs.counts)
            return if (!diag.code.isProtected && diag.code.isTransientFocus) {
                SessionLoopCoordinator.StepResult.TransientFocusRetry(diag)
            } else {
                SessionLoopCoordinator.StepResult.LocalPaused(diag)
            }
        }
        val beforeSig = preObs.signature!!

        val sid = controller.session.sessionId().toLong()
        val epoch = controller.session.currentEpoch().toLong()
        val captureOutcome = controller.screenCapture.captureAndIngest(sid, epoch, controller.hud)
        if (!isCurrent(controller)) return SessionLoopCoordinator.StepResult.Stopped

        val captured = when (captureOutcome) {
            is CaptureOutcome.Captured -> captureOutcome
            is CaptureOutcome.NoFrameYet -> return SessionLoopCoordinator.StepResult.NoFrameYet
            is CaptureOutcome.HandoffFailed -> {
                val diag = LocalDiagnostic(
                    DiagPhase.CAP,
                    DiagCode.HUD_HANDOFF,
                    preObs.capabilities,
                    preObs.counts,
                )
                return SessionLoopCoordinator.StepResult.LocalPaused(diag)
            }
        }

        val capturedTree = a11y.captureTree(
            displayHeightPx = geomBefore.height,
            expectedDisplayId = geomBefore.displayId,
        )
        val afterObs = a11y.observeWindowReadiness(
            expectedDisplayId = geomBefore.displayId,
            displayHeightPx = geomBefore.height,
        )
        val geomAfter = controller.screenCapture.currentGeometry()
        if (!isCurrent(controller)) return SessionLoopCoordinator.StepResult.Stopped

        // Priority 1: Protected window/overlay/node ALWAYS fails closed immediately (zero retries).
        if (capturedTree.classification.code.isProtected) {
            val diag = LocalDiagnostic(
                DiagPhase.POST,
                capturedTree.classification.code,
                capturedTree.classification.capabilities,
                capturedTree.classification.counts,
                nodeCount = capturedTree.nodes.size,
            )
            return SessionLoopCoordinator.StepResult.LocalPaused(diag)
        }
        if (afterObs.code.isProtected) {
            val diag = LocalDiagnostic(
                DiagPhase.POST,
                afterObs.code,
                afterObs.capabilities,
                afterObs.counts,
                nodeCount = capturedTree.nodes.size,
            )
            return SessionLoopCoordinator.StepResult.LocalPaused(diag)
        }

        // Priority 2: Classification failure on captured tree or post-capture window snapshot.
        if (capturedTree.classification.code != DiagCode.OK) {
            val diag = LocalDiagnostic(
                DiagPhase.POST,
                capturedTree.classification.code,
                capturedTree.classification.capabilities,
                capturedTree.classification.counts,
                nodeCount = capturedTree.nodes.size,
            )
            return if (diag.code.isTransientFocus) {
                SessionLoopCoordinator.StepResult.TransientFocusRetry(diag)
            } else {
                SessionLoopCoordinator.StepResult.LocalPaused(diag)
            }
        }
        if (afterObs.code != DiagCode.OK) {
            val diag = LocalDiagnostic(
                DiagPhase.POST,
                afterObs.code,
                afterObs.capabilities,
                afterObs.counts,
                nodeCount = capturedTree.nodes.size,
            )
            return if (diag.code.isTransientFocus) {
                SessionLoopCoordinator.StepResult.TransientFocusRetry(diag)
            } else {
                SessionLoopCoordinator.StepResult.LocalPaused(diag)
            }
        }
        if (capturedTree.meta.treeTruncated) {
            val diag = LocalDiagnostic(
                DiagPhase.POST,
                DiagCode.TREE_TRUNCATED,
                afterObs.capabilities,
                afterObs.counts,
                nodeCount = capturedTree.nodes.size,
            )
            return SessionLoopCoordinator.StepResult.LocalPaused(diag)
        }

        val geometryChanged = geomBefore.width != geomAfter.width ||
            geomBefore.height != geomAfter.height ||
            geomBefore.rotationDegrees != geomAfter.rotationDegrees ||
            geomBefore.displayId != geomAfter.displayId
        if (geometryChanged || !geomAfter.contentVisible || !geomAfter.geometryVerified) {
            return SessionLoopCoordinator.StepResult.NoFrameYet
        }

        val afterSig = afterObs.signature
        val signaturesValidAndMatched = afterSig != null &&
            beforeSig == afterSig &&
            capturedTree.meta.activeAppWindowCount == 1u &&
            capturedTree.meta.activeWindowId == beforeSig.windowId &&
            capturedTree.meta.activeDisplayId == beforeSig.displayId &&
            capturedTree.meta.activeDisplayId == geomBefore.displayId &&
            capturedTree.meta.activePackage == beforeSig.packageName
        if (!signaturesValidAndMatched) {
            val diag = LocalDiagnostic(
                DiagPhase.POST,
                DiagCode.PRE_POST_MISMATCH,
                afterObs.capabilities,
                afterObs.counts,
            )
            return SessionLoopCoordinator.StepResult.TransientFocusRetry(diag)
        }

        if (!captured.hudHideVerified || captured.frameGeneration <= 0L || captured.frameTimestampNs <= 0L) {
            val diag = LocalDiagnostic(
                DiagPhase.CAP,
                DiagCode.FRAME_STALE,
                afterObs.capabilities,
                afterObs.counts,
            )
            return SessionLoopCoordinator.StepResult.LocalPaused(diag)
        }

        val correlatedMeta = capturedTree.meta.copy(
            windowChangedDuringCapture = false,
            provenanceVerified = capturedTree.meta.provenanceVerified,
            frameGeneration = captured.frameGeneration.toULong(),
            frameTimestampNs = captured.frameTimestampNs,
        )

        // Log ONLY status and frame generation (never screen content or UI text).
        controller.hud.updateStatus("Thinking (gen ${captured.frameGeneration})...")
        updateNotification(controller, "Thinking · gen=${captured.frameGeneration}")

        val outcome = try {
            controller.session.step(captured.frameId.toULong(), capturedTree.nodes, correlatedMeta)
        } catch (e: AgentException) {
            return mapStepException(controller, e)
        } catch (_: Exception) {
            val diag = LocalDiagnostic(DiagPhase.STEP, DiagCode.PROVIDER_ERR)
            controller.pendingStopDiag.set(diag)
            return SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification())
        }

        if (!isCurrent(controller)) return SessionLoopCoordinator.StepResult.Stopped

        return when (outcome) {
            is StepOutcome.ExecuteAction -> SessionLoopCoordinator.StepResult.ReadyToExecute(
                actionId = outcome.actionId,
                payload = PendingActionPayload(outcome.action, outcome.target),
            )
            is StepOutcome.NeedsConfirmation -> SessionLoopCoordinator.StepResult.NeedsConfirmation(
                confirmId = outcome.confirmation.confirmId,
                summary = outcome.confirmation.summary,
                reason = outcome.confirmation.reason,
                riskCategory = outcome.confirmation.riskCategory,
            )
            is StepOutcome.SkipUnchanged -> SessionLoopCoordinator.StepResult.SkipUnchanged
            is StepOutcome.Paused -> {
                val (nodeCount, frameStatus) = readCoreStepMetrics(controller)
                val diag = LocalDiagnostic.fromCoreReason(
                    outcome.reason,
                    afterObs.capabilities,
                    afterObs.counts,
                    nodeCount = nodeCount,
                    frameStatus = frameStatus,
                )
                SessionLoopCoordinator.StepResult.PausedByCore(diag.formatNotification(), diag)
            }
            is StepOutcome.Done -> SessionLoopCoordinator.StepResult.Done(outcome.summary)
            is StepOutcome.Stopped -> {
                val stopCode = try {
                    controller.session.lastStopCode()
                } catch (_: Exception) {
                    ""
                }
                val diag = LocalDiagnostic.fromStopCode(stopCode, DiagCode.SERVICE_DESTROYED)
                controller.pendingStopDiag.set(diag)
                recordEndDiag(this, diag.formatSummaryLine())
                SessionLoopCoordinator.StepResult.Stopped
            }
        }
    }

    private data class PendingActionPayload(
        val action: AgentAction,
        val target: ActionTargetBinding,
    )

    private fun resolveConfirmationOnWorker(
        controller: SessionController,
        confirmId: String,
        approved: Boolean,
        expiredByTimer: Boolean,
    ): SessionLoopCoordinator.ResolveResult {
        val a11y = AgentAccessibilityService.current()
        if (a11y != null) {
            val geom = controller.screenCapture.currentGeometry()
            val freshHud = controller.hud.refreshBoundsSync()
            try {
                controller.session.setHudBounds(freshHud)
            } catch (_: Exception) {
            }
            val liveTree = a11y.captureTree(
                displayHeightPx = geom.height,
                expectedDisplayId = geom.displayId,
            )
            try {
                controller.session.refreshSnapshot(liveTree.nodes, liveTree.meta)
            } catch (_: Exception) {
            }
        }

        val res = try {
            controller.session.resolve(confirmId, approved)
        } catch (e: Exception) {
            return if (controller.session.state() is AgentState.Stopped) {
                SessionLoopCoordinator.ResolveResult.FatalError("Stopped: ${e.message}")
            } else {
                SessionLoopCoordinator.ResolveResult.RejectedStale(e.message ?: "Confirmation error")
            }
        }

        if (!isCurrent(controller)) {
            return SessionLoopCoordinator.ResolveResult.FatalError("Stopped")
        }

        return when (res) {
            is ResolveOutcome.Approved -> SessionLoopCoordinator.ResolveResult.ApprovedReadyToExecute(
                actionId = res.actionId,
                payload = PendingActionPayload(res.action, res.target),
            )
            is ResolveOutcome.Denied -> SessionLoopCoordinator.ResolveResult.Denied(expiredByTimer)
            is ResolveOutcome.RejectedStale -> SessionLoopCoordinator.ResolveResult.RejectedStale(res.reason)
        }
    }

    private fun executeAndReportOnWorker(
        controller: SessionController,
        a11y: AgentAccessibilityService,
        actionId: String,
        action: AgentAction,
        target: ActionTargetBinding,
        expectedGeomSeq: Long,
    ): SessionLoopCoordinator.ExecutionResult {
        if (!isCurrent(controller) || !controller.coordinator.isGenerationCurrent(expectedGeomSeq)) {
            return SessionLoopCoordinator.ExecutionResult.AbortedStale
        }
        if (!KeyStoreVault.isConsentGranted(this)) {
            return SessionLoopCoordinator.ExecutionResult.FatalError("Stopped: privacy consent revoked")
        }

        val freshHud = controller.hud.refreshBoundsSync()
        try {
            controller.session.setHudBounds(freshHud)
        } catch (_: Exception) {
        }

        val liveGeom = controller.screenCapture.currentGeometry()
        val liveTree = a11y.captureTree(
            displayHeightPx = liveGeom.height,
            expectedDisplayId = liveGeom.displayId,
        )
        if (!isCurrent(controller) || !controller.coordinator.isGenerationCurrent(expectedGeomSeq)) {
            return SessionLoopCoordinator.ExecutionResult.AbortedStale
        }

        val preVerifyError: String? = if (!liveGeom.contentVisible || !liveGeom.geometryVerified) {
            "Capture geometry/visibility unverified before execution"
        } else {
            try {
                controller.session.verifyBeforeExecute(
                    actionId = actionId,
                    liveNodes = liveTree.nodes,
                    liveMeta = liveTree.meta,
                    liveDisplayWidth = liveGeom.width.toUInt(),
                    liveDisplayHeight = liveGeom.height.toUInt(),
                    liveRotationDegrees = liveGeom.rotationDegrees,
                    liveDisplayId = liveGeom.displayId,
                )
                null
            } catch (e: Exception) {
                e.message ?: "Live target verification failed before execution"
            }
        }

        val preDispatchGuard: () -> String? = {
            val layout = a11y.peekLiveWindowLayout(expectedDisplayId = liveGeom.displayId)
            val foreignAndOverlays = ArrayList<dev.agentdroid.uniffi.UiRect>(
                layout.foreignWindowRects.size + liveTree.meta.sensitiveOverlayRects.size,
            )
            foreignAndOverlays.addAll(layout.foreignWindowRects)
            foreignAndOverlays.addAll(liveTree.meta.sensitiveOverlayRects)
            DispatchGuard.validateBeforeSideEffect(
                action = action,
                target = target,
                stopped = controller.isStopped(),
                sessionGenerationMatches = activeControllerRef.get() === controller,
                coordinatorGenerationMatches = controller.coordinator.isGenerationCurrent(expectedGeomSeq),
                consentGranted = KeyStoreVault.isConsentGranted(this),
                liveGeometry = controller.screenCapture.currentGeometry(),
                liveSignature = layout.signature,
                activeWindowBounds = layout.activeWindowBounds,
                foreignWindowAndOverlayRects = foreignAndOverlays,
                hudBounds = controller.hud.currentBounds(),
                requiredTargetPackage = SessionFactory.REQUIRED_TARGET_PACKAGE,
                selfPackage = packageName,
            )
        }

        val result = if (preVerifyError != null) {
            val dispDiag = LocalDiagnostic(DiagPhase.DISP, DiagCode.DISP_GUARD)
            emitStatus(dispDiag.formatSummaryLine())
            ActionExecutionResult(
                success = false,
                message = "Pre-execution live verification rejected action",
            )
        } else {
            val guardError = preDispatchGuard()
            if (guardError != null) {
                val dispDiag = LocalDiagnostic(DiagPhase.DISP, DiagCode.DISP_GUARD)
                emitStatus(dispDiag.formatSummaryLine())
                if (!isCurrent(controller) || !controller.coordinator.isGenerationCurrent(expectedGeomSeq)) {
                    return SessionLoopCoordinator.ExecutionResult.AbortedStale
                }
                ActionExecutionResult(
                    success = false,
                    message = "Dispatch guard rejected action",
                )
            } else {
                controller.hud.updateStatus("Acting...")
                updateNotification(controller, "Acting...")
                a11y.executeAction(
                    action = action,
                    target = target,
                    isCancelled = { !isCurrent(controller) || !controller.coordinator.isGenerationCurrent(expectedGeomSeq) },
                    preDispatchGuard = preDispatchGuard,
                )
            }
        }

        if (!isCurrent(controller) || !controller.coordinator.isGenerationCurrent(expectedGeomSeq)) {
            return SessionLoopCoordinator.ExecutionResult.AbortedStale
        }

        return try {
            controller.session.report(actionId, result)
            SessionLoopCoordinator.ExecutionResult.CompletedContinue
        } catch (e: Exception) {
            SessionLoopCoordinator.ExecutionResult.FatalError("Report error: ${e.message}")
        }
    }

    private fun mapStepException(
        controller: SessionController,
        e: AgentException,
    ): SessionLoopCoordinator.StepResult {
        val msg = e.message ?: e::class.java.simpleName
        val coreState = try {
            controller.session.state()
        } catch (_: Exception) {
            AgentState.Stopped
        }
        // If Rust transitioned terminally to Stopped (e.g. max_steps exhausted), NEVER retry.
        if (coreState is AgentState.Stopped) {
            val stopCode = try {
                controller.session.lastStopCode()
            } catch (_: Exception) {
                ""
            }
            val diag = LocalDiagnostic.fromStopCode(stopCode, DiagCode.PROVIDER_ERR)
            controller.pendingStopDiag.set(diag)
            recordEndDiag(this, diag.formatSummaryLine())
            return SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification())
        }
        return when (e) {
            is AgentException.Cancelled -> SessionLoopCoordinator.StepResult.Stopped
            is AgentException.Timeout -> {
                val (nodeCount, frameStatus) = readCoreStepMetrics(controller)
                val diag = LocalDiagnostic(
                    DiagPhase.STEP,
                    DiagCode.MODEL_TIMEOUT,
                    nodeCount = nodeCount,
                    frameStatus = frameStatus,
                )
                SessionLoopCoordinator.StepResult.PausedByCore(diag.formatNotification(), diag)
            }
            is AgentException.LoopDetected -> {
                val (nodeCount, frameStatus) = readCoreStepMetrics(controller)
                val diag = LocalDiagnostic(
                    DiagPhase.STEP,
                    DiagCode.LOOP_DETECTED,
                    nodeCount = nodeCount,
                    frameStatus = frameStatus,
                )
                SessionLoopCoordinator.StepResult.PausedByCore(diag.formatNotification(), diag)
            }
            is AgentException.SafetyBlocked ->
                SessionLoopCoordinator.StepResult.RetryableStepError("STEP:DISP_GUARD · Safety blocked action", 500L)
            is AgentException.InvalidToolResponse ->
                SessionLoopCoordinator.StepResult.RetryableStepError("STEP:PROVIDER_ERR · Model returned invalid action", 400L)
            else -> {
                val diag = LocalDiagnostic(DiagPhase.STOP, DiagCode.PROVIDER_ERR)
                controller.pendingStopDiag.set(diag)
                SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification())
            }
        }
    }

    private fun stopController(
        controller: SessionController,
        endDiag: LocalDiagnostic,
        displayReason: String? = null,
    ) {
        val wasActive = activeControllerRef.compareAndSet(controller, null)
        if (wasActive) {
            recordEndDiag(this, endDiag.formatSummaryLine())
        }
        val transientSummary = if (endDiag.code == DiagCode.DONE) {
            controller.pendingDoneSummary.get()
        } else {
            controller.pendingDoneSummary.set(null)
            null
        }
        controller.stopAndTeardown(endDiag)
        if (wasActive) {
            publishUiSnapshot(
                SessionUiSnapshot(
                    phase = SessionUiPhase.IDLE,
                    statusText = displayReason ?: endDiag.formatSummaryLine(),
                    transientDoneSummary = transientSummary,
                ),
            )
            stopServiceCleanly()
        }
    }

    fun stopActiveSession(endDiag: LocalDiagnostic) {
        val controller = activeControllerRef.getAndSet(null)
        val hadPendingStart = startInFlight.getAndSet(false)
        // Do not overwrite persisted Last Session End when stopping while already idle.
        if (controller == null && !hadPendingStart) {
            if (endDiag.code == DiagCode.CONSENT_REVOKED) {
                clearTransientDoneSummary()
            }
            stopServiceCleanly()
            return
        }
        recordEndDiag(this, endDiag.formatSummaryLine())
        controller?.pendingDoneSummary?.set(null)
        controller?.stopAndTeardown(endDiag)
        publishUiSnapshot(
            SessionUiSnapshot(
                phase = SessionUiPhase.IDLE,
                statusText = endDiag.formatSummaryLine(),
                transientDoneSummary = null,
            ),
        )
        stopServiceCleanly()
    }

    fun stopActiveSession(reason: String) {
        stopActiveSession(LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP))
    }

    private fun stopServiceCleanly() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val active = activeControllerRef.getAndSet(null)
        if (active != null) {
            val diag = LocalDiagnostic(DiagPhase.STOP, DiagCode.SERVICE_DESTROYED)
            recordEndDiag(this, diag.formatSummaryLine())
            active.stopAndTeardown(diag)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val active = activeControllerRef.getAndSet(null)
        if (active != null) {
            val diag = active.pendingStopDiag.get()
                ?: LocalDiagnostic(DiagPhase.STOP, DiagCode.SERVICE_DESTROYED)
            recordEndDiag(this, diag.formatSummaryLine())
            active.stopAndTeardown(diag)
        }
        activeServiceRef.compareAndSet(this, null)
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "AgentDroid Active Session",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows active screen-agent session status and emergency Stop control."
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, SessionService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_STOP_CODE, DiagCode.USER_STOP_NOTIF.name)
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("AgentDroid Active")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setContentIntent(contentPending)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "STOP",
                    stopPending,
                ).build(),
            )
            .build()
    }

    private fun updateNotification(controller: SessionController, text: String) {
        if (!isCurrent(controller)) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "dev.agentdroid.action.START_SESSION"
        const val ACTION_STOP = "dev.agentdroid.action.STOP_SESSION"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_MODEL = "model"
        const val EXTRA_MAX_STEPS = "max_steps"
        const val EXTRA_STOP_CODE = "stop_code"

        private const val CHANNEL_ID = "agentdroid_session_channel"
        private const val NOTIFICATION_ID = 4101
        private const val CONFIRM_TTL_MS = 30_000L
        private const val VISIBILITY_RECOVERY_TIMEOUT_MS = 10_000L
        private const val MAX_SESSION_DURATION_MS = 180_000L
        private const val MAX_EMPTY_FRAME_RETRIES = 20
        private const val MAX_TRANSIENT_DONE_CHARS = 4000

        private val activeServiceRef = AtomicReference<SessionService?>(null)
        private val startInFlight = AtomicBoolean(false)
        private val latestUiSnapshotRef = AtomicReference(SessionUiSnapshot())
        private val latestPauseDiagRef = AtomicReference<String?>(null)
        private val latestEndDiagRef = AtomicReference<String?>(null)

        @Volatile
        var statusListener: ((String) -> Unit)? = null

        @Volatile
        var uiSnapshotListener: ((SessionUiSnapshot) -> Unit)? = null

        fun isRunning(): Boolean = activeServiceRef.get()?.activeControllerRef?.get()?.let { !it.isStopped() } == true

        fun isActiveOrPending(): Boolean = isRunning() || startInFlight.get()

        fun latestUiSnapshot(): SessionUiSnapshot = latestUiSnapshotRef.get()

        fun latestStatus(): String = latestUiSnapshotRef.get().statusText

        fun latestPauseDiag(context: Context): String =
            latestPauseDiagRef.get() ?: KeyStoreVault.loadLastPauseDiag(context)

        fun latestEndDiag(context: Context): String =
            latestEndDiagRef.get() ?: KeyStoreVault.loadLastEndDiag(context)

        fun clearTransientDoneSummary() {
            while (true) {
                val cur = latestUiSnapshotRef.get()
                if (cur.transientDoneSummary == null) return
                val updated = cur.copy(transientDoneSummary = null)
                if (latestUiSnapshotRef.compareAndSet(cur, updated)) {
                    uiSnapshotListener?.invoke(updated)
                    return
                }
            }
        }

        fun cancelPendingStartIfIdle(): Boolean {
            if (isRunning()) return false
            val cancelled = startInFlight.compareAndSet(true, false)
            if (cancelled) {
                publishUiSnapshot(
                    SessionUiSnapshot(
                        phase = SessionUiPhase.IDLE,
                        statusText = "Permintaan mulai sesi dibatalkan.",
                        transientDoneSummary = null,
                    ),
                )
            }
            return cancelled
        }

        internal fun resetUiSnapshotForTests(snapshot: SessionUiSnapshot = SessionUiSnapshot()) {
            startInFlight.set(false)
            latestUiSnapshotRef.set(snapshot)
            latestEndDiagRef.set(null)
            latestPauseDiagRef.set(null)
        }

        fun requestEmergencyStop(endDiag: LocalDiagnostic) {
            if (!isActiveOrPending()) {
                if (endDiag.code == DiagCode.CONSENT_REVOKED) {
                    clearTransientDoneSummary()
                }
                return
            }
            activeServiceRef.get()?.stopActiveSession(endDiag) ?: cancelPendingStartIfIdle()
        }

        fun requestEmergencyStop(reason: String = "Emergency stop triggered") {
            requestEmergencyStop(LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP))
        }

        private fun recordPauseDiag(context: Context, line: String) {
            val clean = line.take(160)
            latestPauseDiagRef.set(clean)
            try {
                KeyStoreVault.saveLastPauseDiag(context, clean)
            } catch (_: Exception) {
            }
        }

        private fun recordEndDiag(context: Context, line: String) {
            val clean = line.take(160)
            latestEndDiagRef.set(clean)
            try {
                KeyStoreVault.saveLastEndDiag(context, clean)
            } catch (_: Exception) {
            }
        }

        private fun publishUiSnapshot(snapshot: SessionUiSnapshot) {
            latestUiSnapshotRef.set(snapshot)
            uiSnapshotListener?.invoke(snapshot)
            statusListener?.invoke(snapshot.statusText)
        }

        private fun emitStatus(status: String) {
            val cur = latestUiSnapshotRef.get()
            publishUiSnapshot(cur.copy(statusText = status))
        }
    }
}
