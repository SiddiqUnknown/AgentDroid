package dev.agentdroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentMemoryAndVisualTest {

    private class InMemoryPersistence : MemoryPersistence {
        var data: String? = null
        override fun load(): String? = data
        override fun save(json: String): Boolean {
            data = json
            return true
        }
        override fun clear() {
            data = null
        }
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("agentdroid_vault_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun sanitizerRejectsSensitiveDataAndAllowsHarmlessIndonesianHabits() {
        // Rejected secrets / PII / financial
        assertNull(AgentMemorySanitizer.sanitizeText("password saya rahasia123"))
        assertNull(AgentMemorySanitizer.sanitizeText("PIN ATM 1234"))
        assertNull(AgentMemorySanitizer.sanitizeText("kode OTP 4829"))
        assertNull(AgentMemorySanitizer.sanitizeText("CVV kartu 987"))
        assertNull(AgentMemorySanitizer.sanitizeText("AIzaSyFakeKey1234567890"))
        assertNull(AgentMemorySanitizer.sanitizeText("emailku user@example.com"))
        assertNull(AgentMemorySanitizer.sanitizeText("nomor 123456"))
        assertNull(AgentMemorySanitizer.sanitizeText("kartu 1234 5678"))
        assertNull(AgentMemorySanitizer.sanitizeText("kata sandi masuk"))

        // Sensitive packages
        assertTrue(AgentMemorySanitizer.isSensitivePackage("com.bca.mybca.omni.android"))
        assertTrue(AgentMemorySanitizer.isSensitivePackage("id.dana"))
        assertTrue(AgentMemorySanitizer.isSensitivePackage("com.x8bit.bitwarden"))
        assertTrue(AgentMemorySanitizer.isSensitivePackage("com.gojek.gopay"))
        assertFalse(AgentMemorySanitizer.isSensitivePackage("com.google.android.youtube"))
        assertFalse(AgentMemorySanitizer.isSensitivePackage("com.android.settings"))

        // Harmless Indonesian words that share substrings with "pin" / "nik" MUST pass
        assertEquals(
            "Buat asisten lebih pintar dan pinjam catatan di Notes",
            AgentMemorySanitizer.sanitizeText("  Buat asisten lebih pintar   dan pinjam catatan di Notes "),
        )
        assertEquals(
            "Kalau putar musik buka YouTube Music",
            AgentMemorySanitizer.sanitizeText("Kalau putar musik buka YouTube Music"),
        )
        assertEquals(
            "Main game 2048 pakai swipe cepat",
            AgentMemorySanitizer.sanitizeText("Main game 2048 pakai swipe cepat"),
        )
    }

    @Test
    fun memoryStoreSavesDeduplicatesDeletesRecordsPlaybooksAndEnforcesCaps() {
        var now = 1_000L
        val persistence = InMemoryPersistence()
        val store = AgentMemoryStore(persistence) { now++ }

        assertFalse(store.saveFact("PIN 1234").saved)
        assertTrue(store.saveFact("Kalau putar musik buka YouTube Music").saved)
        assertTrue(store.saveFact("kalau putar musik buka youtube music").saved)
        assertEquals(1, store.loadSnapshot().facts.size)

        // Enforce MAX_FACTS cap
        for (i in 1..25) {
            assertTrue(store.saveFact("Kebiasaan nomor $i").saved)
        }
        assertEquals(AgentMemoryStore.MAX_FACTS, store.loadSnapshot().facts.size)

        // Record & merge playbook, reject sensitive package
        assertFalse(store.recordPlaybook("com.bca.mybca", listOf("buka app", "ketuk transfer")))
        assertTrue(store.recordPlaybook("com.android.settings", listOf("buka com.android.settings", "scroll down", "scroll down", "ketuk \"Tentang ponsel\"")))
        assertTrue(store.recordPlaybook("com.android.settings", listOf("buka com.android.settings", "scroll down", "ketuk \"Tentang ponsel\"")))
        val pb = store.loadSnapshot().playbooks.single()
        assertEquals(2, pb.successCount)
        assertEquals(3, pb.steps.size)

        // Enforce MAX_PLAYBOOKS cap
        for (i in 1..15) {
            store.recordPlaybook("com.example.app$i", listOf("buka app$i", "ketuk mulai"))
        }
        assertEquals(AgentMemoryStore.MAX_PLAYBOOKS, store.loadSnapshot().playbooks.size)

        // Prompt length cap
        val prompt = store.formatForSystemPrompt()
        assertTrue(prompt.startsWith("[MEMORI & KEBIASAAN PENGGUNA]"))
        assertTrue(prompt.length <= AgentMemoryStore.MAX_PROMPT_CHARS)

        // Delete matching & clearAll
        val removed = store.deleteMatching("settings")
        assertEquals(1, removed)
        store.clearAll()
        assertTrue(store.loadSnapshot().facts.isEmpty())
        assertTrue(store.loadSnapshot().playbooks.isEmpty())
        assertEquals("", store.formatForSystemPrompt())
    }

    @Test
    fun visualGridOverlayDetectsSparseTreeComputesGridAndDrawsJpeg() {
        val sparse = "snapshot_id=1\n#1 FrameLayout bounds=(0,0,720,1600)\n#2 View bounds=(0,0,720,1600)\n"
        val rich = "snapshot_id=2\n#1 Btn\n#2 Btn\n#3 Btn\n#4 Btn\n"
        assertTrue(VisualGridOverlay.isSparseCanvasTree(sparse))
        assertFalse(VisualGridOverlay.isSparseCanvasTree(rich))

        val portrait = VisualGridOverlay.computeGridSpec(720, 1600)
        assertEquals(4, portrait.cols)
        assertEquals(6, portrait.rows)
        assertEquals(listOf(180, 360, 540), portrait.xTicks)
        assertEquals(5, portrait.yTicks.size)

        val landscape = VisualGridOverlay.computeGridSpec(1600, 720)
        assertEquals(6, landscape.cols)
        assertEquals(4, landscape.rows)
        assertEquals(5, landscape.xTicks.size)
        assertEquals(listOf(180, 360, 540), landscape.yTicks)

        val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(20, 30, 45))
        val rawJpeg = ByteArrayOutputStream().use { out ->
            assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 80, out))
            out.toByteArray()
        }
        bmp.recycle()

        val gridded = VisualGridOverlay.drawCoordinateGrid(rawJpeg, 720, 1280)
        assertTrue(gridded.isNotEmpty())
        val decoded = BitmapFactory.decodeByteArray(gridded, 0, gridded.size)
        assertNotNull(decoded)
        assertEquals(360, decoded.width)
        assertEquals(640, decoded.height)
        assertFalse("Grid overlay should modify frame pixels", gridded.contentEquals(rawJpeg))
        decoded.recycle()
    }

    @Test
    fun formatInstalledAppsHintFiltersByQueryAndSynonyms() {
        val apps = listOf(
            AppPackageResolver.InstalledApp("com.transsion.calculator", "Kalkulator"),
            AppPackageResolver.InstalledApp("com.google.android.apps.youtube.music", "YouTube Music"),
            AppPackageResolver.InstalledApp("com.android.settings", "Setelan"),
        )
        val filteredMusic = AppPackageResolver.formatInstalledAppsHint(apps, query = "musik")
        assertTrue(filteredMusic.contains("YouTube Music"))
        assertFalse(filteredMusic.contains("Kalkulator"))

        val filteredCalc = AppPackageResolver.formatInstalledAppsHint(apps, query = "calculator")
        assertTrue(filteredCalc.contains("com.transsion.calculator"))

        val none = AppPackageResolver.formatInstalledAppsHint(apps, query = "nonexistentxyz")
        assertEquals("(tidak ada aplikasi cocok)", none)
    }

    @Test
    fun settingsActivityTogglesPersistLivePrefsWithoutTouchingUnsavedModel() {
        val app = RuntimeEnvironment.getApplication()
        KeyStoreVault.saveModel(app, "gemini-live-1")
        KeyStoreVault.saveMaxSteps(app, 20)

        val ctrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val act = ctrl.get()

        act.findViewById<Button>(R.id.btnToggleAdvancedSettings).performClick()
        assertEquals(View.VISIBLE, act.findViewById<View>(R.id.advancedSettingsContainer).visibility)
        act.findViewById<EditText>(R.id.inputModel).setText("gemini-unsaved-model")
        act.findViewById<RadioButton>(R.id.radioLiveModel4).isChecked = true
        act.findViewById<RadioButton>(R.id.radioThinkingMedium).isChecked = true
        act.findViewById<CheckBox>(R.id.checkboxLiveLearning).isChecked = false
        act.findViewById<CheckBox>(R.id.checkboxLiveGameMode).isChecked = true

        assertEquals(KeyStoreVault.ALT_LIVE_MODEL, KeyStoreVault.loadLiveModel(app))
        assertEquals(KeyStoreVault.THINKING_MEDIUM, KeyStoreVault.loadLiveThinkingLevel(app))
        assertFalse(KeyStoreVault.isLiveLearningEnabled(app))
        assertTrue(KeyStoreVault.isLiveGameModeEnabled(app))
        assertEquals("gemini-live-1", KeyStoreVault.loadModel(app))
        assertEquals(20, KeyStoreVault.loadMaxSteps(app))
    }

    @Test
    fun settingsAdvancedStartsCollapsedAndHeroLiveButtonEnabledWhenReadyWithoutText() {
        val setCtrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val settings = setCtrl.get()
        assertEquals(View.GONE, settings.findViewById<View>(R.id.advancedSettingsContainer).visibility)
        settings.findViewById<Button>(R.id.btnToggleAdvancedSettings).performClick()
        assertEquals(View.VISIBLE, settings.findViewById<View>(R.id.advancedSettingsContainer).visibility)
        settings.findViewById<Button>(R.id.btnToggleAdvancedSettings).performClick()
        assertEquals(View.GONE, settings.findViewById<View>(R.id.advancedSettingsContainer).visibility)

        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val main = mainCtrl.get()
        main.readinessSourceOverride = {
            SetupReadinessInput(
                isOfflineVariant = false,
                accessibilityConnected = true,
                capabilities = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = true),
                overlayGranted = true,
                notificationPermissionRequired = true,
                notificationGranted = true,
                batteryExempted = true,
                hasApiKey = true,
                consentGranted = true,
                commandText = "",
                model = "gemini-3.8-flash",
                maxSteps = 20,
                isSessionRunning = false,
            )
        }
        mainCtrl.start().resume().visible()
        main.refreshAllUi()

        assertTrue(main.findViewById<Button>(R.id.btnStartLive).isEnabled)
        assertFalse(main.findViewById<Button>(R.id.btnStart).isEnabled)
    }

    @Test
    fun prepareLiveFrameJpegDownscalesLandscapeAndReducesPayloadSize() {
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(1280 * 720)
        var rng = 123456789
        for (i in pixels.indices) {
            rng = rng * 1664525 + 1013904223
            val r = (rng ushr 16) and 0xFF
            val g = (rng ushr 8) and 0xFF
            val b = rng and 0xFF
            pixels[i] = Color.rgb(r, g, b)
        }
        bmp.setPixels(pixels, 0, 1280, 0, 0, 1280, 720)
        val rawJpeg = ByteArrayOutputStream().use { out ->
            assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 85, out))
            out.toByteArray()
        }
        bmp.recycle()

        val plain = VisualGridOverlay.prepareLiveFrameJpeg(rawJpeg, 2460, 1080, drawGrid = false)
        val plainBmp = BitmapFactory.decodeByteArray(plain, 0, plain.size)
        assertNotNull(plainBmp)
        assertEquals(768, plainBmp.width)
        assertEquals(432, plainBmp.height)
        assertTrue("Downscaled JPEG (${plain.size}) should be smaller than source (${rawJpeg.size})", plain.size < rawJpeg.size)
        plainBmp.recycle()

        val gridded = VisualGridOverlay.prepareLiveFrameJpeg(rawJpeg, 2460, 1080, drawGrid = true)
        val gridBmp = BitmapFactory.decodeByteArray(gridded, 0, gridded.size)
        assertNotNull(gridBmp)
        assertEquals(768, gridBmp.width)
        assertEquals(432, gridBmp.height)
        assertFalse(gridded.contentEquals(plain))
        gridBmp.recycle()

        // Flat UI image that already compresses tiny must never inflate on the plain path.
        val flat = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        flat.eraseColor(Color.WHITE)
        val flatJpeg = ByteArrayOutputStream().use { out ->
            assertTrue(flat.compress(Bitmap.CompressFormat.JPEG, 78, out))
            out.toByteArray()
        }
        flat.recycle()
        val flatOut = VisualGridOverlay.prepareLiveFrameJpeg(flatJpeg, 2460, 1080, drawGrid = false)
        assertTrue("Plain Live frame must not exceed original size", flatOut.size <= flatJpeg.size)
    }

    @Test
    fun appPackageResolverHandlesClashOfClansAliases() {
        val apps = listOf(
            AppPackageResolver.InstalledApp("com.supercell.clashofclans", "Clash of Clans"),
            AppPackageResolver.InstalledApp("com.android.settings", "Setelan"),
        )
        assertEquals(
            AppPackageResolver.Resolution.Resolved("com.supercell.clashofclans"),
            AppPackageResolver.resolveBestPackage("coc", apps, "dev.agentdroid"),
        )
        assertEquals(
            AppPackageResolver.Resolution.Resolved("com.supercell.clashofclans"),
            AppPackageResolver.resolveBestPackage("Clash of Clans", apps, "dev.agentdroid"),
        )
    }
}
