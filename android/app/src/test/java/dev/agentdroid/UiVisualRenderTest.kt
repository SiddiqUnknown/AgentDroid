package dev.agentdroid

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileOutputStream

/**
 * Actual XML-to-PNG visual renders (full-scroll & viewport-cropped), layout bounds, overlap,
 * touch-target (>= 48dp), TalkBack accessibility, narrow-screen (320dp), large-font (1.5x / 2.0x),
 * and targeted regression tests for all 7 AD-UI1 R1 findings (3 P1 + 4 P2).
 * Outputs PNGs strictly to untracked build directory `build/reports/ui-verify/`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiVisualRenderTest {

    private val outputDir = File("build/reports/ui-verify")

    @Before
    fun setUp() {
        outputDir.mkdirs()
        SessionService.resetUiSnapshotForTests()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("agentdroid_vault_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun unreadyInput() = SetupReadinessInput(
        isOfflineVariant = false,
        accessibilityConnected = false,
        capabilities = null,
        overlayGranted = false,
        notificationPermissionRequired = true,
        notificationGranted = false,
        batteryExempted = false,
        hasApiKey = false,
        consentGranted = false,
        commandText = "",
        model = "gemini-3.8-flash",
        maxSteps = 20,
        isSessionRunning = false,
    )

    private fun readyInput(command: String = "Buka Setelan lalu cek versi Android") = SetupReadinessInput(
        isOfflineVariant = false,
        accessibilityConnected = true,
        capabilities = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = true),
        overlayGranted = true,
        notificationPermissionRequired = true,
        notificationGranted = true,
        batteryExempted = false,
        hasApiKey = true,
        consentGranted = true,
        commandText = command,
        model = "gemini-3.8-flash",
        maxSteps = 20,
        isSessionRunning = false,
    )

    private fun applyFontScale(scale: Float) {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Configuration(app.resources.configuration)
        cfg.fontScale = scale
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(cfg, app.resources.displayMetrics)
    }

    private fun measureAndRenderToPng(
        view: View,
        widthPx: Int,
        fileName: String,
        expandScrollContent: Boolean = true,
        cropHeightPx: Int? = null,
    ): Pair<View, File> {
        val target = if (expandScrollContent && view is ScrollView && view.childCount > 0) {
            view.getChildAt(0)
        } else {
            view
        }

        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        target.measure(widthSpec, heightSpec)
        val fullH = target.measuredHeight.coerceIn(1, 14000)
        target.layout(0, 0, widthPx, fullH)

        val renderH = if (cropHeightPx != null) minOf(fullH, cropHeightPx) else fullH
        val bmp = Bitmap.createBitmap(widthPx, renderH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(0xFF0B1117.toInt())
        target.draw(canvas)

        val out = File(outputDir, fileName)
        FileOutputStream(out).use { fos ->
            assertTrue("PNG compression failed for $fileName", bmp.compress(Bitmap.CompressFormat.PNG, 100, fos))
        }
        bmp.recycle()
        assertTrue("Expected non-empty PNG at ${out.absolutePath}", out.exists() && out.length() > 1024L)
        return target to out
    }

    private fun collectLabelForIds(root: View, out: MutableSet<Int>) {
        if (root is TextView && root.labelFor != View.NO_ID) {
            out.add(root.labelFor)
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectLabelForIds(root.getChildAt(i), out)
            }
        }
    }

    private fun assertLayoutQuality(root: View, density: Float, maxWidthPx: Int, contextName: String) {
        val minTouchPx = (48f * density).toInt()
        val labelForIds = mutableSetOf<Int>()
        collectLabelForIds(root, labelForIds)

        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            val idName = try {
                if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else v::class.java.simpleName
            } catch (_: Exception) {
                v::class.java.simpleName
            }

            if (v.isClickable || v is EditText || v is CheckBox) {
                assertTrue(
                    "[$contextName] Touch target width < 48dp on $idName: ${v.width}px (min ${minTouchPx}px)",
                    v.width >= minTouchPx - 2,
                )
                assertTrue(
                    "[$contextName] Touch target height < 48dp on $idName: ${v.height}px (min ${minTouchPx}px)",
                    v.height >= minTouchPx - 2,
                )
            }

            if (v is ImageButton) {
                assertTrue(
                    "[$contextName] ImageButton $idName missing contentDescription",
                    !v.contentDescription.isNullOrBlank(),
                )
            } else if (v is ImageView) {
                assertEquals(
                    "[$contextName] Decorative ImageView $idName must be IMPORTANT_FOR_ACCESSIBILITY_NO",
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                    v.importantForAccessibility,
                )
            }

            if (v is EditText) {
                assertTrue(
                    "[$contextName] EditText $idName must be referenced by a labelFor TextView",
                    v.id != View.NO_ID && labelForIds.contains(v.id),
                )
            }

            if (v is ViewGroup) {
                val innerRight = v.width - v.paddingRight
                val visibleChildren = (0 until v.childCount).map { v.getChildAt(it) }
                    .filter { it.visibility == View.VISIBLE }

                for (child in visibleChildren) {
                    val childId = try {
                        if (child.id != View.NO_ID) child.resources.getResourceEntryName(child.id) else child::class.java.simpleName
                    } catch (_: Exception) {
                        child::class.java.simpleName
                    }
                    assertTrue(
                        "[$contextName] Horizontal overflow on $childId inside $idName: right=${child.right} > innerRight=$innerRight (maxW=$maxWidthPx)",
                        child.right <= innerRight + 2,
                    )
                    assertTrue(
                        "[$contextName] Negative left bound on $childId inside $idName: left=${child.left}",
                        child.left >= -1,
                    )
                }

                if (v is LinearLayout) {
                    for (i in 0 until visibleChildren.size - 1) {
                        val a = visibleChildren[i]
                        val b = visibleChildren[i + 1]
                        if (v.orientation == LinearLayout.HORIZONTAL) {
                            assertTrue(
                                "[$contextName] Horizontal sibling overlap inside $idName: child[$i].right=${a.right} > child[${i + 1}].left=${b.left}",
                                a.right <= b.left + 1,
                            )
                        } else {
                            assertTrue(
                                "[$contextName] Vertical sibling overlap inside $idName: child[$i].bottom=${a.bottom} > child[${i + 1}].top=${b.top}",
                                a.bottom <= b.top + 1,
                            )
                        }
                    }
                }

                for (child in visibleChildren) {
                    walk(child)
                }
            }
        }

        walk(root)
    }

    @Test
    fun render01_onboardingSetupViewportProximityAndHonestCollapse() {
        applyFontScale(1.0f)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        var currentInput = unreadyInput()
        activity.readinessSourceOverride = { currentInput }
        activity.diagnosticsOverride = "None" to "None"
        controller.start().resume().visible()
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()

        assertTrue(
            "MainActivity MUST enforce FLAG_SECURE",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.setupBody).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.examplesContainer).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.diagDetailContainer).visibility)
        assertFalse(activity.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse("btnStop MUST be disabled while Idle", activity.findViewById<Button>(R.id.btnStop).isEnabled)

        val density = activity.resources.displayMetrics.density
        val widthPx = (360f * density).toInt()
        val viewportPx = (780f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            widthPx,
            "01_onboarding_setup.png",
        )
        assertLayoutQuality(laidOut, density, widthPx, "01_onboarding_setup")
        measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            widthPx,
            "01_onboarding_viewport.png",
            cropHeightPx = viewportPx,
        )

        // P2-5: Primary CTA + status card MUST sit inside the initial 780dp viewport.
        val root = activity.findViewById<ViewGroup>(R.id.mainContentRoot)
        val startBottom = activity.computeOffsetTopWithin(root, activity.findViewById(R.id.btnStart)) +
            activity.findViewById<View>(R.id.btnStart).height
        val statusTop = activity.computeOffsetTopWithin(root, activity.findViewById(R.id.sessionStatusCard))
        assertTrue("btnStart should sit inside 780dp viewport, bottom=${startBottom}px", startBottom <= viewportPx)
        assertTrue("sessionStatusCard should start inside 780dp viewport, top=${statusTop}px", statusTop < viewportPx)

        // P2-5: scrollToConsent MUST use offset relative to mainContentRoot, not setupBody!
        val consentBox = activity.findViewById<View>(R.id.privacyDisclosureBox)
        val relScrollOffset = activity.computeOffsetTopWithin(root, consentBox)
        assertTrue(
            "Expected ScrollView-relative offset ($relScrollOffset) > setupBody-local top (${consentBox.top})",
            relScrollOffset > consentBox.top,
        )
        activity.scrollToConsent()
        ShadowLooper.idleMainLooper()
        assertTrue(
            "scrollToConsent must focus disclosure heading, not skip to checkbox",
            activity.findViewById<View>(R.id.privacyDisclosureTitle).hasFocus(),
        )

        // P1-2: Collapsing setup at 0/4 MUST show honest summary (never claim Overlay/Key/Consent).
        activity.findViewById<Button>(R.id.btnToggleSetup).performClick()
        val compact0 = activity.findViewById<TextView>(R.id.setupCompactSummary).text.toString()
        assertTrue("Expected 0/4 summary, got: $compact0", compact0.contains("0/4"))
        assertFalse(compact0.contains("Overlay diizinkan"))
        assertFalse(compact0.contains("Kunci tersimpan"))
        assertFalse(compact0.contains("Persetujuan aktif"))

        // P1-2: Updating readiness (simulating return from Settings / Android Settings) refreshes 1/4..4/4.
        currentInput = currentInput.copy(overlayGranted = true, hasApiKey = true)
        activity.refreshAllUi()
        assertEquals("2/4 siap", activity.findViewById<TextView>(R.id.setupProgressBadge).text.toString())
        assertTrue(activity.findViewById<TextView>(R.id.setupCompactSummary).text.toString().contains("2/4"))
    }

    @Test
    fun render02_readyExamplesToggleDoneSummaryAndCollapsibleDetail() {
        applyFontScale(1.0f)
        KeyStoreVault.setConsentGranted(RuntimeEnvironment.getApplication(), true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        var currentCmd = ""
        activity.readinessSourceOverride = { readyInput(command = currentCmd) }
        activity.diagnosticsOverride =
            "STEP:SENSITIVE_TARGET rw=1 rc=1 app=1 ovl=0 sys=2 n=14 frm=OK" to "STOP:DONE"
        activity.sessionSnapshotOverride = SessionUiSnapshot(
            phase = SessionUiPhase.IDLE,
            statusText = "STOP:DONE — Selesai",
            transientDoneSummary = "Versi Android di perangkat: Android 14.",
        )
        controller.start().resume().visible()
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()

        // P2-5: Expand collapsed examples and click chipExample1.
        assertEquals(View.GONE, activity.findViewById<View>(R.id.examplesContainer).visibility)
        activity.findViewById<Button>(R.id.btnToggleExamples).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.examplesContainer).visibility)
        activity.findViewById<Button>(R.id.chipExample1).performClick()
        currentCmd = activity.findViewById<EditText>(R.id.inputCommand).text.toString()
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()
        // Collapse back for clean default screenshot
        activity.findViewById<Button>(R.id.btnToggleExamples).performClick()

        assertEquals(activity.getString(R.string.example_gemini_1), currentCmd)
        assertTrue(activity.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.setupBody).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.setupCompactSummary).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.setupCompactSummary).text.toString().contains("4/4"))

        // P2-7: Done summary visible inside FLAG_SECURE MainActivity; STOP:DONE stays inside Detail only.
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.doneSummaryBox).visibility)
        assertFalse(
            "Main statusBanner should show clean Indonesian title without raw STOP:DONE token",
            activity.findViewById<TextView>(R.id.statusBanner).text.toString().contains("STOP:DONE"),
        )
        assertTrue(
            activity.findViewById<TextView>(R.id.statusBanner).text.toString().contains("Sesi selesai"),
        )
        assertEquals(
            "Versi Android di perangkat: Android 14.",
            activity.findViewById<TextView>(R.id.doneSummaryText).text.toString(),
        )
        assertFalse(activity.findViewById<TextView>(R.id.doneSummaryText).isSaveEnabled)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.diagDetailContainer).visibility)

        val density = activity.resources.displayMetrics.density
        val widthPx = (360f * density).toInt()
        val viewportPx = (780f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            widthPx,
            "02_ready_command_first.png",
        )
        assertLayoutQuality(laidOut, density, widthPx, "02_ready_command_first")
        measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            widthPx,
            "02_ready_viewport.png",
            cropHeightPx = viewportPx,
        )

        // Toggle Detail open and verify technical codes appear.
        activity.findViewById<Button>(R.id.btnToggleDiagDetail).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.diagDetailContainer).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.diagLastPauseText).text.contains("STEP:SENSITIVE_TARGET"))
        assertTrue(activity.findViewById<TextView>(R.id.diagLastEndText).text.contains("STOP:DONE"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.endRecoveryText).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.endRecoveryText).text.toString().startsWith("Cara pulih:"))

        // P2-7: Transient Done summary MUST NOT enter savedInstanceState Bundle or diagnostics.
        val bundle = Bundle()
        controller.saveInstanceState(bundle)
        assertFalse(bundle.toString().contains("Versi Android di perangkat"))

        // P2-7: Revoking consent clears transient Done summary immediately.
        assertTrue(activity.findViewById<CheckBox>(R.id.checkboxConsent).isChecked)
        activity.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = false
        ShadowLooper.idleMainLooper()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.doneSummaryBox).visibility)
    }

    @Test
    fun p1_1_explicitStatusSourceFixesSecureDarkWaitingConfirmAndSessionEnd() {
        applyFontScale(1.0f)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        activity.readinessSourceOverride = { readyInput() }
        controller.start().resume()
        ShadowLooper.idleMainLooper()

        // PRE:PROT_SECURE_DARK MUST display Dijeda (NOT Aktif)!
        activity.applySessionSnapshot(
            SessionUiSnapshot(SessionUiPhase.PAUSED, "PRE:PROT_SECURE_DARK — Dark or blank app content"),
        )
        assertEquals(
            activity.getString(R.string.state_paused),
            activity.findViewById<TextView>(R.id.sessionStateBadge).text.toString(),
        )
        assertTrue(activity.findViewById<Button>(R.id.btnStop).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.btnStart).isEnabled)

        // WAITING_CONFIRM badge
        activity.applySessionSnapshot(
            SessionUiSnapshot(SessionUiPhase.WAITING_CONFIRM, "Menunggu konfirmasi tindakan berisiko"),
        )
        assertEquals(
            activity.getString(R.string.state_waiting_confirm),
            activity.findViewById<TextView>(R.id.sessionStateBadge).text.toString(),
        )

        // Transition back to ACTIVE after confirm approval/denial
        activity.applySessionSnapshot(
            SessionUiSnapshot(SessionUiPhase.ACTIVE, "Aktif · Mendengarkan"),
        )
        assertEquals(
            activity.getString(R.string.state_active),
            activity.findViewById<TextView>(R.id.sessionStateBadge).text.toString(),
        )

        // Session ends while MainActivity is visible -> Mulai unlocks & Stop disables immediately!
        activity.applySessionSnapshot(SessionUiSnapshot(SessionUiPhase.IDLE, "STOP:DONE"))
        assertEquals(
            activity.getString(R.string.state_idle),
            activity.findViewById<TextView>(R.id.sessionStateBadge).text.toString(),
        )
        assertTrue(activity.findViewById<Button>(R.id.btnStart).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.btnStop).isEnabled)

        // MediaProjection cancel notice is separated from session status badge.
        val method = MainActivity::class.java.getDeclaredMethod(
            "onActivityResult",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            android.content.Intent::class.java,
        )
        method.isAccessible = true
        method.invoke(activity, 1001, Activity.RESULT_CANCELED, null)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.startPermissionNotice).visibility)
        assertEquals(
            activity.getString(R.string.msg_capture_cancelled),
            activity.findViewById<TextView>(R.id.startPermissionNotice).text.toString(),
        )
        assertEquals(
            activity.getString(R.string.state_idle),
            activity.findViewById<TextView>(R.id.sessionStateBadge).text.toString(),
        )
    }

    @Test
    fun p2_4_idleStopAndConsentRevokePreserveLastEndAndCancelPendingStart() {
        applyFontScale(1.0f)
        val app = RuntimeEnvironment.getApplication()
        KeyStoreVault.saveLastEndDiag(app, "STOP:DONE")
        KeyStoreVault.setConsentGranted(app, true)

        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        activity.readinessSourceOverride = { readyInput() }
        controller.start().resume()
        ShadowLooper.idleMainLooper()

        // While Idle: Stop is disabled; calling Stop or unchecking consent MUST NOT overwrite STOP:DONE.
        assertFalse(activity.findViewById<Button>(R.id.btnStop).isEnabled)
        activity.requestStop()
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        activity.findViewById<CheckBox>(R.id.checkboxConsent).isChecked = false
        ShadowLooper.idleMainLooper()
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))

        // While start is pending: Stop becomes enabled and cancels pending start without touching STOP:DONE.
        activity.pendingStartOverrideForTest = true
        activity.refreshAllUi()
        assertTrue(activity.findViewById<Button>(R.id.btnStop).isEnabled)
        activity.requestStop()
        assertFalse(activity.findViewById<Button>(R.id.btnStop).isEnabled)
        assertEquals("STOP:DONE", KeyStoreVault.loadLastEndDiag(app))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.startPermissionNotice).visibility)
    }

    @Test
    fun render03_settingsExplicitSaveAndTransparentKeyTest() {
        applyFontScale(1.0f)
        val app = RuntimeEnvironment.getApplication()
        KeyStoreVault.saveModel(app, "gemini-3.8-flash")
        KeyStoreVault.saveMaxSteps(app, 20)

        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        ShadowLooper.idleMainLooper()

        assertTrue(
            "SettingsActivity MUST enforce FLAG_SECURE",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
        val note = activity.findViewById<TextView>(R.id.testKeyTransparencyNote)
        assertEquals(View.VISIBLE, note.visibility)
        assertTrue(note.text.toString().contains("tanpa data layar"))

        // P2-6: Edit model & max_steps WITHOUT pressing Simpan pengaturan.
        activity.findViewById<EditText>(R.id.inputModel).setText("gemini-custom-unsaved")
        activity.findViewById<EditText>(R.id.inputMaxSteps).setText("77")
        val keyInput = activity.findViewById<EditText>(R.id.inputApiKey)
        keyInput.setText("DUMMY_NOT_A_REAL_KEY_0000")
        assertFalse(keyInput.isSaveEnabled)

        // Clicking Simpan kunci MUST NOT persist model or max_steps.
        activity.findViewById<Button>(R.id.btnSaveKey).performClick()
        assertEquals("gemini-3.8-flash", KeyStoreVault.loadModel(app))
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))

        // Clicking Uji kunci MUST read model in-memory and MUST NOT persist model or max_steps.
        assertEquals("gemini-custom-unsaved", activity.readKeyTestModelInMemory())
        keyInput.setText("")
        activity.findViewById<Button>(R.id.btnTestKey).performClick()
        assertEquals("gemini-3.8-flash", KeyStoreVault.loadModel(app))
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))

        // Invalid max_steps rejected inline before saving.
        activity.findViewById<EditText>(R.id.inputMaxSteps).setText("150")
        assertFalse(activity.saveModelAndMaxSteps())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.errorMaxSteps).visibility)
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))

        // Clicking Simpan pengaturan persists BOTH model and max_steps explicitly.
        activity.findViewById<EditText>(R.id.inputMaxSteps).setText("77")
        assertTrue(activity.saveModelAndMaxSteps())
        assertEquals("gemini-custom-unsaved", KeyStoreVault.loadModel(app))
        assertEquals(77, KeyStoreVault.loadMaxSteps(app))

        val density = activity.resources.displayMetrics.density
        val widthPx = (360f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.settingsScrollView),
            widthPx,
            "03_settings_masked_key.png",
        )
        assertLayoutQuality(laidOut, density, widthPx, "03_settings_masked_key")

        // Verify API key text is scrubbed during onSaveInstanceState.
        keyInput.setText("DUMMY_NOT_A_REAL_KEY_0000")
        val saved = Bundle()
        controller.saveInstanceState(saved)
        assertEquals("", keyInput.text.toString())
        assertFalse(saved.toString().contains("DUMMY_NOT_A_REAL_KEY_0000"))
    }

    @Test
    fun render04_hudPillAndLocalizedRiskConfirmCard() {
        applyFontScale(1.0f)
        val app = RuntimeEnvironment.getApplication()
        app.setTheme(R.style.Theme_AgentDroid)
        val root = LayoutInflater.from(app).inflate(R.layout.hud_overlay, null)
        root.findViewById<TextView>(R.id.hudStatusText).text = "Menunggu konfirmasi"
        root.findViewById<Button>(R.id.hudResumeBtn).visibility = View.GONE
        root.findViewById<View>(R.id.hudConfirmCard).visibility = View.VISIBLE
        root.findViewById<TextView>(R.id.hudConfirmSummary).text = "Ketuk \"Hapus item uji\""
        root.findViewById<TextView>(R.id.hudConfirmReason).text =
            RiskCategoryLocalizer.formatForHud("destructive_action", "Matched keyword (destructive_action)")

        assertTrue(root.filterTouchesWhenObscured)
        assertTrue(root.findViewById<Button>(R.id.hudConfirmBtn).filterTouchesWhenObscured)
        assertTrue(root.findViewById<Button>(R.id.hudCancelBtn).filterTouchesWhenObscured)
        assertTrue(root.findViewById<Button>(R.id.hudStopBtn).filterTouchesWhenObscured)
        assertFalse(root.findViewById<TextView>(R.id.hudConfirmReason).text.contains("destructive_action"))

        val density = app.resources.displayMetrics.density
        val widthPx = (320f * density).toInt()
        val viewportHPx = (640f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            root,
            widthPx,
            "04_hud_and_risk_card.png",
            expandScrollContent = false,
        )
        assertLayoutQuality(laidOut, density, widthPx, "04_hud_and_risk_card")

        assertTrue(
            HudLayoutGuard.verifyPostLayoutControls(
                root = laidOut,
                stopBtn = root.findViewById(R.id.hudStopBtn),
                cancelBtn = root.findViewById(R.id.hudCancelBtn),
                confirmBtn = root.findViewById(R.id.hudConfirmBtn),
                detailsScroll = root.findViewById(R.id.hudConfirmDetailsScroll),
                viewportWidthPx = widthPx,
                viewportHeightPx = viewportHPx,
                topOffsetPx = (24f * density).toInt(),
                minTouchPx = (48f * density).toInt(),
                minButtonGapPx = (16f * density).toInt(),
            ),
        )
    }

    @Test
    @Config(qualifiers = "w320dp-h740dp-xxhdpi")
    fun render05_narrow320dpLargeFontAndScrollableLongHudWithFailClosedGuard() {
        // MainActivity at 320dp & fontScale 1.5x
        applyFontScale(1.5f)
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = { unreadyInput() }
        main.diagnosticsOverride =
            "STEP:PROT_SECURE_DARK rw=1 rc=1 app=1 ovl=0 sys=2 n=8 frm=DARK" to "STOP:BUDGET_STEPS"
        mainCtrl.start().resume()
        main.refreshAllUi()
        ShadowLooper.idleMainLooper()

        val d = main.resources.displayMetrics.density
        val w320 = (320f * d).toInt()
        val (mainLaidOut, _) = measureAndRenderToPng(
            main.findViewById(R.id.mainScrollView),
            w320,
            "05_narrow_320dp_font_1_5x.png",
        )
        assertLayoutQuality(mainLaidOut, d, w320, "05_narrow_320dp_font_1_5x")

        // SettingsActivity at 320dp & fontScale 2.0x
        applyFontScale(2.0f)
        val setCtrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val settings = setCtrl.get()
        ShadowLooper.idleMainLooper()
        val (settingsLaidOut, _) = measureAndRenderToPng(
            settings.findViewById(R.id.settingsScrollView),
            w320,
            "06_narrow_320dp_font_2_0x_settings.png",
        )
        assertLayoutQuality(settingsLaidOut, d, w320, "06_narrow_320dp_font_2_0x_settings")

        // P1-3: Long-content HUD confirmation card at 320dp & fontScale 2.0x inside bounded 560dp viewport!
        val hudRoot = LayoutInflater.from(settings).inflate(R.layout.hud_overlay, null)
        hudRoot.findViewById<TextView>(R.id.hudStatusText).text = "Menunggu konfirmasi"
        hudRoot.findViewById<Button>(R.id.hudResumeBtn).visibility = View.GONE
        val card = hudRoot.findViewById<LinearLayout>(R.id.hudConfirmCard)
        card.visibility = View.VISIBLE
        hudRoot.findViewById<TextView>(R.id.hudConfirmSummary).text =
            "Ketuk \"Hapus seluruh riwayat transaksi dan akun cadangan yang dipilih sekarang juga untuk membersihkan penyimpanan perangkat secara permanen\""
        hudRoot.findViewById<TextView>(R.id.hudConfirmReason).text =
            RiskCategoryLocalizer.formatForHud("destructive_action", "Matched keyword (destructive_action)")

        val pill = hudRoot.findViewById<View>(R.id.hudPill)
        val header = hudRoot.findViewById<View>(R.id.hudConfirmHeader)
        val scroll = hudRoot.findViewById<MaxHeightScrollView>(R.id.hudConfirmDetailsScroll)
        val detailsContent = hudRoot.findViewById<View>(R.id.hudConfirmDetailsContent)
        val actionsRow = hudRoot.findViewById<View>(R.id.hudConfirmActionsRow)

        val safeViewportH = (560f * d).toInt()
        val topOffsetPx = (24f * d).toInt()
        val bottomMarginPx = (12f * d).toInt()
        val wSpec = View.MeasureSpec.makeMeasureSpec(w320, View.MeasureSpec.EXACTLY)
        val uSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        pill.measure(wSpec, uSpec)
        header.measure(wSpec, uSpec)
        actionsRow.measure(wSpec, uSpec)
        val cardChrome = card.paddingTop + card.paddingBottom +
            header.measuredHeight + actionsRow.measuredHeight +
            ((scroll.layoutParams as LinearLayout.LayoutParams).topMargin) +
            ((actionsRow.layoutParams as LinearLayout.LayoutParams).topMargin) +
            ((card.layoutParams as LinearLayout.LayoutParams).topMargin) +
            hudRoot.paddingTop + hudRoot.paddingBottom
        scroll.maxHeightPx = HudLayoutGuard.computeSafeDetailsMaxHeightPx(
            viewportHeightPx = safeViewportH,
            pillHeightPx = pill.measuredHeight,
            cardChromeHeightPx = cardChrome,
            topOffsetPx = topOffsetPx,
            bottomMarginPx = bottomMarginPx,
        )

        val (hudLaidOut, _) = measureAndRenderToPng(
            hudRoot,
            w320,
            "07_narrow_320dp_font_2_0x_hud_long_scroll.png",
            expandScrollContent = false,
        )
        assertLayoutQuality(hudLaidOut, d, w320, "07_narrow_320dp_font_2_0x_hud_long_scroll")
        assertTrue(
            "Long confirmation details MUST scroll inside bounded safe height (scrollH=${scroll.height}, contentH=${detailsContent.height})",
            scroll.height < detailsContent.height,
        )
        assertTrue(
            "STOP, Cancel, and Confirm MUST remain viable inside 560dp viewport at 320dp/2.0x",
            HudLayoutGuard.verifyPostLayoutControls(
                root = hudLaidOut,
                stopBtn = hudRoot.findViewById(R.id.hudStopBtn),
                cancelBtn = hudRoot.findViewById(R.id.hudCancelBtn),
                confirmBtn = hudRoot.findViewById(R.id.hudConfirmBtn),
                detailsScroll = scroll,
                viewportWidthPx = w320,
                viewportHeightPx = safeViewportH,
                topOffsetPx = topOffsetPx,
                minTouchPx = (48f * d).toInt(),
                minButtonGapPx = (16f * d).toInt(),
            ),
        )

        // Fail-closed: an impossibly short viewport (180dp) MUST fail post-layout verification!
        assertFalse(
            "Ultra-short viewport must reject confirmation controls (fail-closed)",
            HudLayoutGuard.verifyPostLayoutControls(
                root = hudLaidOut,
                stopBtn = hudRoot.findViewById(R.id.hudStopBtn),
                cancelBtn = hudRoot.findViewById(R.id.hudCancelBtn),
                confirmBtn = hudRoot.findViewById(R.id.hudConfirmBtn),
                detailsScroll = scroll,
                viewportWidthPx = w320,
                viewportHeightPx = (180f * d).toInt(),
                topOffsetPx = topOffsetPx,
                minTouchPx = (48f * d).toInt(),
                minButtonGapPx = (16f * d).toInt(),
            ),
        )
    }

    @Test
    fun commandDraftSurvivesSaveRestoreWithoutSecrets() {
        applyFontScale(1.0f)
        val ctrl1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act1 = ctrl1.get()
        act1.findViewById<EditText>(R.id.inputCommand).setText("Buka Jam lalu cek alarm")
        val bundle = Bundle()
        ctrl1.saveInstanceState(bundle)

        val ctrl2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act2 = ctrl2.get()
        val ctrl3 = Robolectric.buildActivity(MainActivity::class.java).create(bundle).start().resume()
        assertEquals(
            "Buka Jam lalu cek alarm",
            ctrl3.get().findViewById<EditText>(R.id.inputCommand).text.toString(),
        )
        assertNotNull(act2)
        assertFalse(bundle.toString().contains("enc_api_key"))
    }

    @Test
    fun endRecoveryAndSessionCorrelationHideStalePauseFromOlderSession() {
        applyFontScale(1.0f)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        activity.readinessSourceOverride = { readyInput() }
        // Stale pause from session 4 vs current terminal result from session 5.
        activity.diagnosticsOverride =
            "STEP:PROT_SECURE_DARK sid=4 st=1 tx=0 rx=0" to
                "STOP:API_HTTP_429 sid=5 st=2 tx=2 rx=2 http=429"
        controller.start().resume().visible()
        activity.applySessionSnapshot(SessionUiSnapshot(SessionUiPhase.IDLE, "STOP:API_HTTP_429"))
        ShadowLooper.idleMainLooper()

        assertEquals(View.GONE, activity.findViewById<View>(R.id.pauseGuideBox).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.endTitleText).text.toString().contains("429"))
        assertTrue(activity.findViewById<TextView>(R.id.endExplanationText).text.toString().contains("Sesi #5"))
        assertTrue(activity.findViewById<TextView>(R.id.endExplanationText).text.toString().contains("2 POST terkirim"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.endRecoveryText).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.endRecoveryText).text.toString().startsWith("Cara pulih:"))

        // When pause and end share sid=5, pause card MUST be visible.
        activity.diagnosticsOverride =
            "STEP:PROT_SECURE_DARK sid=5 st=1 tx=1 rx=1" to
                "STOP:API_HTTP_429 sid=5 st=2 tx=2 rx=2 http=429"
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pauseGuideBox).visibility)

        // Check narrow 320dp + 2.0x font scale renders endRecoveryText cleanly with zero overflow/overlap.
        applyFontScale(2.0f)
        val d = activity.resources.displayMetrics.density
        val w320 = (320f * d).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            w320,
            "08_end_recovery_320dp_2_0x.png",
        )
        assertLayoutQuality(laidOut, d, w320, "08_end_recovery_320dp_2_0x")
    }
}
