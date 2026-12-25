package dev.agentdroid

import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.SessionDiagnosticsSnapshot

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
    API_HTTP_400_KEY(false, false, "API key rejected (HTTP 400)"),
    API_HTTP_400(false, false, "Request rejected (HTTP 400)"),
    API_HTTP_401(false, false, "Authentication rejected (HTTP 401)"),
    API_HTTP_403(false, false, "Access denied (HTTP 403)"),
    API_HTTP_404(false, false, "Model or endpoint not found (HTTP 404)"),
    API_HTTP_429(false, false, "Rate limit or quota exceeded (HTTP 429)"),
    API_HTTP_503(false, false, "Service unavailable (HTTP 503)"),
    API_HTTP_5XX(false, false, "Server error (HTTP 5xx)"),
    API_HTTP_ERR(false, false, "Unexpected HTTP error"),
    NET_DNS(false, false, "DNS resolution failed"),
    NET_TCP(false, false, "TCP connection failed"),
    NET_TLS(false, false, "HTTPS/TLS handshake failed"),
    NET_ERR(false, false, "Network transport error"),
    TOOL_RESP_ERR(false, false, "Invalid model tool response"),
    FRAME_INVALID(false, false, "Screen frame invalid"),
    CONFIG_ERR(false, false, "Invalid session configuration"),
    BRIDGE_ERR(false, false, "Internal native bridge error"),
    UNKNOWN_ERR(false, false, "Unclassified session error"),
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

data class SessionDiagTelemetry(
    val sessionId: Long? = null,
    val stepAttempts: Int? = null,
    val postsSent: Int? = null,
    val httpReplies: Int? = null,
    val httpStatus: Int? = null,
    val timeoutStage: ApiKeyTimeoutStage? = null,
    val elapsedMs: Long? = null,
)

data class LocalDiagnostic(
    val phase: DiagPhase,
    val code: DiagCode,
    val capabilities: AccessibilityCapabilityBits? = null,
    val counts: WindowCategoryCounts? = null,
    val nodeCount: Int? = null,
    val frameStatus: DiagFrameStatus? = null,
    val telemetry: SessionDiagTelemetry? = null,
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
        if (telemetry != null) {
            telemetry.sessionId?.takeIf { it > 0L }?.let {
                append(" sid=")
                append(it)
            }
            telemetry.stepAttempts?.takeIf { it in 0..999 }?.let {
                append(" st=")
                append(it)
            }
            telemetry.postsSent?.takeIf { it in 0..999 }?.let {
                append(" tx=")
                append(it)
            }
            telemetry.httpReplies?.takeIf { it in 0..999 }?.let {
                append(" rx=")
                append(it)
            }
            telemetry.httpStatus?.takeIf { it in 100..599 }?.let {
                append(" http=")
                append(it)
            }
            telemetry.timeoutStage?.let {
                append(" stg=")
                append(it.wireToken)
            }
            telemetry.elapsedMs?.takeIf { it in 0L..600_000L }?.let {
                append(" ms=")
                append(it)
            }
        }
    }

    fun formatNotification(): String = "${formatCompact()} · ${code.shortMessage}"

    fun formatSummaryLine(): String {
        val compact = formatCompact()
        val full = "$compact — ${code.shortMessage}"
        return if (full.length <= MAX_SUMMARY_LINE_LEN) full else compact.take(MAX_SUMMARY_LINE_LEN)
    }

    fun formatHudLabel(prefix: String = "Paused"): String = "$prefix (${code.name})"

    companion object {
        const val MAX_SUMMARY_LINE_LEN = 160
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

/**
 * Pure closed-allowlist mapper converting typed UniFFI/Kotlin exceptions and Rust session snapshots
 * into `LocalDiagnostic` records without ever reading `t.message` or `e.msg`.
 */
object SessionErrorMapper {
    private val STAGE_BY_TOKEN: Map<String, ApiKeyTimeoutStage> =
        ApiKeyTimeoutStage.values().associateBy { it.wireToken }

    fun telemetryFromSnapshot(
        snapshot: SessionDiagnosticsSnapshot?,
        fallbackSessionId: Long? = null,
        includeFailureDetails: Boolean = true,
    ): SessionDiagTelemetry {
        val sid = snapshot?.sessionId?.toLong()?.takeIf { it > 0L }
            ?: fallbackSessionId?.takeIf { it > 0L }
        val st = snapshot?.stepAttempts?.toInt()?.takeIf { it in 0..999 }
        val tx = snapshot?.postsSent?.toInt()?.takeIf { it in 0..999 }
        val rx = snapshot?.httpRepliesReceived?.toInt()?.takeIf { it in 0..999 }
        if (!includeFailureDetails || snapshot == null) {
            return SessionDiagTelemetry(
                sessionId = sid,
                stepAttempts = st,
                postsSent = tx,
                httpReplies = rx,
            )
        }
        val http = snapshot.lastHttpStatus.toInt().takeIf { it in 100..599 }
        val stage = STAGE_BY_TOKEN[snapshot.lastTimeoutStage]
        val hasFailureSignal = stage != null || (http != null && http >= 400) || snapshot.lastErrorCode.isNotEmpty()
        val ms = if (hasFailureSignal) snapshot.lastElapsedMs.toLong().takeIf { it in 0L..600_000L } else null
        return SessionDiagTelemetry(
            sessionId = sid,
            stepAttempts = st,
            postsSent = tx,
            httpReplies = rx,
            httpStatus = http,
            timeoutStage = stage,
            elapsedMs = ms,
        )
    }

    fun classifyStepError(
        t: Throwable,
        snapshot: SessionDiagnosticsSnapshot?,
        fallbackSessionId: Long? = null,
    ): Pair<DiagCode, SessionDiagTelemetry> {
        val baseTel = telemetryFromSnapshot(snapshot, fallbackSessionId, includeFailureDetails = true)
        return when (t) {
            is AgentException.ApiException -> {
                val status = t.status.toInt().takeIf { it in 100..599 } ?: baseTel.httpStatus
                val code = if (status == 400 && snapshot?.lastErrorCode == "HTTP_400_API_KEY_INVALID") {
                    DiagCode.API_HTTP_400_KEY
                } else {
                    when (status) {
                        400 -> DiagCode.API_HTTP_400
                        401 -> DiagCode.API_HTTP_401
                        403 -> DiagCode.API_HTTP_403
                        404 -> DiagCode.API_HTTP_404
                        429 -> DiagCode.API_HTTP_429
                        503 -> DiagCode.API_HTTP_503
                        in 500..599 -> DiagCode.API_HTTP_5XX
                        else -> DiagCode.API_HTTP_ERR
                    }
                }
                code to baseTel.copy(httpStatus = status, timeoutStage = null)
            }
            is AgentException.NetworkException -> {
                val code = when (snapshot?.lastErrorCode) {
                    "DNS_ERROR" -> DiagCode.NET_DNS
                    "TCP_CONNECT_ERROR" -> DiagCode.NET_TCP
                    "TLS_ERROR" -> DiagCode.NET_TLS
                    else -> DiagCode.NET_ERR
                }
                code to baseTel.copy(timeoutStage = null)
            }
            is AgentException.Timeout -> DiagCode.MODEL_TIMEOUT to baseTel
            is AgentException.InvalidToolResponse -> DiagCode.TOOL_RESP_ERR to baseTel.copy(timeoutStage = null)
            is AgentException.FrameInvalid, is AgentException.FrameNotFound ->
                DiagCode.FRAME_INVALID to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.InvalidConfig ->
                DiagCode.CONFIG_ERR to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.InvalidState ->
                DiagCode.BRIDGE_ERR to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.ConsentRequired ->
                DiagCode.CONSENT_REVOKED to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.StaleConfirmation ->
                DiagCode.CONF_STALE to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.LoopDetected ->
                DiagCode.LOOP_DETECTED to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.SafetyBlocked ->
                DiagCode.DISP_GUARD to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException.Cancelled ->
                DiagCode.USER_STOP_APP to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            is AgentException ->
                DiagCode.UNKNOWN_ERR to baseTel.copy(timeoutStage = null)
            is LinkageError, is Exception ->
                DiagCode.BRIDGE_ERR to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
            else ->
                DiagCode.UNKNOWN_ERR to baseTel.copy(httpStatus = null, timeoutStage = null, elapsedMs = null)
        }
    }

    fun mapBridgeException(
        t: Throwable,
        snapshot: SessionDiagnosticsSnapshot?,
        fallbackSessionId: Long? = null,
    ): LocalDiagnostic {
        val tel = telemetryFromSnapshot(snapshot, fallbackSessionId, includeFailureDetails = false)
        return LocalDiagnostic(DiagPhase.STOP, DiagCode.BRIDGE_ERR, telemetry = tel)
    }

    fun mapReportException(
        t: Throwable,
        snapshot: SessionDiagnosticsSnapshot?,
        fallbackSessionId: Long? = null,
    ): LocalDiagnostic {
        val tel = telemetryFromSnapshot(snapshot, fallbackSessionId, includeFailureDetails = false)
        val code = when (t) {
            is AgentException.ConsentRequired -> DiagCode.CONSENT_REVOKED
            is AgentException.Cancelled -> DiagCode.USER_STOP_APP
            else -> DiagCode.BRIDGE_ERR
        }
        return LocalDiagnostic(DiagPhase.STOP, code, telemetry = tel)
    }
}
