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
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.ResolveOutcome
import dev.agentdroid.uniffi.Session
import dev.agentdroid.uniffi.SessionConfig
import dev.agentdroid.uniffi.StepOutcome
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SessionService : Service() {

    private val stopping = AtomicBoolean(false)
    private val pausedByCore = AtomicBoolean(false)
    private val waitingForConfirm = AtomicBoolean(false)

    private var worker: ExecutorService? = null
    private var session: Session? = null
    private var screenCapture: ScreenCapture? = null
    private var hud: Hud? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef.set(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession("Stopped by user")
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

                if (resultCode != Activity.RESULT_OK || projectionData == null || command.isEmpty()) {
                    emitStatus("Cannot start: missing MediaProjection permission or command.")
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Android 14 STRICT requirement: call startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection().
                val notif = buildNotification("Starting session...")
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )

                beginSession(resultCode, projectionData, command, model)
                return START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun beginSession(
        resultCode: Int,
        projectionData: Intent,
        command: String,
        model: String,
    ) {
        // Tear down any previous session cleanly before starting a new one.
        cleanupResourcesOnly()
        stopping.set(false)
        pausedByCore.set(false)
        waitingForConfirm.set(false)

        if (!KeyStoreVault.isConsentGranted(this)) {
            emitStatus("Explicit privacy consent is required before starting.")
            stopSession("Consent not granted")
            return
        }

        val apiKey = KeyStoreVault.loadApiKey(this)
        if (apiKey.isNullOrBlank()) {
            emitStatus("No Gemini API key stored in Android Keystore.")
            stopSession("Missing API key")
            return
        }

        if (!AgentAccessibilityService.isConnected()) {
            emitStatus("Accessibility Service is not enabled.")
            stopSession("Accessibility service unavailable")
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpm.getMediaProjection(resultCode, projectionData)
        } catch (e: Exception) {
            emitStatus("MediaProjection initialization failed: ${e.message}")
            stopSession("MediaProjection failed")
            return
        }

        if (projection == null) {
            emitStatus("MediaProjection returned null.")
            stopSession("MediaProjection null")
            return
        }

        val rustSession = try {
            Session(
                config = SessionConfig(
                    model = model,
                    maxSteps = 20u,
                    stepTimeoutMs = 25_000uL,
                    appPackage = packageName,
                    consentGranted = true,
                ),
                apiKey = apiKey,
            )
        } catch (e: Exception) {
            projection.stop()
            emitStatus("Failed to initialize Rust session: ${e.message}")
            stopSession("Session init error")
            return
        }

        try {
            rustSession.start(command)
        } catch (e: Exception) {
            rustSession.stop()
            projection.stop()
            emitStatus("Failed to start session: ${e.message}")
            stopSession("Session start error")
            return
        }

        session = rustSession

        val overlay = Hud(
            context = this,
            onStopRequested = { stopSession("Stopped via HUD") },
            onResumeRequested = { resumeFromPause() },
            onConfirmationDecision = { confirmId, approved -> handleConfirmation(confirmId, approved) },
            onBoundsChanged = { rect -> session?.setHudBounds(rect) },
        )
        hud = overlay
        overlay.show("Listening")

        val capture = ScreenCapture(
            context = this,
            mediaProjection = projection,
            onProjectionRevoked = { reason -> stopSession(reason) },
        )
        screenCapture = capture
        capture.start()

        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AgentDroid-SessionLoop").apply { isDaemon = true }
        }
        worker = exec

        emitStatus("Active · Listening ($model)")
        updateNotification("Listening · Tap Stop or Volume key to abort")
        scheduleNextStep(delayMs = 300L)
    }

    private fun scheduleNextStep(delayMs: Long) {
        val exec = worker ?: return
        if (stopping.get() || pausedByCore.get() || waitingForConfirm.get()) {
            return
        }
        try {
            exec.execute {
                if (delayMs > 0L) {
                    val deadline = System.currentTimeMillis() + delayMs
                    while (System.currentTimeMillis() < deadline) {
                        if (stopping.get() || pausedByCore.get() || waitingForConfirm.get()) {
                            return@execute
                        }
                        try {
                            Thread.sleep(40L)
                        } catch (_: InterruptedException) {
                            return@execute
                        }
                    }
                }
                runOneStep()
            }
        } catch (_: Exception) {
        }
    }

    private fun runOneStep() {
        if (stopping.get() || pausedByCore.get() || waitingForConfirm.get()) return
        val s = session ?: return
        val capture = screenCapture ?: return
        val a11y = AgentAccessibilityService.current()
        if (a11y == null) {
            stopSession("Accessibility Service disconnected")
            return
        }

        val sid = s.sessionId().toLong()
        val frameId = capture.captureAndIngest(sid, hud)
        if (frameId == null) {
            // VirtualDisplay has not pushed its first frame yet; retry shortly without hammering CPU.
            scheduleNextStep(250L)
            return
        }
        if (stopping.get()) return

        val rawNodes = a11y.captureRawNodes()
        if (stopping.get()) return

        hud?.updateStatus("Thinking...")
        updateNotification("Thinking · Requesting next action")

        val outcome = try {
            s.step(frameId.toULong(), rawNodes)
        } catch (e: AgentException) {
            handleStepError(e)
            return
        } catch (e: Exception) {
            emitStatus("Unexpected error: ${e.message}")
            stopSession("Unexpected runtime error")
            return
        }

        if (stopping.get()) return

        when (outcome) {
            is StepOutcome.ExecuteAction -> {
                executeAndReport(s, a11y, outcome.actionId, outcome.action)
            }
            is StepOutcome.NeedsConfirmation -> {
                waitingForConfirm.set(true)
                hud?.showConfirmation(outcome.confirmation)
                updateNotification("Waiting Confirm: ${outcome.confirmation.summary}")
                emitStatus("Waiting Confirm: ${outcome.confirmation.summary}")
            }
            is StepOutcome.SkipUnchanged -> {
                hud?.updateStatus("Listening")
                scheduleNextStep(350L)
            }
            is StepOutcome.Paused -> {
                pausedByCore.set(true)
                hud?.updateStatus("Paused", showResume = true)
                updateNotification("Paused: ${outcome.reason}")
                emitStatus("Paused: ${outcome.reason}")
            }
            is StepOutcome.Done -> {
                emitStatus("Done: ${outcome.summary}")
                stopSession("Done: ${outcome.summary}")
            }
            is StepOutcome.Stopped -> {
                stopSession("Stopped")
            }
        }
    }

    private fun handleConfirmation(confirmId: String, approved: Boolean) {
        val exec = worker ?: return
        val s = session ?: return
        exec.execute {
            if (stopping.get()) return@execute
            val a11y = AgentAccessibilityService.current()
            if (a11y != null) {
                // Feed the latest live UI snapshot so Rust re-verifies target integrity before execution.
                s.refreshSnapshot(a11y.captureRawNodes())
            }
            val res = try {
                s.resolve(confirmId, approved)
            } catch (e: Exception) {
                waitingForConfirm.set(false)
                emitStatus("Confirmation error: ${e.message}")
                scheduleNextStep(300L)
                return@execute
            }

            waitingForConfirm.set(false)
            when (res) {
                is ResolveOutcome.Approved -> {
                    if (a11y == null) {
                        stopSession("Accessibility Service disconnected")
                        return@execute
                    }
                    executeAndReport(s, a11y, res.actionId, res.action)
                }
                is ResolveOutcome.Denied -> {
                    hud?.updateStatus("Listening")
                    emitStatus("Action cancelled by user; continuing.")
                    scheduleNextStep(350L)
                }
                is ResolveOutcome.RejectedStale -> {
                    hud?.updateStatus("Listening")
                    emitStatus("Rejected stale confirmation: ${res.reason}")
                    scheduleNextStep(350L)
                }
            }
        }
    }

    private fun resumeFromPause() {
        val exec = worker ?: return
        val s = session ?: return
        exec.execute {
            if (stopping.get()) return@execute
            try {
                s.resume()
                pausedByCore.set(false)
                hud?.updateStatus("Listening", showResume = false)
                updateNotification("Listening · Resumed")
                emitStatus("Resumed session.")
                scheduleNextStep(250L)
            } catch (e: Exception) {
                emitStatus("Cannot resume: ${e.message}")
            }
        }
    }

    private fun executeAndReport(
        s: Session,
        a11y: AgentAccessibilityService,
        actionId: String,
        action: AgentAction,
    ) {
        hud?.updateStatus("Acting...")
        updateNotification("Acting...")

        val result = a11y.executeAction(action) { stopping.get() }
        if (stopping.get()) return

        try {
            s.report(actionId, result)
        } catch (e: Exception) {
            emitStatus("Report error: ${e.message}")
            stopSession("Report error")
            return
        }

        hud?.updateStatus("Listening")
        updateNotification("Listening · Tap Stop or Volume key to abort")
        scheduleNextStep(400L)
    }

    private fun handleStepError(e: AgentException) {
        val msg = e.message ?: e::class.java.simpleName
        when (e) {
            is AgentException.Cancelled -> stopSession("Stopped")
            is AgentException.Timeout,
            is AgentException.LoopDetected,
            -> {
                pausedByCore.set(true)
                hud?.updateStatus("Paused", showResume = true)
                updateNotification("Paused: $msg")
                emitStatus("Paused: $msg")
            }
            is AgentException.SafetyBlocked -> {
                hud?.updateStatus("Blocked · Listening")
                emitStatus("Safety blocked action: $msg")
                scheduleNextStep(500L)
            }
            else -> {
                emitStatus("Step error: $msg")
                stopSession("Stopped after error: $msg")
            }
        }
    }

    /**
     * Immediate, non-blocking stop: calls Rust `session.stop()` immediately so any pending
     * HTTP socket is shut down and zeroized without waiting on the worker thread.
     */
    fun stopSession(reason: String) {
        if (!stopping.compareAndSet(false, true)) {
            return
        }
        // Call Rust stop() right away (lock-free cancel + socket shutdown).
        try {
            session?.stop()
        } catch (_: Exception) {
        }
        cleanupResourcesOnly()
        emitStatus(reason)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun cleanupResourcesOnly() {
        hud?.hideConfirmation()
        hud?.dismiss()
        hud = null

        screenCapture?.close()
        screenCapture = null

        session?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        session = null

        worker?.shutdownNow()
        worker = null
    }

    override fun onDestroy() {
        stopping.set(true)
        cleanupResourcesOnly()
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

    private fun updateNotification(text: String) {
        if (stopping.get()) return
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

        private const val CHANNEL_ID = "agentdroid_session_channel"
        private const val NOTIFICATION_ID = 4101

        private val activeServiceRef = AtomicReference<SessionService?>(null)
        private val latestStatusRef = AtomicReference("Idle")

        @Volatile
        var statusListener: ((String) -> Unit)? = null

        fun isRunning(): Boolean = activeServiceRef.get() != null

        fun latestStatus(): String = latestStatusRef.get()

        fun requestEmergencyStop(reason: String = "Emergency stop triggered") {
            activeServiceRef.get()?.stopSession(reason)
        }

        private fun emitStatus(status: String) {
            latestStatusRef.set(status)
            statusListener?.invoke(status)
        }
    }
}
