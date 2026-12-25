package dev.agentdroid

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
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
import android.view.ViewGroup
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
import java.util.concurrent.Executors

open class MainActivity : Activity() {

    private lateinit var mainScrollView: ScrollView
    private lateinit var mainContentRoot: LinearLayout
    private lateinit var modeBadge: TextView
    private lateinit var btnOpenSettings: ImageButton

    private lateinit var updateBannerCard: LinearLayout
    private lateinit var updateBannerTitle: TextView
    private lateinit var updateBannerStatus: TextView
    private lateinit var btnUpdateNow: Button
    private lateinit var btnUpdateFallbackBrowser: Button
    private lateinit var btnDismissUpdate: ImageButton

    private lateinit var commandCard: LinearLayout
    private lateinit var btnStartLive: Button
    private lateinit var inputCommand: EditText
    private lateinit var btnVoiceCommand: ImageButton
    private lateinit var voiceStatusText: TextView
    private lateinit var btnToggleExamples: Button
    private lateinit var examplesContainer: LinearLayout
    private lateinit var chipExample1: Button
    private lateinit var chipExample2: Button
    private lateinit var chipExample3: Button
    private lateinit var btnStart: Button
    private lateinit var startPermissionNotice: TextView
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

    private lateinit var rowAccessibility: LinearLayout
    private lateinit var statusAccessibility: TextView
    private lateinit var btnAccessibility: Button
    private lateinit var btnAppInfo: Button
    private lateinit var rowOverlay: LinearLayout
    private lateinit var statusOverlay: TextView
    private lateinit var btnOverlay: Button
    private lateinit var rowNotification: LinearLayout
    private lateinit var statusNotification: TextView
    private lateinit var btnNotification: Button
    private lateinit var rowBattery: LinearLayout
    private lateinit var statusBattery: TextView
    private lateinit var btnBattery: Button
    private lateinit var rowApiKey: LinearLayout
    private lateinit var statusApiKey: TextView
    private lateinit var btnOpenSettingsFromSetup: Button
    private lateinit var privacyDisclosureBox: LinearLayout
    private lateinit var privacyDisclosureTitle: TextView
    private lateinit var checkboxConsent: CheckBox

    private lateinit var sessionStateBadge: TextView
    private lateinit var statusBanner: TextView
    private lateinit var sessionLogText: TextView
    private lateinit var doneSummaryBox: LinearLayout
    private lateinit var doneSummaryText: TextView
    private lateinit var btnStop: Button
    private lateinit var pauseGuideBox: LinearLayout
    private lateinit var pauseTitleText: TextView
    private lateinit var pauseExplanationText: TextView
    private lateinit var pauseRecoveryText: TextView
    private lateinit var endTitleText: TextView
    private lateinit var endExplanationText: TextView
    private lateinit var endRecoveryText: TextView
    private lateinit var btnToggleDiagDetail: Button
    private lateinit var diagDetailContainer: LinearLayout
    private lateinit var diagLastPauseText: TextView
    private lateinit var diagLastEndText: TextView

    private var pendingAttemptId: Long = -1L
    private var pendingBackgroundAttemptId: Long = -1L
    private var pendingCommand: String? = null
    private var pendingModel: String? = null
    private var pendingMaxSteps: Int = KeyStoreVault.DEFAULT_MAX_STEPS
    private var pendingVoiceMode: Boolean = false
    private var pendingVoiceStandby: Boolean = false
    private var pendingLiveMode: Boolean = false
    private var voiceController: VoiceController? = null
    private var suppressConsentListener: Boolean = false
    private var lastAppliedSnapshotVersion: Long = 0L

    private var previousRequiredReady: Boolean? = null
    private var manualSetupExpandedOverride: Boolean? = null
    private var setupExpanded: Boolean = true
    private var examplesExpanded: Boolean = false
    private var diagDetailExpanded: Boolean = false
    private var currentReadinessState: SetupReadinessState? = null
    private var currentSnapshot: SessionUiSnapshot = SessionUiSnapshot()

    private val updateExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AgentDroid-Updater").apply { isDaemon = true }
    }
    private var detectedUpdate: AvailableUpdate? = null
    private var updateDismissed: Boolean = false
    private var updateInProgress: Boolean = false
    private var pendingInstallAfterUnknownSources: Boolean = false
    private var updateCheckStarted: Boolean = false

    // Internal test hooks (null/false in production) for deterministic Robolectric state rendering.
    internal var readinessSourceOverride: (() -> SetupReadinessInput)? = null
    internal var diagnosticsOverride: Pair<String, String>? = null
    internal var sessionSnapshotOverride: SessionUiSnapshot? = null
    internal var pendingStartOverrideForTest: Boolean = false
    internal var serviceStarterOverride: ((Intent) -> Unit)? = null
    internal var screenCaptureLauncherOverride: ((Intent, Int) -> Unit)? = null
    internal var availableUpdateOverrideForTest: AvailableUpdate? = null
    internal var updateCheckDisabledForTest: Boolean = false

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
        maybeCheckForUpdates()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallResultIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        SessionService.uiSnapshotListener = { _ ->
            runOnUiThread {
                applySessionSnapshot(currentUiSnapshot())
            }
        }
        syncConsentCheckboxQuietly()
        reconcileLocalPendingAttempt()
        applySessionSnapshot(currentUiSnapshot())
        if (pendingInstallAfterUnknownSources && !updateInProgress && packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterUnknownSources = false
            detectedUpdate?.let { startInAppUpdate(it) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            syncConsentCheckboxQuietly()
            reconcileLocalPendingAttempt()
            applySessionSnapshot(currentUiSnapshot())
        }
    }

    override fun onPause() {
        SessionService.uiSnapshotListener = null
        voiceController?.cancelListening()
        super.onPause()
    }

    override fun onDestroy() {
        updateExecutor.shutdownNow()
        voiceController?.destroy()
        voiceController = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Persist ONLY non-secret UI draft, toggles, and active pending attempt token; never secrets or Done summary.
        outState.putString(KEY_DRAFT_COMMAND, inputCommand.text?.toString().orEmpty())
        outState.putBoolean(KEY_EXAMPLES_EXPANDED, examplesExpanded)
        outState.putBoolean(KEY_DIAG_DETAIL_EXPANDED, diagDetailExpanded)
        manualSetupExpandedOverride?.let {
            outState.putBoolean(KEY_SETUP_EXPANDED_OVERRIDE, it)
        }
        if (pendingAttemptId > 0L && SessionService.isPendingStartAttempt(pendingAttemptId)) {
            outState.putLong(KEY_PENDING_ATTEMPT_ID, pendingAttemptId)
            pendingCommand?.let { outState.putString(KEY_PENDING_COMMAND, it) }
            pendingModel?.let { outState.putString(KEY_PENDING_MODEL, it) }
            outState.putInt(KEY_PENDING_MAX_STEPS, pendingMaxSteps)
        }
        if (pendingBackgroundAttemptId > 0L &&
            (SessionService.isPendingStartAttempt(pendingBackgroundAttemptId) ||
                SessionService.lifecycle.isStartingAttempt(pendingBackgroundAttemptId))
        ) {
            outState.putLong(KEY_PENDING_BACKGROUND_ATTEMPT_ID, pendingBackgroundAttemptId)
        }
        super.onSaveInstanceState(outState)
    }

    private fun bindViews() {
        mainScrollView = findViewById(R.id.mainScrollView)
        mainContentRoot = findViewById(R.id.mainContentRoot)
        modeBadge = findViewById(R.id.modeBadge)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)

        updateBannerCard = findViewById(R.id.updateBannerCard)
        updateBannerTitle = findViewById(R.id.updateBannerTitle)
        updateBannerStatus = findViewById(R.id.updateBannerStatus)
        btnUpdateNow = findViewById(R.id.btnUpdateNow)
        btnUpdateFallbackBrowser = findViewById(R.id.btnUpdateFallbackBrowser)
        btnDismissUpdate = findViewById(R.id.btnDismissUpdate)

        commandCard = findViewById(R.id.commandCard)
        btnStartLive = findViewById(R.id.btnStartLive)
        inputCommand = findViewById(R.id.inputCommand)
        btnVoiceCommand = findViewById(R.id.btnVoiceCommand)
        voiceStatusText = findViewById(R.id.voiceStatusText)
        btnToggleExamples = findViewById(R.id.btnToggleExamples)
        examplesContainer = findViewById(R.id.examplesContainer)
        chipExample1 = findViewById(R.id.chipExample1)
        chipExample2 = findViewById(R.id.chipExample2)
        chipExample3 = findViewById(R.id.chipExample3)
        btnStart = findViewById(R.id.btnStart)
        startPermissionNotice = findViewById(R.id.startPermissionNotice)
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

        rowAccessibility = findViewById(R.id.rowAccessibility)
        statusAccessibility = findViewById(R.id.statusAccessibility)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnAppInfo = findViewById(R.id.btnAppInfo)
        rowOverlay = findViewById(R.id.rowOverlay)
        statusOverlay = findViewById(R.id.statusOverlay)
        btnOverlay = findViewById(R.id.btnOverlay)
        rowNotification = findViewById(R.id.rowNotification)
        statusNotification = findViewById(R.id.statusNotification)
        btnNotification = findViewById(R.id.btnNotification)
        rowBattery = findViewById(R.id.rowBattery)
        statusBattery = findViewById(R.id.statusBattery)
        btnBattery = findViewById(R.id.btnBattery)
        rowApiKey = findViewById(R.id.rowApiKey)
        statusApiKey = findViewById(R.id.statusApiKey)
        btnOpenSettingsFromSetup = findViewById(R.id.btnOpenSettingsFromSetup)
        privacyDisclosureBox = findViewById(R.id.privacyDisclosureBox)
        privacyDisclosureTitle = findViewById(R.id.privacyDisclosureTitle)
        checkboxConsent = findViewById(R.id.checkboxConsent)

        sessionStateBadge = findViewById(R.id.sessionStateBadge)
        statusBanner = findViewById(R.id.statusBanner)
        sessionLogText = findViewById(R.id.sessionLogText)
        doneSummaryBox = findViewById(R.id.doneSummaryBox)
        doneSummaryText = findViewById(R.id.doneSummaryText)
        btnStop = findViewById(R.id.btnStop)
        pauseGuideBox = findViewById(R.id.pauseGuideBox)
        pauseTitleText = findViewById(R.id.pauseTitleText)
        pauseExplanationText = findViewById(R.id.pauseExplanationText)
        pauseRecoveryText = findViewById(R.id.pauseRecoveryText)
        endTitleText = findViewById(R.id.endTitleText)
        endExplanationText = findViewById(R.id.endExplanationText)
        endRecoveryText = findViewById(R.id.endRecoveryText)
        btnToggleDiagDetail = findViewById(R.id.btnToggleDiagDetail)
        diagDetailContainer = findViewById(R.id.diagDetailContainer)
        diagLastPauseText = findViewById(R.id.diagLastPauseText)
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
            examplesExpanded = savedInstanceState.getBoolean(KEY_EXAMPLES_EXPANDED, false)
            diagDetailExpanded = savedInstanceState.getBoolean(KEY_DIAG_DETAIL_EXPANDED, false)
            val savedAttemptId = savedInstanceState.getLong(KEY_PENDING_ATTEMPT_ID, -1L)
            if (savedAttemptId > 0L && SessionService.isPendingStartAttempt(savedAttemptId)) {
                pendingAttemptId = savedAttemptId
                pendingCommand = savedInstanceState.getString(KEY_PENDING_COMMAND)
                pendingModel = savedInstanceState.getString(KEY_PENDING_MODEL)
                pendingMaxSteps = savedInstanceState.getInt(KEY_PENDING_MAX_STEPS, KeyStoreVault.DEFAULT_MAX_STEPS)
            } else {
                pendingAttemptId = -1L
                pendingCommand = null
                pendingModel = null
                pendingMaxSteps = KeyStoreVault.DEFAULT_MAX_STEPS
            }
            val savedBgAttemptId = savedInstanceState.getLong(KEY_PENDING_BACKGROUND_ATTEMPT_ID, -1L)
            pendingBackgroundAttemptId = if (savedBgAttemptId > 0L &&
                (SessionService.isPendingStartAttempt(savedBgAttemptId) ||
                    SessionService.lifecycle.isStartingAttempt(savedBgAttemptId))
            ) {
                savedBgAttemptId
            } else {
                -1L
            }
        }
        applyExamplesExpandedUi()
        applyDiagDetailExpandedUi()
        syncConsentCheckboxQuietly()
    }

    private fun syncConsentCheckboxQuietly() {
        suppressConsentListener = true
        checkboxConsent.isChecked = KeyStoreVault.isConsentGranted(this)
        suppressConsentListener = false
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
        btnStartLive.setOnClickListener { startLiveVoiceFromHero() }
        btnVoiceCommand.setOnClickListener { toggleVoiceInput() }
        btnDismissUpdate.setOnClickListener {
            updateDismissed = true
            updateBannerCard.visibility = View.GONE
        }
        btnUpdateNow.setOnClickListener {
            detectedUpdate?.let { startInAppUpdate(it) }
        }
        btnUpdateFallbackBrowser.setOnClickListener {
            val url = detectedUpdate?.releasePageUrl ?: AppUpdater.DEFAULT_RELEASE_PAGE_URL
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
            }
        }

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

        btnToggleExamples.setOnClickListener {
            examplesExpanded = !examplesExpanded
            applyExamplesExpandedUi()
        }

        btnToggleDiagDetail.setOnClickListener {
            diagDetailExpanded = !diagDetailExpanded
            applyDiagDetailExpandedUi()
        }

        btnToggleSetup.setOnClickListener {
            val nextExpanded = !setupExpanded
            manualSetupExpandedOverride = nextExpanded
            setupExpanded = nextExpanded
            applySetupExpandedUi()
        }

        checkboxConsent.setOnCheckedChangeListener { _, isChecked ->
            if (suppressConsentListener) return@setOnCheckedChangeListener
            KeyStoreVault.setConsentGranted(this, isChecked)
            if (!isChecked) {
                cancelLocalPendingStart()
                val res = SessionService.onConsentRevoked(this)
                if (res.cancelledPendingAttempt && res.endDiagToRecord == null) {
                    showPermissionNotice(getString(R.string.msg_consent_revoked))
                }
                if (sessionSnapshotOverride?.transientDoneSummary != null) {
                    sessionSnapshotOverride = sessionSnapshotOverride?.copy(transientDoneSummary = null)
                }
            }
            applySessionSnapshot(currentUiSnapshot())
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
                StartBlocker.ACCESSIBILITY, StartBlocker.ACCESSIBILITY_FLAGS -> {
                    scrollToSetupSection(rowAccessibility)
                    openAccessibilitySettings()
                }
                StartBlocker.OVERLAY -> {
                    scrollToSetupSection(rowOverlay)
                    openOverlaySettings()
                }
                StartBlocker.API_KEY, StartBlocker.INVALID_MAX_STEPS -> {
                    scrollToSetupSection(rowApiKey)
                    openSettings()
                }
                StartBlocker.CONSENT -> scrollToConsent()
                StartBlocker.EMPTY_COMMAND -> scrollToViewInScrollView(commandCard, inputCommand)
                StartBlocker.ALREADY_RUNNING -> requestStop()
                null -> Unit
            }
        }

        btnStart.setOnClickListener { beginStartFlow() }
        btnStop.setOnClickListener { requestStop() }
    }

    internal fun refreshAllUi() {
        applySessionSnapshot(currentUiSnapshot())
    }

    private fun currentUiSnapshot(): SessionUiSnapshot =
        sessionSnapshotOverride ?: SessionService.latestUiSnapshot()

    private fun reconcileLocalPendingAttempt() {
        if (pendingAttemptId > 0L && !SessionService.isPendingStartAttempt(pendingAttemptId)) {
            pendingAttemptId = -1L
            pendingCommand = null
            pendingModel = null
            pendingMaxSteps = KeyStoreVault.DEFAULT_MAX_STEPS
        }
    }

    private fun hasPendingStart(): Boolean =
        pendingStartOverrideForTest ||
            SessionService.hasPendingStartAttempt() ||
            (pendingAttemptId > 0L && SessionService.isPendingStartAttempt(pendingAttemptId))

    private fun cancelLocalPendingStart(): Boolean {
        val hadPending = pendingAttemptId > 0L || pendingBackgroundAttemptId > 0L ||
            pendingCommand != null || pendingStartOverrideForTest
        pendingAttemptId = -1L
        pendingBackgroundAttemptId = -1L
        pendingCommand = null
        pendingModel = null
        pendingMaxSteps = KeyStoreVault.DEFAULT_MAX_STEPS
        pendingVoiceMode = false
        pendingVoiceStandby = false
        pendingLiveMode = false
        pendingStartOverrideForTest = false
        return hadPending
    }

    private fun showPermissionNotice(message: String) {
        startPermissionNotice.text = message
        startPermissionNotice.visibility = View.VISIBLE
    }

    private fun clearPermissionNotice() {
        startPermissionNotice.text = ""
        startPermissionNotice.visibility = View.GONE
    }

    private fun applyExamplesExpandedUi() {
        examplesContainer.visibility = if (examplesExpanded) View.VISIBLE else View.GONE
        btnToggleExamples.text = getString(
            if (examplesExpanded) R.string.examples_collapse else R.string.examples_expand,
        )
    }

    private fun applyDiagDetailExpandedUi() {
        diagDetailContainer.visibility = if (diagDetailExpanded) View.VISIBLE else View.GONE
        btnToggleDiagDetail.text = getString(
            if (diagDetailExpanded) R.string.diag_detail_hide else R.string.diag_detail_show,
        )
    }

    private fun readCurrentReadinessInput(): SetupReadinessInput {
        val activeSession = currentSnapshot.isActiveSession ||
            SessionService.isActiveOrPending() ||
            hasPendingStart()
        readinessSourceOverride?.let {
            val raw = it()
            return raw.copy(isSessionRunning = raw.isSessionRunning || activeSession)
        }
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
            isSessionRunning = activeSession,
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

        setupCompactSummary.text = SetupSummaryFormatter.buildCompactSummary(input, state)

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
        btnStartLive.visibility = if (input.isOfflineVariant) View.GONE else View.VISIBLE
        btnStartLive.isEnabled = !input.isOfflineVariant && state.allRequiredReady && !input.isSessionRunning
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

        if (blocker == StartBlocker.EMPTY_COMMAND && !input.isOfflineVariant && state.allRequiredReady) {
            startReadinessBox.setBackgroundResource(R.drawable.bg_badge_ready)
            startReadinessHint.setTextColor(getColor(R.color.status_ready_text))
            startReadinessHint.text = getString(R.string.ready_to_start_live)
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
        val hasRealPause = !DiagnosticGuidance.isNoPausePlaceholder(pauseRaw)
        val pauseCorrelated = DiagnosticGuidance.isPauseCorrelatedWithEnd(pauseRaw, endRaw)
        pauseGuideBox.visibility = if ((hasRealPause && pauseCorrelated) || currentSnapshot.phase == SessionUiPhase.PAUSED) {
            View.VISIBLE
        } else {
            View.GONE
        }
        pauseTitleText.text = pauseEntry.title
        pauseExplanationText.text = pauseEntry.explanation
        pauseRecoveryText.text = getString(R.string.recovery_prefix, pauseEntry.recovery)
        diagLastPauseText.text = getString(R.string.diag_last_pause_format, pauseEntry.compactLine)

        val endEntry = DiagnosticGuidance.describeEnd(endRaw)
        endTitleText.text = endEntry.title
        endExplanationText.text = endEntry.explanation
        if (endEntry.recovery.isNotBlank()) {
            endRecoveryText.text = getString(R.string.recovery_prefix, endEntry.recovery)
            endRecoveryText.visibility = View.VISIBLE
        } else {
            endRecoveryText.text = ""
            endRecoveryText.visibility = View.GONE
        }
        diagLastEndText.text = getString(R.string.diag_last_end_format, endEntry.compactLine)
    }

    internal fun applySessionSnapshot(snapshot: SessionUiSnapshot) {
        if (snapshot.version > 0L && snapshot.version < lastAppliedSnapshotVersion) {
            return
        }
        if (snapshot.version > 0L) {
            lastAppliedSnapshotVersion = snapshot.version
        }
        currentSnapshot = snapshot
        reconcileLocalPendingAttempt()
        statusBanner.text = "${SessionFactory.MODE_LABEL} · ${formatUserFacingStatus(snapshot.statusText)}"
        sessionLogText.text = getString(R.string.emergency_stop_hint)
        when (snapshot.phase) {
            SessionUiPhase.IDLE -> {
                sessionStateBadge.text = getString(R.string.state_idle)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_info)
                sessionStateBadge.setTextColor(getColor(R.color.status_info_text))
            }
            SessionUiPhase.ACTIVE -> {
                sessionStateBadge.text = getString(R.string.state_active)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_ready)
                sessionStateBadge.setTextColor(getColor(R.color.status_ready_text))
            }
            SessionUiPhase.PAUSED -> {
                sessionStateBadge.text = getString(R.string.state_paused)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                sessionStateBadge.setTextColor(getColor(R.color.status_warn_text))
            }
            SessionUiPhase.WAITING_CONFIRM -> {
                sessionStateBadge.text = getString(R.string.state_waiting_confirm)
                sessionStateBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                sessionStateBadge.setTextColor(getColor(R.color.status_warn_text))
            }
        }

        val doneText = snapshot.transientDoneSummary?.trim().orEmpty()
        if (doneText.isNotEmpty()) {
            doneSummaryText.text = doneText
            doneSummaryBox.visibility = View.VISIBLE
        } else {
            doneSummaryText.text = ""
            doneSummaryBox.visibility = View.GONE
        }

        val stopEnabled = snapshot.isActiveSession || hasPendingStart()
        btnStop.isEnabled = stopEnabled
        btnStop.setTextColor(getColor(if (stopEnabled) R.color.text_on_accent else R.color.text_disabled))

        refreshReadiness()
        refreshDiagnostics()

        // Background MainActivity strictly once AFTER this attempt enters foreground ACTIVE state
        // so startService -> startForeground(MEDIA_PROJECTION) completes while MainActivity is TOP.
        if (pendingBackgroundAttemptId > 0L) {
            if (snapshot.phase == SessionUiPhase.ACTIVE &&
                snapshot.activeAttemptId == pendingBackgroundAttemptId
            ) {
                pendingBackgroundAttemptId = -1L
                moveTaskToBack(true)
            } else if (!SessionService.isPendingStartAttempt(pendingBackgroundAttemptId) &&
                !SessionService.lifecycle.isStartingAttempt(pendingBackgroundAttemptId)
            ) {
                pendingBackgroundAttemptId = -1L
            }
        }
    }

    internal fun computeOffsetTopWithin(container: ViewGroup, descendant: View): Int {
        var offset = 0
        var cur: View? = descendant
        while (cur != null && cur !== container) {
            offset += cur.top
            cur = cur.parent as? View
        }
        return if (cur === container) offset else 0
    }

    private fun scrollToViewInScrollView(target: View, focusTarget: View? = null) {
        val marginPx = (12f * resources.displayMetrics.density).toInt()
        mainScrollView.post {
            val y = (computeOffsetTopWithin(mainContentRoot, target) - marginPx).coerceAtLeast(0)
            mainScrollView.smoothScrollTo(0, y)
            if (focusTarget != null) {
                focusTarget.requestFocus()
                focusTarget.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
            }
        }
    }

    private fun scrollToSetupSection(section: View, focusTarget: View? = null) {
        manualSetupExpandedOverride = true
        setupExpanded = true
        applySetupExpandedUi()
        scrollToViewInScrollView(section, focusTarget)
    }

    private fun performActionForStep(step: SetupStep?) {
        when (step) {
            SetupStep.ACCESSIBILITY, SetupStep.ACCESSIBILITY_FLAGS -> {
                scrollToSetupSection(rowAccessibility)
                openAccessibilitySettings()
            }
            SetupStep.OVERLAY -> {
                scrollToSetupSection(rowOverlay)
                openOverlaySettings()
            }
            SetupStep.API_KEY -> {
                scrollToSetupSection(rowApiKey)
                openSettings()
            }
            SetupStep.CONSENT -> scrollToConsent()
            SetupStep.NOTIFICATION -> {
                scrollToSetupSection(rowNotification)
                requestNotificationPermissionIfNeeded()
            }
            SetupStep.BATTERY -> {
                scrollToSetupSection(rowBattery)
                requestBatteryExemption()
            }
            null -> Unit
        }
    }

    internal fun scrollToConsent() {
        scrollToSetupSection(privacyDisclosureBox, privacyDisclosureTitle)
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    internal fun maybeCheckForUpdates() {
        val override = availableUpdateOverrideForTest
        if (override != null) {
            showUpdateBanner(override)
            return
        }
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT ||
            readinessSourceOverride != null ||
            updateCheckDisabledForTest ||
            updateCheckStarted
        ) {
            return
        }
        updateCheckStarted = true
        val installedVersion = AppUpdater.readInstalledVersionName(this)
        updateExecutor.execute {
            val found = AppUpdater.checkLatestReleaseSync(installedVersion) ?: return@execute
            runOnUiThread {
                if (!isFinishing && !isDestroyed && !updateDismissed) {
                    showUpdateBanner(found)
                }
            }
        }
    }

    private fun showUpdateBanner(update: AvailableUpdate) {
        detectedUpdate = update
        updateDismissed = false
        updateBannerTitle.text = getString(R.string.update_banner_title, update.tagName)
        updateBannerStatus.text = getString(R.string.update_banner_subtitle)
        updateBannerStatus.setTextColor(getColor(R.color.text_secondary))
        btnUpdateNow.isEnabled = true
        btnUpdateFallbackBrowser.visibility = View.GONE
        updateBannerCard.visibility = View.VISIBLE
    }

    private fun startInAppUpdate(update: AvailableUpdate) {
        if (updateInProgress) return
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterUnknownSources = true
            updateBannerStatus.text = getString(R.string.update_need_install_perm)
            updateBannerStatus.setTextColor(getColor(R.color.status_warn_text))
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    ),
                )
            } catch (_: Exception) {
                btnUpdateFallbackBrowser.visibility = View.VISIBLE
            }
            return
        }

        updateInProgress = true
        btnUpdateNow.isEnabled = false
        btnUpdateFallbackBrowser.visibility = View.GONE
        updateBannerStatus.text = getString(R.string.update_downloading, update.tagName, 0)
        updateBannerStatus.setTextColor(getColor(R.color.text_secondary))

        updateExecutor.execute {
            AppUpdater.downloadAndCommitInstall(applicationContext, update) { state ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (state) {
                        is UpdateInstallState.Downloading -> {
                            updateBannerStatus.text = getString(R.string.update_downloading, update.tagName, state.percent)
                            updateBannerStatus.setTextColor(getColor(R.color.text_secondary))
                        }
                        is UpdateInstallState.Verifying -> {
                            updateBannerStatus.text = getString(R.string.update_verifying, update.tagName)
                            updateBannerStatus.setTextColor(getColor(R.color.text_secondary))
                        }
                        is UpdateInstallState.Installing -> {
                            updateBannerStatus.text = getString(R.string.update_installing)
                            updateBannerStatus.setTextColor(getColor(R.color.status_ready_text))
                        }
                        is UpdateInstallState.NeedsUnknownSourcesPermission -> {
                            updateInProgress = false
                            pendingInstallAfterUnknownSources = true
                            btnUpdateNow.isEnabled = true
                            updateBannerStatus.text = getString(R.string.update_need_install_perm)
                            updateBannerStatus.setTextColor(getColor(R.color.status_warn_text))
                        }
                        is UpdateInstallState.Failed -> {
                            updateInProgress = false
                            btnUpdateNow.isEnabled = true
                            updateBannerStatus.text = state.message
                            updateBannerStatus.setTextColor(getColor(R.color.status_danger_text))
                            btnUpdateFallbackBrowser.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }
    }

    private fun handleInstallResultIntent(intent: Intent?) {
        if (intent?.action != AppUpdater.ACTION_INSTALL_UPDATE_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    try {
                        startActivity(confirmIntent)
                    } catch (_: Exception) {
                        updateInProgress = false
                        btnUpdateNow.isEnabled = true
                        updateBannerStatus.text = getString(R.string.update_failed_generic)
                        updateBannerStatus.setTextColor(getColor(R.color.status_danger_text))
                        btnUpdateFallbackBrowser.visibility = View.VISIBLE
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                updateInProgress = false
                updateBannerCard.visibility = View.GONE
                Toast.makeText(this, getString(R.string.update_success_toast), Toast.LENGTH_LONG).show()
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                updateInProgress = false
                btnUpdateNow.isEnabled = true
                updateBannerStatus.text = getString(R.string.update_aborted)
                updateBannerStatus.setTextColor(getColor(R.color.status_warn_text))
                updateBannerCard.visibility = View.VISIBLE
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            -> {
                updateInProgress = false
                btnUpdateNow.isEnabled = true
                updateBannerStatus.text = getString(R.string.update_install_conflict)
                updateBannerStatus.setTextColor(getColor(R.color.status_danger_text))
                btnUpdateFallbackBrowser.visibility = View.VISIBLE
                updateBannerCard.visibility = View.VISIBLE
            }
            else -> {
                updateInProgress = false
                btnUpdateNow.isEnabled = true
                updateBannerStatus.text = getString(R.string.update_failed_generic)
                updateBannerStatus.setTextColor(getColor(R.color.status_danger_text))
                btnUpdateFallbackBrowser.visibility = View.VISIBLE
                updateBannerCard.visibility = View.VISIBLE
            }
        }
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
        } else if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                toggleVoiceInput()
            } else {
                showVoiceStatus(getString(R.string.voice_permission_needed), isError = true)
            }
        }
    }

    private fun toggleVoiceInput() {
        val vc = voiceController
        if (vc != null && vc.isListening) {
            vc.stopListening()
            return
        }
        if (!VoiceController.hasRecordAudioPermission(this)) {
            showVoiceStatus(getString(R.string.voice_permission_needed), isError = false)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        if (!VoiceController.isSpeechRecognitionAvailable(this)) {
            showVoiceStatus(getString(R.string.voice_unavailable), isError = true)
            return
        }
        if (SessionService.isRunning()) {
            moveTaskToBack(true)
            return
        }
        if (inputCommand.text.isNullOrBlank()) {
            beginStartFlow(voiceMode = true, voiceStandby = true, liveMode = true)
            return
        }
        startVoiceListening()
    }

    private fun startLiveVoiceFromHero() {
        if (!VoiceController.hasRecordAudioPermission(this)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            showVoiceStatus(getString(R.string.voice_permission_needed), isError = true)
            return
        }
        if (SessionService.isRunning()) {
            moveTaskToBack(true)
            return
        }
        beginStartFlow(voiceMode = true, voiceStandby = true, liveMode = true)
    }

    private fun startVoiceListening() {
        val vc = voiceController ?: VoiceController(this).also { voiceController = it }
        showVoiceStatus(getString(R.string.voice_listening), isError = false)
        vc.startListening(
            onStateChanged = { listening ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnVoiceCommand.setBackgroundResource(
                        if (listening) R.drawable.bg_btn_danger else R.drawable.bg_btn_secondary,
                    )
                }
            },
            onPartialText = { partial ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    inputCommand.setText(partial)
                    inputCommand.setSelection(partial.length)
                }
            },
            onFinalText = { finalText ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnVoiceCommand.setBackgroundResource(R.drawable.bg_btn_secondary)
                    if (VoiceCommandParser.isStopCommand(finalText)) {
                        voiceStatusText.visibility = View.GONE
                        requestStop()
                        return@runOnUiThread
                    }
                    inputCommand.setText(finalText)
                    inputCommand.setSelection(finalText.length)
                    voiceStatusText.visibility = View.GONE
                    refreshReadiness()
                    if (currentReadinessState?.startBlocker == null) {
                        beginStartFlow(voiceMode = true)
                    }
                }
            },
            onError = { msg ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnVoiceCommand.setBackgroundResource(R.drawable.bg_btn_secondary)
                    showVoiceStatus(msg, isError = true)
                }
            },
        )
    }

    private fun showVoiceStatus(message: String, isError: Boolean) {
        voiceStatusText.text = message
        voiceStatusText.setTextColor(
            getColor(if (isError) R.color.status_warn_text else R.color.status_info_text),
        )
        voiceStatusText.visibility = View.VISIBLE
    }

    internal fun requestStop() {
        val hadLocalPending = cancelLocalPendingStart()
        val activeOrStarting = SessionService.lifecycle.isActiveOrStarting()
        if (activeOrStarting) {
            SessionService.requestEmergencyStop(
                LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_APP),
            )
            sessionLogText.text = getString(R.string.msg_session_stopped_req)
        } else {
            val cancelledStorePending = SessionService.cancelPendingStartAttempt(null)
            if (cancelledStorePending || hadLocalPending) {
                showPermissionNotice(getString(R.string.msg_pending_start_cancelled))
            }
        }
        applySessionSnapshot(currentUiSnapshot())
    }

    private fun beginStartFlow(voiceMode: Boolean = false, voiceStandby: Boolean = false, liveMode: Boolean = false) {
        refreshReadiness()
        val state = currentReadinessState ?: return
        val allowEmpty = (voiceStandby || liveMode) && state.startBlocker == StartBlocker.EMPTY_COMMAND
        if (state.startBlocker != null && !allowEmpty) {
            when (state.startBlocker) {
                StartBlocker.ACCESSIBILITY, StartBlocker.ACCESSIBILITY_FLAGS -> {
                    scrollToSetupSection(rowAccessibility)
                    openAccessibilitySettings()
                }
                StartBlocker.OVERLAY -> {
                    scrollToSetupSection(rowOverlay)
                    openOverlaySettings()
                }
                StartBlocker.API_KEY, StartBlocker.INVALID_MAX_STEPS -> {
                    scrollToSetupSection(rowApiKey)
                    openSettings()
                }
                StartBlocker.CONSENT -> scrollToConsent()
                StartBlocker.EMPTY_COMMAND -> scrollToViewInScrollView(commandCard, inputCommand)
                StartBlocker.ALREADY_RUNNING -> Unit
            }
            return
        }

        val command = inputCommand.text?.toString()?.trim().orEmpty()
        val model = KeyStoreVault.loadModel(this).trim().ifEmpty { KeyStoreVault.DEFAULT_MODEL }
        val maxSteps = KeyStoreVault.loadMaxSteps(this)

        val attemptId = SessionService.reserveStartAttempt()
        if (attemptId == null) {
            applySessionSnapshot(currentUiSnapshot())
            return
        }

        clearPermissionNotice()
        if (sessionSnapshotOverride?.transientDoneSummary != null) {
            sessionSnapshotOverride = sessionSnapshotOverride?.copy(transientDoneSummary = null)
        }
        KeyStoreVault.setConsentGranted(this, true)
        pendingAttemptId = attemptId
        pendingCommand = command
        pendingModel = model
        pendingMaxSteps = maxSteps
        pendingVoiceMode = voiceMode
        pendingVoiceStandby = voiceStandby
        pendingLiveMode = liveMode
        applySessionSnapshot(currentUiSnapshot())

        // Android 14+: request full default-display capture (avoid single-app partial share).
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        try {
            val launcher = screenCaptureLauncherOverride
            if (launcher != null) {
                launcher(captureIntent, REQ_MEDIA_PROJECTION)
            } else {
                @Suppress("DEPRECATION")
                startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION)
            }
        } catch (_: Exception) {
            SessionService.cancelPendingStartAttempt(attemptId)
            cancelLocalPendingStart()
            showPermissionNotice(getString(R.string.msg_start_dispatch_failed))
            applySessionSnapshot(currentUiSnapshot())
        }
    }

    @Deprecated("Using standard platform Activity result without AndroidX.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            val attemptId = pendingAttemptId
            val command = pendingCommand
            val model = pendingModel
            val maxSteps = pendingMaxSteps
            val voiceMode = pendingVoiceMode
            val voiceStandby = pendingVoiceStandby
            val liveMode = pendingLiveMode
            pendingCommand = null
            pendingModel = null
            pendingMaxSteps = KeyStoreVault.DEFAULT_MAX_STEPS
            pendingVoiceMode = false
            pendingVoiceStandby = false
            pendingLiveMode = false
            if (resultCode != RESULT_OK || data == null || (!voiceStandby && !liveMode && command.isNullOrEmpty()) || attemptId <= 0L) {
                if (attemptId > 0L) {
                    SessionService.cancelPendingStartAttempt(attemptId)
                }
                pendingAttemptId = -1L
                pendingBackgroundAttemptId = -1L
                showPermissionNotice(getString(R.string.msg_capture_cancelled))
                applySessionSnapshot(currentUiSnapshot())
                return
            }
            val consentNow = KeyStoreVault.isConsentGranted(this)
            if (!SessionService.markStartDispatched(attemptId, consentGrantedNow = consentNow)) {
                pendingAttemptId = -1L
                pendingBackgroundAttemptId = -1L
                showPermissionNotice(
                    getString(if (!consentNow) R.string.msg_consent_revoked else R.string.msg_pending_start_cancelled),
                )
                applySessionSnapshot(currentUiSnapshot())
                return
            }
            clearPermissionNotice()
            val svcIntent = Intent(this, SessionService::class.java).apply {
                action = SessionService.ACTION_START
                putExtra(SessionService.EXTRA_START_ATTEMPT_ID, attemptId)
                putExtra(SessionService.EXTRA_RESULT_CODE, resultCode)
                putExtra(SessionService.EXTRA_PROJECTION_DATA, data)
                putExtra(SessionService.EXTRA_COMMAND, command.orEmpty())
                putExtra(SessionService.EXTRA_MODEL, model)
                putExtra(SessionService.EXTRA_MAX_STEPS, maxSteps)
                putExtra(SessionService.EXTRA_VOICE_MODE, voiceMode)
                putExtra(SessionService.EXTRA_VOICE_STANDBY, voiceStandby)
                putExtra(SessionService.EXTRA_LIVE_MODE, liveMode)
            }
            pendingBackgroundAttemptId = attemptId
            try {
                val starter = serviceStarterOverride
                if (starter != null) {
                    starter(svcIntent)
                } else {
                    // Legal on API 29–35 while MainActivity is foreground (PROCESS_STATE_TOP):
                    // avoids fgRequired crash on rejected/cancelled/early-failed starts while still
                    // letting SessionService promote to FGS (MEDIA_PROJECTION) before projection.
                    startService(svcIntent)
                }
            } catch (_: Exception) {
                SessionService.cancelPendingStartAttempt(attemptId)
                pendingAttemptId = -1L
                pendingBackgroundAttemptId = -1L
                showPermissionNotice(getString(R.string.msg_start_dispatch_failed))
                applySessionSnapshot(currentUiSnapshot())
                return
            }
            // Keep pendingAttemptId reserved in SessionLifecycleStore until SessionService claims it,
            // and keep MainActivity foreground until ACTIVE(activeAttemptId) confirms FGS promotion.
            applySessionSnapshot(currentUiSnapshot())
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
        private const val REQ_RECORD_AUDIO = 1003
        internal const val KEY_DRAFT_COMMAND = "draft_command_non_secret"
        internal const val KEY_SETUP_EXPANDED_OVERRIDE = "setup_expanded_override"
        internal const val KEY_EXAMPLES_EXPANDED = "examples_expanded"
        internal const val KEY_DIAG_DETAIL_EXPANDED = "diag_detail_expanded"
        internal const val KEY_PENDING_ATTEMPT_ID = "pending_start_attempt_id"
        internal const val KEY_PENDING_BACKGROUND_ATTEMPT_ID = "pending_background_attempt_id"
        internal const val KEY_PENDING_COMMAND = "pending_start_command_non_secret"
        internal const val KEY_PENDING_MODEL = "pending_start_model_non_secret"
        internal const val KEY_PENDING_MAX_STEPS = "pending_start_max_steps"
    }
}
