package dev.agentdroid

/**
 * Privacy-safe, structured local diagnostics for AgentDroid session lifecycle and window checks.
 *
 * Guarantees:
 * - Holds ONLY allowlisted enum codes, 2-bit runtime capability flags, and minimal category counts.
 * - NEVER stores or formats screen content, node text, package names, window/view IDs, commands,
 *   API keys, or raw exception messages.
 * - NEVER sent to the model/provider.
 */
enum class DiagPhase {
    PRE,
    CAP,
    POST,
    STEP,
    CONF,
    DISP,
    STOP,
}

enum class DiagCode(
    val isProtected: Boolean,
    val isTransientFocus: Boolean,
    val shortMessage: String,
) {
    // Protected / privacy fail-closed (ALWAYS highest priority, NEVER retried)
    PROT_CRED(true, false, "Protected credential/biometric overlay"),
    PROT_SYS_SHADE(true, false, "System notification shade or lockscreen"),
    PROT_SECURE_DARK(true, false, "Dark or blank app content"),
    PROT_EMPTY_FRAME(true, false, "Empty or transparent frame"),
    PROT_INSUFF_AREA(true, false, "Insufficient unmasked app area"),
    PROT_OTP(true, false, "Protected verification code detected"),
    SENSITIVE_TARGET(true, false, "Sensitive credential control on target"),
    SENSITIVE_OVERLAY(true, false, "Sensitive system/IME/overlay control"),
    SENSITIVE_GESTURE(true, false, "Gesture crosses sensitive control"),
    NON_APP_NODE(true, false, "Target is non-application node"),
    SENSITIVE_INPUT(true, false, "Sensitive credential input field"),
    SENSITIVE_TEXT(true, false, "Blocked credential-like text input"),

    // Transient focus-settling (short bounded retry for fresh observation only)
    WIN_ZERO_APP(false, true, "No active app window yet"),
    PKG_SELF(false, true, "AgentDroid window still active"),
    ROOT_NULL(false, true, "Active window root null"),
    PRE_POST_MISMATCH(false, true, "Active window changed during capture"),
    PROV_UNVERIFIED(false, false, "Frame/window provenance unverified"),

    // Healthy / non-retryable failure / lifecycle / stop codes
    OK(false, false, "OK"),
    A11Y_DISCONNECTED(false, false, "Accessibility service disconnected"),
    CAP_NO_CNT(false, false, "Missing retrieve-content capability"),
    CAP_NO_WIN(false, false, "Missing retrieve-windows flag"),
    WIN_EXC(false, false, "Window enumeration threw error"),
    WIN_EMPTY(false, false, "Interactive window list empty"),
    WIN_MULTI_APP(false, false, "Multiple active app windows"),
    ROOT_EXC(false, false, "Active window root threw error"),
    WIN_NEG_ID(false, false, "Active window ID invalid"),
    DISP_MISMATCH(false, false, "Display ID mismatch"),
    PKG_EMPTY(false, false, "Active package name empty"),
    NO_ACTIVE_NODES(false, false, "No nodes in active window"),
    TREE_TRUNCATED(false, false, "UI tree truncated"),
    HUD_HANDOFF(false, false, "HUD hide handoff failed"),
    FRAME_STALE(false, false, "Frame provenance mismatch"),
    NO_FRAME(false, false, "No fresh screen frame"),
    GEOM_UNVERIFIED(false, false, "Capture geometry unverified"),
    CONF_HUD_FAIL(false, false, "Confirmation HUD unavailable"),
    CONF_STALE(false, false, "Confirmation rejected stale"),
    DISP_GUARD(false, false, "Action blocked by dispatch guard"),
    BUDGET_STEPS(false, false, "Step/request limit reached"),
    BUDGET_DURATION(false, false, "Session duration limit reached"),
    BUDGET_IDLE(false, false, "Unchanged-screen limit reached"),
    LOOP_DETECTED(false, false, "Repeated action loop paused"),
    MODEL_TIMEOUT(false, false, "Provider request timed out"),
    PROVIDER_ERR(false, false, "Provider or tool error"),
    USER_STOP_HUD(false, false, "Stopped from HUD"),
    USER_STOP_NOTIF(false, false, "Stopped from notification"),
    USER_STOP_APP(false, false, "Stopped from app"),
    USER_STOP_VOL(false, false, "Stopped via volume key"),
    CONSENT_REVOKED(false, false, "Privacy consent revoked"),
    PROJ_REVOKED(false, false, "Screen capture stopped"),
    RESUME_UNAVAIL(false, false, "Session cannot resume"),
    START_FAILED(false, false, "Session failed to start"),
    SERVICE_DESTROYED(false, false, "Service ended unexpectedly"),
    DONE(false, false, "Session completed"),
    STEP_PAUSED_UNKNOWN(false, false, "Session paused fail-closed"),
}

data class AccessibilityCapabilityBits(
    val retrieveWindows: Boolean,
    val retrieveContent: Boolean,
)

data class WindowCategoryCounts(
    val activeApp: Int,
    val overlay: Int,
    val system: Int,
)

enum class DiagFrameStatus(val tag: String) {
    NONE("NONE"),
    OK("OK"),
    EMPTY_ALPHA("EMPTY"),
    WHOLE_DARK("DARK"),
    INTERIOR_DARK("IDARK"),
    CROPPED("CROP"),
    INSUFF_AREA("AREA"),
    DARK_CONTENT("DCONT"),
    DISP_MISMATCH("DISP"),
    STALE_PROV("STALE"),
}

data class LocalDiagnostic(
    val phase: DiagPhase,
    val code: DiagCode,
    val capabilities: AccessibilityCapabilityBits? = null,
    val counts: WindowCategoryCounts? = null,
    val nodeCount: Int? = null,
    val frameStatus: DiagFrameStatus? = null,
) {
    /** Compact code token placed at the very start of notifications so shade truncation keeps it. */
    fun formatCompact(): String = buildString {
        append(phase.name)
        append(':')
        append(code.name)
        if (capabilities != null) {
            append(" rw=")
            append(if (capabilities.retrieveWindows) '1' else '0')
            append(" rc=")
            append(if (capabilities.retrieveContent) '1' else '0')
        }
        if (counts != null) {
            append(" app=")
            append(counts.activeApp)
            append(" ovl=")
            append(counts.overlay)
            append(" sys=")
            append(counts.system)
        }
        if (nodeCount != null) {
            append(" n=")
            append(nodeCount)
        }
        if (frameStatus != null) {
            append(" frm=")
            append(frameStatus.tag)
        }
    }

    fun formatNotification(): String = "${formatCompact()} · ${code.shortMessage}"

    fun formatSummaryLine(): String = "${formatCompact()} — ${code.shortMessage}"

    fun formatHudLabel(prefix: String = "Paused"): String = "$prefix (${code.name})"

    companion object {
        private val CODE_BY_NAME: Map<String, DiagCode> =
            DiagCode.values().associateBy { it.name }

        /**
         * Extracts ONLY an allowlisted `DiagCode` token from a Rust core pause reason string.
         * Never retains or re-emits arbitrary text from `rawReason`.
         */
        fun fromCoreReason(
            rawReason: String,
            capabilities: AccessibilityCapabilityBits? = null,
            counts: WindowCategoryCounts? = null,
            nodeCount: Int? = null,
            frameStatus: DiagFrameStatus? = null,
        ): LocalDiagnostic {
            val trimmed = rawReason.trim()
            val extractedCode: DiagCode = if (trimmed.startsWith("STEP:")) {
                val token = trimmed.removePrefix("STEP:")
                    .takeWhile { it.isLetterOrDigit() || it == '_' }
                CODE_BY_NAME[token] ?: DiagCode.STEP_PAUSED_UNKNOWN
            } else {
                DiagCode.STEP_PAUSED_UNKNOWN
            }
            return LocalDiagnostic(
                phase = DiagPhase.STEP,
                code = extractedCode,
                capabilities = capabilities,
                counts = counts,
                nodeCount = nodeCount,
                frameStatus = frameStatus,
            )
        }

        fun fromStopCode(
            rawStopCode: String,
            fallback: DiagCode = DiagCode.USER_STOP_APP,
        ): LocalDiagnostic {
            val code = when (rawStopCode.trim()) {
                "BUDGET_STEPS" -> DiagCode.BUDGET_STEPS
                "BUDGET_DURATION" -> DiagCode.BUDGET_DURATION
                "BUDGET_IDLE" -> DiagCode.BUDGET_IDLE
                "DONE" -> DiagCode.DONE
                "USER_STOP" -> fallback
                else -> fallback
            }
            return LocalDiagnostic(phase = DiagPhase.STOP, code = code)
        }
    }
}
