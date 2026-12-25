package dev.agentdroid

enum class SetupStep {
    ACCESSIBILITY,
    ACCESSIBILITY_FLAGS,
    OVERLAY,
    API_KEY,
    CONSENT,
    NOTIFICATION,
    BATTERY,
}

enum class StartBlocker {
    ALREADY_RUNNING,
    ACCESSIBILITY,
    ACCESSIBILITY_FLAGS,
    OVERLAY,
    API_KEY,
    CONSENT,
    EMPTY_COMMAND,
    INVALID_MAX_STEPS,
}

data class SetupReadinessInput(
    val isOfflineVariant: Boolean,
    val accessibilityConnected: Boolean,
    val capabilities: AccessibilityCapabilityBits?,
    val overlayGranted: Boolean,
    val notificationPermissionRequired: Boolean,
    val notificationGranted: Boolean,
    val batteryExempted: Boolean,
    val hasApiKey: Boolean,
    val consentGranted: Boolean,
    val commandText: String,
    val model: String,
    val maxSteps: Int,
    val isSessionRunning: Boolean,
)

data class SetupReadinessState(
    val allRequiredReady: Boolean,
    val completedRequired: Int,
    val totalRequired: Int,
    val nextStep: SetupStep?,
    val startBlocker: StartBlocker?,
    val canStartSession: Boolean,
    val shouldAutoCollapseSetup: Boolean,
)

enum class SessionUiPhase {
    IDLE,
    ACTIVE,
    PAUSED,
    WAITING_CONFIRM,
}

data class SessionUiSnapshot(
    val phase: SessionUiPhase = SessionUiPhase.IDLE,
    val statusText: String = "Siaga",
    // Volatile RAM-only provider Done summary; never persisted, logged, or placed on HUD.
    val transientDoneSummary: String? = null,
    val version: Long = 0L,
    val activeAttemptId: Long = 0L,
) {
    val isActiveSession: Boolean
        get() = phase != SessionUiPhase.IDLE
}

/**
 * Formats terminal `STOP:` diagnostic tokens as plain Indonesian titles for the main status
 * banner so raw tokens such as `STOP:DONE` stay strictly inside the collapsible `Detail` section.
 */
fun formatUserFacingStatus(statusText: String): String {
    val clean = statusText.trim()
    if (clean.startsWith("STOP:")) {
        return DiagnosticGuidance.describeEnd(clean).title
    }
    return clean.ifEmpty { "Siaga" }
}

object SetupSummaryFormatter {
    fun buildCompactSummary(input: SetupReadinessInput, state: SetupReadinessState): String {
        val rw = if (input.capabilities?.retrieveWindows == true) 1 else 0
        val rc = if (input.capabilities?.retrieveContent == true) 1 else 0
        val a11yFullOk = input.accessibilityConnected && rw == 1 && rc == 1

        if (state.allRequiredReady) {
            val base = if (input.isOfflineVariant) {
                "${state.completedRequired}/${state.totalRequired} prasyarat wajib siap · Aksesibilitas (rw=$rw rc=$rc) · Overlay · Mode offline · Persetujuan."
            } else {
                "${state.completedRequired}/${state.totalRequired} prasyarat wajib siap · Aksesibilitas (rw=$rw rc=$rc) · Overlay · Kunci API · Persetujuan."
            }
            val optionalNotes = mutableListOf<String>()
            if (input.notificationPermissionRequired && !input.notificationGranted) {
                optionalNotes.add("izin notifikasi")
            }
            if (!input.batteryExempted) {
                optionalNotes.add("optimasi baterai")
            }
            return if (optionalNotes.isEmpty()) {
                base
            } else {
                "$base\nCatatan opsional: ${optionalNotes.joinToString(", ")}"
            }
        }

        val readyItems = mutableListOf<String>()
        val missingItems = mutableListOf<String>()
        if (a11yFullOk) {
            readyItems.add("Aksesibilitas (rw=$rw rc=$rc)")
        } else if (input.accessibilityConnected) {
            missingItems.add("Flag Aksesibilitas (rw/rc)")
        } else {
            missingItems.add("Aksesibilitas")
        }
        if (input.overlayGranted) readyItems.add("Overlay") else missingItems.add("Overlay")
        if (!input.isOfflineVariant) {
            if (input.hasApiKey) readyItems.add("Kunci API") else missingItems.add("Kunci API")
        }
        if (input.consentGranted) readyItems.add("Persetujuan") else missingItems.add("Persetujuan")

        val readyPart = if (readyItems.isNotEmpty()) " · Sudah siap: ${readyItems.joinToString(", ")}" else ""
        return "${state.completedRequired}/${state.totalRequired} prasyarat wajib siap$readyPart · Belum siap: ${missingItems.joinToString(", ")}."
    }
}

object SetupReadinessEvaluator {

    fun evaluate(input: SetupReadinessInput): SetupReadinessState {
        val a11yFlagsOk = input.accessibilityConnected &&
            input.capabilities?.retrieveWindows == true &&
            input.capabilities.retrieveContent
        val keyOk = input.isOfflineVariant || input.hasApiKey

        val totalRequired = if (input.isOfflineVariant) 3 else 4
        var completedRequired = 0
        if (a11yFlagsOk) completedRequired += 1
        if (input.overlayGranted) completedRequired += 1
        if (!input.isOfflineVariant && input.hasApiKey) completedRequired += 1
        if (input.consentGranted) completedRequired += 1

        val allRequiredReady = completedRequired == totalRequired

        val nextStep: SetupStep? = when {
            !input.accessibilityConnected -> SetupStep.ACCESSIBILITY
            !a11yFlagsOk -> SetupStep.ACCESSIBILITY_FLAGS
            !input.overlayGranted -> SetupStep.OVERLAY
            !keyOk -> SetupStep.API_KEY
            !input.consentGranted -> SetupStep.CONSENT
            input.notificationPermissionRequired && !input.notificationGranted -> SetupStep.NOTIFICATION
            !input.batteryExempted -> SetupStep.BATTERY
            else -> null
        }

        val maxStepsValid = input.maxSteps in KeyStoreVault.MIN_MAX_STEPS..KeyStoreVault.MAX_MAX_STEPS
        val startBlocker: StartBlocker? = when {
            input.isSessionRunning -> StartBlocker.ALREADY_RUNNING
            !input.accessibilityConnected -> StartBlocker.ACCESSIBILITY
            !a11yFlagsOk -> StartBlocker.ACCESSIBILITY_FLAGS
            !input.overlayGranted -> StartBlocker.OVERLAY
            !keyOk -> StartBlocker.API_KEY
            !input.consentGranted -> StartBlocker.CONSENT
            !maxStepsValid -> StartBlocker.INVALID_MAX_STEPS
            input.commandText.trim().isEmpty() -> StartBlocker.EMPTY_COMMAND
            else -> null
        }

        return SetupReadinessState(
            allRequiredReady = allRequiredReady,
            completedRequired = completedRequired,
            totalRequired = totalRequired,
            nextStep = nextStep,
            startBlocker = startBlocker,
            canStartSession = startBlocker == null,
            shouldAutoCollapseSetup = allRequiredReady,
        )
    }

    /**
     * Automatically collapses the setup card once all required prerequisites become ready,
     * while preserving an explicit manual toggle performed in the current readiness state.
     */
    fun resolveSetupExpanded(
        previousReady: Boolean?,
        currentReady: Boolean,
        manualExpandedOverride: Boolean?,
    ): Boolean {
        if (!currentReady) {
            return manualExpandedOverride ?: true
        }
        if (previousReady == false) {
            return false
        }
        return manualExpandedOverride ?: false
    }
}

object CommandExamples {
    val geminiExampleResIds: List<Int> = listOf(
        R.string.example_gemini_1,
        R.string.example_gemini_2,
        R.string.example_gemini_3,
    )

    val offlineExampleResIds: List<Int> = listOf(
        R.string.example_offline_1,
        R.string.example_offline_2,
        R.string.example_offline_3,
    )

    fun exampleResIds(isOfflineVariant: Boolean): List<Int> =
        if (isOfflineVariant) offlineExampleResIds else geminiExampleResIds
}
