package dev.agentdroid

import android.content.Context
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.ApiTestResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiKeyTestDiagnosticsTest {

    private val canary = "CANARY_SUPER_SECRET_48291"
    private lateinit var app: Context

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("agentdroid_vault_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        KeyStoreVault.saveModel(app, "gemini-3.8-flash")
        KeyStoreVault.saveMaxSteps(app, 20)
    }

    @Test
    fun everyAllowlistedCodeFormatsIndonesianReasonRecoveryAndCode() {
        for (code in ApiKeyTestCode.values()) {
            val formatted = ApiKeyTestDiagnostics.formatForUi(app, code, "gemini-3.8-flash")
            assertTrue("Missing safe code for $code: $formatted", formatted.contains("Kode: ${code.wireCode}"))
            assertTrue("Unexpected blank output for $code", formatted.length > 20)
            if (code != ApiKeyTestCode.OK) {
                assertTrue("Missing recovery prefix for $code: $formatted", formatted.contains("Cara pulih:"))
            }
        }

        // HTTP 200 MAX_TOKENS must never misreport key as invalid.
        val maxTokens = ApiKeyTestDiagnostics.formatForUi(app, ApiKeyTestCode.HTTP_200_MAX_TOKENS)
        assertTrue(maxTokens.contains("HTTP 200"))
        assertTrue(maxTokens.contains("bukan bukti kunci rusak"))
        assertFalse(maxTokens.lowercase().contains("kunci tidak valid"))

        // 400 explicit invalid key vs ambiguous 400 must be distinct and honest.
        val badKey400 = ApiKeyTestDiagnostics.formatForUi(app, ApiKeyTestCode.HTTP_400_API_KEY_INVALID)
        val ambig400 = ApiKeyTestDiagnostics.formatForUi(app, ApiKeyTestCode.HTTP_400_INVALID_ARGUMENT)
        assertTrue(badKey400.contains("kunci tidak valid"))
        assertTrue(ambig400.contains("tanpa alasan spesifik"))
    }

    @Test
    fun strictAllowlistSanitizesUntrustedStringsAndExceptions() {
        val untrustedFail = ApiTestResult(
            ok = false,
            httpStatus = 403u,
            model = canary,
            message = "Server leaked $canary",
        )
        val failCode = ApiKeyTestDiagnostics.fromApiTestResult(untrustedFail)
        assertEquals(ApiKeyTestCode.UNKNOWN_ERROR, failCode)
        val failUi = ApiKeyTestDiagnostics.formatForUi(app, failCode, untrustedFail.model)
        assertFalse(failUi.contains(canary))

        // Fail closed when ok=true with non-OK message or ok=false with OK message.
        assertEquals(
            ApiKeyTestCode.UNKNOWN_ERROR,
            ApiKeyTestDiagnostics.fromApiTestResult(ApiTestResult(ok = true, httpStatus = 200u, model = "m", message = canary)),
        )
        assertEquals(
            ApiKeyTestCode.UNKNOWN_ERROR,
            ApiKeyTestDiagnostics.fromApiTestResult(ApiTestResult(ok = false, httpStatus = 200u, model = "m", message = "OK")),
        )

        // Typed exception mapping never reads message.
        assertEquals(ApiKeyTestCode.TIMEOUT, ApiKeyTestDiagnostics.fromThrowable(AgentException.Timeout()))
        assertEquals(
            ApiKeyTestCode.NETWORK_ERROR,
            ApiKeyTestDiagnostics.fromThrowable(AgentException.NetworkException(canary)),
        )
        val exCode = ApiKeyTestDiagnostics.fromThrowable(RuntimeException(canary))
        assertEquals(ApiKeyTestCode.UNKNOWN_ERROR, exCode)
        assertFalse(ApiKeyTestDiagnostics.formatForUi(app, exCode).contains(canary))
    }

    @Test
    fun settingsActivityDistinguishesMissingKeyVsVaultDecryptFailureAndNeverSavesSettings() {
        val ctrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = ctrl.get()
        activity.asyncRunnerOverride = { it() }

        var called = 0
        activity.apiKeyTesterOverride = { _, _, _ ->
            called += 1
            ApiTestResult(ok = true, httpStatus = 200u, model = "gemini-custom-unsaved", message = "OK")
        }

        // Unsaved model & max_steps must never be persisted by Uji kunci.
        activity.findViewById<EditText>(R.id.inputModel).setText("gemini-custom-unsaved")
        activity.findViewById<EditText>(R.id.inputMaxSteps).setText("55")
        val keyInput = activity.findViewById<EditText>(R.id.inputApiKey)
        val btnTest = activity.findViewById<Button>(R.id.btnTestKey)
        val output = activity.findViewById<TextView>(R.id.apiTestOutput)

        // 1) Empty input + vault has no key -> LOCAL_KEY_MISSING, zero calls
        keyInput.setText("")
        activity.vaultHasApiKeyOverride = { false }
        activity.vaultLoadApiKeyOverride = { null }
        btnTest.performClick()
        assertEquals(0, called)
        assertTrue(output.text.toString().contains("Kode: LOCAL_KEY_MISSING"))

        // 2) Empty input + vault has key but decrypt returns null -> LOCAL_VAULT_UNAVAILABLE, zero calls
        activity.vaultHasApiKeyOverride = { true }
        activity.vaultLoadApiKeyOverride = { null }
        btnTest.performClick()
        assertEquals(0, called)
        assertTrue(output.text.toString().contains("Kode: LOCAL_VAULT_UNAVAILABLE"))

        // 3) Invalid model ID -> INVALID_MODEL_ID, zero calls, canary never echoed
        activity.findViewById<EditText>(R.id.inputModel).setText("bad/model?key=$canary")
        keyInput.setText("TYPED_TEST_KEY")
        btnTest.performClick()
        assertEquals(0, called)
        assertTrue(output.text.toString().contains("Kode: INVALID_MODEL_ID"))
        assertFalse(output.text.toString().contains(canary))

        // 4) Typed input overrides vault key and runs with unsaved model without persisting settings
        activity.findViewById<EditText>(R.id.inputModel).setText("gemini-custom-unsaved")
        var observedKey = ""
        var observedModel = ""
        activity.apiKeyTesterOverride = { k, m, _ ->
            called += 1
            observedKey = k
            observedModel = m
            ApiTestResult(ok = true, httpStatus = 200u, model = m, message = "OK")
        }
        activity.vaultHasApiKeyOverride = { true }
        activity.vaultLoadApiKeyOverride = { "VAULT_STORED_KEY" }
        btnTest.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, called)
        assertEquals("TYPED_TEST_KEY", observedKey)
        assertEquals("gemini-custom-unsaved", observedModel)
        assertTrue(btnTest.isEnabled)
        assertTrue(output.text.toString().contains("Kode: OK"))
        assertEquals("gemini-3.8-flash", KeyStoreVault.loadModel(app))
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))
        assertFalse(KeyStoreVault.hasApiKey(app))

        // 5) Empty input uses vault stored key when decrypt succeeds
        keyInput.setText("")
        activity.apiKeyTesterOverride = { k, m, _ ->
            called += 1
            observedKey = k
            observedModel = m
            ApiTestResult(ok = false, httpStatus = 403u, model = m, message = "HTTP_403_PERMISSION_DENIED")
        }
        btnTest.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(2, called)
        assertEquals("VAULT_STORED_KEY", observedKey)
        assertTrue(btnTest.isEnabled)
        assertTrue(output.text.toString().contains("Kode: HTTP_403_PERMISSION_DENIED"))
        assertEquals("gemini-3.8-flash", KeyStoreVault.loadModel(app))
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))

        // 6) Raw exception message with canary is scrubbed to UNKNOWN_ERROR
        activity.apiKeyTesterOverride = { _, _, _ -> throw RuntimeException(canary) }
        btnTest.performClick()
        ShadowLooper.idleMainLooper()
        assertTrue(btnTest.isEnabled)
        assertTrue(output.text.toString().contains("Kode: UNKNOWN_ERROR"))
        assertFalse(output.text.toString().contains(canary))

        // 7) Staged timeout renders Indonesian stage guidance, elapsed_ms, HTTP status, and safe code
        activity.apiKeyTesterOverride = { _, m, _ ->
            ApiTestResult(ok = false, httpStatus = 403u, model = m, message = "TIMEOUT:CHUNK_TERMINATOR:12022:HTTP_403")
        }
        btnTest.performClick()
        ShadowLooper.idleMainLooper()
        val timeoutText = output.text.toString()
        assertTrue(btnTest.isEnabled)
        assertTrue("Missing stage code: $timeoutText", timeoutText.contains("TIMEOUT:CHUNK_TERMINATOR"))
        assertTrue("Missing HTTP status: $timeoutText", timeoutText.contains("HTTP 403"))
        assertTrue("Missing elapsed_ms: $timeoutText", timeoutText.contains("12022 ms"))
        assertTrue("Missing recovery guidance: $timeoutText", timeoutText.contains("Cara pulih:"))
        assertEquals("gemini-3.8-flash", KeyStoreVault.loadModel(app))
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))
    }

    @Test
    fun parsesAllEightTimeoutStagesAndRejectsInjectedOrMalformedTokens() {
        for (stage in ApiKeyTimeoutStage.values()) {
            val withoutHttp = ApiKeyTestDiagnostics.parseResult(
                ApiTestResult(ok = false, httpStatus = 0u, model = "m", message = "TIMEOUT:${stage.wireToken}:412"),
            )
            assertEquals(ApiKeyTestCode.TIMEOUT, withoutHttp.code)
            assertEquals(stage, withoutHttp.timeoutStage)
            assertEquals(412L, withoutHttp.elapsedMs)
            assertEquals(null, withoutHttp.httpStatus)
            val uiNoHttp = ApiKeyTestDiagnostics.formatForUi(app, withoutHttp)
            assertTrue(uiNoHttp.contains("TIMEOUT:${stage.wireToken} · 412 ms"))
            assertTrue(uiNoHttp.contains("Cara pulih:"))

            val withHttp = ApiKeyTestDiagnostics.parseResult(
                ApiTestResult(
                    ok = false,
                    httpStatus = 403u,
                    model = "m",
                    message = "TIMEOUT:${stage.wireToken}:12015:HTTP_403",
                ),
            )
            assertEquals(ApiKeyTestCode.TIMEOUT, withHttp.code)
            assertEquals(stage, withHttp.timeoutStage)
            assertEquals(12015L, withHttp.elapsedMs)
            assertEquals(403, withHttp.httpStatus)
            val uiWithHttp = ApiKeyTestDiagnostics.formatForUi(app, withHttp)
            assertTrue(uiWithHttp.contains("HTTP 403"))
            assertTrue(uiWithHttp.contains("TIMEOUT:${stage.wireToken} · HTTP 403 · 12015 ms"))
        }

        val badCases = listOf(
            ApiTestResult(ok = false, httpStatus = 0u, model = canary, message = "TIMEOUT:BOGUS:100"),
            ApiTestResult(ok = false, httpStatus = 0u, model = canary, message = "TIMEOUT:DNS:100:http://evil.example/$canary"),
            ApiTestResult(ok = false, httpStatus = 0u, model = canary, message = "TIMEOUT:FIRST_BYTE:12000 $canary"),
            ApiTestResult(ok = false, httpStatus = 99u, model = canary, message = "TIMEOUT:RESPONSE_BODY:500:HTTP_99"),
            ApiTestResult(ok = false, httpStatus = 700u, model = canary, message = "TIMEOUT:RESPONSE_BODY:500:HTTP_700"),
            ApiTestResult(ok = false, httpStatus = 500u, model = canary, message = "TIMEOUT:RESPONSE_BODY:500:HTTP_403"),
            ApiTestResult(ok = false, httpStatus = 0u, model = canary, message = "TIMEOUT:DNS:-5"),
            ApiTestResult(ok = false, httpStatus = 0u, model = canary, message = "TIMEOUT:DNS:9999999999"),
            ApiTestResult(ok = false, httpStatus = 403u, model = canary, message = "TIMEOUT:FIRST_BYTE:500"),
            ApiTestResult(ok = true, httpStatus = 0u, model = canary, message = "TIMEOUT:FIRST_BYTE:500"),
        )
        for (bad in badCases) {
            val parsed = ApiKeyTestDiagnostics.parseResult(bad)
            assertEquals("Expected UNKNOWN_ERROR for ${bad.message}", ApiKeyTestCode.UNKNOWN_ERROR, parsed.code)
            val ui = ApiKeyTestDiagnostics.formatForUi(app, parsed, bad.model)
            assertFalse("Leaked canary for ${bad.message}: $ui", ui.contains(canary))
            assertFalse("Leaked evil url for ${bad.message}: $ui", ui.contains("evil.example"))
        }
    }
}
