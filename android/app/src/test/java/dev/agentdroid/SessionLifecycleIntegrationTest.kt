package dev.agentdroid

import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic host-side integration tests exercising real `MainActivity` dispatch,
 * real `SessionService` start/stop/cleanup paths, and real `SessionLifecycleStore`.
 * Note: Robolectric does NOT simulate AOSP `ActiveServices.java` `fgRequired` crashes,
 * HiOS background restrictions, or real `MediaProjection`/`AndroidKeyStore` bindings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    qualifiers = "w360dp-h780dp-xxhdpi",
    shadows = [
        SessionLifecycleIntegrationTest.RecordingMediaProjectionManagerShadow::class,
        SessionLifecycleIntegrationTest.RecordingServiceShadow::class,
    ],
)
class SessionLifecycleIntegrationTest {

    @Implements(Service::class)
    class RecordingServiceShadow : ShadowService() {
        @Implementation
        override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
            startForegroundTypes.add(foregroundServiceType)
            events.add("startForeground:type=$foregroundServiceType")
            super.startForeground(id, notification, foregroundServiceType)
        }

        @Implementation
        override fun stopForeground(flags: Int) {
            stopForegroundFlags.add(flags)
            events.add("stopForeground:flags=$flags")
            super.stopForeground(flags)
        }

        @Implementation
        override fun stopSelfResult(startId: Int): Boolean {
            stopSelfResultIds.add(startId)
            events.add("stopSelfResult:$startId")
            return super.stopSelfResult(startId)
        }

        @Implementation
        override fun stopSelf() {
            stopSelfNoArgCalls.incrementAndGet()
            events.add("stopSelf")
            super.stopSelf()
        }

        companion object {
            val events = CopyOnWriteArrayList<String>()
            val startForegroundTypes = CopyOnWriteArrayList<Int>()
            val stopForegroundFlags = CopyOnWriteArrayList<Int>()
            val stopSelfResultIds = CopyOnWriteArrayList<Int>()
            val stopSelfNoArgCalls = AtomicInteger(0)

            fun reset() {
                events.clear()
                startForegroundTypes.clear()
                stopForegroundFlags.clear()
                stopSelfResultIds.clear()
                stopSelfNoArgCalls.set(0)
            }
        }
    }

    @Implements(MediaProjectionManager::class)
    class RecordingMediaProjectionManagerShadow {
        @Implementation
        protected fun getMediaProjection(resultCode: Int, resultData: Intent): MediaProjection? {
            getMediaProjectionCalls.incrementAndGet()
            eventSink?.add("getMediaProjection")
            return null
        }

        companion object {
            val getMediaProjectionCalls = AtomicInteger(0)
            var eventSink: CopyOnWriteArrayList<String>? = null
        }
    }

    class RecordingMainActivity : MainActivity() {
        val startServiceIntents = CopyOnWriteArrayList<Intent>()
        val startForegroundServiceIntents = CopyOnWriteArrayList<Intent>()
        val moveTaskToBackCalls = CopyOnWriteArrayList<Boolean>()
        var interceptServiceStarts: Boolean = true

        override fun startService(service: Intent?): ComponentName? {
            if (service != null) startServiceIntents.add(service)
            return if (interceptServiceStarts) {
                ComponentName(this, SessionService::class.java)
            } else {
                super.startService(service)
            }
        }

        override fun startForegroundService(service: Intent?): ComponentName? {
            if (service != null) startForegroundServiceIntents.add(service)
            return if (interceptServiceStarts) {
                ComponentName(this, SessionService::class.java)
            } else {
                super.startForegroundService(service)
            }
        }

        override fun moveTaskToBack(nonRoot: Boolean): Boolean {
            moveTaskToBackCalls.add(nonRoot)
            return true
        }
    }

    class RecordingSessionService : SessionService() {
        val events get() = RecordingServiceShadow.events
        val startForegroundTypes get() = RecordingServiceShadow.startForegroundTypes
        val stopForegroundFlags get() = RecordingServiceShadow.stopForegroundFlags
        val stopSelfResultIds get() = RecordingServiceShadow.stopSelfResultIds
        val stopSelfNoArgCalls get() = RecordingServiceShadow.stopSelfNoArgCalls
    }

    private class FakeSessionHandle(
        override val generation: Long,
        override val attemptId: Long,
        override val consentEpochAtStart: Long,
    ) : SessionLifecycleStore.SessionHandle {
        private val stopDiag = AtomicReference<LocalDiagnostic?>(null)
        private val doneSummary = AtomicReference<String?>(null)
        val teardownCount = AtomicInteger(0)
        val teardownDiags = CopyOnWriteArrayList<LocalDiagnostic?>()

        override fun pendingStopDiag(): LocalDiagnostic? = stopDiag.get()
        override fun setPendingStopDiag(diag: LocalDiagnostic) {
            stopDiag.set(diag)
        }

        override fun pendingDoneSummary(): String? = doneSummary.get()
        override fun setPendingDoneSummary(summary: String?) {
            doneSummary.set(summary)
        }

        override fun stopAndTeardown(endDiag: LocalDiagnostic?) {
            if (teardownCount.incrementAndGet() == 1) {
                teardownDiags.add(endDiag)
            }
        }
    }

    @Before
    fun setUp() {
        RecordingServiceShadow.reset()
        RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.set(0)
        RecordingMediaProjectionManagerShadow.eventSink = null
        SessionService.uiSnapshotListener = null
        SessionService.statusListener = null
        SessionService.resetUiSnapshotForTests()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("agentdroid_vault_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        KeyStoreVault.setConsentGranted(app, true)
    }

    private fun readyInput(command: String = "Buka Setelan lalu cek versi Android") = SetupReadinessInput(
        isOfflineVariant = false,
        accessibilityConnected = true,
        capabilities = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = true),
        overlayGranted = true,
        notificationPermissionRequired = true,
        notificationGranted = true,
        batteryExempted = true,
        hasApiKey = true,
        consentGranted = true,
        commandText = command,
        model = "gemini-3.8-flash",
        maxSteps = 20,
        isSessionRunning = false,
    )

    private fun invokeOnActivityResult(activity: MainActivity, requestCode: Int, resultCode: Int, data: Intent?) {
        val m = MainActivity::class.java.getDeclaredMethod(
            "onActivityResult",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Intent::class.java,
        )
        m.isAccessible = true
        m.invoke(activity, requestCode, resultCode, data)
    }

    private fun createStartedRecordingService(): Pair<org.robolectric.android.controller.ServiceController<RecordingSessionService>, RecordingSessionService> {
        val ctrl = Robolectric.buildService(RecordingSessionService::class.java).create()
        val svc = ctrl.get()
        RecordingMediaProjectionManagerShadow.eventSink = svc.events
        return ctrl to svc
    }

    @Test
    fun p1_rejectLastActionStartWhileIdleAfterCancelUsesStartServiceAndStopsCleanly() {
        val app = RuntimeEnvironment.getApplication()
        KeyStoreVault.saveLastEndDiag(app, "STOP:DONE")

        val mainCtrl = Robolectric.buildActivity(RecordingMainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        main.screenCaptureLauncherOverride = { _, _ -> Unit }
        mainCtrl.start().resume().visible()
        main.findViewById<EditText>(R.id.inputCommand).setText("Buka Setelan lalu cek versi Android")
        ShadowLooper.idleMainLooper()

        main.findViewById<Button>(R.id.btnStart).performClick()
        assertFalse(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertTrue(main.findViewById<Button>(R.id.btnStop).isEnabled)

        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.projection"))
        // Legal API 29-35 foreground-Activity launch MUST use startService (never startForegroundService)
        // and MUST NOT call moveTaskToBack before ACTIVE(activeAttemptId) confirms FGS promotion.
        assertEquals(1, main.startServiceIntents.size)
        assertEquals(0, main.startForegroundServiceIntents.size)
        assertEquals(0, main.moveTaskToBackCalls.size)

        val capturedStart = main.startServiceIntents.single()
        val attemptId = capturedStart.getLongExtra(SessionService.EXTRA_START_ATTEMPT_ID, -1L)
        assertTrue(attemptId > 0L)

        // Start stays locked across dispatch gap until claim or cancel.
        main.applySessionSnapshot(SessionService.latestUiSnapshot())
        assertFalse(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertTrue(main.findViewById<Button>(R.id.btnStop).isEnabled)

        // Cancel BEFORE service receives ACTION_START; STOP:DONE remains untouched.
        main.findViewById<Button>(R.id.btnStop).performClick()
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // Late ACTION_START arrives while idle -> zero startForeground, zero MediaProjection, clean stopSelfResult(1).
        val (svcCtrl, svc) = createStartedRecordingService()
        svc.onStartCommand(capturedStart, 0, 1)
        ShadowLooper.idleMainLooper()

        assertEquals(0, svc.startForegroundTypes.size)
        assertEquals(0, svc.stopForegroundFlags.size)
        assertEquals(listOf(1), svc.stopSelfResultIds)
        assertEquals(0, svc.stopSelfNoArgCalls.get())
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertFalse(SessionService.isRunning())
        assertEquals(SessionUiPhase.IDLE, SessionService.latestUiSnapshot().phase)
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))
        svcCtrl.destroy()
    }

    @Test
    fun p1_p2_rejectedDuplicateAdvancesStartIdAndNormalEndStopsServiceCleanly() {
        val (svcCtrl, svc) = createStartedRecordingService()

        // Start Session A (gen=1, startId=1, foreground active).
        val attemptA = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(attemptA, consentGrantedNow = true))
        val claimA = SessionService.lifecycle.claimStartAttempt(attemptA, consentGrantedNow = true)
        assertTrue(claimA.accepted)
        val handleA = FakeSessionHandle(claimA.sessionGen, claimA.attemptId, claimA.consentEpochAtStart)
        svc.markMainStartForTest(claimA.sessionGen, startId = 1, inForeground = true)
        assertTrue(SessionService.lifecycle.attachActiveHandle(handleA, "Aktif · Sesi A").accepted)

        // Duplicate ACTION_START arrives with startId=2 while Session A is active -> rejected without touching A.
        val dupIntent = Intent(svc, SessionService::class.java).apply {
            action = SessionService.ACTION_START
            putExtra(SessionService.EXTRA_START_ATTEMPT_ID, attemptA)
        }
        svc.onStartCommand(dupIntent, 0, 2)
        ShadowLooper.idleMainLooper()

        assertEquals(0, svc.startForegroundTypes.size)
        assertEquals(0, svc.stopForegroundFlags.size)
        assertTrue(svc.stopSelfResultIds.isEmpty())
        assertEquals(0, handleA.teardownCount.get())
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertTrue(SessionService.isRunning())

        // Normal termination of Session A MUST stop foreground and call stopSelfResult(2), NOT stale startId 1!
        svc.terminateHandleOnService(handleA, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE))
        ShadowLooper.idleMainLooper()

        assertEquals(1, handleA.teardownCount.get())
        assertEquals(1, svc.stopForegroundFlags.size)
        assertEquals(listOf(2), svc.stopSelfResultIds)
        assertEquals(0, svc.stopSelfNoArgCalls.get())
        assertFalse(SessionService.isRunning())
        svcCtrl.destroy()
    }

    @Test
    fun p2_delayedCleanupFromSessionACannotStopNewerSessionB() {
        val (svcCtrl, svc) = createStartedRecordingService()

        // Session A active (gen=1, startId=1, foreground active).
        val attemptA = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(attemptA, consentGrantedNow = true))
        val claimA = SessionService.lifecycle.claimStartAttempt(attemptA, consentGrantedNow = true)
        val handleA = FakeSessionHandle(claimA.sessionGen, claimA.attemptId, claimA.consentEpochAtStart)
        svc.markMainStartForTest(claimA.sessionGen, startId = 1, inForeground = true)
        assertTrue(SessionService.lifecycle.attachActiveHandle(handleA, "Aktif A").accepted)

        // Pause main looper so Session A's worker-thread cleanup queues behind Session B starting.
        ShadowLooper.pauseMainLooper()
        val workerDone = java.util.concurrent.CountDownLatch(1)
        Thread {
            try {
                svc.terminateHandleOnService(handleA, LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP))
            } finally {
                workerDone.countDown()
            }
        }.start()
        assertTrue(workerDone.await(2L, java.util.concurrent.TimeUnit.SECONDS))
        // Teardown of A runs immediately (non-blocking), while stopForeground/stopSelfResult wait on main thread.
        assertEquals(1, handleA.teardownCount.get())
        assertTrue(svc.stopForegroundFlags.isEmpty())
        assertTrue(svc.stopSelfResultIds.isEmpty())

        // Session B starts on main thread BEFORE Session A's queued cleanup executes.
        val attemptB = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(attemptB, consentGrantedNow = true))
        val claimB = SessionService.lifecycle.claimStartAttempt(attemptB, consentGrantedNow = true)
        val handleB = FakeSessionHandle(claimB.sessionGen, claimB.attemptId, claimB.consentEpochAtStart)
        svc.markMainStartForTest(claimB.sessionGen, startId = 2, inForeground = true)
        assertTrue(SessionService.lifecycle.attachActiveHandle(handleB, "Aktif B").accepted)

        // Run main looper so Session A's delayed cleanup fires -> MUST NOT touch Session B!
        ShadowLooper.idleMainLooper()
        assertTrue("Stale cleanup A must not stopForeground B", svc.stopForegroundFlags.isEmpty())
        assertTrue("Stale cleanup A must not stopSelfResult B", svc.stopSelfResultIds.isEmpty())
        assertEquals(0, handleB.teardownCount.get())
        assertTrue(SessionService.isRunning())
        assertEquals(SessionUiPhase.ACTIVE, SessionService.latestUiSnapshot().phase)

        // Stopping Session B cleans up cleanly using startId=2.
        svc.terminateHandleOnService(handleB, LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP))
        ShadowLooper.idleMainLooper()
        assertEquals(1, handleB.teardownCount.get())
        assertEquals(1, svc.stopForegroundFlags.size)
        assertEquals(listOf(2), svc.stopSelfResultIds)
        svcCtrl.destroy()
    }

    @Test
    fun p1_normalStartDefersOneShotMoveTaskToBackUntilActiveAndPromotesFgsBeforeChecks() {
        val mainCtrl = Robolectric.buildActivity(RecordingMainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        main.screenCaptureLauncherOverride = { _, _ -> Unit }
        mainCtrl.start().resume().visible()
        main.findViewById<EditText>(R.id.inputCommand).setText("Buka Setelan lalu cek versi Android")
        ShadowLooper.idleMainLooper()

        main.findViewById<Button>(R.id.btnStart).performClick()
        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.projection"))
        assertEquals(1, main.startServiceIntents.size)
        assertEquals(0, main.startForegroundServiceIntents.size)
        assertEquals(0, main.moveTaskToBackCalls.size)

        val attemptId = main.startServiceIntents.single()
            .getLongExtra(SessionService.EXTRA_START_ATTEMPT_ID, -1L)
        val claim = SessionService.lifecycle.claimStartAttempt(attemptId, consentGrantedNow = true)
        assertTrue(claim.accepted)
        // Starting snapshot has activeAttemptId == 0L so MainActivity stays foreground.
        main.applySessionSnapshot(claim.snapshotToNotify!!)
        assertEquals(0, main.moveTaskToBackCalls.size)

        val handle = FakeSessionHandle(claim.sessionGen, claim.attemptId, claim.consentEpochAtStart)
        val attached = SessionService.lifecycle.attachActiveHandle(handle, "Aktif · Mendengarkan")
        assertTrue(attached.accepted)
        assertEquals(attemptId, attached.snapshotToNotify!!.activeAttemptId)
        main.applySessionSnapshot(attached.snapshotToNotify!!)
        assertEquals(listOf(true), main.moveTaskToBackCalls)

        // Subsequent onResume / ACTIVE updates MUST NOT call moveTaskToBack again.
        main.applySessionSnapshot(attached.snapshotToNotify!!)
        assertEquals(1, main.moveTaskToBackCalls.size)
    }

    @Test
    fun p1_earlyFailuresBeforeAndAfterStartForegroundCleanUpWithoutMoveTaskToBack() {
        val mainCtrl = Robolectric.buildActivity(RecordingMainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        main.screenCaptureLauncherOverride = { _, _ -> Unit }
        mainCtrl.start().resume().visible()
        main.findViewById<EditText>(R.id.inputCommand).setText("Buka Setelan lalu cek versi Android")
        ShadowLooper.idleMainLooper()

        val (svcCtrl, svc) = createStartedRecordingService()

        // (a) Invalid maxSteps fails BEFORE startForeground -> stopSelfResult(1), zero stopForeground, no backgrounding.
        main.findViewById<Button>(R.id.btnStart).performClick()
        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.bad.steps"))
        val badStepsIntent = Intent(main.startServiceIntents.last()).apply {
            putExtra(SessionService.EXTRA_MAX_STEPS, 999)
        }
        svc.onStartCommand(badStepsIntent, 0, 1)
        ShadowLooper.idleMainLooper()

        assertEquals(0, svc.startForegroundTypes.size)
        assertEquals(0, svc.stopForegroundFlags.size)
        assertEquals(listOf(1), svc.stopSelfResultIds)
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertEquals(0, main.moveTaskToBackCalls.size)
        assertEquals(SessionUiPhase.IDLE, SessionService.latestUiSnapshot().phase)

        // (b) Valid start intent fails inside beginSession (no Keystore/A11y in Robolectric) AFTER startForeground:
        // verifies MEDIA_PROJECTION type is used BEFORE projection and stopForeground + stopSelfResult(2) clean up.
        main.applySessionSnapshot(SessionService.latestUiSnapshot())
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        main.findViewById<Button>(R.id.btnStart).performClick()
        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.a11y.missing"))
        val validIntent = main.startServiceIntents.last()
        svc.onStartCommand(validIntent, 0, 2)
        ShadowLooper.idleMainLooper()

        assertEquals(listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION), svc.startForegroundTypes)
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertEquals(1, svc.stopForegroundFlags.size)
        assertEquals(listOf(1, 2), svc.stopSelfResultIds)
        assertEquals(0, main.moveTaskToBackCalls.size)
        assertEquals(SessionUiPhase.IDLE, SessionService.latestUiSnapshot().phase)
        main.applySessionSnapshot(SessionService.latestUiSnapshot())
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        svcCtrl.destroy()
    }

    @Test
    fun p1_claimRejectedBeforeDispatchedWithoutConsumingReservation() {
        val (svcCtrl, svc) = createStartedRecordingService()
        val attemptId = SessionService.reserveStartAttempt()!!

        // Premature ACTION_START arriving before markStartDispatched must be rejected
        // AND must keep the reservation intact.
        val prematureIntent = Intent(svc, SessionService::class.java).apply {
            action = SessionService.ACTION_START
            putExtra(SessionService.EXTRA_START_ATTEMPT_ID, attemptId)
            putExtra(SessionService.EXTRA_RESULT_CODE, Activity.RESULT_OK)
            putExtra(SessionService.EXTRA_PROJECTION_DATA, Intent("fake.premature"))
            putExtra(SessionService.EXTRA_COMMAND, "Buka Setelan")
        }
        svc.onStartCommand(prematureIntent, 0, 1)
        ShadowLooper.idleMainLooper()

        assertEquals(0, svc.startForegroundTypes.size)
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertEquals(listOf(1), svc.stopSelfResultIds)
        assertTrue("Reservation must remain intact after premature claim rejection", SessionService.isPendingStartAttempt(attemptId))

        // Once legitimately marked dispatched, claim succeeds.
        assertTrue(SessionService.markStartDispatched(attemptId, consentGrantedNow = true))
        val claim = SessionService.lifecycle.claimStartAttempt(attemptId, consentGrantedNow = true)
        assertTrue(claim.accepted)
        svcCtrl.destroy()
    }

    @Test
    fun onTaskRemovedAndOnDestroyAreIdempotentPublishIdleOnceAndAllowReopen() {
        val app = RuntimeEnvironment.getApplication()
        val idleSnapshots = CopyOnWriteArrayList<SessionUiSnapshot>()
        SessionService.uiSnapshotListener = { snap ->
            if (snap.phase == SessionUiPhase.IDLE) idleSnapshots.add(snap)
        }

        val (svcCtrl, svc) = createStartedRecordingService()
        val attemptId = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(attemptId, consentGrantedNow = true))
        val claim = SessionService.lifecycle.claimStartAttempt(attemptId, consentGrantedNow = true)
        val handle = FakeSessionHandle(claim.sessionGen, claim.attemptId, claim.consentEpochAtStart)
        svc.markMainStartForTest(claim.sessionGen, startId = 1, inForeground = true)
        assertTrue(SessionService.lifecycle.attachActiveHandle(handle, "Aktif · Mendengarkan").accepted)
        KeyStoreVault.saveLastEndDiag(app, "Running")

        svc.onTaskRemoved(null)
        ShadowLooper.idleMainLooper()
        assertEquals(1, handle.teardownCount.get())
        assertEquals(1, idleSnapshots.size)
        assertEquals(1, svc.stopForegroundFlags.size)
        assertEquals(listOf(1), svc.stopSelfResultIds)
        assertEquals(SessionUiPhase.IDLE, SessionService.latestUiSnapshot().phase)
        assertFalse(SessionService.isRunning())
        val savedEnd = KeyStoreVault.loadLastEndDiag(app)
        assertTrue(savedEnd.startsWith("STOP:SERVICE_DESTROYED"))

        svc.onDestroy()
        assertEquals(1, handle.teardownCount.get())
        assertEquals(1, idleSnapshots.size)
        assertEquals(savedEnd, KeyStoreVault.loadLastEndDiag(app))

        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        mainCtrl.start().resume().visible()
        ShadowLooper.idleMainLooper()

        assertEquals(main.getString(R.string.state_idle), main.findViewById<TextView>(R.id.sessionStateBadge).text.toString())
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        main.requestStop()
        assertEquals(savedEnd, KeyStoreVault.loadLastEndDiag(app))
        svcCtrl.destroy()
    }

    @Test
    fun staleGenerationCallbacksCannotAffectNewerSession() {
        val store = SessionService.lifecycle
        val a1 = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(a1, consentGrantedNow = true))
        val c1 = store.claimStartAttempt(a1, consentGrantedNow = true)
        val g1 = FakeSessionHandle(c1.sessionGen, c1.attemptId, c1.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g1, "G1 aktif").accepted)
        assertTrue(store.terminateHandle(g1, LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP), null, true).accepted)

        val a2 = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(a2, consentGrantedNow = true))
        val c2 = store.claimStartAttempt(a2, consentGrantedNow = true)
        val g2 = FakeSessionHandle(c2.sessionGen, c2.attemptId, c2.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g2, "G2 aktif").accepted)

        assertFalse(store.updateNonTerminalPhase(g1, SessionUiPhase.PAUSED, "stale pause").accepted)
        assertFalse(store.updateActiveStatusText(g1, "stale text").accepted)
        assertFalse(store.terminateHandle(g1, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE), "stale answer", true).accepted)

        val snap = store.latestSnapshot()
        assertEquals(SessionUiPhase.ACTIVE, snap.phase)
        assertEquals("G2 aktif", snap.statusText)
        assertNull(snap.transientDoneSummary)
        assertEquals(0, g2.teardownCount.get())
    }

    @Test
    fun revokedDoneNeverReappearsAfterConsentRegrantOrOutOfOrderUiDelivery() {
        val app = RuntimeEnvironment.getApplication()
        val store = SessionService.lifecycle
        val secretDone = "Ringkasan tugas sementara 14"

        val a1 = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(a1, consentGrantedNow = true))
        val c1 = store.claimStartAttempt(a1, consentGrantedNow = true)
        val g1 = FakeSessionHandle(c1.sessionGen, c1.attemptId, c1.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g1, "Aktif").accepted)

        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        mainCtrl.start().resume().visible()
        ShadowLooper.idleMainLooper()

        main.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = false
        ShadowLooper.idleMainLooper()
        assertTrue("Expected G1 torn down on consent revoke", g1.teardownCount.get() >= 1)
        main.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = true
        ShadowLooper.idleMainLooper()

        assertFalse(store.terminateHandle(g1, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE), secretDone, consentGrantedNow = true).accepted)
        assertNull(store.latestSnapshot().transientDoneSummary)
        assertEquals(View.GONE, main.findViewById<View>(R.id.doneSummaryBox).visibility)

        val a2 = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(a2, consentGrantedNow = true))
        val c2 = store.claimStartAttempt(a2, consentGrantedNow = true)
        val g2 = FakeSessionHandle(c2.sessionGen, c2.attemptId, c2.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g2, "G2 aktif").accepted)
        val doneRes = store.terminateHandle(g2, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE), secretDone, consentGrantedNow = true)
        assertTrue(doneRes.accepted)
        val oldDoneSnapshot = doneRes.snapshotToNotify!!
        main.applySessionSnapshot(oldDoneSnapshot)
        assertEquals(View.VISIBLE, main.findViewById<View>(R.id.doneSummaryBox).visibility)

        main.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = false
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, main.findViewById<View>(R.id.doneSummaryBox).visibility)

        main.applySessionSnapshot(oldDoneSnapshot)
        assertEquals(View.GONE, main.findViewById<View>(R.id.doneSummaryBox).visibility)
        assertEquals("", main.findViewById<TextView>(R.id.doneSummaryText).text.toString())

        assertFalse(KeyStoreVault.loadLastEndDiag(app).contains(secretDone))
        assertFalse(KeyStoreVault.loadLastPauseDiag(app).contains(secretDone))
        val bundle = Bundle()
        mainCtrl.saveInstanceState(bundle)
        assertFalse(bundle.toString().contains(secretDone))
    }

    @Test
    fun permissionDenialDispatchFailureRotationAndMissingTokenRedeliveryRecoverCleanly() {
        val app = RuntimeEnvironment.getApplication()
        KeyStoreVault.saveLastEndDiag(app, "STOP:DONE")

        val mainCtrl = Robolectric.buildActivity(RecordingMainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        main.screenCaptureLauncherOverride = { _, _ -> Unit }
        mainCtrl.start().resume().visible()
        main.findViewById<EditText>(R.id.inputCommand).setText("Buka Setelan lalu cek versi Android")
        ShadowLooper.idleMainLooper()

        // 1. Permission denial recovers UI and preserves STOP:DONE.
        main.findViewById<Button>(R.id.btnStart).performClick()
        invokeOnActivityResult(main, 1001, Activity.RESULT_CANCELED, null)
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals(0, main.moveTaskToBackCalls.size)
        assertEquals(main.getString(R.string.msg_capture_cancelled), main.findViewById<TextView>(R.id.startPermissionNotice).text.toString())
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // 2. Dispatch failure cancels reservation and restores UI cleanly.
        main.serviceStarterOverride = { throw IllegalStateException("service start denied") }
        main.findViewById<Button>(R.id.btnStart).performClick()
        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.projection"))
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals(0, main.moveTaskToBackCalls.size)
        assertEquals(main.getString(R.string.msg_start_dispatch_failed), main.findViewById<TextView>(R.id.startPermissionNotice).text.toString())
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // 3. Rotation during MediaProjection prompt preserves non-secret attempt token without secrets.
        main.serviceStarterOverride = null
        main.findViewById<Button>(R.id.btnStart).performClick()
        val saved = Bundle()
        mainCtrl.saveInstanceState(saved)
        assertFalse(saved.toString().contains("enc_api_key"))
        val savedToken = saved.getLong(MainActivity.KEY_PENDING_ATTEMPT_ID, -1L)
        assertTrue(savedToken > 0L)

        val rotatedCtrl = Robolectric.buildActivity(RecordingMainActivity::class.java).create(saved)
        val rotated = rotatedCtrl.get()
        rotated.readinessSourceOverride = { readyInput() }
        rotatedCtrl.start().resume().visible()
        ShadowLooper.idleMainLooper()
        assertFalse(rotated.findViewById<Button>(R.id.btnStart).isEnabled)
        assertTrue(rotated.findViewById<Button>(R.id.btnStop).isEnabled)

        invokeOnActivityResult(rotated, 1001, Activity.RESULT_OK, Intent("fake.projection.rotated"))
        assertEquals(1, rotated.startServiceIntents.size)
        assertEquals(0, rotated.startForegroundServiceIntents.size)
        assertEquals(0, rotated.moveTaskToBackCalls.size)
        assertEquals(savedToken, rotated.startServiceIntents[0].getLongExtra(SessionService.EXTRA_START_ATTEMPT_ID, -1L))

        // Duplicate RESULT_OK must NOT dispatch a second Intent.
        invokeOnActivityResult(rotated, 1001, Activity.RESULT_OK, Intent("fake.projection.dup"))
        assertEquals(1, rotated.startServiceIntents.size)

        // 4. Redelivery with missing token to SessionService is rejected before startForeground/projection.
        val (svcCtrl, svc) = createStartedRecordingService()
        val noTokenIntent = Intent(app, SessionService::class.java).apply {
            action = SessionService.ACTION_START
            putExtra(SessionService.EXTRA_RESULT_CODE, Activity.RESULT_OK)
            putExtra(SessionService.EXTRA_PROJECTION_DATA, Intent("fake.no.token"))
            putExtra(SessionService.EXTRA_COMMAND, "Buka Setelan")
        }
        svc.onStartCommand(noTokenIntent, 0, 9)
        ShadowLooper.idleMainLooper()
        assertEquals(0, svc.startForegroundTypes.size)
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertEquals(listOf(9), svc.stopSelfResultIds)
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))
        svcCtrl.destroy()
    }
}
