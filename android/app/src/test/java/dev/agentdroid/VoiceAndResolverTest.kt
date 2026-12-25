package dev.agentdroid

import android.speech.SpeechRecognizer
import dev.agentdroid.uniffi.ActionTargetBinding
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.GlobalNavAction
import dev.agentdroid.uniffi.UiRect
import dev.agentdroid.uniffi.UiWindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList

class VoiceAndResolverTest {

    @Test
    fun appPackageResolverHandlesExactOemSynonymsAndSuggestions() {
        val installed = listOf(
            AppPackageResolver.InstalledApp("com.transsion.calculator", "Kalkulator"),
            AppPackageResolver.InstalledApp("com.transsion.deskclock", "Jam"),
            AppPackageResolver.InstalledApp("com.android.settings", "Setelan"),
            AppPackageResolver.InstalledApp("com.whatsapp", "WhatsApp"),
            AppPackageResolver.InstalledApp("dev.agentdroid", "AgentDroid"),
        )

        val exact = AppPackageResolver.resolveBestPackage("com.android.settings", installed, "dev.agentdroid")
        assertEquals(AppPackageResolver.Resolution.ExactMatch("com.android.settings"), exact)

        val calc = AppPackageResolver.resolveBestPackage("com.google.android.calculator", installed, "dev.agentdroid")
        assertEquals(AppPackageResolver.Resolution.Resolved("com.transsion.calculator"), calc)

        val clock = AppPackageResolver.resolveBestPackage("com.google.android.deskclock", installed, "dev.agentdroid")
        assertEquals(AppPackageResolver.Resolution.Resolved("com.transsion.deskclock"), clock)

        val selfBlocked = AppPackageResolver.resolveBestPackage("dev.agentdroid", installed, "dev.agentdroid")
        assertTrue(selfBlocked is AppPackageResolver.Resolution.NotFound)

        val missing = AppPackageResolver.resolveBestPackage("com.unknown.xyzapp", installed, "dev.agentdroid")
        assertTrue(missing is AppPackageResolver.Resolution.NotFound)
        val suggestions = (missing as AppPackageResolver.Resolution.NotFound).suggestions
        assertTrue(suggestions.isNotEmpty())
        assertFalse(suggestions.contains("dev.agentdroid"))
    }

    @Test
    fun voiceCommandParserDetectsStopSanitizesTtsAndMapsErrors() {
        assertTrue(VoiceCommandParser.isStopCommand("Stop"))
        assertTrue(VoiceCommandParser.isStopCommand("berhenti!"))
        assertTrue(VoiceCommandParser.isStopCommand("Hentikan agen."))
        assertTrue(VoiceCommandParser.isStopCommand("  BATAL  "))
        assertFalse(VoiceCommandParser.isStopCommand("Buka Setelan lalu berhenti di versi Android"))
        assertFalse(VoiceCommandParser.isStopCommand("Cari lagu stop"))

        val sanitized = VoiceCommandParser.sanitizeForTts("Halo\n\tdunia   " + "a".repeat(300), maxChars = 40)
        assertTrue(sanitized.startsWith("Halo dunia "))
        assertTrue(sanitized.length <= 40)

        assertTrue(VoiceCommandParser.mapSpeechErrorToIndonesian(SpeechRecognizer.ERROR_NO_MATCH).contains("tidak terdengar"))
        assertTrue(VoiceCommandParser.mapSpeechErrorToIndonesian(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS).contains("RECORD_AUDIO"))
    }

    @Test
    fun coordinatorVoiceStandbyKeepsAliveOnDoneAndAllowsNewVoiceCommand() {
        val queue = ArrayDeque<() -> Unit>()
        val timers = mutableListOf<Pair<Long, () -> Unit>>()
        val cancelled = CopyOnWriteArrayList<Int>()
        val standbyEvents = CopyOnWriteArrayList<String>()
        val spoken = CopyOnWriteArrayList<String>()
        val stops = CopyOnWriteArrayList<String>()
        var stepCount = 0

        val port = object : SessionLoopCoordinator.Port {
            override fun submitWorker(task: () -> Unit): Boolean {
                queue.addLast(task)
                return true
            }

            override fun scheduleTimer(delayMs: Long, task: () -> Unit): SessionLoopCoordinator.Cancellable {
                val idx = timers.size
                timers.add(delayMs to task)
                return object : SessionLoopCoordinator.Cancellable {
                    override fun cancel() {
                        cancelled.add(idx)
                    }
                }
            }

            override fun isConsentGranted(): Boolean = true
            override fun isSessionDurationExceeded(): Boolean = false
            override fun readLiveGeometry() = SessionLoopCoordinator.LiveGeometry(true, true)
            override fun notifyCoreGeometryChanged(reason: String) = SessionLoopCoordinator.CoreState.LISTENING
            override fun runSingleStep(): SessionLoopCoordinator.StepResult {
                stepCount += 1
                return SessionLoopCoordinator.StepResult.Done("Tugas selesai $stepCount")
            }

            override fun executeAndReportAction(actionId: String, payload: Any?, expectedGeomSeq: Long) =
                SessionLoopCoordinator.ExecutionResult.CompletedContinue

            override fun showConfirmationCardSync(confirmId: String, summary: String, reason: String) = true
            override fun hideConfirmationCard() = Unit
            override fun resolveConfirmation(confirmId: String, approved: Boolean, expiredByTimer: Boolean) =
                SessionLoopCoordinator.ResolveResult.Denied(expiredByTimer)

            override fun resumeCore() = true
            override fun updateHud(status: String, showActionButton: Boolean, actionButtonLabel: String) = Unit
            override fun updateNotification(text: String) = Unit
            override fun emitStatus(status: String) = Unit
            override fun onTerminalStop(reason: String) {
                stops.add(reason)
            }

            override fun keepAliveOnDone(): Boolean = true
            override fun onVoiceStandbyEntered(summary: String) {
                standbyEvents.add(summary)
            }

            override fun onVoiceEventSpeak(text: String) {
                spoken.add(text)
            }
        }

        val coord = SessionLoopCoordinator(port, voiceStandbyTimeoutMs = 60_000L)
        coord.startInitialLoop(delayMs = 0L)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()

        assertFalse(coord.isStopped())
        assertEquals(SessionLoopCoordinator.PauseOrigin.VOICE_STANDBY, coord.pauseOrigin)
        assertEquals(listOf("Tugas selesai 1"), standbyEvents)
        assertEquals(0, stops.size)
        // Standby auto-stop timer MUST be armed at 60_000ms.
        assertTrue(timers.any { it.first == 60_000L })

        // User taps Mic and cancels -> stays in VOICE_STANDBY.
        coord.onVoiceCommandRequested()
        coord.onVoiceCommandCancelled("Suara tidak terdengar jelas.")
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(SessionLoopCoordinator.PauseOrigin.VOICE_STANDBY, coord.pauseOrigin)

        // User speaks a new command -> resets loop cleanly and runs step 2.
        coord.resetForNewVoiceCommand(initialDelayMs = 0L)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(2, stepCount)
        assertEquals(listOf("Tugas selesai 1", "Tugas selesai 2"), standbyEvents)
        assertEquals(0, stops.size)

        // Standby idle timeout fires -> terminates cleanly as STOP:DONE.
        val lastTimerIdx = timers.lastIndex
        assertFalse(cancelled.contains(lastTimerIdx))
        timers[lastTimerIdx].second.invoke()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertTrue(coord.isStopped())
        assertEquals(1, stops.size)
        assertTrue(stops[0].startsWith("STOP:DONE"))
    }

    @Test
    fun coordinatorTransientProviderRetryEscalatesResetsAndPausesWithRetryButton() {
        val queue = ArrayDeque<() -> Unit>()
        val scheduledDelays = mutableListOf<Long>()
        val timers = mutableListOf<() -> Unit>()
        val hudUpdates = mutableListOf<Triple<String, Boolean, String>>()
        val spoken = mutableListOf<String>()
        val stops = mutableListOf<String>()
        val stepResults = ArrayDeque<SessionLoopCoordinator.StepResult>()

        val retryDiag = LocalDiagnostic(DiagPhase.STEP, DiagCode.API_HTTP_503)
        fun retryStep() = SessionLoopCoordinator.StepResult.TransientProviderRetry(
            diagnostic = retryDiag,
            hudLabel = "Server sibuk (503) · Ulangi",
            spokenRetryNotice = "Server Gemini sedang sibuk, mencoba lagi.",
            spokenExhaustedNotice = "Server Gemini masih sibuk. Ketuk coba lagi di layar atau hentikan.",
        )

        val port = object : SessionLoopCoordinator.Port {
            override fun submitWorker(task: () -> Unit): Boolean {
                queue.addLast(task)
                return true
            }

            override fun scheduleTimer(delayMs: Long, task: () -> Unit): SessionLoopCoordinator.Cancellable {
                scheduledDelays.add(delayMs)
                timers.add(task)
                return object : SessionLoopCoordinator.Cancellable {
                    override fun cancel() = Unit
                }
            }

            override fun isConsentGranted(): Boolean = true
            override fun isSessionDurationExceeded(): Boolean = false
            override fun readLiveGeometry() = SessionLoopCoordinator.LiveGeometry(true, true)
            override fun notifyCoreGeometryChanged(reason: String) = SessionLoopCoordinator.CoreState.LISTENING
            override fun runSingleStep(): SessionLoopCoordinator.StepResult = stepResults.removeFirst()
            override fun executeAndReportAction(actionId: String, payload: Any?, expectedGeomSeq: Long) =
                SessionLoopCoordinator.ExecutionResult.CompletedContinue

            override fun showConfirmationCardSync(confirmId: String, summary: String, reason: String) = true
            override fun hideConfirmationCard() = Unit
            override fun resolveConfirmation(confirmId: String, approved: Boolean, expiredByTimer: Boolean) =
                SessionLoopCoordinator.ResolveResult.Denied(expiredByTimer)

            override fun resumeCore() = true
            override fun updateHud(status: String, showActionButton: Boolean, actionButtonLabel: String) {
                hudUpdates.add(Triple(status, showActionButton, actionButtonLabel))
            }

            override fun updateNotification(text: String) = Unit
            override fun emitStatus(status: String) = Unit
            override fun onTerminalStop(reason: String) {
                stops.add(reason)
            }

            override fun onVoiceEventSpeak(text: String) {
                spoken.add(text)
            }
        }

        val coord = SessionLoopCoordinator(
            port = port,
            maxTransientProviderRetries = 3,
            transientRetryDelaysMs = listOf(1_500L, 3_000L, 5_000L),
        )

        // 2 transient failures -> 1 success (resets counter) -> 4 transient failures (exhausts 3 retries -> pause).
        stepResults.addLast(retryStep())
        stepResults.addLast(retryStep())
        stepResults.addLast(SessionLoopCoordinator.StepResult.ReadyToExecute("a1", null))
        stepResults.addLast(retryStep())
        stepResults.addLast(retryStep())
        stepResults.addLast(retryStep())
        stepResults.addLast(retryStep())
        // After pressing HUD Retry -> succeeds and finishes.
        stepResults.addLast(SessionLoopCoordinator.StepResult.Done("Berhasil"))

        fun drainAll() {
            while (queue.isNotEmpty() || (timers.isNotEmpty() && !coord.isStopped() && coord.pauseOrigin == SessionLoopCoordinator.PauseOrigin.NONE)) {
                while (queue.isNotEmpty()) queue.removeFirst().invoke()
                if (timers.isNotEmpty() && !coord.isStopped() && coord.pauseOrigin == SessionLoopCoordinator.PauseOrigin.NONE) {
                    val nextTimer = timers.removeAt(0)
                    nextTimer.invoke()
                }
            }
        }

        coord.startInitialLoop(delayMs = 0L)
        drainAll()

        // Escalating delays before reset: 1500, 3000; ReadyToExecute action delay: 400; after reset: 1500, 3000, 5000.
        assertEquals(listOf(1_500L, 3_000L, 400L, 1_500L, 3_000L, 5_000L), scheduledDelays)
        // Session paused locally (NOT terminated) with Retry button visible.
        assertFalse(coord.isStopped())
        assertEquals(0, stops.size)
        assertEquals(SessionLoopCoordinator.PauseOrigin.LOCAL_OBSERVATION_PAUSED, coord.pauseOrigin)
        val lastHud = hudUpdates.last()
        assertTrue(lastHud.second)
        assertEquals("Retry", lastHud.third)
        // Spoken retry notice fired once per streak + exhausted notice once.
        assertEquals(
            listOf(
                "Server Gemini sedang sibuk, mencoba lagi.",
                "Server Gemini sedang sibuk, mencoba lagi.",
                "Server Gemini masih sibuk. Ketuk coba lagi di layar atau hentikan.",
            ),
            spoken,
        )

        // Pressing Retry clears pause and finishes Done.
        timers.clear()
        coord.onHudActionButtonPressed()
        drainAll()
        assertTrue(coord.isStopped())
        assertEquals(1, stops.size)
        assertTrue(stops[0].startsWith("STOP:DONE"))
    }

    @Test
    fun windowClassifierIgnoresNonShadeHiosSystemOverlayAndUnfocusedTransition() {
        val fullBounds = UiRect(0, 0, 918, 2091)
        val appWin = ObservedWindowInfo(
            kind = UiWindowKind.APPLICATION,
            windowId = 1,
            displayId = 0,
            isActive = true,
            isFocused = true,
            layer = 1,
            bounds = fullBounds,
            rootPresent = true,
            rootThrewException = false,
            rootPackage = "com.whatsapp",
            windowTitle = "WhatsApp",
            rootChildCount = 3,
        )
        val caps = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = true)

        // Full-screen HiOS overlay (non-SystemUI) must NOT pause as PROT_SYS_SHADE.
        val hiosOverlay = ObservedWindowInfo(
            kind = UiWindowKind.SYSTEM,
            windowId = 2,
            displayId = 0,
            isActive = false,
            isFocused = false,
            layer = 2,
            bounds = fullBounds,
            rootPresent = true,
            rootThrewException = false,
            rootPackage = "com.transsion.multiwindow",
            windowTitle = "",
            rootChildCount = 2,
        )
        assertEquals(
            DiagCode.OK,
            WindowClassifier.classify(true, caps, false, false, 0, 2091, "dev.agentdroid", listOf(appWin, hiosOverlay)).code,
        )

        // Unfocused/inactive empty-title SystemUI transition window must NOT pause as PROT_SYS_SHADE.
        val ghostSystemUi = hiosOverlay.copy(rootPackage = "com.android.systemui")
        assertEquals(
            DiagCode.OK,
            WindowClassifier.classify(true, caps, false, false, 0, 2091, "dev.agentdroid", listOf(appWin, ghostSystemUi)).code,
        )

        // Real notification shade title STILL fails closed.
        val realShade = ghostSystemUi.copy(windowTitle = "Notification shade")
        assertEquals(
            DiagCode.PROT_SYS_SHADE,
            WindowClassifier.classify(true, caps, false, false, 0, 2091, "dev.agentdroid", listOf(appWin, realShade)).code,
        )

        // Active focused full-screen SystemUI window with children STILL fails closed.
        val activeSystemUi = ghostSystemUi.copy(isActive = true, isFocused = true, rootChildCount = 3)
        assertEquals(
            DiagCode.PROT_SYS_SHADE,
            WindowClassifier.classify(true, caps, false, false, 0, 2091, "dev.agentdroid", listOf(appWin, activeSystemUi)).code,
        )
    }

    @Test
    fun coordinatorEnterVoiceStandbyImmediateArms10MinTimerAndAcceptsCommand() {
        val queue = ArrayDeque<() -> Unit>()
        val timerDelays = mutableListOf<Long>()
        var stepCount = 0

        val port = object : SessionLoopCoordinator.Port {
            override fun submitWorker(task: () -> Unit): Boolean {
                queue.addLast(task)
                return true
            }

            override fun scheduleTimer(delayMs: Long, task: () -> Unit): SessionLoopCoordinator.Cancellable {
                timerDelays.add(delayMs)
                return object : SessionLoopCoordinator.Cancellable {
                    override fun cancel() = Unit
                }
            }

            override fun isConsentGranted(): Boolean = true
            override fun isSessionDurationExceeded(): Boolean = false
            override fun readLiveGeometry() = SessionLoopCoordinator.LiveGeometry(true, true)
            override fun notifyCoreGeometryChanged(reason: String) = SessionLoopCoordinator.CoreState.LISTENING
            override fun runSingleStep(): SessionLoopCoordinator.StepResult {
                stepCount += 1
                return SessionLoopCoordinator.StepResult.Done("Selesai")
            }

            override fun executeAndReportAction(actionId: String, payload: Any?, expectedGeomSeq: Long) =
                SessionLoopCoordinator.ExecutionResult.CompletedContinue

            override fun showConfirmationCardSync(confirmId: String, summary: String, reason: String) = true
            override fun hideConfirmationCard() = Unit
            override fun resolveConfirmation(confirmId: String, approved: Boolean, expiredByTimer: Boolean) =
                SessionLoopCoordinator.ResolveResult.Denied(expiredByTimer)

            override fun resumeCore() = true
            override fun updateHud(status: String, showActionButton: Boolean, actionButtonLabel: String) = Unit
            override fun updateNotification(text: String) = Unit
            override fun emitStatus(status: String) = Unit
            override fun onTerminalStop(reason: String) = Unit
            override fun keepAliveOnDone(): Boolean = true
        }

        val coord = SessionLoopCoordinator(port)
        coord.enterVoiceStandbyImmediate()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()

        assertEquals(SessionLoopCoordinator.PauseOrigin.VOICE_STANDBY, coord.pauseOrigin)
        assertTrue(timerDelays.contains(600_000L))
        assertEquals(0, stepCount)

        coord.resetForNewVoiceCommand(initialDelayMs = 0L)
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(1, stepCount)
        assertEquals(SessionLoopCoordinator.PauseOrigin.VOICE_STANDBY, coord.pauseOrigin)
    }

    @Test
    fun describeActionForHudIsIndonesianAndNeverLeaksTypedText() {
        val target = ActionTargetBinding(
            sessionId = 1uL,
            epoch = 1uL,
            snapshotId = 1uL,
            windowId = 1,
            displayId = 0,
            packageName = "com.android.settings",
            displayWidth = 918u,
            displayHeight = 2091u,
            rotationDegrees = 0,
            nodeId = "#1",
            viewId = "",
            className = "",
            label = "Cari",
            ancestorSignature = "",
            riskCategory = "allow",
            bounds = UiRect(0, 0, 100, 100),
            requireEditable = false,
            preferNodeClick = true,
        )

        assertEquals("Membuka Settings...", SessionService.describeActionForHud(AgentAction.OpenApp("com.android.settings"), target))
        assertEquals("Mengetuk Cari...", SessionService.describeActionForHud(AgentAction.TapNode("#1", x = 50, y = 50), target))
        assertEquals("Mengetuk elemen...", SessionService.describeActionForHud(AgentAction.TapNode("#1", x = 50, y = 50), target.copy(requireEditable = true)))
        val secretText = "rahasia_pribadi_12345"
        val typeDesc = SessionService.describeActionForHud(
            AgentAction.TypeText(
                text = secretText,
                nodeId = "#1",
                targetX = 50,
                targetY = 50,
                sensitiveTarget = false,
                submit = true,
            ),
            target,
        )
        assertEquals("Mengetik teks...", typeDesc)
        assertFalse(typeDesc.contains(secretText))
        assertEquals("Tombol Kembali...", SessionService.describeActionForHud(AgentAction.GlobalAction(GlobalNavAction.BACK), target))
        assertEquals("Ke Beranda...", SessionService.describeActionForHud(AgentAction.GlobalAction(GlobalNavAction.HOME), target))
    }

    @Test
    fun clampNodeBoundsToWindowPreventsFullScreenImeFromMaskingApp() {
        val fullScreen = UiRect(0, 0, 918, 2091)
        val keyboardWin = UiRect(0, 1338, 918, 2091)

        // Gboard root DecorView reporting full screen inside bottom keyboard window MUST clamp to keyboard bounds.
        val clampedIme = AgentAccessibilityService.clampNodeBoundsToWindow(
            nodeBounds = fullScreen,
            winBounds = keyboardWin,
            winKind = UiWindowKind.INPUT_METHOD,
        )
        assertEquals(UiRect(0, 1338, 918, 2091), clampedIme)

        // APPLICATION nodes are never altered.
        val appNode = UiRect(20, 100, 900, 500)
        assertEquals(
            appNode,
            AgentAccessibilityService.clampNodeBoundsToWindow(
                nodeBounds = appNode,
                winBounds = keyboardWin,
                winKind = UiWindowKind.APPLICATION,
            ),
        )
    }
}
