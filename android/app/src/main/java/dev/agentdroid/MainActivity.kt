package dev.agentdroid

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import dev.agentdroid.uniffi.defaultGeminiModel
import dev.agentdroid.uniffi.testGeminiApiKey
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var statusBanner: TextView
    private lateinit var statusAccessibility: TextView
    private lateinit var statusOverlay: TextView
    private lateinit var statusBattery: TextView
    private lateinit var statusApiKey: TextView
    private lateinit var apiTestOutput: TextView
    private lateinit var sessionLogText: TextView
    private lateinit var diagLastPauseText: TextView
    private lateinit var diagLastEndText: TextView

    private lateinit var checkboxConsent: CheckBox
    private lateinit var inputApiKey: EditText
    private lateinit var inputModel: EditText
    private lateinit var inputMaxSteps: EditText
    private lateinit var inputCommand: EditText

    private lateinit var btnAccessibility: Button
    private lateinit var btnAppInfo: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnBattery: Button
    private lateinit var btnSaveKey: Button
    private lateinit var btnTestKey: Button
    private lateinit var btnClearKey: Button
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button

    private var pendingCommand: String? = null
    private var pendingModel: String? = null
    private var pendingMaxSteps: Int = KeyStoreVault.DEFAULT_MAX_STEPS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Protect onboarding and API key entry window against screenshots and screen capture.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)

        bindViews()
        loadInitialConfig()
        wireButtons()
        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        SessionService.statusListener = { status ->
            runOnUiThread {
                statusBanner.text = "Phase 1 · ${SessionFactory.MODE_LABEL} · $status"
                sessionLogText.text = status
                refreshDiagnostics()
            }
        }
        refreshChecklist()
        refreshDiagnostics()
        statusBanner.text = "Phase 1 · ${SessionFactory.MODE_LABEL} · ${SessionService.latestStatus()}"
    }

    override fun onPause() {
        SessionService.statusListener = null
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Never persist API key text in Android savedInstanceState bundles.
        inputApiKey.setText("")
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        inputApiKey.setText("")
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews() {
        statusBanner = findViewById(R.id.statusBanner)
        statusAccessibility = findViewById(R.id.statusAccessibility)
        statusOverlay = findViewById(R.id.statusOverlay)
        statusBattery = findViewById(R.id.statusBattery)
        statusApiKey = findViewById(R.id.statusApiKey)
        apiTestOutput = findViewById(R.id.apiTestOutput)
        sessionLogText = findViewById(R.id.sessionLogText)
        diagLastPauseText = findViewById(R.id.diagLastPauseText)
        diagLastEndText = findViewById(R.id.diagLastEndText)

        checkboxConsent = findViewById(R.id.checkboxConsent)
        inputApiKey = findViewById(R.id.inputApiKey)
        inputModel = findViewById(R.id.inputModel)
        inputMaxSteps = findViewById(R.id.inputMaxSteps)
        inputCommand = findViewById(R.id.inputCommand)

        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnAppInfo = findViewById(R.id.btnAppInfo)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnBattery = findViewById(R.id.btnBattery)
        btnSaveKey = findViewById(R.id.btnSaveKey)
        btnTestKey = findViewById(R.id.btnTestKey)
        btnClearKey = findViewById(R.id.btnClearKey)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
    }

    private fun loadInitialConfig() {
        checkboxConsent.isChecked = KeyStoreVault.isConsentGranted(this)
        val savedModel = KeyStoreVault.loadModel(this)
        val fallbackModel = try {
            defaultGeminiModel()
        } catch (_: Throwable) {
            KeyStoreVault.DEFAULT_MODEL
        }
        inputModel.setText(savedModel.ifBlank { fallbackModel })
        inputMaxSteps.setText(KeyStoreVault.loadMaxSteps(this).toString())
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            inputApiKey.isEnabled = false
            btnSaveKey.isEnabled = false
            btnTestKey.isEnabled = false
            btnClearKey.isEnabled = false
            apiTestOutput.text = "OfflineTest build: INTERNET permission removed; scripted provider scoped to dev.agentdroid.fixturetarget."
            if (inputCommand.text.isNullOrBlank()) {
                inputCommand.setText("Run offline fixture verification")
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun wireButtons() {
        checkboxConsent.setOnCheckedChangeListener { _, isChecked ->
            KeyStoreVault.setConsentGranted(this, isChecked)
            if (!isChecked) {
                // Immediately terminate any running session when privacy consent is revoked.
                SessionService.requestEmergencyStop(
                    LocalDiagnostic(DiagPhase.STOP, DiagCode.CONSENT_REVOKED),
                )
                try {
                    val stopIntent = Intent(this, SessionService::class.java).apply {
                        action = SessionService.ACTION_STOP
                        putExtra(SessionService.EXTRA_STOP_CODE, DiagCode.CONSENT_REVOKED.name)
                    }
                    startService(stopIntent)
                } catch (_: Exception) {
                }
            }
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnAppInfo.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }

        btnOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }

        btnBattery.setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                )
                startActivity(intent)
            } else {
                Toast.makeText(this, "Battery optimization already exempted.", Toast.LENGTH_SHORT).show()
            }
        }

        btnSaveKey.setOnClickListener {
            val raw = inputApiKey.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                Toast.makeText(this, "Enter a Gemini API key first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                KeyStoreVault.saveApiKey(this, raw)
                KeyStoreVault.saveModel(this, inputModel.text?.toString().orEmpty())
                inputApiKey.setText("")
                refreshChecklist()
                apiTestOutput.text = "Key encrypted and saved in Android Keystore."
            } catch (e: Exception) {
                apiTestOutput.text = "Failed to save key: ${e.message}"
            }
        }

        btnClearKey.setOnClickListener {
            KeyStoreVault.clearApiKey(this)
            inputApiKey.setText("")
            refreshChecklist()
            apiTestOutput.text = "Stored API key cleared."
        }

        btnTestKey.setOnClickListener {
            runExplicitApiKeyTest()
        }

        btnStart.setOnClickListener {
            beginStartFlow()
        }

        btnStop.setOnClickListener {
            SessionService.requestEmergencyStop(
                LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP),
            )
            try {
                val stopIntent = Intent(this, SessionService::class.java).apply {
                    action = SessionService.ACTION_STOP
                    putExtra(SessionService.EXTRA_STOP_CODE, DiagCode.USER_STOP_APP.name)
                }
                startService(stopIntent)
            } catch (_: Exception) {
            }
        }
    }

    private fun runExplicitApiKeyTest() {
        val model = inputModel.text?.toString()?.trim().orEmpty().ifEmpty { KeyStoreVault.DEFAULT_MODEL }
        KeyStoreVault.saveModel(this, model)
        val typed = inputApiKey.text?.toString()?.trim().orEmpty()
        val keyToTest = typed.ifEmpty { KeyStoreVault.loadApiKey(this).orEmpty() }
        if (keyToTest.isEmpty()) {
            apiTestOutput.text = "Enter or save a Gemini API key before testing."
            return
        }

        btnTestKey.isEnabled = false
        apiTestOutput.text = "Testing Gemini API key against generativelanguage.googleapis.com ($model)..."
        ioExecutor.execute {
            val resultText = try {
                val res = testGeminiApiKey(keyToTest, model, 12_000uL)
                if (res.ok) {
                    "OK · ${res.message}"
                } else {
                    "Failed (HTTP ${res.httpStatus}): ${res.message}"
                }
            } catch (e: Exception) {
                "Test failed: ${e.message}"
            }
            runOnUiThread {
                btnTestKey.isEnabled = true
                apiTestOutput.text = resultText
            }
        }
    }

    private fun beginStartFlow() {
        if (!checkboxConsent.isChecked) {
            Toast.makeText(this, "Explicit privacy consent is required before starting.", Toast.LENGTH_LONG).show()
            return
        }
        KeyStoreVault.setConsentGranted(this, true)

        if (!AgentAccessibilityService.isConnected()) {
            Toast.makeText(this, "Enable AgentDroid Accessibility Service first.", Toast.LENGTH_LONG).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow Display over other apps (HUD) first.", Toast.LENGTH_LONG).show()
            return
        }
        if (!SessionFactory.IS_OFFLINE_TEST_VARIANT && !KeyStoreVault.hasApiKey(this)) {
            Toast.makeText(this, "Save your Gemini API key in Keystore first.", Toast.LENGTH_LONG).show()
            return
        }

        val command = inputCommand.text?.toString()?.trim().orEmpty()
        if (command.isEmpty()) {
            Toast.makeText(this, "Enter a command for AgentDroid.", Toast.LENGTH_SHORT).show()
            return
        }

        val rawMaxSteps = inputMaxSteps.text?.toString()?.trim().orEmpty()
        val parsedMaxSteps = rawMaxSteps.toIntOrNull()
        if (parsedMaxSteps == null ||
            parsedMaxSteps < KeyStoreVault.MIN_MAX_STEPS ||
            parsedMaxSteps > KeyStoreVault.MAX_MAX_STEPS
        ) {
            Toast.makeText(
                this,
                "Max steps must be an integer between ${KeyStoreVault.MIN_MAX_STEPS} and ${KeyStoreVault.MAX_MAX_STEPS}.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        val model = inputModel.text?.toString()?.trim().orEmpty().ifEmpty { KeyStoreVault.DEFAULT_MODEL }
        KeyStoreVault.saveModel(this, model)
        KeyStoreVault.saveMaxSteps(this, parsedMaxSteps)
        pendingCommand = command
        pendingModel = model
        pendingMaxSteps = parsedMaxSteps

        // Android 14+: request full default-display capture (avoid single-app partial share).
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Using standard platform Activity result without AndroidX.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            val command = pendingCommand
            val model = pendingModel
            val maxSteps = pendingMaxSteps
            pendingCommand = null
            pendingModel = null
            pendingMaxSteps = KeyStoreVault.DEFAULT_MAX_STEPS
            if (resultCode != RESULT_OK || data == null || command.isNullOrEmpty()) {
                sessionLogText.text = "Screen capture consent cancelled."
                return
            }
            if (!KeyStoreVault.isConsentGranted(this)) {
                sessionLogText.text = "Privacy consent was revoked before start."
                return
            }
            val svcIntent = Intent(this, SessionService::class.java).apply {
                action = SessionService.ACTION_START
                putExtra(SessionService.EXTRA_RESULT_CODE, resultCode)
                putExtra(SessionService.EXTRA_PROJECTION_DATA, data)
                putExtra(SessionService.EXTRA_COMMAND, command)
                putExtra(SessionService.EXTRA_MODEL, model)
                putExtra(SessionService.EXTRA_MAX_STEPS, maxSteps)
            }
            startForegroundService(svcIntent)
            // MainActivity can be finished or backgrounded safely while SessionService runs.
            moveTaskToBack(true)
        }
    }

    private fun refreshDiagnostics() {
        diagLastPauseText.text = "Last Pause: ${SessionService.latestPauseDiag(this)}"
        diagLastEndText.text = "Last Session End: ${SessionService.latestEndDiag(this)}"
    }

    private fun refreshChecklist() {
        val a11ySvc = AgentAccessibilityService.current()
        if (a11ySvc != null) {
            val caps = a11ySvc.readEffectiveCapabilities()
            val rw = if (caps.retrieveWindows) 1 else 0
            val rc = if (caps.retrieveContent) 1 else 0
            statusAccessibility.text = "Enabled (rw=$rw rc=$rc)"
            statusAccessibility.setTextColor(
                if (caps.retrieveWindows && caps.retrieveContent) 0xFF4ADE80.toInt() else 0xFFFBBF24.toInt(),
            )
        } else {
            statusAccessibility.text = "Not enabled (required)"
            statusAccessibility.setTextColor(0xFFFBBF24.toInt())
        }

        val overlayOk = Settings.canDrawOverlays(this)
        statusOverlay.text = if (overlayOk) "Allowed" else "Not allowed (required)"
        statusOverlay.setTextColor(if (overlayOk) 0xFF4ADE80.toInt() else 0xFFFBBF24.toInt())

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        statusBattery.text = if (batteryOk) "Exempted" else "Not exempted (recommended on Infinix/HiOS)"
        statusBattery.setTextColor(if (batteryOk) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())

        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            statusApiKey.text = "Offline fixture mode (no API key or INTERNET permission)"
            statusApiKey.setTextColor(0xFF4ADE80.toInt())
        } else {
            val keySaved = KeyStoreVault.hasApiKey(this)
            statusApiKey.text = if (keySaved) {
                "Encrypted key saved in Android Keystore (AES-256-GCM)"
            } else {
                "No API key stored in Keystore"
            }
            statusApiKey.setTextColor(if (keySaved) 0xFF4ADE80.toInt() else 0xFFFBBF24.toInt())
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val REQ_MEDIA_PROJECTION = 1001
        private const val REQ_POST_NOTIFICATIONS = 1002
    }
}
