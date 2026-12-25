package dev.agentdroid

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
 * Actual XML-to-PNG visual render, layout bounds, overlap, touch-target (>= 48dp),
 * TalkBack accessibility, narrow-screen (320dp), and large-font (1.5x / 2.0x) tests.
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
    ): Pair<View, File> {
        val target = if (expandScrollContent && view is ScrollView && view.childCount > 0) {
            view.getChildAt(0)
        } else {
            view
        }

        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        target.measure(widthSpec, heightSpec)
        val renderH = target.measuredHeight.coerceIn(1, 14000)
        target.layout(0, 0, widthPx, renderH)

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
    fun render01_onboardingSetupAndChecks() {
        applyFontScale(1.0f)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        activity.readinessSourceOverride = { unreadyInput() }
        activity.diagnosticsOverride = "None" to "None"
        controller.start().resume()
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()

        assertTrue(
            "MainActivity MUST enforce FLAG_SECURE",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.setupBody).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.nextStepBanner).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.privacyDisclosureBox).visibility)
        assertFalse(activity.findViewById<Button>(R.id.btnStart).isEnabled)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnStartQuickFix).visibility)

        val density = activity.resources.displayMetrics.density
        val widthPx = (360f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            widthPx,
            "01_onboarding_setup.png",
        )
        assertLayoutQuality(laidOut, density, widthPx, "01_onboarding_setup")
    }

    @Test
    fun render02_readyCommandFirstAutoCollapseAndGuidance() {
        applyFontScale(1.0f)
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        var currentCmd = ""
        activity.readinessSourceOverride = { readyInput(command = currentCmd) }
        activity.diagnosticsOverride =
            "STEP:SENSITIVE_TARGET rw=1 rc=1 app=1 ovl=0 sys=2 n=14 frm=OK" to "STOP:DONE"
        controller.start().resume()
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()

        // Clicking example chip fills command input and enables Start.
        val exampleChip = activity.findViewById<Button>(R.id.chipExample1)
        exampleChip.performClick()
        currentCmd = activity.findViewById<EditText>(R.id.inputCommand).text.toString()
        activity.refreshAllUi()
        ShadowLooper.idleMainLooper()

        assertEquals(activity.getString(R.string.example_gemini_1), currentCmd)
        assertTrue(activity.findViewById<Button>(R.id.btnStart).isEnabled)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.setupBody).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.setupCompactSummary).visibility)
        assertTrue(
            activity.findViewById<TextView>(R.id.diagLastPauseText).text.contains("STEP:SENSITIVE_TARGET"),
        )
        assertTrue(
            activity.findViewById<TextView>(R.id.pauseRecoveryText).text.contains("Cara pulih:"),
        )

        val density = activity.resources.displayMetrics.density
        val widthPx = (360f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.mainScrollView),
            widthPx,
            "02_ready_command_first.png",
        )
        assertLayoutQuality(laidOut, density, widthPx, "02_ready_command_first")
    }

    @Test
    fun render03_settingsMaskedKeyFlagSecureAndValidation() {
        applyFontScale(1.0f)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        ShadowLooper.idleMainLooper()

        assertTrue(
            "SettingsActivity MUST enforce FLAG_SECURE",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )

        val keyInput = activity.findViewById<EditText>(R.id.inputApiKey)
        keyInput.setText("DUMMY_NOT_A_REAL_KEY_0000")
        assertFalse(keyInput.isSaveEnabled)

        // Verify invalid max_steps triggers inline error cleanly.
        val stepsInput = activity.findViewById<EditText>(R.id.inputMaxSteps)
        stepsInput.setText("150")
        assertFalse(activity.saveModelAndMaxSteps())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.errorMaxSteps).visibility)

        val density = activity.resources.displayMetrics.density
        val widthPx = (360f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            activity.findViewById(R.id.settingsScrollView),
            widthPx,
            "03_settings_masked_key.png",
        )
        assertLayoutQuality(laidOut, density, widthPx, "03_settings_masked_key")

        // Verify API key text is scrubbed during onSaveInstanceState.
        val saved = Bundle()
        controller.saveInstanceState(saved)
        assertEquals("", keyInput.text.toString())
        assertFalse(saved.toString().contains("DUMMY_NOT_A_REAL_KEY_0000"))
    }

    @Test
    fun render04_hudPillAndRiskConfirmCard() {
        applyFontScale(1.0f)
        val app = RuntimeEnvironment.getApplication()
        app.setTheme(R.style.Theme_AgentDroid)
        val root = LayoutInflater.from(app).inflate(R.layout.hud_overlay, null)
        root.findViewById<TextView>(R.id.hudStatusText).text = "Menunggu konfirmasi"
        root.findViewById<Button>(R.id.hudResumeBtn).visibility = View.VISIBLE
        root.findViewById<View>(R.id.hudConfirmCard).visibility = View.VISIBLE
        root.findViewById<TextView>(R.id.hudConfirmSummary).text = "Ketuk \"Hapus item uji\""
        root.findViewById<TextView>(R.id.hudConfirmReason).text = "Tindakan berisiko: destructive_action"

        assertTrue(root.filterTouchesWhenObscured)
        assertTrue(root.findViewById<Button>(R.id.hudConfirmBtn).filterTouchesWhenObscured)
        assertTrue(root.findViewById<Button>(R.id.hudCancelBtn).filterTouchesWhenObscured)
        assertTrue(root.findViewById<Button>(R.id.hudStopBtn).filterTouchesWhenObscured)

        val density = app.resources.displayMetrics.density
        val widthPx = (320f * density).toInt()
        val (laidOut, _) = measureAndRenderToPng(
            root,
            widthPx,
            "04_hud_and_risk_card.png",
            expandScrollContent = false,
        )
        assertLayoutQuality(laidOut, density, widthPx, "04_hud_and_risk_card")

        val cancelBtn = root.findViewById<Button>(R.id.hudCancelBtn)
        val confirmBtn = root.findViewById<Button>(R.id.hudConfirmBtn)
        val gapPx = confirmBtn.left - cancelBtn.right
        assertTrue(
            "Cancel and Confirm buttons must have >= 16dp gap, got ${gapPx}px",
            gapPx >= (16f * density).toInt() - 1,
        )
    }

    @Test
    @Config(qualifiers = "w320dp-h740dp-xxhdpi")
    fun render05_narrow320dpLargeFont15xAnd20x() {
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

        // HUD confirm card at 320dp & fontScale 2.0x
        val hudRoot = LayoutInflater.from(settings).inflate(R.layout.hud_overlay, null)
        hudRoot.findViewById<TextView>(R.id.hudStatusText).text = "Menunggu konfirmasi"
        hudRoot.findViewById<Button>(R.id.hudResumeBtn).visibility = View.VISIBLE
        hudRoot.findViewById<View>(R.id.hudConfirmCard).visibility = View.VISIBLE
        hudRoot.findViewById<TextView>(R.id.hudConfirmSummary).text = "Ketuk \"Hapus item uji\""
        hudRoot.findViewById<TextView>(R.id.hudConfirmReason).text = "Tindakan berisiko: destructive_action"
        val (hudLaidOut, _) = measureAndRenderToPng(
            hudRoot,
            w320,
            "07_narrow_320dp_font_2_0x_hud.png",
            expandScrollContent = false,
        )
        assertLayoutQuality(hudLaidOut, d, w320, "07_narrow_320dp_font_2_0x_hud")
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
        // Recreate with saved bundle to mirror returning from Settings / config change.
        val ctrl3 = Robolectric.buildActivity(MainActivity::class.java).create(bundle).start().resume()
        assertEquals(
            "Buka Jam lalu cek alarm",
            ctrl3.get().findViewById<EditText>(R.id.inputCommand).text.toString(),
        )
        assertNotNull(act2)
        assertFalse(bundle.toString().contains("enc_api_key"))
    }
}
