package dev.agentdroid

import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.SessionDiagnosticsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies closed-allowlist error classification, bounded telemetry formatting, Indonesian
 * guidance/recovery copy, session correlation (`sid`), and strict zero-leak canary sanitization.
 */
class SessionDiagnosticsMappingTest {

    private val canaries = listOf(
        "AIzaSyCANARY_SECRET_KEY",
        "https://evil.example/leak",
        "203.0.113.42",
        "Buka Setelan CANARY_PROMPT",
        "com.android.settings",
        "RAW_EXCEPTION_STACK",
        "SERVER_HTML_BODY",
    )

    private fun snap(
        sid: Long = 7L,
        st: Int = 2,
        tx: Int = 2,
        rx: Int = 2,
        http: Int = 0,
        stage: String = "",
        ms: Long = 0L,
        errCode: String = "",
    ) = SessionDiagnosticsSnapshot(
        sessionId = sid.toULong(),
        stepAttempts = st.toUInt(),
        postsSent = tx.toUInt(),
        httpRepliesReceived = rx.toUInt(),
        lastHttpStatus = http.toUShort(),
        lastTimeoutStage = stage,
        lastElapsedMs = ms.toULong(),
        lastErrorCode = errCode,
    )

    @Test
    fun classifiesAllHttpNetworkTimeoutAndBridgeCategoriesWithoutReadingMessages() {
        val tainted = canaries.joinToString(" ")

        val cases: List<Triple<Throwable, SessionDiagnosticsSnapshot, DiagCode>> = listOf(
            Triple(AgentException.ApiException(400u, tainted), snap(http = 400, errCode = "HTTP_400_API_KEY_INVALID"), DiagCode.API_HTTP_400_KEY),
            Triple(AgentException.ApiException(400u, tainted), snap(http = 400, errCode = "HTTP_400_INVALID_ARGUMENT"), DiagCode.API_HTTP_400),
            Triple(AgentException.ApiException(401u, tainted), snap(http = 401), DiagCode.API_HTTP_401),
            Triple(AgentException.ApiException(403u, tainted), snap(http = 403), DiagCode.API_HTTP_403),
            Triple(AgentException.ApiException(404u, tainted), snap(http = 404), DiagCode.API_HTTP_404),
            Triple(AgentException.ApiException(429u, tainted), snap(http = 429), DiagCode.API_HTTP_429),
            Triple(AgentException.ApiException(503u, tainted), snap(http = 503), DiagCode.API_HTTP_503),
            Triple(AgentException.ApiException(502u, tainted), snap(http = 502), DiagCode.API_HTTP_5XX),
            Triple(AgentException.ApiException(418u, tainted), snap(http = 418), DiagCode.API_HTTP_ERR),
            Triple(AgentException.NetworkException(tainted), snap(tx = 1, rx = 1, errCode = "DNS_ERROR"), DiagCode.NET_DNS),
            Triple(AgentException.NetworkException(tainted), snap(tx = 1, rx = 1, errCode = "TCP_CONNECT_ERROR"), DiagCode.NET_TCP),
            Triple(AgentException.NetworkException(tainted), snap(tx = 1, rx = 1, errCode = "TLS_ERROR"), DiagCode.NET_TLS),
            Triple(AgentException.NetworkException(tainted), snap(tx = 1, rx = 1, errCode = "NETWORK_ERROR"), DiagCode.NET_ERR),
            Triple(AgentException.Timeout(), snap(tx = 2, rx = 1, stage = "FIRST_BYTE", ms = 25_010L, errCode = "TIMEOUT"), DiagCode.MODEL_TIMEOUT),
            Triple(AgentException.Timeout(), snap(tx = 2, rx = 2, http = 403, stage = "CHUNK_TERMINATOR", ms = 25_002L, errCode = "TIMEOUT"), DiagCode.MODEL_TIMEOUT),
            Triple(AgentException.InvalidToolResponse(tainted), snap(http = 200, errCode = "TOOL_PARSE_ERR"), DiagCode.TOOL_RESP_ERR),
            Triple(AgentException.FrameInvalid(tainted), snap(errCode = "FRAME_INVALID"), DiagCode.FRAME_INVALID),
            Triple(AgentException.FrameNotFound(12uL), snap(errCode = "FRAME_INVALID"), DiagCode.FRAME_INVALID),
            Triple(AgentException.InvalidConfig(tainted), snap(errCode = "INVALID_CONFIG"), DiagCode.CONFIG_ERR),
            Triple(AgentException.InvalidState(tainted), snap(), DiagCode.BRIDGE_ERR),
            Triple(RuntimeException(tainted), snap(), DiagCode.BRIDGE_ERR),
            Triple(UnsatisfiedLinkError(tainted), snap(), DiagCode.BRIDGE_ERR),
        )

        for ((err, snapshot, expectedCode) in cases) {
            val (code, tel) = SessionErrorMapper.classifyStepError(err, snapshot, fallbackSessionId = 99L)
            assertEquals("Unexpected code for $err (${snapshot.lastErrorCode})", expectedCode, code)
            val diag = LocalDiagnostic(DiagPhase.STOP, code, telemetry = tel)
            val summary = diag.formatSummaryLine()
            assertTrue("Summary exceeds 160 chars: ${summary.length}", summary.length <= 160)
            val guidance = DiagnosticGuidance.describeEnd(summary)
            assertEquals(expectedCode, guidance.code)
            assertTrue(guidance.title.isNotBlank())
            assertTrue(guidance.explanation.isNotBlank())
            assertTrue(guidance.recovery.isNotBlank())
            for (canary in canaries) {
                assertFalse("Summary leaked $canary", summary.contains(canary))
                assertFalse("Title leaked $canary", guidance.title.contains(canary))
                assertFalse("Explanation leaked $canary", guidance.explanation.contains(canary))
                assertFalse("Recovery leaked $canary", guidance.recovery.contains(canary))
                assertFalse("Detail compactLine leaked $canary", guidance.compactLine.contains(canary))
            }
        }

        val bridgeDiag = SessionErrorMapper.mapBridgeException(RuntimeException(tainted), snap(tx = 1, rx = 1), 7L)
        assertEquals(DiagCode.BRIDGE_ERR, bridgeDiag.code)
        assertFalse(bridgeDiag.formatSummaryLine().contains("RAW_EXCEPTION_STACK"))

        val reportDiag = SessionErrorMapper.mapReportException(IllegalStateException(tainted), snap(tx = 1, rx = 1), 7L)
        assertEquals(DiagCode.BRIDGE_ERR, reportDiag.code)
        assertFalse(reportDiag.formatSummaryLine().contains("SERVER_HTML_BODY"))
    }

    @Test
    fun legacyFormatUnchangedAndWorstCaseTelemetryFits160CharLimit() {
        val legacy = LocalDiagnostic(DiagPhase.STOP, DiagCode.PROVIDER_ERR)
        assertEquals("STOP:PROVIDER_ERR", legacy.formatCompact())
        assertEquals("STOP:PROVIDER_ERR — Provider or tool error", legacy.formatSummaryLine())

        val worst = LocalDiagnostic(
            phase = DiagPhase.STEP,
            code = DiagCode.API_HTTP_400_KEY,
            capabilities = AccessibilityCapabilityBits(true, true),
            counts = WindowCategoryCounts(activeApp = 1, overlay = 2, system = 3),
            nodeCount = 200,
            frameStatus = DiagFrameStatus.STALE_PROV,
            telemetry = SessionDiagTelemetry(
                sessionId = 999999L,
                stepAttempts = 100,
                postsSent = 100,
                httpReplies = 100,
                httpStatus = 400,
                timeoutStage = ApiKeyTimeoutStage.CHUNK_TERMINATOR,
                elapsedMs = 600_000L,
            ),
        )
        assertTrue(worst.formatCompact().length <= 160)
        assertTrue(worst.formatSummaryLine().length <= 160)
    }

    @Test
    fun correlatesPauseAndEndBySessionIdAndFormatsStageAwareTimeout() {
        assertTrue(DiagnosticGuidance.isNoPausePlaceholder("None (sid=12)"))
        assertTrue(DiagnosticGuidance.isRunningPlaceholder("Running (sid=12)"))
        assertEquals(12L, DiagnosticGuidance.extractSessionId("None (sid=12)"))
        assertEquals(12L, DiagnosticGuidance.extractSessionId("Running (sid=12)"))
        assertEquals(12L, DiagnosticGuidance.extractSessionId("STOP:API_HTTP_429 sid=12 st=2 tx=2 rx=2 http=429"))

        assertTrue(
            DiagnosticGuidance.isPauseCorrelatedWithEnd(
                "STEP:PROT_SECURE_DARK sid=12 st=1 tx=1 rx=1",
                "STOP:API_HTTP_429 sid=12 st=2 tx=2 rx=2 http=429",
            ),
        )
        assertFalse(
            DiagnosticGuidance.isPauseCorrelatedWithEnd(
                "STEP:PROT_SECURE_DARK sid=11 st=1 tx=1 rx=1",
                "STOP:API_HTTP_429 sid=12 st=2 tx=2 rx=2 http=429",
            ),
        )
        assertFalse(
            DiagnosticGuidance.isPauseCorrelatedWithEnd(
                "STEP:PROT_SECURE_DARK rw=1 rc=1",
                "Running (sid=12)",
            ),
        )
        assertTrue(
            DiagnosticGuidance.isPauseCorrelatedWithEnd(
                "STEP:PROT_SECURE_DARK rw=1 rc=1",
                "STOP:DONE",
            ),
        )

        val timeoutEntry = DiagnosticGuidance.describeEnd(
            "STOP:MODEL_TIMEOUT sid=12 st=2 tx=2 rx=2 http=403 stg=CHUNK_TERMINATOR ms=25002",
        )
        assertTrue(timeoutEntry.explanation.contains("Sesi #12"))
        assertTrue(timeoutEntry.explanation.contains("2 langkah"))
        assertTrue(timeoutEntry.explanation.contains("2 POST terkirim"))
        assertTrue(timeoutEntry.explanation.contains("2 balasan HTTP"))
        assertTrue(timeoutEntry.explanation.contains("HTTP 403"))
        assertTrue(timeoutEntry.explanation.contains("akhir chunk HTTP"))
        assertTrue(timeoutEntry.explanation.contains("25002 ms"))
        assertTrue(timeoutEntry.compactLine.contains("stg=CHUNK_TERMINATOR"))
    }
}
