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
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var mainScrollView: ScrollView
    private lateinit var modeBadge: TextView
    private lateinit var btnOpenSettings: ImageButton

    private lateinit var inputCommand: EditText
    private lateinit var chipExample1: Button
    private lateinit var chipExample2: Button
    private lateinit var chipExample3: Button
    private lateinit var btnStart: Button
    private lateinit var startReadinessBox: LinearLayout
    private lateinit var startReadinessHint: TextView
    private lateinit var btnStartQuickFix: Button

    private lateinit var iconSetupStatus: ImageView
    private lateinit var setupProgressBadge: TextView
    private lateinit var btnToggleSetup: Button
    private lateinit var setupCompactSummary: TextView
    private lateinit var setupBody: LinearLayout
    private lateinit var nextStepBanner: LinearLayout
    private lateinit var nextStepText: TextView
    private lateinit var btnNextStepAction: Button

    private lateinit var statusAccessibility: TextView
    private lateinit var btnAccessibility: Button
    private lateinit var btnAppInfo: Button
    private lateinit var statusOverlay: TextView
    private lateinit var btnOverlay: Button
    private lateinit var statusNotification: TextView
    private lateinit var btnNotification: Button
    private lateinit var statusBattery: TextView
    private lateinit var btnBattery: Button
    private lateinit var statusApiKey: TextView
    private lateinit var btnOpenSettingsFromSetup: Button
    private lateinit var privacyDisclosureBox: LinearLayout
    private lateinit var checkboxConsent: CheckBox

    private lateinit var sessionStateBadge: TextView
    private lateinit var statusBanner: TextView
    private lateinit var sessionLogText: TextView
    private lateinit var btnStop: Button
    private lateinit var pauseTitleText: TextView
    private lateinit var pauseExplanationText: TextView
    private lateinit var pauseRecoveryText: TextView
    private lateinit var diagLastPauseText: TextView
    private lateinit var endTitleText: TextView
    private lateinit var endExplanationText: TextView
    private lateinit var diagLastEndText: TextView

    private var pendingCommand: String? = null
    private var pendingModel: String? = null
    private var pendingMaxSteps: Int = KeyStoreVault.DEFAULT_MAX_STEPS

    private var previousRequiredReady: Boolean? = null
    private var manualSetupExpandedOverride: Boolean? = null
    private var setupExpanded: Boolean = true
    private var currentReadinessState: SetupReadinessState? = null

    // Internal test hooks (null in production) for deterministic Robolectric state rendering.
    internal var readinessSourceOverride: (() -> SetupReadinessInput)? = null
    internal var diagnosticsOverride: Pair<String, String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Protect onboarding and active control surface against screenshots and screen capture.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)

        bindViews()
        applySystemInsets(mainScrollView)
        restoreNonSecretState(savedInstanceState)
        configureModeContent()
        wireControls()
        refreshAllUi()
    }

    override fun onResume() {
        super.onResume()
        SessionService.statusListener = { status ->
            runOnUiThread {
                updateSessionStatusHeader(status)
                sessionLogText.text = status
                refreshDiagnostics()
            }
        }
        refreshAllUi()
        updateSessionStatusHeader(SessionService.latestStatus())
    }

    override fun onPause() {
        SessionService.statusListener = null
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Persist ONLY non-secret UI draft command and manual setup toggle; never store secrets.
        outState.putString(KEY_DRAFT_COMMAND, inputCommand.text?.toString().orEmpty())
        manualSetupExpandedOverride?.let {
            outState.putBoolean(KEY_SETUP_EXPANDED_OVERRIDE, it)
        }
        super.onSaveInstanceState(outState)
    }

    private fun bindViews() {
        mainScrollView = findViewById(R.id.mainScrollView)
        modeBadge = findViewById(R.id.modeBadge)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)

        inputCommand = findViewById(R.id.inputCommand)
        chipExample1 = findViewById(R.id.chipExample1)
        chipExample2 = findViewById(R.id.chipExample2)
        chipExample3 = findViewById(R.id.chipExample3)
        btnStart = findViewById(R.id.btnStart)
        startReadinessBox = findViewById(R.id.startReadinessBox)
        startReadinessHint = findViewById(R.id.startReadinessHint)
        btnStartQuickFix = findViewById(R.id.btnStartQuickFix)

        iconSetupStatus = findViewById(R.id.iconSetupStatus)
        setupProgressBadge = findViewById(R.id.setupProgressBadge)
        btnToggleSetup = findViewById(R.id.btnToggleSetup)
        setupCompactSummary = findViewById(R.id.setupCompactSummary)
        setupBody = findViewById(R.id.setupBody)
        nextStepBanner = findViewById(R.id.nextStepBanner)
        nextStepText = findViewById(R.id.nextStepText)
        btnNextStepAction = findViewById(R.id.btnNextStepAction)

        statusAccessibility = findViewById(R.id.statusAccessibility)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnAppInfo = findViewById(R.id.btnAppInfo)
        statusOverlay = findViewById(R.id.statusOverlay)
        btnOverlay = findViewById(R.id.btnOverlay)
        statusNotification = findViewById(R.id.statusNotification)
        btnNotification = findViewById(R.id.btnNotification)
        statusBattery = findViewById(R.id.statusBattery)
        btnBattery = findViewById(R.id.btnBattery)
        statusApiKey = findViewById(R.id.statusApiKey)
        btnOpenSettingsFromSetup = findViewById(R.id.btnOpenSettingsFromSetup)
        privacyDisclosureBox = findViewById(R.id.privacyDisclosureBox)
        checkboxConsent = findViewById(R.id.checkboxConsent)

        sessionStateBadge = findViewById(R.id.sessionStateBadge)
        statusBanner = findViewById(R.id.statusBanner)
        sessionLogText = findViewById(R.id.sessionLogText)
        btnStop = findViewById(R.id.btnStop)
        pauseTitleText = findViewById(R.id.pauseTitleText)
        pauseExplanationText = findViewById(R.id.pauseExplanationText)
        pauseRecoveryText = findViewById(R.id.pauseRecoveryText)
        diagLastPauseText = findViewById(R.id.diagLastPauseText)
        endTitleText = findViewById(R.id.endTitleText)
        endExplanationText = findViewById(R.id.endExplanationText)
        diagLastEndText = findViewById(R.id.diagLastEndText)
    }

    private fun restoreNonSecretState(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) {
            val draft = savedInstanceState.getString(KEY_DRAFT_COMMAND)
            if (draft != null) {
                inputCommand.setText(draft)
            }
            if (savedInstanceState.containsKey(KEY_SETUP_EXPANDED_OVERRIDE)) {
                manualSetupExpandedOverride = savedInstanceState.getBoolean(KEY_SETUP_EXPANDED_OVERRIDE)
            }
        }
        checkboxConsent.isChecked = KeyStoreVault.isConsentGranted(this)
    }

    private fun configureModeContent() {
        modeBadge.text = SessionFactory.MODE_LABEL
        val exampleIds = CommandExamples.exampleResIds(SessionFactory.IS_OFFLINE_TEST_VARIANT)
        chipExample1.text = getString(exampleIds[0])
        chipExample2.text = getString(exampleIds[1])
        chipExample3.text = getString(exampleIds[2])

        if (SessionFactory.IS_OFFLINE_TEST_VARIANT && inputCommand.text.isNullOrBlank()) {
            inputCommand.setText(getString(exampleIds[0]))
        }
    }

    @SuppressLint("BatteryLife")
    private fun wireControls() {
        btnOpenSettings.setOnClickListener { openSettings() }
        btnOpenSettingsFromSetup.setOnClickListener { openSettings() }

        val fillExample = View.OnClickListener { v ->
            val text = (v as Button).text?.toString().orEmpty()
            inputCommand.setText(text)
            inputCommand.setSelection(text.length)
            refreshReadiness()
        }
        chipExample1.setOnClickListener(fillExample)
        chipExample2.setOnClickListener(fillExample)
        chipExample3.setOnClickListener(fillExample)

        inputCommand.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                refreshReadiness()
            }
        })

        btnToggleSetup.setOnClickListener {
            val nextExpanded = !setupExpanded
            manualSetupExpandedOverride = nextExpanded
            setupExpanded = nextExpanded
            applySetupExpandedUi()
        }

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
            refreshReadiness()
        }

        btnAccessibility.setOnClickListener { openAccessibilitySettings() }
        btnAppInfo.setOnClickListener { openAppInfoSettings() }
        btnOverlay.setOnClickListener { openOverlaySettings() }
        btnNotification.setOnClickListener { requestNotificationPermissionIfNeeded() }
        btnBattery.setOnClickListener { requestBatteryExemption() }

        btnNextStepAction.setOnClickListener {
            performActionForStep(currentReadinessState?.nextStep)
        }

        btnStartQuickFix.setOnClickListener {
            when (currentReadinessState?.startBlocker) {
                StartBlocker.ACCESSIBILITY, StartBlocker.ACCESSIBILITY_FLAGS -> openAccessibilitySettings()
                StartBlocker.OVERLAY -> openOverlaySettings()
                StartBlocker.API_KEY, StartBlocker.INVALID_MAX_STEPS -> openSettings()
                StartBlocker.CONSENT -> scrollToConsent()
                StartBlocker.EMPTY_COMMAND -> inputCommand.requestFocus()
                StartBlocker.ALREADY_RUNNING -> requestStop()
                null -> Unit
            }
        }

        btnStart.setOnClickListener { beginStartFlow() }
        btnStop.setOnClickListener { requestStop() }
    }

    internal fun refreshAllUi() {
        refreshReadiness()
        refreshDiagnostics()
    }

    private fun readCurrentReadinessInput(): SetupReadinessInput {
        readinessSourceOverride?.let { return it() }
        val a11ySvc = AgentAccessibilityService.current()
        val caps = a11ySvc?.readEffectiveCapabilities()
        val overlayOk = Settings.canDrawOverlays(this)
        val notifRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val notifOk = !notifRequired ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        val keySaved = KeyStoreVault.hasApiKey(this)
        val consentOk = checkboxConsent.isChecked || KeyStoreVault.isConsentGranted(this)
        return SetupReadinessInput(
            isOfflineVariant = SessionFactory.IS_OFFLINE_TEST_VARIANT,
            accessibilityConnected = a11ySvc != null,
            capabilities = caps,
            overlayGranted = overlayOk,
            notificationPermissionRequired = notifRequired,
            notificationGranted = notifOk,
            batteryExempted = batteryOk,
            hasApiKey = keySaved,
            consentGranted = consentOk,
            commandText = inputCommand.text?.toString().orEmpty(),
            model = KeyStoreVault.loadModel(this),
            maxSteps = KeyStoreVault.loadMaxSteps(this),
            isSessionRunning = SessionService.isRunning(),
        )
    }

    private fun refreshReadiness() {
        val input = readCurrentReadinessInput()
        val state = SetupReadinessEvaluator.evaluate(input)
        currentReadinessState = state

        val rw = if (input.capabilities?.retrieveWindows == true) 1 else 0
        val rc = if (input.capabilities?.retrieveContent == true) 1 else 0
        val a11yFullOk = input.accessibilityConnected && rw == 1 && rc == 1

        // Accessibility row
        when {
            a11yFullOk -> {
                statusAccessibility.text = getString(R.string.status_accessibility_ok, rw, rc)
                statusAccessibility.setTextColor(getColor(R.color.status_ready_text))
            }
            input.accessibilityConnected -> {
                statusAccessibility.text = getString(R.string.status_accessibility_partial, rw, rc)
                statusAccessibility.setTextColor(getColor(R.color.status_warn_text))
            }
            else -> {
                statusAccessibility.text = getString(R.string.status_accessibility_missing)
                statusAccessibility.setTextColor(getColor(R.color.status_warn_text))
            }
        }

        // Overlay row
        statusOverlay.text = getString(
            if (input.overlayGranted) R.string.status_overlay_ok else R.string.status_overlay_missing,
        )
        statusOverlay.setTextColor(
            getColor(if (input.overlayGranted) R.color.status_ready_text else R.color.status_warn_text),
        )

        // Notification row
        when {
            !input.notificationPermissionRequired -> {
                statusNotification.text = getString(R.string.status_notification_na)
                statusNotification.setTextColor(getColor(R.color.text_secondary))
                btnNotification.visibility = View.GONE
            }
            input.notificationGranted -> {
                statusNotification.text = getString(R.string.status_notification_ok)
                statusNotification.setTextColor(getColor(R.color.status_ready_text))
                btnNotification.visibility = View.GONE
            }
            else -> {
                statusNotification.text = getString(R.string.status_notification_missing)
                statusNotification.setTextColor(getColor(R.color.status_warn_text))
                btnNotification.visibility = View.VISIBLE
            }
        }

        // Battery row
        statusBattery.text = getString(
            if (input.batteryExempted) R.string.status_battery_ok else R.string.status_battery_missing,
        )
        statusBattery.setTextColor(
            getColor(if (input.batteryExempted) R.color.status_ready_text else R.color.text_secondary),
        )

        // Key / Model row
        if (input.isOfflineVariant) {
            statusApiKey.text = getString(R.string.status_key_offline, input.maxSteps)
            statusApiKey.setTextColor(getColor(R.color.status_ready_text))
        } else if (input.hasApiKey) {
            statusApiKey.text = getString(R.string.status_key_saved, input.model, input.maxSteps)
            statusApiKey.setTextColor(getColor(R.color.status_ready_text))
        } else {
            statusApiKey.text = getString(R.string.status_key_missing)
            statusApiKey.setTextColor(getColor(R.color.status_warn_text))
        }

        // Setup badge + icon + auto-collapse resolution
        if (state.allRequiredReady) {
            iconSetupStatus.setImageResource(R.drawable.ic_check_circle)
            setupProgressBadge.text = getString(R.string.setup_progress_ready)
            setupProgressBadge.setBackgroundResource(R.drawable.bg_badge_ready)
            setupProgressBadge.setTextColor(getColor(R.color.status_ready_text))
        } else {
            iconSetupStatus.setImageResource(R.drawable.ic_alert)
            setupProgressBadge.text = getString(
                R.string.setup_progress_format,
                state.completedRequired,
                state.totalRequired,
            )
            setupProgressBadge.setBackgroundResource(R.drawable.bg_badge_warn)
            setupProgressBadge.setTextColor(getColor(R.color.status_warn_text))
        }

        val optionalNotes = mutableListOf<String>()
        if (input.notificationPermissionRequired && !input.notificationGranted) {
            optionalNotes.add("izin notifikasi")
        }
        if (!input.batteryExempted) {
            optionalNotes.add("optimasi baterai")
        }
        val baseCompact = if (input.isOfflineVariant) {
            getString(R.string.setup_compact_ready_offline, rw, rc)
        } else {
            getString(R.string.setup_compact_ready_gemini, rw, rc)
        }
        setupCompactSummary.text = if (optionalNotes.isEmpty()) {
            baseCompact
        } else {
            "$baseCompact\n${getString(R.string.setup_compact_optional_hint, optionalNotes.joinToString(", "))}"
        }

        if (previousRequiredReady != null && previousRequiredReady != state.allRequiredReady) {
            manualSetupExpandedOverride = null
        }
        setupExpanded = SetupReadinessEvaluator.resolveSetupExpanded(
            previousReady = previousRequiredReady,
            currentReady = state.allRequiredReady,
            manualExpandedOverride = manualSetupExpandedOverride,
        )
        previousRequiredReady = state.allRequiredReady
        applySetupExpandedUi()

        // Highlighted next step banner
        bindNextStepBanner(state.nextStep)

        // Start CTA + explicit actionable readiness message
        bindStartReadinessBox(input, state)
    }

    private fun applySetupExpandedUi() {
        if (setupExpanded) {
            setupBody.visibility = View.VISIBLE
            setupCompactSummary.visibility = View.GONE
            btnToggleSetup.text = getString(R.string.setup_collapse)
        } else {
            setupBody.visibility = View.GONE
            setupCompactSummary.visibility = View.VISIBLE
            btnToggleSetup.text = getString(R.string.setup_expand)
        }
    }

    private fun bindNextStepBanner(step: SetupStep?) {
        if (step == null) {
            nextStepBanner.visibility = View.GONE
            return
        }
        nextStepBanner.visibility = View.VISIBLE
        when (step) {
            SetupStep.ACCESSIBILITY -> {
                nextStepText.text = getString(R.string.next_step_accessibility)
                btnNextStepAction.text = getString(R.string.quick_fix_accessibility)
            }
            SetupStep.ACCESSIBILITY_FLAGS -> {
                nextStepText.text = getString(R.string.next_step_accessibility_flags)
                btnNextStepAction.text = getString(R.string.quick_fix_accessibility)
            }
            SetupStep.OVERLAY -> {
                nextStepText.text = getString(R.string.next_step_overlay)
                btnNextStepAction.text = getString(R.string.quick_fix_overlay)
            }
            SetupStep.API_KEY -> {
                nextStepText.text = getString(R.string.next_step_api_key)
                btnNextStepAction.text = getString(R.string.quick_fix_settings)
            }
            SetupStep.CONSENT -> {
                nextStepText.text = getString(R.string.next_step_consent)
                btnNextStepAction.text = getString(R.string.quick_fix_consent)
            }
            SetupStep.NOTIFICATION -> {
                nextStepText.text = getString(R.string.next_step_notification)
                btnNextStepAction.text = getString(R.string.quick_fix_notification)
            }
            SetupStep.BATTERY -> {
                nextStepText.text = getString(R.string.next_step_battery)
                btnNextStepAction.text = getString(R.string.quick_fix_battery)
            }
        }
    }

    private fun bindStartReadinessBox(input: SetupReadinessInput, state: SetupReadinessState) {
        val blocker = state.startBlocker
        btnStart.isEnabled = blocker == null
        if (blocker == null) {
            startReadinessBox.setBackgroundResource(R.drawable.bg_badge_ready)
            startReadinessHint.setTextColor(getColor(R.color.status_ready_text))
            startReadinessHint.text = if (input.isOfflineVariant) {
                getString(R.string.ready_to_start_offline, input.maxSteps)
            } else {
                getString(R.string.ready_to_start_summary, input.model, input.maxSteps)
            }
            btnStartQuickFix.visibility = View.GONE
            return
        }

        startReadinessBox.setBackgroundResource(R.drawable.bg_badge_warn)
        startReadinessHint.setTextColor(getColor(R.color.status_warn_text))
        when (blocker) {
            StartBlocker.ACCESSIBILITY -> {
                startReadinessHint.text = getString(R.string.start_blocked_accessibility)
                btnStartQuickFix.text = getString(R.string.quick_fix_accessibility)
                btnStartQuickFix.visibility = View.VISIBLE
            }
            StartBlocker.ACCESSIBILITY_FLAGS -> {
                startReadinessHint.text = getString(R.string.start_blocked_accessibility_flags)
                btnStartQuickFix.text = getString(R.string.quick_fix_accessibility)
                btnStartQuickFix.visibility = View.VISIBLE
            }
            StartBlocker.OVERLAY -> {
                startReadinessHint.text = getString(R.string.start_blocked_overlay)
                btnStartQuickFix.text = getString(R.string.quick_fix_overlay)
                btnStartQuickFix.visibility = View.VISIBLE
            }
            StartBlocker.API_KEY -> {
                startReadinessHint.text = getString(R.string.start_blocked_api_key)
                btnStartQuickFix.text = getString(R.string.quick_fix_settings)
                btnStartQuickFix.visibility = View.VISIBLE
            }
            StartBlocker.CONSENT -> {
                startReadinessHint.text = getString(R.string.start_blocked_consent)
                btnStartQuickFix.text = getString(R.string.quick_fix_consent)
                btnStartQuickFix.visibility = View.VISIBLE
            }
            StartBlocker.EMPTY_COMMAND -> {
                startReadinessHint.text = getString(R.string.start_blocked_empty_command)
                btnStartQuickFix.visibility = View.GONE
            }
            StartBlocker.INVALID_MAX_STEPS -> {
                startReadinessHint.text = getString(R.string.start_blocked_max_steps)
                btnStartQuickFix.text = getString(R.string.quick_fix_settings)
                btnStartQuickFix.visibility = View.VISIBLE
            }
            StartBlocker.ALREADY_RUNNING -> {
                startReadinessHint.text = getString(R.string.start_blocked_running)
                btnStartQuickFix.visibility = View.GONE
            }
        }
    }

    private fun refreshDiagnostics() {
        val (pauseRaw, endRaw) = diagnosticsOverride
            ?: (SessionService.latestPauseDiag(this) to SessionService.latestEndDiag(this))
        val pauseEntry = DiagnosticGuidance.describePause(pauseRaw)
        pauseTitleText.text = pauseEntry.title
        pauseExplanationText.text = pauseEntry.explanation
        pauseRecoveryText.text = getString(R.string.recovery_prefix, pauseEntry.recovery)
        diagLastPauseText.text = getString(R.string.diag_last_pause_format, pauseEntry.compactLine)

        val endEntry = DiagnosticGuidance.describeEnd(endRaw)
        endTitleText.text = endEntry.title
        endExplanationText.text = endEntry.explanation
        diagLastEndText.text = getString(R.string.diag_last_end_format, endEntry.compactLine)
    }

    private fun updateSessionStatusHeader(status: String) {
        statusBanner.text = "${SessionFactory.MODE_LABEL} · $status"
        val lower = status.lowercase()
        when {
            lower.contains("paused") || lower.contains("jeda") || lower.contains("waiting") -> {
                sessionStateBadge.text = getString(R.string.state_paused)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                sessionStateBadge.setTextColor(getColor(R.color.status_warn_text))
            }
            SessionService.isRunning() || lower.contains("active") || lower.contains("listening") ||
                lower.contains("thinking") || lower.contains("acting") -> {
                sessionStateBadge.text = getString(R.string.state_active)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_ready)
                sessionStateBadge.setTextColor(getColor(R.color.status_ready_text))
            }
            else -> {
                sessionStateBadge.text = getString(R.string.state_idle)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_info)
                sessionStateBadge.setTextColor(getColor(R.color.status_info_text))
            }
        }
    }

    private fun performActionForStep(step: SetupStep?) {
        when (step) {
            SetupStep.ACCESSIBILITY, SetupStep.ACCESSIBILITY_FLAGS -> openAccessibilitySettings()
            SetupStep.OVERLAY -> openOverlaySettings()
            SetupStep.API_KEY -> openSettings()
            SetupStep.CONSENT -> scrollToConsent()
            SetupStep.NOTIFICATION -> requestNotificationPermissionIfNeeded()
            SetupStep.BATTERY -> requestBatteryExemption()
            null -> Unit
        }
    }

    private fun scrollToConsent() {
        manualSetupExpandedOverride = true
        setupExpanded = true
        applySetupExpandedUi()
        mainScrollView.post {
            mainScrollView.smoothScrollTo(0, privacyDisclosureBox.top)
            checkboxConsent.requestFocus()
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openAppInfoSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        )
        startActivity(intent)
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        startActivity(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        } else {
            Toast.makeText(this, getString(R.string.toast_battery_already_ok), Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            refreshReadiness()
        }
    }

    private fun requestStop() {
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
        sessionLogText.text = getString(R.string.msg_session_stopped_req)
        refreshDiagnostics()
    }

    private fun beginStartFlow() {
        refreshReadiness()
        val state = currentReadinessState ?: return
        if (state.startBlocker != null) {
            when (state.startBlocker) {
                StartBlocker.ACCESSIBILITY, StartBlocker.ACCESSIBILITY_FLAGS -> openAccessibilitySettings()
                StartBlocker.OVERLAY -> openOverlaySettings()
                StartBlocker.API_KEY, StartBlocker.INVALID_MAX_STEPS -> openSettings()
                StartBlocker.CONSENT -> scrollToConsent()
                StartBlocker.EMPTY_COMMAND -> inputCommand.requestFocus()
                StartBlocker.ALREADY_RUNNING -> Unit
            }
            return
        }

        val command = inputCommand.text?.toString()?.trim().orEmpty()
        val model = KeyStoreVault.loadModel(this).trim().ifEmpty { KeyStoreVault.DEFAULT_MODEL }
        val maxSteps = KeyStoreVault.loadMaxSteps(this)

        KeyStoreVault.setConsentGranted(this, true)
        pendingCommand = command
        pendingModel = model
        pendingMaxSteps = maxSteps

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
                sessionLogText.text = getString(R.string.msg_capture_cancelled)
                return
            }
            if (!KeyStoreVault.isConsentGranted(this)) {
                sessionLogText.text = getString(R.string.msg_consent_revoked)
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

    private fun applySystemInsets(target: View) {
        val baseLeft = target.paddingLeft
        val baseTop = target.paddingTop
        val baseRight = target.paddingRight
        val baseBottom = target.paddingBottom
        target.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime(),
                )
                v.setPadding(baseLeft + sys.left, baseTop + sys.top, baseRight + sys.right, baseBottom + sys.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    baseLeft + insets.systemWindowInsetLeft,
                    baseTop + insets.systemWindowInsetTop,
                    baseRight + insets.systemWindowInsetRight,
                    baseBottom + insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        target.requestApplyInsets()
    }

    companion object {
        private const val REQ_MEDIA_PROJECTION = 1001
        private const val REQ_POST_NOTIFICATIONS = 1002
        internal const val KEY_DRAFT_COMMAND = "draft_command_non_secret"
        internal const val KEY_SETUP_EXPANDED_OVERRIDE = "setup_expanded_override"
    }
}
