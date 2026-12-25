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
