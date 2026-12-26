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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import dev.agentdroid.uniffi.SessionDiagnosticsSnapshot
import dev.agentdroid.uniffi.StepFrameStatus
import dev.agentdroid.uniffi.StepOutcome
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

open class SessionService : Service() {

    // Main-thread-owned Android service lifecycle state (never mutated off the main thread).
    private val mainHandler = Handler(Looper.getMainLooper())
    private var destroyedOnMain: Boolean = false
    private var isForegroundOnMain: Boolean = false
    private var latestReceivedStartId: Int = 0
    private var latestAcceptedGenOnMain: Long = 0L

    /**
     * Per-session isolated controller with monotonic generation. Fast Stop -> Start creates a new
     * controller so old callbacks/workers can never touch the new session.
     */
    private class SessionController(
        override val generation: Long,
        override val attemptId: Long,
        override val consentEpochAtStart: Long,
        @Volatile var sessionId: Long,
        @Volatile var session: Session,
        val hud: Hud,
        val screenCapture: ScreenCapture,
        val worker: ExecutorService,
        val timer: ScheduledExecutorService,
        val model: String,
        val maxSteps: Int,
        @Volatile var voiceMode: Boolean,
        val voiceController: VoiceController?,
        @Volatile var liveController: GeminiLiveController? = null,
    ) : SessionLifecycleStore.SessionHandle {
        val stopped = AtomicBoolean(false)
        private val pendingStopDiagRef = AtomicReference<LocalDiagnostic?>(null)
        // Volatile RAM-only Done summary from provider; never logged, persisted, or shown on HUD.
        private val pendingDoneSummaryRef = AtomicReference<String?>(null)
        @Volatile var startedAtElapsedMs: Long = SystemClock.elapsedRealtime()
        lateinit var coordinator: SessionLoopCoordinator

        fun isStopped(): Boolean = stopped.get()

        override fun pendingStopDiag(): LocalDiagnostic? = pendingStopDiagRef.get()

        override fun setPendingStopDiag(diag: LocalDiagnostic) {
            pendingStopDiagRef.set(diag)
        }

        override fun pendingDoneSummary(): String? = pendingDoneSummaryRef.get()

        override fun setPendingDoneSummary(summary: String?) {
            pendingDoneSummaryRef.set(summary)
        }

        override fun stopAndTeardown(endDiag: LocalDiagnostic?) {
            if (!stopped.compareAndSet(false, true)) return
            if (endDiag != null) {
                pendingStopDiagRef.compareAndSet(null, endDiag)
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
            liveController?.stop()
            hud.hideConfirmation()
            hud.dismiss()
            if (voiceController != null) {
                val spokenNotice = endDiag?.code?.let(::spokenNoticeForTerminalDiag)
                val doneSummary = if (endDiag?.code == DiagCode.DONE) pendingDoneSummary() else null
                when {
                    spokenNotice != null -> voiceController.speakThenDestroy(spokenNotice)
                    !doneSummary.isNullOrBlank() -> voiceController.speakThenDestroy(doneSummary)
                    else -> voiceController.destroy()
                }
            }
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef.set(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestReceivedStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                val rawCode = intent.getStringExtra(EXTRA_STOP_CODE).orEmpty()
                val code = DiagCode.values().find { it.name == rawCode } ?: DiagCode.USER_STOP_NOTIF
                val res = if (code == DiagCode.CONSENT_REVOKED) {
                    lifecycle.onConsentRevoked()
                } else {
                    lifecycle.terminateAnyActiveOrStarting(
                        LocalDiagnostic(DiagPhase.STOP, code),
                        cancelPendingToo = true,
                        preferPendingDiag = false,
                    )
                }
                applyTransition(
                    res,
                    callStopService = true,
                    expectedGen = res.sessionGen.takeIf { it > 0L },
                    requestedStartId = startId,
                )
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val attemptId = intent.getLongExtra(EXTRA_START_ATTEMPT_ID, -1L)
                val claim = lifecycle.claimStartAttempt(
                    attemptId = attemptId,
                    consentGrantedNow = KeyStoreVault.isConsentGranted(this),
                )
                // Reject un-dispatched, cancelled, late, duplicate, or redelivered start intents
                // BEFORE startForeground, getMediaProjection, or touching any session/data.
                if (!claim.accepted) {
                    scheduleServiceCleanupOnMain(expectedGen = null, requestedStartId = startId)
                    return START_NOT_STICKY
                }
                latestAcceptedGenOnMain = claim.sessionGen
                dispatchSnapshot(claim.snapshotToNotify)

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
                val voiceMode = intent.getBooleanExtra(EXTRA_VOICE_MODE, false)
                val voiceStandby = intent.getBooleanExtra(EXTRA_VOICE_STANDBY, false)
                val liveMode = intent.getBooleanExtra(EXTRA_LIVE_MODE, false)

                if (resultCode != Activity.RESULT_OK || projectionData == null || (!voiceStandby && !liveMode && command.isEmpty())) {
                    failStarting(
                        claim.sessionGen,
                        DiagCode.START_FAILED,
                        "Cannot start: missing MediaProjection permission or command.",
                        startId,
                    )
                    return START_NOT_STICKY
                }
                if (maxSteps < KeyStoreVault.MIN_MAX_STEPS || maxSteps > KeyStoreVault.MAX_MAX_STEPS) {
                    failStarting(
                        claim.sessionGen,
                        DiagCode.START_FAILED,
                        "Cannot start: invalid max_steps ($maxSteps).",
                        startId,
                    )
                    return START_NOT_STICKY
                }

                // Android 14 STRICT requirement: call startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection().
                try {
                    val notif = buildNotification(if (liveMode) "Menghubungkan Gemini Live..." else "Starting session...")
                    val fgsType = if (
                        liveMode &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        VoiceController.hasRecordAudioPermission(this)
                    ) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    }
                    startForeground(
                        NOTIFICATION_ID,
                        notif,
                        fgsType,
                    )
                    isForegroundOnMain = true
                } catch (_: Exception) {
                    failStarting(claim.sessionGen, DiagCode.START_FAILED, "startForeground failed.", startId)
                    return START_NOT_STICKY
                }

                beginSession(
                    sessionGen = claim.sessionGen,
                    attemptId = claim.attemptId,
                    consentEpochAtStart = claim.consentEpochAtStart,
                    resultCode = resultCode,
                    projectionData = projectionData,
                    command = command,
                    model = model,
                    maxSteps = maxSteps,
                    voiceMode = voiceMode,
                    voiceStandby = voiceStandby,
                    liveMode = liveMode,
                    startId = startId,
                )
                return START_NOT_STICKY
            }
            else -> {
                scheduleServiceCleanupOnMain(expectedGen = null, requestedStartId = startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun isCurrent(controller: SessionController): Boolean =
        !controller.isStopped() && lifecycle.isActiveHandle(controller)

    private fun beginSession(
        sessionGen: Long,
        attemptId: Long,
        consentEpochAtStart: Long,
        resultCode: Int,
        projectionData: Intent,
        command: String,
        model: String,
        maxSteps: Int,
        voiceMode: Boolean,
        voiceStandby: Boolean = false,
        liveMode: Boolean = false,
        startId: Int,
    ) {
        if (!lifecycle.isStartingCurrent(sessionGen)) {
            scheduleServiceCleanupOnMain(expectedGen = sessionGen, requestedStartId = startId)
            return
        }

        if (!KeyStoreVault.isConsentGranted(this)) {
            failStarting(
                sessionGen,
                DiagCode.CONSENT_REVOKED,
                "Explicit privacy consent is required before starting.",
                startId,
            )
            return
        }

        val apiKey = if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            ""
        } else {
            val loaded = KeyStoreVault.loadApiKey(this)
            if (loaded.isNullOrBlank()) {
                failStarting(
                    sessionGen,
                    DiagCode.START_FAILED,
                    "No Gemini API key stored in Android Keystore.",
                    startId,
                )
                return
            }
            loaded
        }

        if (!AgentAccessibilityService.isConnected()) {
            failStarting(
                sessionGen,
                DiagCode.A11Y_DISCONNECTED,
                "Accessibility Service is not enabled.",
                startId,
            )
            return
        }

        if (!lifecycle.isStartingCurrent(sessionGen)) {
            scheduleServiceCleanupOnMain(expectedGen = sessionGen, requestedStartId = startId)
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpm.getMediaProjection(resultCode, projectionData)
        } catch (_: Exception) {
            failStarting(sessionGen, DiagCode.PROJ_REVOKED, "MediaProjection initialization failed.", startId)
            return
        }

        if (projection == null) {
            failStarting(sessionGen, DiagCode.PROJ_REVOKED, "MediaProjection returned null.", startId)
            return
        }

        val rustSession = try {
            SessionFactory.createSession(
                config = SessionConfig(
                    model = model,
                    maxSteps = maxSteps.toUInt(),
                    stepTimeoutMs = 40_000uL,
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
            failStarting(sessionGen, DiagCode.START_FAILED, "Failed to initialize Rust session.", startId)
            return
        }

        if (liveMode) {
            try {
                rustSession.start("Gemini Live voice session")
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
                failStarting(sessionGen, DiagCode.START_FAILED, "Failed to start Live session.", startId)
                return
            }
        } else if (!voiceStandby) {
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
                failStarting(sessionGen, DiagCode.START_FAILED, "Failed to start session.", startId)
                return
            }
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
                    if (isCurrent(c)) {
                        val live = c.liveController
                        if (live != null) {
                            live.onConfirmationDecision(confirmId, approved)
                        } else {
                            c.coordinator.onConfirmationDecision(confirmId, approved)
                        }
                    }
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
            onMicRequested = {
                controllerHolder.get()?.let { c ->
                    if (isCurrent(c)) {
                        val live = c.liveController
                        if (live != null) {
                            live.toggleMute()
                        } else {
                            onHudMicPressed(c)
                        }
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
            failStarting(
                sessionGen,
                DiagCode.HUD_HANDOFF,
                "Failed to display HUD overlay (check overlay permission).",
                startId,
            )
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
            onGeometryChanged = { reason, ready ->
                controllerHolder.get()?.let { c ->
                    if (isCurrent(c)) {
                        val live = c.liveController
                        if (live != null) {
                            live.onDisplayGeometryChanged(reason, ready)
                        } else {
                            c.hud.onDisplayGeometryChanged()
                            c.coordinator.onGeometryOrVisibilityChanged(reason)
                        }
                    }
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
            failStarting(sessionGen, DiagCode.START_FAILED, "Failed to start ScreenCapture.", startId)
            return
        }

        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AgentDroid-Loop-$sessionGen").apply { isDaemon = true }
        }
        val timer = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AgentDroid-Timer-$sessionGen").apply { isDaemon = true }
        }

        val rustSessionId = try {
            rustSession.sessionId().toLong()
        } catch (_: Exception) {
            0L
        }

        val canUseVoice = VoiceController.hasRecordAudioPermission(this) &&
            VoiceController.isSpeechRecognitionAvailable(this)
        val vc = if (!liveMode && (voiceStandby || voiceMode || (canUseVoice && KeyStoreVault.isVoiceTtsEnabled(this)))) {
            VoiceController(this)
        } else {
            null
        }

        val controller = SessionController(
            generation = sessionGen,
            attemptId = attemptId,
            consentEpochAtStart = consentEpochAtStart,
            sessionId = rustSessionId,
            session = rustSession,
            hud = overlay,
            screenCapture = capture,
            worker = exec,
            timer = timer,
            model = model,
            maxSteps = maxSteps,
            voiceMode = voiceMode,
            voiceController = vc,
        )
        controller.coordinator = buildCoordinator(controller)
        if (liveMode) {
            val liveModel = KeyStoreVault.loadLiveModel(this)
            controller.liveController = GeminiLiveController(
                context = this,
                apiKey = apiKey,
                model = liveModel,
                session = rustSession,
                hud = overlay,
                screenCapture = capture,
                isStillCurrent = { isCurrent(controller) },
                onUpdateNotification = { text -> updateNotification(controller, text) },
                onFatalError = { code, _ ->
                    if (isCurrent(controller)) {
                        stopController(controller, LocalDiagnostic(DiagPhase.STOP, code))
                    }
                },
            )
        }
        controllerHolder.set(controller)

        val attached = lifecycle.attachActiveHandle(
            handle = controller,
            statusText = "Aktif · Mendengarkan (${SessionFactory.MODE_LABEL}, maks $maxSteps langkah)",
        )
        if (!attached.accepted) {
            controller.stopAndTeardown()
            scheduleServiceCleanupOnMain(expectedGen = sessionGen, requestedStartId = startId)
            return
        }

        val sidSuffix = if (controller.sessionId > 0L) " (sid=${controller.sessionId})" else ""
        recordPauseDiag(this, "None$sidSuffix")
        recordEndDiag(this, "Running$sidSuffix")
        dispatchSnapshot(attached.snapshotToNotify)
        if (liveMode) {
            updateNotification(controller, "Live · Menghubungkan...")
            controller.liveController?.start()
        } else if (voiceStandby) {
            updateNotification(controller, "Siaga suara · Ketuk Mic di HUD atau Stop")
            controller.coordinator.enterVoiceStandbyImmediate()
            mainHandler.postDelayed(
                {
                    if (isCurrent(controller) && controller.voiceController?.isListening != true) {
                        onHudMicPressed(controller)
                    }
                },
                450L,
            )
        } else {
            updateNotification(controller, "Listening · Tap Stop or Volume key to abort")
            if (controller.voiceMode) {
                controller.voiceController?.speak("Siap.")
            }
            controller.coordinator.startInitialLoop(delayMs = 300L)
        }
    }

    private fun canShowHudMic(controller: SessionController): Boolean =
        controller.voiceController != null &&
            VoiceController.hasRecordAudioPermission(this) &&
            VoiceController.isSpeechRecognitionAvailable(this)

    private fun onHudMicPressed(controller: SessionController) {
        val vc = controller.voiceController ?: return
        if (vc.isListening) {
            vc.stopListening()
            return
        }
        if (!VoiceController.hasRecordAudioPermission(this)) {
            controller.hud.updateStatus("Izin mikrofon diperlukan", showMic = false)
            return
        }
        controller.coordinator.onVoiceCommandRequested()
        controller.hud.updateStatus("Mendengarkan...", showMic = true, micListening = true)
        vc.startListening(
            onStateChanged = { listening ->
                if (isCurrent(controller)) {
                    controller.hud.updateStatus(
                        status = if (listening) "Mendengarkan..." else "Memproses suara...",
                        showMic = true,
                        micListening = listening,
                    )
                }
            },
            onPartialText = { _ ->
                // Never log or persist partial transcripts; keep concise status indicator.
                if (isCurrent(controller)) {
                    controller.hud.updateStatus("Mendengarkan...", showMic = true, micListening = true)
                }
            },
            onFinalText = { spokenText ->
                if (isCurrent(controller)) {
                    handleNewVoiceCommandOnActiveSession(controller, spokenText)
                }
            },
            onError = { msg ->
                if (isCurrent(controller)) {
                    controller.coordinator.onVoiceCommandCancelled(msg)
                    controller.hud.updateStatus(msg, showMic = canShowHudMic(controller), micListening = false)
                }
            },
        )
    }

    private fun handleNewVoiceCommandOnActiveSession(controller: SessionController, spokenText: String) {
        if (!isCurrent(controller)) return
        if (!KeyStoreVault.isConsentGranted(this)) {
            stopController(controller, LocalDiagnostic(DiagPhase.STOP, DiagCode.CONSENT_REVOKED))
            return
        }
        if (VoiceCommandParser.isStopCommand(spokenText)) {
            stopController(controller, LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_HUD))
            return
        }
        controller.worker.execute {
            if (!isCurrent(controller)) return@execute
            val apiKey = if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
                ""
            } else {
                val loaded = KeyStoreVault.loadApiKey(this)
                if (loaded.isNullOrBlank()) {
                    stopController(controller, LocalDiagnostic(DiagPhase.STOP, DiagCode.START_FAILED))
                    return@execute
                }
                loaded
            }
            val oldSession = controller.session
            val newSession = try {
                SessionFactory.createSession(
                    config = SessionConfig(
                        model = controller.model,
                        maxSteps = controller.maxSteps.toUInt(),
                        stepTimeoutMs = 40_000uL,
                        appPackage = packageName,
                        consentGranted = true,
                        confirmTtlMs = CONFIRM_TTL_MS.toULong(),
                        maxSessionDurationMs = MAX_SESSION_DURATION_MS.toULong(),
                    ),
                    apiKey = apiKey,
                )
            } catch (_: Exception) {
                controller.coordinator.onVoiceCommandCancelled("Gagal memulai perintah baru")
                return@execute
            }
            try {
                newSession.start(spokenText.trim())
            } catch (_: Exception) {
                try {
                    newSession.stop()
                    newSession.close()
                } catch (_: Exception) {
                }
                controller.coordinator.onVoiceCommandCancelled("Gagal memulai perintah baru")
                return@execute
            }
            if (!isCurrent(controller)) {
                try {
                    newSession.stop()
                    newSession.close()
                } catch (_: Exception) {
                }
                return@execute
            }
            controller.session = newSession
            controller.startedAtElapsedMs = SystemClock.elapsedRealtime()
            controller.sessionId = try {
                newSession.sessionId().toLong()
            } catch (_: Exception) {
                0L
            }
            controller.voiceMode = true
            try {
                oldSession.stop()
                oldSession.close()
            } catch (_: Exception) {
            }
            try {
                newSession.setHudBounds(controller.hud.refreshBoundsSync())
            } catch (_: Exception) {
            }
            val sidSuffix = if (controller.sessionId > 0L) " (sid=${controller.sessionId})" else ""
            recordPauseDiag(this, "None$sidSuffix")
            recordEndDiag(this, "Running$sidSuffix")
            controller.voiceController?.speak("Siap.")
            controller.coordinator.resetForNewVoiceCommand(initialDelayMs = 250L)
        }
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
                        ?: run {
                            val diag = enrichDiagnostic(controller, LocalDiagnostic(DiagPhase.STOP, DiagCode.BRIDGE_ERR))
                            controller.setPendingStopDiag(diag)
                            return SessionLoopCoordinator.ExecutionResult.FatalError(diag.formatNotification(), diag)
                        }
                    val a11y = AgentAccessibilityService.current()
                        ?: run {
                            val diag = enrichDiagnostic(controller, LocalDiagnostic(DiagPhase.STOP, DiagCode.A11Y_DISCONNECTED))
                            controller.setPendingStopDiag(diag)
                            return SessionLoopCoordinator.ExecutionResult.FatalError(diag.formatNotification(), diag)
                        }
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
                    val showMic = !showActionButton && canShowHudMic(controller)
                    controller.hud.updateStatus(
                        status = status,
                        showResume = showActionButton,
                        resumeButtonLabel = actionButtonLabel,
                        showMic = showMic,
                        micListening = controller.voiceController?.isListening == true,
                    )
                }

                override fun keepAliveOnDone(): Boolean =
                    (controller.voiceMode || KeyStoreVault.isVoiceTtsEnabled(this@SessionService)) &&
                        canShowHudMic(controller)

                override fun onVoiceStandbyEntered(summary: String) {
                    controller.hud.updateStatus(
                        status = getString(R.string.voice_standby_hint),
                        showResume = false,
                        showMic = true,
                        micListening = false,
                    )
                    controller.voiceController?.speak(summary)
                }

                override fun onVoiceEventSpeak(text: String) {
                    if (controller.voiceMode || KeyStoreVault.isVoiceTtsEnabled(this@SessionService)) {
                        controller.voiceController?.speak(text)
                    }
                }

                override fun updateNotification(text: String) {
                    this@SessionService.updateNotification(controller, text)
                }

                override fun emitStatus(status: String) {
                    val res = lifecycle.updateActiveStatusText(controller, status)
                    dispatchSnapshot(res.snapshotToNotify)
                }

                override fun onSessionPhaseChanged(phase: SessionUiPhase, statusText: String) {
                    // Terminal IDLE is published strictly once via onTerminalStop -> stopController.
                    if (phase == SessionUiPhase.IDLE) return
                    val res = lifecycle.updateNonTerminalPhase(controller, phase, statusText)
                    dispatchSnapshot(res.snapshotToNotify)
                }

                override fun onSessionDoneSummary(summary: String) {
                    if (!lifecycle.isActiveHandle(controller)) return
                    controller.setPendingDoneSummary(
                        summary.trim().take(SessionLifecycleStore.MAX_TRANSIENT_DONE_CHARS).ifBlank { null },
                    )
                }

                override fun onTerminalStop(reason: String) {
                    val diag = controller.pendingStopDiag()
                        ?: controller.coordinator.lastEndDiagnostic
                        ?: LocalDiagnostic(DiagPhase.STOP, DiagCode.SERVICE_DESTROYED)
                    stopController(controller, diag)
                }

                override fun recordPauseDiagnostic(diagnostic: LocalDiagnostic) {
                    if (!lifecycle.isActiveHandle(controller)) return
                    recordPauseDiag(this@SessionService, enrichDiagnostic(controller, diagnostic).formatSummaryLine())
                }

                override fun recordEndDiagnostic(diagnostic: LocalDiagnostic) {
                    if (!lifecycle.isActiveHandle(controller)) return
                    controller.setPendingStopDiag(enrichDiagnostic(controller, diagnostic))
                }
            },
            confirmTtlMs = CONFIRM_TTL_MS,
            visibilityRecoveryTimeoutMs = VISIBILITY_RECOVERY_TIMEOUT_MS,
            maxEmptyFrameRetries = MAX_EMPTY_FRAME_RETRIES,
            voiceStandbyTimeoutMs = VOICE_STANDBY_TIMEOUT_MS,
        )
    }

    private fun failStarting(sessionGen: Long, code: DiagCode, fallbackMessage: String, startId: Int) {
        val diag = LocalDiagnostic(DiagPhase.STOP, code)
        val res = lifecycle.failStartingSession(
            sessionGen = sessionGen,
            endDiag = diag,
            statusText = "${diag.formatCompact()} · $fallbackMessage",
        )
        applyTransition(
            res,
            callStopService = res.accepted,
            expectedGen = sessionGen,
            requestedStartId = startId,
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

    private fun readDiagnosticsSnapshotSafe(controller: SessionController): SessionDiagnosticsSnapshot? {
        return try {
            controller.session.diagnosticsSnapshot()
        } catch (_: Exception) {
            null
        }
    }

    private fun enrichDiagnostic(
        controller: SessionController,
        diag: LocalDiagnostic,
        includeFailureDetails: Boolean = false,
    ): LocalDiagnostic {
        if (diag.telemetry != null) return diag
        val tel = SessionErrorMapper.telemetryFromSnapshot(
            snapshot = readDiagnosticsSnapshotSafe(controller),
            fallbackSessionId = controller.sessionId,
            includeFailureDetails = includeFailureDetails,
        )
        return diag.copy(telemetry = tel)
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
        controller.hud.updateStatus("Berpikir (langkah ${captured.frameGeneration})...", showMic = canShowHudMic(controller))
        updateNotification(controller, "Berpikir · gen=${captured.frameGeneration}")

        val outcome = try {
            controller.session.step(captured.frameId.toULong(), capturedTree.nodes, correlatedMeta)
        } catch (e: AgentException) {
            return mapStepException(controller, e)
        } catch (e: LinkageError) {
            val diag = SessionErrorMapper.mapBridgeException(
                e,
                readDiagnosticsSnapshotSafe(controller),
                controller.sessionId,
            )
            controller.setPendingStopDiag(diag)
            return SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification(), diag)
        } catch (e: Exception) {
            val diag = SessionErrorMapper.mapBridgeException(
                e,
                readDiagnosticsSnapshotSafe(controller),
                controller.sessionId,
            )
            controller.setPendingStopDiag(diag)
            return SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification(), diag)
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
                val diag = enrichDiagnostic(
                    controller,
                    LocalDiagnostic.fromCoreReason(
                        outcome.reason,
                        afterObs.capabilities,
                        afterObs.counts,
                        nodeCount = nodeCount,
                        frameStatus = frameStatus,
                    ),
                )
                SessionLoopCoordinator.StepResult.PausedByCore(diag.formatNotification(), diag)
            }
            is StepOutcome.Done -> {
                val diag = enrichDiagnostic(controller, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE))
                SessionLoopCoordinator.StepResult.Done(outcome.summary, diag)
            }
            is StepOutcome.Stopped -> {
                val stopCode = try {
                    controller.session.lastStopCode()
                } catch (_: Exception) {
                    ""
                }
                val diag = enrichDiagnostic(
                    controller,
                    LocalDiagnostic.fromStopCode(stopCode, DiagCode.SERVICE_DESTROYED),
                    includeFailureDetails = true,
                )
                controller.setPendingStopDiag(diag)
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
            val layout = a11y.peekLiveWindowLayout(
                expectedDisplayId = liveGeom.displayId,
                displayHeightPx = liveGeom.height,
            )
            val foreignAndOverlays = ArrayList<dev.agentdroid.uniffi.UiRect>(
                layout.foreignWindowRects.size + liveTree.meta.sensitiveOverlayRects.size,
            )
            foreignAndOverlays.addAll(layout.foreignWindowRects)
            foreignAndOverlays.addAll(liveTree.meta.sensitiveOverlayRects)
            DispatchGuard.validateBeforeSideEffect(
                action = action,
                target = target,
                stopped = controller.isStopped(),
                sessionGenerationMatches = lifecycle.isActiveHandle(controller),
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
            dispatchSnapshot(lifecycle.updateActiveStatusText(controller, dispDiag.formatSummaryLine()).snapshotToNotify)
            ActionExecutionResult(
                success = false,
                message = "Pre-execution live verification rejected action",
            )
        } else {
            val guardError = preDispatchGuard()
            if (guardError != null) {
                val dispDiag = LocalDiagnostic(DiagPhase.DISP, DiagCode.DISP_GUARD)
                dispatchSnapshot(lifecycle.updateActiveStatusText(controller, dispDiag.formatSummaryLine()).snapshotToNotify)
                if (!isCurrent(controller) || !controller.coordinator.isGenerationCurrent(expectedGeomSeq)) {
                    return SessionLoopCoordinator.ExecutionResult.AbortedStale
                }
                ActionExecutionResult(
                    success = false,
                    message = "Dispatch guard rejected action",
                )
            } else {
                val hudLabel = describeActionForHud(action, target)
                controller.hud.updateStatus(hudLabel, showMic = canShowHudMic(controller))
                updateNotification(controller, hudLabel)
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
            val diag = SessionErrorMapper.mapReportException(
                e,
                readDiagnosticsSnapshotSafe(controller),
                controller.sessionId,
            )
            controller.setPendingStopDiag(diag)
            SessionLoopCoordinator.ExecutionResult.FatalError(diag.formatNotification(), diag)
        }
    }

    private fun mapStepException(
        controller: SessionController,
        e: AgentException,
    ): SessionLoopCoordinator.StepResult {
        val coreState = try {
            controller.session.state()
        } catch (_: Exception) {
            AgentState.Stopped
        }
        val snapshot = readDiagnosticsSnapshotSafe(controller)
        val (mappedCode, telemetry) = SessionErrorMapper.classifyStepError(e, snapshot, controller.sessionId)
        // If Rust transitioned terminally to Stopped (e.g. max_steps exhausted), NEVER retry.
        if (coreState is AgentState.Stopped) {
            val stopCode = try {
                controller.session.lastStopCode()
            } catch (_: Exception) {
                ""
            }
            val diag = LocalDiagnostic.fromStopCode(stopCode, mappedCode).copy(telemetry = telemetry)
            controller.setPendingStopDiag(diag)
            return SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification(), diag)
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
                    telemetry = telemetry,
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
                    telemetry = telemetry,
                )
                SessionLoopCoordinator.StepResult.PausedByCore(diag.formatNotification(), diag)
            }
            is AgentException.SafetyBlocked ->
                SessionLoopCoordinator.StepResult.RetryableStepError("STEP:DISP_GUARD · Safety blocked action", 500L)
            is AgentException.InvalidToolResponse ->
                SessionLoopCoordinator.StepResult.RetryableStepError("STEP:TOOL_RESP_ERR · Model returned invalid action", 400L)
            is AgentException.ApiException -> {
                val status = e.status.toInt()
                if (status in setOf(429, 500, 502, 503, 504)) {
                    val diag = LocalDiagnostic(DiagPhase.STEP, mappedCode, telemetry = telemetry)
                    val hudLabel = when (status) {
                        429 -> "Batas API (429) · Ulangi"
                        503 -> "Server sibuk (503) · Ulangi"
                        else -> "Server error ($status) · Ulangi"
                    }
                    val spokenRetry = if (status == 429) {
                        "Batas kuota API tercapai, mencoba lagi."
                    } else {
                        "Server Gemini sedang sibuk, mencoba lagi."
                    }
                    val spokenExhausted = if (status == 429) {
                        "Kuota API habis. Ganti model ke gemini-3.1-flash-lite atau pakai mode Live."
                    } else {
                        "Server Gemini masih sibuk. Ketuk coba lagi di layar atau hentikan."
                    }
                    return SessionLoopCoordinator.StepResult.TransientProviderRetry(
                        diagnostic = diag,
                        hudLabel = hudLabel,
                        spokenRetryNotice = spokenRetry,
                        spokenExhaustedNotice = spokenExhausted,
                    )
                }
                val diag = LocalDiagnostic(DiagPhase.STOP, mappedCode, telemetry = telemetry)
                controller.setPendingStopDiag(diag)
                SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification(), diag)
            }
            is AgentException.NetworkException -> {
                val diag = LocalDiagnostic(DiagPhase.STEP, mappedCode, telemetry = telemetry)
                SessionLoopCoordinator.StepResult.TransientProviderRetry(
                    diagnostic = diag,
                    hudLabel = "Jaringan bermasalah · Ulangi",
                    spokenRetryNotice = "Koneksi jaringan bermasalah, mencoba lagi.",
                    spokenExhaustedNotice = "Koneksi jaringan gagal. Ketuk coba lagi di layar atau hentikan.",
                )
            }
            else -> {
                val diag = LocalDiagnostic(DiagPhase.STOP, mappedCode, telemetry = telemetry)
                controller.setPendingStopDiag(diag)
                SessionLoopCoordinator.StepResult.FatalError(diag.formatNotification(), diag)
            }
        }
    }

    private fun applyTransition(
        result: SessionLifecycleStore.TransitionResult,
        callStopService: Boolean = false,
        expectedGen: Long? = null,
        requestedStartId: Int? = null,
    ) {
        result.endDiagToRecord?.let { recordEndDiag(this, it.formatSummaryLine()) }
        result.handleToTeardown?.let { handle ->
            if (result.endDiagToRecord?.code != DiagCode.DONE) {
                handle.setPendingDoneSummary(null)
            }
            handle.stopAndTeardown(result.endDiagToRecord)
        }
        dispatchSnapshot(result.snapshotToNotify)
        if (callStopService) {
            val genGuard = expectedGen ?: result.sessionGen.takeIf { it > 0L }
            scheduleServiceCleanupOnMain(expectedGen = genGuard, requestedStartId = requestedStartId)
        }
    }

    internal fun terminateHandleOnService(
        handle: SessionLifecycleStore.SessionHandle,
        endDiag: LocalDiagnostic,
    ) {
        val res = lifecycle.terminateHandle(
            handle = handle,
            endDiag = endDiag,
            doneSummary = handle.pendingDoneSummary(),
            consentGrantedNow = KeyStoreVault.isConsentGranted(this),
        )
        applyTransition(res, callStopService = res.accepted, expectedGen = handle.generation)
    }

    internal fun markMainStartForTest(sessionGen: Long, startId: Int, inForeground: Boolean = true) {
        latestAcceptedGenOnMain = sessionGen
        latestReceivedStartId = startId
        isForegroundOnMain = inForeground
    }

    private fun stopController(
        controller: SessionController,
        endDiag: LocalDiagnostic,
    ) {
        terminateHandleOnService(controller, enrichDiagnostic(controller, endDiag))
    }

    fun stopActiveSession(endDiag: LocalDiagnostic) {
        val res = if (endDiag.code == DiagCode.CONSENT_REVOKED) {
            lifecycle.onConsentRevoked()
        } else {
            lifecycle.terminateAnyActiveOrStarting(
                endDiag = endDiag,
                cancelPendingToo = true,
                preferPendingDiag = false,
            )
        }
        applyTransition(
            res,
            callStopService = true,
            expectedGen = res.sessionGen.takeIf { it > 0L },
        )
    }

    fun stopActiveSession(reason: String) {
        stopActiveSession(LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP))
    }

    /**
     * Serializes `stopForeground` and `stopSelfResult` strictly on the main thread and re-checks
     * instance ownership, session generation, active state, and `startId` right before execution
     * so a delayed worker cleanup can never tear down a newer session start.
     */
    private fun scheduleServiceCleanupOnMain(expectedGen: Long?, requestedStartId: Int?) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            performServiceCleanupOnMain(expectedGen, requestedStartId)
        } else {
            mainHandler.post {
                performServiceCleanupOnMain(expectedGen, requestedStartId)
            }
        }
    }

    private fun performServiceCleanupOnMain(expectedGen: Long?, requestedStartId: Int?) {
        if (destroyedOnMain || activeServiceRef.get() !== this) return
        if (lifecycle.isActiveOrStarting()) return
        if (expectedGen != null && expectedGen > 0L && latestAcceptedGenOnMain != expectedGen) return

        val targetStartId: Int? = if (expectedGen != null && expectedGen > 0L) {
            // Advance past any rejected duplicate ACTION_START IDs so the service actually stops.
            if (latestReceivedStartId > 0) latestReceivedStartId else requestedStartId
        } else {
            if (requestedStartId != null && latestReceivedStartId > 0 && requestedStartId != latestReceivedStartId) {
                return
            }
            requestedStartId ?: latestReceivedStartId.takeIf { it > 0 }
        }

        if (isForegroundOnMain) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            isForegroundOnMain = false
        }
        if (targetStartId != null && targetStartId > 0) {
            stopSelfResult(targetStartId)
        } else {
            stopSelf()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val res = lifecycle.terminateAnyActiveOrStarting(
            endDiag = LocalDiagnostic(DiagPhase.STOP, DiagCode.SERVICE_DESTROYED),
            cancelPendingToo = true,
            preferPendingDiag = false,
        )
        applyTransition(
            res,
            callStopService = res.accepted,
            expectedGen = res.sessionGen.takeIf { it > 0L },
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyedOnMain = true
        isForegroundOnMain = false
        val res = lifecycle.terminateAnyActiveOrStarting(
            endDiag = LocalDiagnostic(DiagPhase.STOP, DiagCode.SERVICE_DESTROYED),
            cancelPendingToo = false,
            preferPendingDiag = true,
        )
        applyTransition(res, callStopService = false)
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
        const val EXTRA_VOICE_MODE = "voice_mode"
        const val EXTRA_VOICE_STANDBY = "voice_standby"
        const val EXTRA_LIVE_MODE = "live_mode"
        const val EXTRA_STOP_CODE = "stop_code"
        const val EXTRA_START_ATTEMPT_ID = "start_attempt_id"

        private const val CHANNEL_ID = "agentdroid_session_channel"
        private const val NOTIFICATION_ID = 4101
        private const val CONFIRM_TTL_MS = 30_000L
        private const val VISIBILITY_RECOVERY_TIMEOUT_MS = 10_000L
        private const val MAX_SESSION_DURATION_MS = 600_000L
        private const val VOICE_STANDBY_TIMEOUT_MS = 600_000L
        private const val MAX_EMPTY_FRAME_RETRIES = 20

        internal fun describeActionForHud(action: AgentAction, target: ActionTargetBinding): String = when (action) {
            is AgentAction.OpenApp -> "Membuka ${shortAppLabel(action.packageName)}..."
            is AgentAction.TapNode -> {
                val safeLabel = if (!target.requireEditable) target.label.trim().take(18) else ""
                if (safeLabel.isNotEmpty()) "Mengetuk $safeLabel..." else "Mengetuk elemen..."
            }
            is AgentAction.Tap -> "Mengetuk layar..."
            is AgentAction.LongPress -> "Menahan tekan..."
            is AgentAction.TypeText -> "Mengetik teks..."
            is AgentAction.Scroll -> "Menggulir layar..."
            is AgentAction.Swipe -> "Menggeser layar..."
            is AgentAction.GlobalAction -> when (action.action) {
                dev.agentdroid.uniffi.GlobalNavAction.BACK -> "Tombol Kembali..."
                dev.agentdroid.uniffi.GlobalNavAction.HOME -> "Ke Beranda..."
                dev.agentdroid.uniffi.GlobalNavAction.RECENTS -> "Aplikasi Terbaru..."
                dev.agentdroid.uniffi.GlobalNavAction.NOTIFICATIONS -> "Panel Notifikasi..."
            }
            is AgentAction.Wait -> "Menunggu layar..."
            is AgentAction.Done -> "Selesai"
        }

        private fun shortAppLabel(packageName: String): String {
            val raw = packageName.trim().substringAfterLast('.').ifEmpty { "aplikasi" }
            return raw.replaceFirstChar { it.uppercaseChar() }.take(18)
        }

        internal val lifecycle = SessionLifecycleStore()
        private val activeServiceRef = AtomicReference<SessionService?>(null)
        private val latestPauseDiagRef = AtomicReference<String?>(null)
        private val latestEndDiagRef = AtomicReference<String?>(null)

        @Volatile
        var statusListener: ((String) -> Unit)? = null

        @Volatile
        var uiSnapshotListener: ((SessionUiSnapshot) -> Unit)? = null

        fun isRunning(): Boolean = lifecycle.isRunning()

        fun isActiveOrPending(): Boolean = lifecycle.isActiveOrPending()

        fun reserveStartAttempt(): Long? {
            val (attemptId, clearedSnapshot) = lifecycle.reserveStartAttempt()
            dispatchSnapshot(clearedSnapshot)
            return attemptId
        }

        fun isPendingStartAttempt(attemptId: Long): Boolean = lifecycle.isPendingStartAttempt(attemptId)

        fun hasPendingStartAttempt(): Boolean = lifecycle.hasPendingStartAttempt()

        fun markStartDispatched(attemptId: Long, consentGrantedNow: Boolean): Boolean =
            lifecycle.markStartDispatched(attemptId, consentGrantedNow)

        fun cancelPendingStartAttempt(attemptId: Long? = null): Boolean =
            lifecycle.cancelPendingStartAttempt(attemptId).cancelledPendingAttempt

        fun latestUiSnapshot(): SessionUiSnapshot = lifecycle.latestSnapshot()

        fun latestStatus(): String = lifecycle.latestSnapshot().statusText

        fun latestPauseDiag(context: Context): String =
            latestPauseDiagRef.get() ?: KeyStoreVault.loadLastPauseDiag(context)

        fun latestEndDiag(context: Context): String =
            latestEndDiagRef.get() ?: KeyStoreVault.loadLastEndDiag(context)

        fun clearTransientDoneSummary() {
            dispatchSnapshot(lifecycle.clearTransientDoneSummary())
        }

        fun cancelPendingStartIfIdle(): Boolean = cancelPendingStartAttempt(null)

        internal fun resetUiSnapshotForTests(snapshot: SessionUiSnapshot = SessionUiSnapshot()) {
            lifecycle.resetForTests(snapshot)
            latestEndDiagRef.set(null)
            latestPauseDiagRef.set(null)
        }

        internal fun onConsentRevoked(context: Context): SessionLifecycleStore.TransitionResult {
            val res = lifecycle.onConsentRevoked()
            val svc = activeServiceRef.get()
            if (svc != null) {
                svc.applyTransition(res, callStopService = res.endDiagToRecord != null)
            } else {
                res.endDiagToRecord?.let { recordEndDiag(context, it.formatSummaryLine()) }
                res.handleToTeardown?.let {
                    it.setPendingDoneSummary(null)
                    it.stopAndTeardown(res.endDiagToRecord)
                }
                dispatchSnapshot(res.snapshotToNotify)
            }
            return res
        }

        fun requestEmergencyStop(endDiag: LocalDiagnostic) {
            val svc = activeServiceRef.get()
            if (svc != null) {
                svc.stopActiveSession(endDiag)
                return
            }
            val res = if (endDiag.code == DiagCode.CONSENT_REVOKED) {
                lifecycle.onConsentRevoked()
            } else {
                lifecycle.terminateAnyActiveOrStarting(
                    endDiag = endDiag,
                    cancelPendingToo = true,
                    preferPendingDiag = false,
                )
            }
            res.handleToTeardown?.let {
                it.setPendingDoneSummary(null)
                it.stopAndTeardown(res.endDiagToRecord)
            }
            dispatchSnapshot(res.snapshotToNotify)
        }

        fun requestEmergencyStop(reason: String = "Emergency stop triggered") {
            requestEmergencyStop(LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP))
        }

        private fun spokenNoticeForTerminalDiag(code: DiagCode): String? = when (code) {
            DiagCode.API_HTTP_400_KEY -> "Kunci API tidak valid."
            DiagCode.API_HTTP_401, DiagCode.API_HTTP_403 -> "Akses kunci API ditolak."
            DiagCode.API_HTTP_404 -> "Model Gemini tidak ditemukan."
            DiagCode.API_HTTP_429 -> "Batas kuota API tercapai."
            DiagCode.API_HTTP_503, DiagCode.API_HTTP_5XX -> "Server Gemini sedang tidak tersedia."
            DiagCode.NET_DNS, DiagCode.NET_TCP, DiagCode.NET_TLS, DiagCode.NET_ERR -> "Koneksi jaringan terputus."
            DiagCode.BUDGET_STEPS -> "Batas langkah tercapai."
            DiagCode.BUDGET_DURATION -> "Batas waktu sesi tercapai."
            DiagCode.A11Y_DISCONNECTED -> "Layanan aksesibilitas terputus."
            else -> null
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

        /**
         * Delivers the latest monotonic snapshot strictly outside locks so out-of-order threads
         * cannot regress UI state or resurrect a cleared Done summary.
         */
        private fun dispatchSnapshot(snapshot: SessionUiSnapshot?) {
            if (snapshot == null) return
            val latest = lifecycle.latestSnapshot()
            uiSnapshotListener?.invoke(latest)
            statusListener?.invoke(latest.statusText)
        }
    }
}
