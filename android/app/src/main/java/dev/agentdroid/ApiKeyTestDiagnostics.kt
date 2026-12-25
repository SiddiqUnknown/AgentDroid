package dev.agentdroid

import android.content.Context
import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.ApiTestResult

/**
 * Strict allowlist of safe diagnostic codes for the explicit Gemini API key test.
 * Never carries server `error.message`, raw exception text, HTTP bodies, headers, prompts,
 * model replies, or API keys.
 */
enum class ApiKeyTestCode(
    val wireCode: String,
    val isSuccess: Boolean = false,
    val isWarning: Boolean = false,
) {
    OK("OK", isSuccess = true),
    LOCAL_KEY_MISSING("LOCAL_KEY_MISSING", isWarning = true),
    LOCAL_VAULT_UNAVAILABLE("LOCAL_VAULT_UNAVAILABLE"),
    INVALID_MODEL_ID("INVALID_MODEL_ID", isWarning = true),
    DNS_ERROR("DNS_ERROR"),
    TCP_CONNECT_ERROR("TCP_CONNECT_ERROR"),
    TLS_ERROR("TLS_ERROR"),
    TIMEOUT("TIMEOUT"),
    NETWORK_ERROR("NETWORK_ERROR"),
    HTTP_400_API_KEY_INVALID("HTTP_400_API_KEY_INVALID"),
    HTTP_400_INVALID_ARGUMENT("HTTP_400_INVALID_ARGUMENT"),
    HTTP_401_UNAUTHENTICATED("HTTP_401_UNAUTHENTICATED"),
    HTTP_403_PERMISSION_DENIED("HTTP_403_PERMISSION_DENIED"),
    HTTP_404_NOT_FOUND("HTTP_404_NOT_FOUND"),
    HTTP_429_RESOURCE_EXHAUSTED("HTTP_429_RESOURCE_EXHAUSTED"),
    HTTP_503_UNAVAILABLE("HTTP_503_UNAVAILABLE"),
    HTTP_5XX_SERVER_ERROR("HTTP_5XX_SERVER_ERROR"),
    HTTP_ERROR("HTTP_ERROR"),
    HTTP_200_MAX_TOKENS("HTTP_200_MAX_TOKENS", isWarning = true),
    HTTP_200_THOUGHT_ONLY("HTTP_200_THOUGHT_ONLY", isWarning = true),
    HTTP_200_BLOCKED("HTTP_200_BLOCKED", isWarning = true),
    HTTP_200_NO_CANDIDATE("HTTP_200_NO_CANDIDATE", isWarning = true),
    HTTP_200_NO_FINAL_TEXT("HTTP_200_NO_FINAL_TEXT", isWarning = true),
    HTTP_200_NON_STOP("HTTP_200_NON_STOP", isWarning = true),
    HTTP_200_INVALID_RESPONSE("HTTP_200_INVALID_RESPONSE", isWarning = true),
    UNKNOWN_ERROR("UNKNOWN_ERROR"),
}

enum class ApiKeyTimeoutStage(val wireToken: String) {
    DNS("DNS"),
    TCP_CONNECT("TCP_CONNECT"),
    TLS_HANDSHAKE("TLS_HANDSHAKE"),
    REQUEST_WRITE("REQUEST_WRITE"),
    FIRST_BYTE("FIRST_BYTE"),
    RESPONSE_HEADERS("RESPONSE_HEADERS"),
    RESPONSE_BODY("RESPONSE_BODY"),
    CHUNK_TERMINATOR("CHUNK_TERMINATOR"),
}

data class ApiKeyTestOutcome(
    val code: ApiKeyTestCode,
    val timeoutStage: ApiKeyTimeoutStage? = null,
    val elapsedMs: Long? = null,
    val httpStatus: Int? = null,
)

data class ApiKeyTestGuidance(
    val code: ApiKeyTestCode,
    val reasonRes: Int,
    val recoveryRes: Int,
)

data class ApiKeyTimeoutGuidance(
    val stage: ApiKeyTimeoutStage,
    val reasonRes: Int,
    val recoveryRes: Int,
)

object ApiKeyTestDiagnostics {
    private const val MAX_MODEL_ID_LEN = 96
    private const val MAX_TIMEOUT_ELAPSED_MS = 600_000L
    private val byWireCode: Map<String, ApiKeyTestCode> =
        ApiKeyTestCode.values().associateBy { it.wireCode }
    private val byTimeoutStage: Map<String, ApiKeyTimeoutStage> =
        ApiKeyTimeoutStage.values().associateBy { it.wireToken }

    /**
     * Mirrors Rust `validate_model_name` so invalid IDs are caught locally without echoing input.
     */
    fun isValidModelId(model: String): Boolean {
        val trimmed = model.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_MODEL_ID_LEN) return false
        return trimmed.all { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.'
        }
    }

    fun parseWireCode(raw: String?): ApiKeyTestCode =
        raw?.let { byWireCode[it] } ?: ApiKeyTestCode.UNKNOWN_ERROR

    fun parseResult(result: ApiTestResult): ApiKeyTestOutcome {
        if (result.ok) {
            return if (result.message == ApiKeyTestCode.OK.wireCode) {
                ApiKeyTestOutcome(ApiKeyTestCode.OK)
            } else {
                ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
            }
        }
        val raw = result.message
        if (raw.startsWith("TIMEOUT:")) {
            return parseTimeoutWire(raw, result.httpStatus.toInt())
        }
        val parsed = parseWireCode(raw)
        val safeCode = if (parsed == ApiKeyTestCode.OK) ApiKeyTestCode.UNKNOWN_ERROR else parsed
        return ApiKeyTestOutcome(safeCode)
    }

    private fun parseTimeoutWire(raw: String, wireHttpStatus: Int): ApiKeyTestOutcome {
        val parts = raw.split(':')
        if (parts.size != 3 && parts.size != 4) {
            return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
        }
        if (parts[0] != ApiKeyTestCode.TIMEOUT.wireCode) {
            return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
        }
        val stage = byTimeoutStage[parts[1]]
            ?: return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
        val elapsedStr = parts[2]
        if (elapsedStr.isEmpty() || elapsedStr.length > 9 || !elapsedStr.all { it in '0'..'9' }) {
            return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
        }
        val elapsedMs = elapsedStr.toLongOrNull()
            ?.takeIf { it in 0L..MAX_TIMEOUT_ELAPSED_MS }
            ?: return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)

        val validatedStatus = if (parts.size == 4) {
            val statusToken = parts[3]
            if (!statusToken.startsWith("HTTP_") || statusToken.length != 8) {
                return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
            }
            val digits = statusToken.substring(5)
            if (!digits.all { it in '0'..'9' }) {
                return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
            }
            val parsedStatus = digits.toIntOrNull()
                ?.takeIf { it in 100..599 }
                ?: return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
            if (wireHttpStatus != 0 && wireHttpStatus != parsedStatus) {
                return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
            }
            parsedStatus
        } else {
            if (wireHttpStatus != 0) {
                return ApiKeyTestOutcome(ApiKeyTestCode.UNKNOWN_ERROR)
            }
            null
        }

        return ApiKeyTestOutcome(
            code = ApiKeyTestCode.TIMEOUT,
            timeoutStage = stage,
            elapsedMs = elapsedMs,
            httpStatus = validatedStatus,
        )
    }

    fun fromApiTestResult(result: ApiTestResult): ApiKeyTestCode = parseResult(result).code

    /**
     * Maps thrown errors strictly by typed class — never reads or forwards `t.message`.
     */
    fun fromThrowable(t: Throwable): ApiKeyTestCode = when (t) {
        is AgentException.Timeout -> ApiKeyTestCode.TIMEOUT
        is AgentException.NetworkException -> ApiKeyTestCode.NETWORK_ERROR
        else -> ApiKeyTestCode.UNKNOWN_ERROR
    }

    fun guidanceFor(code: ApiKeyTestCode): ApiKeyTestGuidance = when (code) {
        ApiKeyTestCode.OK -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_ok,
            R.string.key_test_recovery_ok,
        )
        ApiKeyTestCode.LOCAL_KEY_MISSING -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_local_key_missing,
            R.string.key_test_recovery_local_key_missing,
        )
        ApiKeyTestCode.LOCAL_VAULT_UNAVAILABLE -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_local_vault_unavailable,
            R.string.key_test_recovery_local_vault_unavailable,
        )
        ApiKeyTestCode.INVALID_MODEL_ID -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_invalid_model_id,
            R.string.key_test_recovery_invalid_model_id,
        )
        ApiKeyTestCode.DNS_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_dns_error,
            R.string.key_test_recovery_dns_error,
        )
        ApiKeyTestCode.TCP_CONNECT_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_tcp_connect_error,
            R.string.key_test_recovery_tcp_connect_error,
        )
        ApiKeyTestCode.TLS_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_tls_error,
            R.string.key_test_recovery_tls_error,
        )
        ApiKeyTestCode.TIMEOUT -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_timeout,
            R.string.key_test_recovery_timeout,
        )
        ApiKeyTestCode.NETWORK_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_network_error,
            R.string.key_test_recovery_network_error,
        )
        ApiKeyTestCode.HTTP_400_API_KEY_INVALID -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_400_api_key_invalid,
            R.string.key_test_recovery_http_400_api_key_invalid,
        )
        ApiKeyTestCode.HTTP_400_INVALID_ARGUMENT -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_400_invalid_argument,
            R.string.key_test_recovery_http_400_invalid_argument,
        )
        ApiKeyTestCode.HTTP_401_UNAUTHENTICATED -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_401_unauthenticated,
            R.string.key_test_recovery_http_401_unauthenticated,
        )
        ApiKeyTestCode.HTTP_403_PERMISSION_DENIED -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_403_permission_denied,
            R.string.key_test_recovery_http_403_permission_denied,
        )
        ApiKeyTestCode.HTTP_404_NOT_FOUND -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_404_not_found,
            R.string.key_test_recovery_http_404_not_found,
        )
        ApiKeyTestCode.HTTP_429_RESOURCE_EXHAUSTED -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_429_resource_exhausted,
            R.string.key_test_recovery_http_429_resource_exhausted,
        )
        ApiKeyTestCode.HTTP_503_UNAVAILABLE -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_503_unavailable,
            R.string.key_test_recovery_http_503_unavailable,
        )
        ApiKeyTestCode.HTTP_5XX_SERVER_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_5xx_server_error,
            R.string.key_test_recovery_http_5xx_server_error,
        )
        ApiKeyTestCode.HTTP_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_error,
            R.string.key_test_recovery_http_error,
        )
        ApiKeyTestCode.HTTP_200_MAX_TOKENS -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_max_tokens,
            R.string.key_test_recovery_http_200_max_tokens,
        )
        ApiKeyTestCode.HTTP_200_THOUGHT_ONLY -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_thought_only,
            R.string.key_test_recovery_http_200_thought_only,
        )
        ApiKeyTestCode.HTTP_200_BLOCKED -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_blocked,
            R.string.key_test_recovery_http_200_blocked,
        )
        ApiKeyTestCode.HTTP_200_NO_CANDIDATE -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_no_candidate,
            R.string.key_test_recovery_http_200_no_candidate,
        )
        ApiKeyTestCode.HTTP_200_NO_FINAL_TEXT -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_no_final_text,
            R.string.key_test_recovery_http_200_no_final_text,
        )
        ApiKeyTestCode.HTTP_200_NON_STOP -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_non_stop,
            R.string.key_test_recovery_http_200_non_stop,
        )
        ApiKeyTestCode.HTTP_200_INVALID_RESPONSE -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_http_200_invalid_response,
            R.string.key_test_recovery_http_200_invalid_response,
        )
        ApiKeyTestCode.UNKNOWN_ERROR -> ApiKeyTestGuidance(
            code,
            R.string.key_test_reason_unknown_error,
            R.string.key_test_recovery_unknown_error,
        )
    }

    fun timeoutGuidanceFor(stage: ApiKeyTimeoutStage): ApiKeyTimeoutGuidance = when (stage) {
        ApiKeyTimeoutStage.DNS -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_dns,
            R.string.key_test_timeout_recovery_dns,
        )
        ApiKeyTimeoutStage.TCP_CONNECT -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_tcp_connect,
            R.string.key_test_timeout_recovery_tcp_connect,
        )
        ApiKeyTimeoutStage.TLS_HANDSHAKE -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_tls_handshake,
            R.string.key_test_timeout_recovery_tls_handshake,
        )
        ApiKeyTimeoutStage.REQUEST_WRITE -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_request_write,
            R.string.key_test_timeout_recovery_request_write,
        )
        ApiKeyTimeoutStage.FIRST_BYTE -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_first_byte,
            R.string.key_test_timeout_recovery_first_byte,
        )
        ApiKeyTimeoutStage.RESPONSE_HEADERS -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_response_headers,
            R.string.key_test_timeout_recovery_response_headers,
        )
        ApiKeyTimeoutStage.RESPONSE_BODY -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_response_body,
            R.string.key_test_timeout_recovery_response_body,
        )
        ApiKeyTimeoutStage.CHUNK_TERMINATOR -> ApiKeyTimeoutGuidance(
            stage,
            R.string.key_test_timeout_reason_chunk_terminator,
            R.string.key_test_timeout_recovery_chunk_terminator,
        )
    }

    fun formatForUi(
        context: Context,
        outcome: ApiKeyTestOutcome,
        validatedModel: String? = null,
    ): String {
        val stage = outcome.timeoutStage
        val elapsedMs = outcome.elapsedMs
        if (outcome.code == ApiKeyTestCode.TIMEOUT && stage != null && elapsedMs != null) {
            val guidance = timeoutGuidanceFor(stage)
            val baseReason = context.getString(guidance.reasonRes)
            val recovery = context.getString(guidance.recoveryRes)
            val status = outcome.httpStatus?.takeIf { it in 100..599 }
            return if (status != null) {
                val reason = context.getString(R.string.key_test_timeout_reason_with_http, baseReason, status)
                val safeCode = context.getString(
                    R.string.key_test_timeout_code_http,
                    stage.wireToken,
                    status,
                    elapsedMs,
                )
                context.getString(R.string.key_test_fmt_result, reason, recovery, safeCode)
            } else {
                val safeCode = context.getString(
                    R.string.key_test_timeout_code,
                    stage.wireToken,
                    elapsedMs,
                )
                context.getString(R.string.key_test_fmt_result, baseReason, recovery, safeCode)
            }
        }
        return formatForUi(context, outcome.code, validatedModel)
    }

    fun formatForUi(
        context: Context,
        code: ApiKeyTestCode,
        validatedModel: String? = null,
    ): String {
        val guidance = guidanceFor(code)
        val reason = context.getString(guidance.reasonRes)
        val recovery = context.getString(guidance.recoveryRes)
        return if (code == ApiKeyTestCode.OK && validatedModel != null && isValidModelId(validatedModel)) {
            context.getString(
                R.string.key_test_fmt_ok_model,
                validatedModel.trim(),
                reason,
                recovery,
                code.wireCode,
            )
        } else {
            context.getString(R.string.key_test_fmt_result, reason, recovery, code.wireCode)
        }
    }
}
