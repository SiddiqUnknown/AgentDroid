package dev.agentdroid

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import dev.agentdroid.uniffi.ApiTestResult
import dev.agentdroid.uniffi.defaultGeminiModel
import dev.agentdroid.uniffi.testGeminiApiKey
import java.util.concurrent.Executors

/**
 * Dedicated settings screen for masked Gemini API key storage (Keystore AES-256-GCM),
 * model selection, explicit API key testing, and hard max_steps configuration (1..100).
 * Always protected with FLAG_SECURE and never persists API key input in savedInstanceState.
 */
class SettingsActivity : Activity() {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    internal var vaultHasApiKeyOverride: (() -> Boolean)? = null
    internal var vaultLoadApiKeyOverride: (() -> String?)? = null
    internal var apiKeyTesterOverride: ((String, String, ULong) -> ApiTestResult)? = null
    internal var asyncRunnerOverride: ((() -> Unit) -> Unit)? = null

    private lateinit var settingsScrollView: ScrollView
    private lateinit var btnBackSettings: ImageButton
    private lateinit var statusApiKey: TextView
    private lateinit var offlineSettingsNotice: TextView
    private lateinit var inputApiKey: EditText
    private lateinit var btnSaveKey: Button
    private lateinit var btnTestKey: Button
    private lateinit var btnClearKey: Button
    private lateinit var apiTestOutput: TextView

    private lateinit var inputModel: EditText
    private lateinit var chipModelDefault: Button
    private lateinit var errorModel: TextView
    private lateinit var inputMaxSteps: EditText
    private lateinit var chipSteps10: Button
    private lateinit var chipSteps20: Button
    private lateinit var chipSteps40: Button
    private lateinit var errorMaxSteps: TextView
    private lateinit var checkboxVoiceTts: CheckBox
    private lateinit var btnSaveSettings: Button
    private lateinit var settingsSavedFeedback: TextView
    private lateinit var btnToggleAdvancedSettings: Button
    private lateinit var advancedSettingsContainer: LinearLayout
    private lateinit var radioGroupLiveModel: RadioGroup
    private lateinit var radioLiveModel1: RadioButton
    private lateinit var radioLiveModel4: RadioButton
    private lateinit var radioGroupLiveThinking: RadioGroup
    private lateinit var radioThinkingMinimal: RadioButton
    private lateinit var radioThinkingLow: RadioButton
    private lateinit var radioThinkingMedium: RadioButton
    private lateinit var checkboxLiveLearning: CheckBox
    private lateinit var checkboxLiveGameMode: CheckBox
    private lateinit var memorySummaryText: TextView
    private lateinit var btnClearMemory: Button

    private lateinit var settingsUpdateCard: LinearLayout
    private lateinit var settingsVersionText: TextView
    private lateinit var btnCheckUpdate: Button
    private lateinit var settingsUpdateStatus: TextView
    private lateinit var btnSettingsUpdateNow: Button
    private var foundUpdate: AvailableUpdate? = null
    private var pendingInstallAfterPerm: Boolean = false
    private var updateDownloading: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Protect masked API key viewing/entry from screenshots and screen capture.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_settings)

        bindViews()
        applySystemInsets(settingsScrollView)
        loadInitialValues()
        wireControls()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Never persist API key text in Android savedInstanceState bundles.
        inputApiKey.setText("")
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        refreshMemorySummary()
        if (pendingInstallAfterPerm && !updateDownloading && packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPerm = false
            foundUpdate?.let { startSettingsInAppUpdate(it) }
        }
    }

    override fun onDestroy() {
        inputApiKey.setText("")
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews() {
        settingsScrollView = findViewById(R.id.settingsScrollView)
        btnBackSettings = findViewById(R.id.btnBackSettings)
        statusApiKey = findViewById(R.id.statusApiKey)
        offlineSettingsNotice = findViewById(R.id.offlineSettingsNotice)
        inputApiKey = findViewById(R.id.inputApiKey)
        btnSaveKey = findViewById(R.id.btnSaveKey)
        btnTestKey = findViewById(R.id.btnTestKey)
        btnClearKey = findViewById(R.id.btnClearKey)
        apiTestOutput = findViewById(R.id.apiTestOutput)

        inputModel = findViewById(R.id.inputModel)
        chipModelDefault = findViewById(R.id.chipModelDefault)
        errorModel = findViewById(R.id.errorModel)
        inputMaxSteps = findViewById(R.id.inputMaxSteps)
        chipSteps10 = findViewById(R.id.chipSteps10)
        chipSteps20 = findViewById(R.id.chipSteps20)
        chipSteps40 = findViewById(R.id.chipSteps40)
        errorMaxSteps = findViewById(R.id.errorMaxSteps)
        checkboxVoiceTts = findViewById(R.id.checkboxVoiceTts)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)
        settingsSavedFeedback = findViewById(R.id.settingsSavedFeedback)
        btnToggleAdvancedSettings = findViewById(R.id.btnToggleAdvancedSettings)
        advancedSettingsContainer = findViewById(R.id.advancedSettingsContainer)
        radioGroupLiveModel = findViewById(R.id.radioGroupLiveModel)
        radioLiveModel1 = findViewById(R.id.radioLiveModel1)
        radioLiveModel4 = findViewById(R.id.radioLiveModel4)
        radioGroupLiveThinking = findViewById(R.id.radioGroupLiveThinking)
        radioThinkingMinimal = findViewById(R.id.radioThinkingMinimal)
        radioThinkingLow = findViewById(R.id.radioThinkingLow)
        radioThinkingMedium = findViewById(R.id.radioThinkingMedium)
        checkboxLiveLearning = findViewById(R.id.checkboxLiveLearning)
        checkboxLiveGameMode = findViewById(R.id.checkboxLiveGameMode)
        memorySummaryText = findViewById(R.id.memorySummaryText)
        btnClearMemory = findViewById(R.id.btnClearMemory)
        settingsUpdateCard = findViewById(R.id.settingsUpdateCard)
        settingsVersionText = findViewById(R.id.settingsVersionText)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        settingsUpdateStatus = findViewById(R.id.settingsUpdateStatus)
        btnSettingsUpdateNow = findViewById(R.id.btnSettingsUpdateNow)
    }

    private fun loadInitialValues() {
        val fallbackModel = try {
            defaultGeminiModel()
        } catch (_: Throwable) {
            KeyStoreVault.DEFAULT_MODEL
        }
        val savedModel = KeyStoreVault.loadModel(this).ifBlank { fallbackModel }
        val savedMaxSteps = KeyStoreVault.loadMaxSteps(this)
        inputModel.setText(savedModel)
        inputMaxSteps.setText(savedMaxSteps.toString())
        checkboxVoiceTts.isChecked = KeyStoreVault.isVoiceTtsEnabled(this)
        when (KeyStoreVault.loadLiveModel(this)) {
            KeyStoreVault.ALT_LIVE_MODEL -> radioLiveModel4.isChecked = true
            else -> radioLiveModel1.isChecked = true
        }
        when (KeyStoreVault.loadLiveThinkingLevel(this)) {
            KeyStoreVault.THINKING_MINIMAL -> radioThinkingMinimal.isChecked = true
            KeyStoreVault.THINKING_MEDIUM -> radioThinkingMedium.isChecked = true
            else -> radioThinkingLow.isChecked = true
        }
        checkboxLiveLearning.isChecked = KeyStoreVault.isLiveLearningEnabled(this)
        checkboxLiveGameMode.isChecked = KeyStoreVault.isLiveGameModeEnabled(this)
        refreshMemorySummary()
        refreshKeyStatus(savedModel, savedMaxSteps)

        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            offlineSettingsNotice.visibility = View.VISIBLE
            inputApiKey.isEnabled = false
            btnSaveKey.isEnabled = false
            btnTestKey.isEnabled = false
            btnClearKey.isEnabled = false
            settingsUpdateCard.visibility = View.GONE
        } else {
            val installedVer = AppUpdater.readInstalledVersionName(this)
            settingsVersionText.text = getString(R.string.settings_version_label, installedVer)
        }
    }

    private fun wireControls() {
        btnBackSettings.setOnClickListener { finish() }

        btnSaveKey.setOnClickListener {
            val raw = inputApiKey.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                apiTestOutput.text = getString(R.string.msg_key_empty)
                apiTestOutput.setTextColor(getColor(R.color.status_warn_text))
                return@setOnClickListener
            }
            try {
                KeyStoreVault.saveApiKey(this, raw)
                val savedModel = KeyStoreVault.loadModel(this)
                inputApiKey.setText("")
                refreshKeyStatus(savedModel, KeyStoreVault.loadMaxSteps(this))
                apiTestOutput.text = getString(R.string.msg_key_saved)
                apiTestOutput.setTextColor(getColor(R.color.status_ready_text))
            } catch (_: Exception) {
                apiTestOutput.text = getString(R.string.msg_key_save_failed)
                apiTestOutput.setTextColor(getColor(R.color.status_danger_text))
            }
        }

        btnClearKey.setOnClickListener {
            KeyStoreVault.clearApiKey(this)
            inputApiKey.setText("")
            refreshKeyStatus(KeyStoreVault.loadModel(this), KeyStoreVault.loadMaxSteps(this))
            apiTestOutput.text = getString(R.string.msg_key_cleared)
            apiTestOutput.setTextColor(getColor(R.color.text_secondary))
        }

        btnTestKey.setOnClickListener {
            runExplicitApiKeyTest()
        }

        chipModelDefault.setOnClickListener {
            inputModel.setText(KeyStoreVault.DEFAULT_MODEL)
            errorModel.visibility = View.GONE
        }

        chipSteps10.setOnClickListener {
            inputMaxSteps.setText("10")
            errorMaxSteps.visibility = View.GONE
        }
        chipSteps20.setOnClickListener {
            inputMaxSteps.setText("20")
            errorMaxSteps.visibility = View.GONE
        }
        chipSteps40.setOnClickListener {
            inputMaxSteps.setText("40")
            errorMaxSteps.visibility = View.GONE
        }

        checkboxVoiceTts.setOnCheckedChangeListener { _, isChecked ->
            KeyStoreVault.saveVoiceTtsEnabled(this, isChecked)
        }

        btnToggleAdvancedSettings.setOnClickListener {
            val expand = advancedSettingsContainer.visibility != View.VISIBLE
            advancedSettingsContainer.visibility = if (expand) View.VISIBLE else View.GONE
            btnToggleAdvancedSettings.text = getString(
                if (expand) R.string.settings_advanced_collapse else R.string.settings_advanced_expand,
            )
        }

        radioGroupLiveModel.setOnCheckedChangeListener { _, checkedId ->
            val selected = if (checkedId == R.id.radioLiveModel4) {
                KeyStoreVault.ALT_LIVE_MODEL
            } else {
                KeyStoreVault.DEFAULT_LIVE_MODEL
            }
            KeyStoreVault.saveLiveModel(this, selected)
        }

        radioGroupLiveThinking.setOnCheckedChangeListener { _, checkedId ->
            val level = when (checkedId) {
                R.id.radioThinkingMinimal -> KeyStoreVault.THINKING_MINIMAL
                R.id.radioThinkingMedium -> KeyStoreVault.THINKING_MEDIUM
                else -> KeyStoreVault.THINKING_LOW
            }
            KeyStoreVault.saveLiveThinkingLevel(this, level)
        }

        checkboxLiveLearning.setOnCheckedChangeListener { _, isChecked ->
            KeyStoreVault.saveLiveLearningEnabled(this, isChecked)
        }

        checkboxLiveGameMode.setOnCheckedChangeListener { _, isChecked ->
            KeyStoreVault.saveLiveGameModeEnabled(this, isChecked)
        }

        btnClearMemory.setOnClickListener {
            AgentMemoryStore.forContext(this).clearAll()
            refreshMemorySummary()
            memorySummaryText.text = getString(R.string.msg_memory_cleared)
        }

        btnSaveSettings.setOnClickListener {
            saveModelAndMaxSteps()
        }

        btnCheckUpdate.setOnClickListener {
            checkForUpdateManually()
        }

        btnSettingsUpdateNow.setOnClickListener {
            foundUpdate?.let { startSettingsInAppUpdate(it) }
        }
    }

    private fun checkForUpdateManually() {
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT || updateDownloading) return
        val installedVer = AppUpdater.readInstalledVersionName(this)
        btnCheckUpdate.isEnabled = false
        btnSettingsUpdateNow.visibility = View.GONE
        settingsUpdateStatus.text = getString(R.string.update_checking)
        settingsUpdateStatus.setTextColor(getColor(R.color.text_secondary))
        ioExecutor.execute {
            val found = AppUpdater.checkLatestReleaseSync(installedVer)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnCheckUpdate.isEnabled = true
                if (found != null) {
                    foundUpdate = found
                    settingsUpdateStatus.text = getString(R.string.update_banner_title, found.tagName)
                    settingsUpdateStatus.setTextColor(getColor(R.color.status_ready_text))
                    btnSettingsUpdateNow.visibility = View.VISIBLE
                } else {
                    foundUpdate = null
                    settingsUpdateStatus.text = getString(R.string.update_up_to_date, installedVer)
                    settingsUpdateStatus.setTextColor(getColor(R.color.text_secondary))
                }
            }
        }
    }

    private fun startSettingsInAppUpdate(update: AvailableUpdate) {
        if (updateDownloading) return
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPerm = true
            settingsUpdateStatus.text = getString(R.string.update_need_install_perm)
            settingsUpdateStatus.setTextColor(getColor(R.color.status_warn_text))
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    ),
                )
            } catch (_: Exception) {
            }
            return
        }
        updateDownloading = true
        btnCheckUpdate.isEnabled = false
        btnSettingsUpdateNow.isEnabled = false
        settingsUpdateStatus.text = getString(R.string.update_downloading, update.tagName, 0)
        settingsUpdateStatus.setTextColor(getColor(R.color.text_secondary))
        ioExecutor.execute {
            AppUpdater.downloadAndCommitInstall(applicationContext, update) { state ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (state) {
                        is UpdateInstallState.Downloading -> {
                            settingsUpdateStatus.text = getString(R.string.update_downloading, update.tagName, state.percent)
                            settingsUpdateStatus.setTextColor(getColor(R.color.text_secondary))
                        }
                        is UpdateInstallState.Verifying -> {
                            settingsUpdateStatus.text = getString(R.string.update_verifying, update.tagName)
                            settingsUpdateStatus.setTextColor(getColor(R.color.text_secondary))
                        }
                        is UpdateInstallState.Installing -> {
                            updateDownloading = false
                            btnCheckUpdate.isEnabled = true
                            btnSettingsUpdateNow.isEnabled = true
                            settingsUpdateStatus.text = getString(R.string.update_installing)
                            settingsUpdateStatus.setTextColor(getColor(R.color.status_ready_text))
                        }
                        is UpdateInstallState.NeedsUnknownSourcesPermission -> {
                            updateDownloading = false
                            pendingInstallAfterPerm = true
                            btnCheckUpdate.isEnabled = true
                            btnSettingsUpdateNow.isEnabled = true
                            settingsUpdateStatus.text = getString(R.string.update_need_install_perm)
                            settingsUpdateStatus.setTextColor(getColor(R.color.status_warn_text))
                        }
                        is UpdateInstallState.Failed -> {
                            updateDownloading = false
                            btnCheckUpdate.isEnabled = true
                            btnSettingsUpdateNow.isEnabled = true
                            settingsUpdateStatus.text = state.message
                            settingsUpdateStatus.setTextColor(getColor(R.color.status_danger_text))
                        }
                    }
                }
            }
        }
    }

    internal fun saveModelAndMaxSteps(): Boolean {
        val model = inputModel.text?.toString()?.trim().orEmpty()
        val rawMaxSteps = inputMaxSteps.text?.toString()?.trim().orEmpty()
        val parsedSteps = rawMaxSteps.toIntOrNull()

        var valid = true
        if (model.isEmpty()) {
            errorModel.text = getString(R.string.error_model_empty)
            errorModel.visibility = View.VISIBLE
            valid = false
        } else {
            errorModel.visibility = View.GONE
        }

        if (parsedSteps == null ||
            parsedSteps < KeyStoreVault.MIN_MAX_STEPS ||
            parsedSteps > KeyStoreVault.MAX_MAX_STEPS
        ) {
            errorMaxSteps.text = getString(R.string.error_max_steps_range)
            errorMaxSteps.visibility = View.VISIBLE
            valid = false
        } else {
            errorMaxSteps.visibility = View.GONE
        }

        if (!valid || parsedSteps == null) {
            advancedSettingsContainer.visibility = View.VISIBLE
            btnToggleAdvancedSettings.text = getString(R.string.settings_advanced_collapse)
            settingsSavedFeedback.visibility = View.GONE
            return false
        }

        KeyStoreVault.saveModel(this, model)
        KeyStoreVault.saveMaxSteps(this, parsedSteps)
        refreshKeyStatus(model, parsedSteps)
        settingsSavedFeedback.text = getString(R.string.msg_settings_saved, model, parsedSteps)
        settingsSavedFeedback.visibility = View.VISIBLE
        return true
    }

    internal fun readKeyTestModelInMemory(): String =
        inputModel.text?.toString()?.trim().orEmpty().ifEmpty { KeyStoreVault.loadModel(this) }

    private fun renderKeyTestResult(outcome: ApiKeyTestOutcome, validatedModel: String? = null) {
        apiTestOutput.text = ApiKeyTestDiagnostics.formatForUi(this, outcome, validatedModel)
        val colorRes = when {
            outcome.code.isSuccess -> R.color.status_ready_text
            outcome.code.isWarning -> R.color.status_warn_text
            else -> R.color.status_danger_text
        }
        apiTestOutput.setTextColor(getColor(colorRes))
    }

    private fun runExplicitApiKeyTest() {
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            return
        }
        val model = readKeyTestModelInMemory()
        val typed = inputApiKey.text?.toString()?.trim().orEmpty()
        val keyToTest = if (typed.isNotEmpty()) {
            typed
        } else {
            val hasSaved = vaultHasApiKeyOverride?.invoke() ?: KeyStoreVault.hasApiKey(this)
            if (!hasSaved) {
                renderKeyTestResult(ApiKeyTestOutcome(ApiKeyTestCode.LOCAL_KEY_MISSING))
                return
            }
            val stored = (vaultLoadApiKeyOverride?.invoke() ?: KeyStoreVault.loadApiKey(this))
                ?.trim()
                .orEmpty()
            if (stored.isEmpty()) {
                renderKeyTestResult(ApiKeyTestOutcome(ApiKeyTestCode.LOCAL_VAULT_UNAVAILABLE))
                return
            }
            stored
        }

        if (!ApiKeyTestDiagnostics.isValidModelId(model)) {
            renderKeyTestResult(ApiKeyTestOutcome(ApiKeyTestCode.INVALID_MODEL_ID))
            return
        }

        btnTestKey.isEnabled = false
        apiTestOutput.text = getString(R.string.msg_key_testing, model)
        apiTestOutput.setTextColor(getColor(R.color.text_secondary))
        val task = {
            val outcome = try {
                val res = apiKeyTesterOverride?.invoke(keyToTest, model, 12_000uL)
                    ?: testGeminiApiKey(keyToTest, model, 12_000uL)
                ApiKeyTestDiagnostics.parseResult(res)
            } catch (t: Throwable) {
                ApiKeyTestOutcome(ApiKeyTestDiagnostics.fromThrowable(t))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnTestKey.isEnabled = true
                renderKeyTestResult(outcome, model)
            }
        }
        val runner = asyncRunnerOverride
        if (runner != null) {
            runner(task)
        } else {
            ioExecutor.execute(task)
        }
    }

    private fun refreshMemorySummary() {
        val store = AgentMemoryStore.forContext(this)
        val snap = store.loadSnapshot()
        memorySummaryText.text = store.formatSummaryForSettings()
        btnClearMemory.isEnabled = snap.facts.isNotEmpty() || snap.playbooks.isNotEmpty()
    }

    private fun refreshKeyStatus(model: String, maxSteps: Int) {
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            statusApiKey.text = getString(R.string.status_key_offline, maxSteps)
            statusApiKey.setBackgroundResource(R.drawable.bg_badge_ready)
            statusApiKey.setTextColor(getColor(R.color.status_ready_text))
            return
        }
        val keySaved = KeyStoreVault.hasApiKey(this)
        if (keySaved) {
            statusApiKey.text = getString(R.string.status_key_saved, model, maxSteps)
            statusApiKey.setBackgroundResource(R.drawable.bg_badge_ready)
            statusApiKey.setTextColor(getColor(R.color.status_ready_text))
        } else {
            statusApiKey.text = getString(R.string.status_key_missing)
            statusApiKey.setBackgroundResource(R.drawable.bg_badge_warn)
            statusApiKey.setTextColor(getColor(R.color.status_warn_text))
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
}
