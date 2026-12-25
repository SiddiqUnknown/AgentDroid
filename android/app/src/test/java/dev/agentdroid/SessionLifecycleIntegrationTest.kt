package dev.agentdroid

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import org.junit.Assert.assertNotNull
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic production-path integration tests exercising real `MainActivity`,
 * real `SessionService`, real `SessionLifecycleStore`, and real `Intent` delivery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xxhdpi", shadows = [SessionLifecycleIntegrationTest.RecordingMediaProjectionManagerShadow::class])
class SessionLifecycleIntegrationTest {

    @Implements(MediaProjectionManager::class)
    class RecordingMediaProjectionManagerShadow {
        @Implementation
        protected fun getMediaProjection(resultCode: Int, resultData: Intent): MediaProjection? {
            getMediaProjectionCalls.incrementAndGet()
            return null
        }

        companion object {
            val getMediaProjectionCalls = AtomicInteger(0)
        }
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
        RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.set(0)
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

    @Test
    fun cancelBeforeActionStartReachesServiceRejectsLateAndDuplicateIntentsWithoutProjection() {
        val app = RuntimeEnvironment.getApplication()
        KeyStoreVault.saveLastEndDiag(app, "STOP:DONE")

        val dispatchedIntents = mutableListOf<Intent>()
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        main.screenCaptureLauncherOverride = { _, _ -> Unit }
        main.serviceStarterOverride = { intent -> dispatchedIntents.add(intent) }
        mainCtrl.start().resume().visible()
        main.findViewById<EditText>(R.id.inputCommand).setText("Buka Setelan lalu cek versi Android")
        ShadowLooper.idleMainLooper()

        // Reserve start attempt through real btnStart click.
        main.findViewById<Button>(R.id.btnStart).performClick()
        assertFalse("Mulai sesi must lock immediately during pending start", main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertTrue("Stop must enable immediately during pending start", main.findViewById<Button>(R.id.btnStop).isEnabled)

        // Deliver MediaProjection RESULT_OK; capture ACTION_START before service receives it.
        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.projection"))
        assertEquals(1, dispatchedIntents.size)
        val capturedStart = dispatchedIntents.single()
        val attemptId = capturedStart.getLongExtra(SessionService.EXTRA_START_ATTEMPT_ID, -1L)
        assertTrue(attemptId > 0L)

        // Even after onResume/applySessionSnapshot BEFORE service claims ACTION_START, Start stays locked & Stop enabled.
        main.applySessionSnapshot(SessionService.latestUiSnapshot())
        assertFalse("Mulai sesi must remain locked across ACTION_START gap", main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertTrue("Stop must remain enabled across ACTION_START gap", main.findViewById<Button>(R.id.btnStop).isEnabled)

        // Cancel locally BEFORE service receives ACTION_START; STOP:DONE must stay untouched.
        main.findViewById<Button>(R.id.btnStop).performClick()
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // Late ACTION_START arrives at real SessionService -> MUST be rejected BEFORE getMediaProjection.
        val serviceCtrl = Robolectric.buildService(SessionService::class.java).create()
        val service = serviceCtrl.get()
        service.onStartCommand(capturedStart, 0, 1)
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertFalse(SessionService.isRunning())
        assertEquals(SessionUiPhase.IDLE, SessionService.latestUiSnapshot().phase)
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // Now start a legitimate session attempt G2 and verify duplicate/stale ACTION_START #1 does not harm G2.
        val attempt2 = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(attempt2, consentGrantedNow = true))
        val claim2 = SessionService.lifecycle.claimStartAttempt(attempt2, consentGrantedNow = true)
        assertTrue(claim2.accepted)
        val handle2 = FakeSessionHandle(claim2.sessionGen, claim2.attemptId, claim2.consentEpochAtStart)
        assertTrue(SessionService.lifecycle.attachActiveHandle(handle2, "Aktif · Mendengarkan").accepted)

        service.onStartCommand(capturedStart, 0, 2)
        val dupAttempt2 = Intent(capturedStart).apply {
            putExtra(SessionService.EXTRA_START_ATTEMPT_ID, attempt2)
        }
        service.onStartCommand(dupAttempt2, 0, 3)

        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertTrue(SessionService.isRunning())
        assertEquals(0, handle2.teardownCount.get())
        assertEquals(SessionUiPhase.ACTIVE, SessionService.latestUiSnapshot().phase)
        serviceCtrl.destroy()
    }

    @Test
    fun onTaskRemovedAndOnDestroyAreIdempotentPublishIdleOnceAndAllowReopen() {
        val app = RuntimeEnvironment.getApplication()
        val idleSnapshots = CopyOnWriteArrayList<SessionUiSnapshot>()
        SessionService.uiSnapshotListener = { snap ->
            if (snap.phase == SessionUiPhase.IDLE) idleSnapshots.add(snap)
        }

        val serviceCtrl = Robolectric.buildService(SessionService::class.java).create()
        val service = serviceCtrl.get()

        val attemptId = SessionService.reserveStartAttempt()!!
        assertTrue(SessionService.markStartDispatched(attemptId, consentGrantedNow = true))
        val claim = SessionService.lifecycle.claimStartAttempt(attemptId, consentGrantedNow = true)
        assertTrue(claim.accepted)
        val handle = FakeSessionHandle(claim.sessionGen, claim.attemptId, claim.consentEpochAtStart)
        assertTrue(SessionService.lifecycle.attachActiveHandle(handle, "Aktif · Mendengarkan").accepted)
        KeyStoreVault.saveLastEndDiag(app, "Running")

        // Task removed while session is active -> teardown once, IDLE published once, SERVICE_DESTROYED saved.
        service.onTaskRemoved(null)
        assertEquals(1, handle.teardownCount.get())
        assertEquals(1, idleSnapshots.size)
        assertEquals(SessionUiPhase.IDLE, SessionService.latestUiSnapshot().phase)
        assertFalse(SessionService.isRunning())
        assertTrue(KeyStoreVault.loadLastEndDiag(app).startsWith("STOP:SERVICE_DESTROYED"))
        val savedEndAfterTaskRemoved = KeyStoreVault.loadLastEndDiag(app)

        // Subsequent onDestroy() MUST be strictly idempotent (no second teardown, no second IDLE publish).
        service.onDestroy()
        assertEquals(1, handle.teardownCount.get())
        assertEquals(1, idleSnapshots.size)
        assertEquals(savedEndAfterTaskRemoved, KeyStoreVault.loadLastEndDiag(app))

        // Reopen a brand-new MainActivity in the same process.
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        mainCtrl.start().resume().visible()
        ShadowLooper.idleMainLooper()

        assertEquals(
            main.getString(R.string.state_idle),
            main.findViewById<TextView>(R.id.sessionStateBadge).text.toString(),
        )
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        // Calling requestStop when idle must not overwrite STOP:SERVICE_DESTROYED.
        main.requestStop()
        assertEquals(savedEndAfterTaskRemoved, KeyStoreVault.loadLastEndDiag(app))
    }

    @Test
    fun staleGenerationCallbacksCannotAffectNewerSession() {
        val store = SessionService.lifecycle
        val a1 = SessionService.reserveStartAttempt()!!
        val c1 = store.claimStartAttempt(a1, consentGrantedNow = true)
        val g1 = FakeSessionHandle(c1.sessionGen, c1.attemptId, c1.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g1, "G1 aktif").accepted)
        assertTrue(store.terminateHandle(g1, LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP), null, true).accepted)

        val a2 = SessionService.reserveStartAttempt()!!
        val c2 = store.claimStartAttempt(a2, consentGrantedNow = true)
        val g2 = FakeSessionHandle(c2.sessionGen, c2.attemptId, c2.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g2, "G2 aktif").accepted)

        // Late callbacks from G1 must all be rejected.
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

        // Subtest A: consent revoked then re-granted BEFORE delayed Done commits.
        val a1 = SessionService.reserveStartAttempt()!!
        val c1 = store.claimStartAttempt(a1, consentGrantedNow = true)
        val g1 = FakeSessionHandle(c1.sessionGen, c1.attemptId, c1.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g1, "Aktif").accepted)

        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        mainCtrl.start().resume().visible()
        ShadowLooper.idleMainLooper()

        // User revokes consent while G1 is active, then re-grants consent before G1 Done finishes.
        main.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = false
        ShadowLooper.idleMainLooper()
        assertTrue("Expected G1 torn down on consent revoke", g1.teardownCount.get() >= 1)
        main.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = true
        ShadowLooper.idleMainLooper()

        // Delayed Done from G1 with stale consentEpochAtStart must never surface summary.
        assertFalse(store.terminateHandle(g1, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE), secretDone, consentGrantedNow = true).accepted)
        assertNull(store.latestSnapshot().transientDoneSummary)
        assertEquals(View.GONE, main.findViewById<View>(R.id.doneSummaryBox).visibility)

        // Subtest B: G2 commits Done cleanly, consent revoke clears it, then out-of-order old UI snapshot arrives.
        val a2 = SessionService.reserveStartAttempt()!!
        val c2 = store.claimStartAttempt(a2, consentGrantedNow = true)
        val g2 = FakeSessionHandle(c2.sessionGen, c2.attemptId, c2.consentEpochAtStart)
        assertTrue(store.attachActiveHandle(g2, "G2 aktif").accepted)
        val doneRes = store.terminateHandle(g2, LocalDiagnostic(DiagPhase.STOP, DiagCode.DONE), secretDone, consentGrantedNow = true)
        assertTrue(doneRes.accepted)
        val oldDoneSnapshot = doneRes.snapshotToNotify!!
        assertEquals(secretDone, oldDoneSnapshot.transientDoneSummary)

        main.applySessionSnapshot(oldDoneSnapshot)
        assertEquals(View.VISIBLE, main.findViewById<View>(R.id.doneSummaryBox).visibility)

        // Revoking consent advances version & clears Done summary.
        main.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = false
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, main.findViewById<View>(R.id.doneSummaryBox).visibility)

        // Delayed older snapshot (lower version) MUST be ignored by MainActivity.
        main.applySessionSnapshot(oldDoneSnapshot)
        assertEquals(View.GONE, main.findViewById<View>(R.id.doneSummaryBox).visibility)
        assertEquals("", main.findViewById<TextView>(R.id.doneSummaryText).text.toString())

        // Verify Done summary never leaked into KeyStoreVault, diagnostics, or savedInstanceState.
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

        val dispatched = mutableListOf<Intent>()
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { readyInput() }
        main.screenCaptureLauncherOverride = { _, _ -> Unit }
        main.serviceStarterOverride = { intent -> dispatched.add(intent) }
        mainCtrl.start().resume().visible()
        main.findViewById<EditText>(R.id.inputCommand).setText("Buka Setelan lalu cek versi Android")
        ShadowLooper.idleMainLooper()

        // 1. Permission denial recovers UI and preserves STOP:DONE.
        main.findViewById<Button>(R.id.btnStart).performClick()
        assertFalse(main.findViewById<Button>(R.id.btnStart).isEnabled)
        invokeOnActivityResult(main, 1001, Activity.RESULT_CANCELED, null)
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals(main.getString(R.string.msg_capture_cancelled), main.findViewById<TextView>(R.id.startPermissionNotice).text.toString())
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // 2. startForegroundService failure cancels reservation and restores UI cleanly.
        main.serviceStarterOverride = { throw IllegalStateException("FGS start denied") }
        main.findViewById<Button>(R.id.btnStart).performClick()
        invokeOnActivityResult(main, 1001, Activity.RESULT_OK, Intent("fake.projection"))
        assertTrue(main.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals(main.getString(R.string.msg_start_dispatch_failed), main.findViewById<TextView>(R.id.startPermissionNotice).text.toString())
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // 3. Rotation during MediaProjection prompt preserves non-secret attempt token without secrets.
        main.serviceStarterOverride = { intent -> dispatched.add(intent) }
        main.findViewById<Button>(R.id.btnStart).performClick()
        val saved = Bundle()
        mainCtrl.saveInstanceState(saved)
        assertFalse(saved.toString().contains("enc_api_key"))
        val savedToken = saved.getLong(MainActivity.KEY_PENDING_ATTEMPT_ID, -1L)
        assertTrue(savedToken > 0L)

        val rotatedCtrl = Robolectric.buildActivity(MainActivity::class.java).create(saved)
        val rotated = rotatedCtrl.get()
        rotated.readinessSourceOverride = { readyInput() }
        rotated.serviceStarterOverride = { intent -> dispatched.add(intent) }
        rotatedCtrl.start().resume().visible()
        ShadowLooper.idleMainLooper()
        assertFalse(rotated.findViewById<Button>(R.id.btnStart).isEnabled)
        assertTrue(rotated.findViewById<Button>(R.id.btnStop).isEnabled)

        // Dispatch after rotation carries the exact same reserved attemptId.
        invokeOnActivityResult(rotated, 1001, Activity.RESULT_OK, Intent("fake.projection.rotated"))
        assertEquals(1, dispatched.size)
        assertEquals(savedToken, dispatched[0].getLongExtra(SessionService.EXTRA_START_ATTEMPT_ID, -1L))

        // Duplicate RESULT_OK for same attemptId must NOT dispatch a second Intent.
        invokeOnActivityResult(rotated, 1001, Activity.RESULT_OK, Intent("fake.projection.dup"))
        assertEquals(1, dispatched.size)

        // 4. Redelivery with missing/invalid token to SessionService is rejected before getMediaProjection.
        val serviceCtrl = Robolectric.buildService(SessionService::class.java).create()
        val service = serviceCtrl.get()
        val noTokenIntent = Intent(app, SessionService::class.java).apply {
            action = SessionService.ACTION_START
            putExtra(SessionService.EXTRA_RESULT_CODE, Activity.RESULT_OK)
            putExtra(SessionService.EXTRA_PROJECTION_DATA, Intent("fake.no.token"))
            putExtra(SessionService.EXTRA_COMMAND, "Buka Setelan")
        }
        service.onStartCommand(noTokenIntent, 0, 9)
        assertEquals(0, RecordingMediaProjectionManagerShadow.getMediaProjectionCalls.get())
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))
        assertNotNull(service)
        serviceCtrl.destroy()
    }
}
