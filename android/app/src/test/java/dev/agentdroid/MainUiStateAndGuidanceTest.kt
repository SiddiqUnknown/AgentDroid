package dev.agentdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive JVM unit tests for `SetupReadinessEvaluator`, `CommandExamples`, and
 * `DiagnosticGuidance` Indonesian pause/recovery/end mappings.
 */
class MainUiStateAndGuidanceTest {

    private fun baseInput(
        isOffline: Boolean = false,
        a11yConnected: Boolean = true,
        caps: AccessibilityCapabilityBits? = AccessibilityCapabilityBits(true, true),
        overlay: Boolean = true,
        notifRequired: Boolean = true,
        notifGranted: Boolean = true,
        battery: Boolean = true,
        hasKey: Boolean = true,
        consent: Boolean = true,
        cmd: String = "Buka Setelan lalu cek versi Android",
        model: String = "gemini-3.8-flash",
        maxSteps: Int = 20,
        running: Boolean = false,
    ) = SetupReadinessInput(
        isOfflineVariant = isOffline,
        accessibilityConnected = a11yConnected,
        capabilities = caps,
        overlayGranted = overlay,
        notificationPermissionRequired = notifRequired,
        notificationGranted = notifGranted,
        batteryExempted = battery,
        hasApiKey = hasKey,
        consentGranted = consent,
        commandText = cmd,
        model = model,
        maxSteps = maxSteps,
        isSessionRunning = running,
    )

    @Test
    fun readinessEvaluatorPrioritizesRequiredBlockersAndAutoCollapsesWhenReady() {
        val noA11y = SetupReadinessEvaluator.evaluate(baseInput(a11yConnected = false, caps = null))
        assertFalse(noA11y.allRequiredReady)
        assertEquals(SetupStep.ACCESSIBILITY, noA11y.nextStep)
        assertEquals(StartBlocker.ACCESSIBILITY, noA11y.startBlocker)
        assertEquals(3, noA11y.completedRequired)
        assertEquals(4, noA11y.totalRequired)

        val partialFlags = SetupReadinessEvaluator.evaluate(
            baseInput(caps = AccessibilityCapabilityBits(retrieveWindows = false, retrieveContent = true)),
        )
        assertFalse(partialFlags.allRequiredReady)
        assertEquals(SetupStep.ACCESSIBILITY_FLAGS, partialFlags.nextStep)
        assertEquals(StartBlocker.ACCESSIBILITY_FLAGS, partialFlags.startBlocker)

        val noOverlay = SetupReadinessEvaluator.evaluate(baseInput(overlay = false))
        assertEquals(SetupStep.OVERLAY, noOverlay.nextStep)
        assertEquals(StartBlocker.OVERLAY, noOverlay.startBlocker)

        val noKey = SetupReadinessEvaluator.evaluate(baseInput(hasKey = false))
        assertEquals(SetupStep.API_KEY, noKey.nextStep)
        assertEquals(StartBlocker.API_KEY, noKey.startBlocker)

        val noConsent = SetupReadinessEvaluator.evaluate(baseInput(consent = false))
        assertEquals(SetupStep.CONSENT, noConsent.nextStep)
        assertEquals(StartBlocker.CONSENT, noConsent.startBlocker)

        val badSteps = SetupReadinessEvaluator.evaluate(baseInput(maxSteps = 0))
        assertTrue(badSteps.allRequiredReady)
        assertEquals(StartBlocker.INVALID_MAX_STEPS, badSteps.startBlocker)
        assertFalse(badSteps.canStartSession)

        val emptyCmd = SetupReadinessEvaluator.evaluate(baseInput(cmd = "   "))
        assertTrue(emptyCmd.allRequiredReady)
        assertEquals(StartBlocker.EMPTY_COMMAND, emptyCmd.startBlocker)
        assertFalse(emptyCmd.canStartSession)

        val running = SetupReadinessEvaluator.evaluate(baseInput(running = true))
        assertEquals(StartBlocker.ALREADY_RUNNING, running.startBlocker)
        assertFalse(running.canStartSession)

        // Optional recommendations do NOT block Start and still auto-collapse required setup.
        val readyWithOptional = SetupReadinessEvaluator.evaluate(baseInput(notifGranted = false, battery = false))
        assertTrue(readyWithOptional.allRequiredReady)
        assertTrue(readyWithOptional.shouldAutoCollapseSetup)
        assertTrue(readyWithOptional.canStartSession)
        assertEquals(SetupStep.NOTIFICATION, readyWithOptional.nextStep)

        val readyNoBattery = SetupReadinessEvaluator.evaluate(baseInput(battery = false))
        assertEquals(SetupStep.BATTERY, readyNoBattery.nextStep)
        assertTrue(readyNoBattery.canStartSession)

        val fullyReady = SetupReadinessEvaluator.evaluate(baseInput())
        assertTrue(fullyReady.canStartSession)
        assertNull(fullyReady.nextStep)
        assertNull(fullyReady.startBlocker)

        // Offline variant skips API key requirement (3 required items total).
        val offlineReady = SetupReadinessEvaluator.evaluate(baseInput(isOffline = true, hasKey = false))
        assertTrue(offlineReady.allRequiredReady)
        assertEquals(3, offlineReady.totalRequired)
        assertEquals(3, offlineReady.completedRequired)
        assertTrue(offlineReady.canStartSession)
    }

    @Test
    fun setupExpandCollapseResolvesAutoCollapseAndManualOverride() {
        assertTrue(SetupReadinessEvaluator.resolveSetupExpanded(null, currentReady = false, manualExpandedOverride = null))
        assertFalse(SetupReadinessEvaluator.resolveSetupExpanded(null, currentReady = true, manualExpandedOverride = null))
        assertFalse(SetupReadinessEvaluator.resolveSetupExpanded(false, currentReady = true, manualExpandedOverride = true))
        assertTrue(SetupReadinessEvaluator.resolveSetupExpanded(true, currentReady = true, manualExpandedOverride = true))
        assertFalse(SetupReadinessEvaluator.resolveSetupExpanded(false, currentReady = false, manualExpandedOverride = false))
    }

    @Test
    fun diagnosticGuidanceCoversEveryDiagCodeExhaustivelyWithoutLeakingCanaries() {
        val canaries = listOf("com.secret.bank", "OTP=998877", "AIzaFAKEKEY", "secret_pin", "send 500")
        for (code in DiagCode.values()) {
            val rawPause = "STEP:${code.name} rw=1 rc=1 app=1 ovl=0 sys=2 n=9 frm=OK — msg"
            val pause = DiagnosticGuidance.describePause(rawPause)
            assertEquals("pause code ${code.name}", code, pause.code)
            assertTrue("blank pause title for ${code.name}", pause.title.isNotBlank())
            assertTrue("blank pause explanation for ${code.name}", pause.explanation.isNotBlank())
            assertTrue("blank pause recovery for ${code.name}", pause.recovery.isNotBlank())
            assertEquals("STEP:${code.name} rw=1 rc=1 app=1 ovl=0 sys=2 n=9 frm=OK", pause.compactLine)

            val rawEnd = "STOP:${code.name} — msg"
            val end = DiagnosticGuidance.describeEnd(rawEnd)
            assertEquals("end code ${code.name}", code, end.code)
            assertTrue("blank end title for ${code.name}", end.title.isNotBlank())
            assertTrue("blank end explanation for ${code.name}", end.explanation.isNotBlank())
            assertTrue("blank end recovery for ${code.name}", end.recovery.isNotBlank())
        }

        // Unknown raw string discards untrusted payload in title/explanation/recovery.
        val tainted = "RAW com.secret.bank OTP=998877 AIzaFAKEKEY secret_pin send 500"
        val unknown = DiagnosticGuidance.describePause(tainted)
        assertEquals(DiagCode.STEP_PAUSED_UNKNOWN, unknown.code)
        for (canary in canaries) {
            assertFalse(unknown.title.contains(canary))
            assertFalse(unknown.explanation.contains(canary))
            assertFalse(unknown.recovery.contains(canary))
        }

        assertNotNull(DiagnosticGuidance.describePause("None").title)
        assertNotNull(DiagnosticGuidance.describeEnd("Running").title)
        assertFalse(
            DiagnosticGuidance.describeEnd("STOP:API_HTTP_403 sid=7 st=2 tx=2 rx=2 http=403 — AIzaFAKEKEY com.secret.bank")
                .compactLine.contains("AIzaFAKEKEY"),
        )
        assertEquals(3, CommandExamples.exampleResIds(false).size)
        assertEquals(3, CommandExamples.exampleResIds(true).size)
    }

    @Test
    fun setupCompactSummaryIsStrictlyHonestAcrossZeroToFullReadiness() {
        // 0/4 Gemini — MUST NEVER claim ungranted permissions, key, or consent.
        val zeroInput = baseInput(
            a11yConnected = false,
            caps = null,
            overlay = false,
            hasKey = false,
            consent = false,
        )
        val zeroSummary = SetupSummaryFormatter.buildCompactSummary(
            zeroInput,
            SetupReadinessEvaluator.evaluate(zeroInput),
        )
        assertTrue(zeroSummary.contains("0/4"))
        assertFalse(zeroSummary.contains("Overlay diizinkan"))
        assertFalse(zeroSummary.contains("Kunci tersimpan"))
        assertFalse(zeroSummary.contains("Persetujuan aktif"))
        assertTrue(zeroSummary.contains("Belum siap:"))

        // 1/4 Gemini (only overlay granted)
        val oneInput = zeroInput.copy(overlayGranted = true)
        val oneSummary = SetupSummaryFormatter.buildCompactSummary(
            oneInput,
            SetupReadinessEvaluator.evaluate(oneInput),
        )
        assertTrue(oneSummary.contains("1/4"))
        assertTrue(oneSummary.contains("Sudah siap: Overlay"))
        assertTrue(oneSummary.contains("Aksesibilitas"))
        assertTrue(oneSummary.contains("Kunci API"))
        assertTrue(oneSummary.contains("Persetujuan"))

        // 2/4 Gemini (overlay + key)
        val twoInput = oneInput.copy(hasApiKey = true)
        val twoSummary = SetupSummaryFormatter.buildCompactSummary(
            twoInput,
            SetupReadinessEvaluator.evaluate(twoInput),
        )
        assertTrue(twoSummary.contains("2/4"))
        assertTrue(twoSummary.contains("Overlay, Kunci API"))
        assertFalse(twoSummary.contains("Persetujuan aktif"))

        // 3/4 Gemini (partial a11y flags)
        val threeInput = twoInput.copy(
            accessibilityConnected = true,
            capabilities = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = false),
            consentGranted = true,
        )
        val threeSummary = SetupSummaryFormatter.buildCompactSummary(
            threeInput,
            SetupReadinessEvaluator.evaluate(threeInput),
        )
        assertTrue(threeSummary.contains("3/4"))
        assertTrue(threeSummary.contains("Flag Aksesibilitas (rw/rc)"))

        // 4/4 Gemini with optional battery ungranted
        val fourInput = baseInput(battery = false)
        val fourSummary = SetupSummaryFormatter.buildCompactSummary(
            fourInput,
            SetupReadinessEvaluator.evaluate(fourInput),
        )
        assertTrue(fourSummary.contains("4/4"))
        assertTrue(fourSummary.contains("optimasi baterai"))

        // Offline 0/3 and 3/3
        val offlineZero = zeroInput.copy(isOfflineVariant = true)
        val offlineZeroSummary = SetupSummaryFormatter.buildCompactSummary(
            offlineZero,
            SetupReadinessEvaluator.evaluate(offlineZero),
        )
        assertTrue(offlineZeroSummary.contains("0/3"))
        assertFalse(offlineZeroSummary.contains("Kunci API"))
        assertFalse(offlineZeroSummary.contains("Persetujuan aktif"))

        val offlineFull = baseInput(isOffline = true, hasKey = false)
        val offlineFullSummary = SetupSummaryFormatter.buildCompactSummary(
            offlineFull,
            SetupReadinessEvaluator.evaluate(offlineFull),
        )
        assertTrue(offlineFullSummary.contains("3/3"))
        assertTrue(offlineFullSummary.contains("Mode offline"))
    }

    @Test
    fun riskCategoryLocalizerTranslatesAllCategoriesIntoNaturalIndonesian() {
        val rawTokens = listOf(
            "payment_or_purchase",
            "send_or_submit",
            "destructive_action",
            "untagged_target",
            "ambiguous_target",
        )
        for (token in rawTokens) {
            val formatted = RiskCategoryLocalizer.formatForHud(token, "Matched keyword ($token)")
            assertTrue("Expected Kategori prefix for $token", formatted.startsWith("Kategori: "))
            assertFalse("Raw English token $token leaked on HUD", formatted.contains(token))
        }
        // Fallback scanning from rawReason when riskCategory is empty
        val fromReason = RiskCategoryLocalizer.formatForHud("", "Matched high-risk control keyword `hapus` (destructive_action)")
        assertTrue(fromReason.contains("penghapusan"))
        assertFalse(fromReason.contains("destructive_action"))
        // Unknown fallback
        val unknown = RiskCategoryLocalizer.formatForHud("other_custom", "unrecognized reason")
        assertTrue(unknown.contains("Tindakan perlu konfirmasi"))
        assertFalse(unknown.contains("other_custom"))
    }
}
