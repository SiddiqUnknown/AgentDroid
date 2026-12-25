package dev.agentdroid

import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppUpdaterTest {

    @Test
    fun compareVersionsHandlesSemverRevisionAndBuildTags() {
        assertTrue(AppUpdater.compareVersions("v0.3.1", "0.3.0") > 0)
        assertEquals(0, AppUpdater.compareVersions("v0.3.1", "0.3.1"))
        assertTrue(AppUpdater.compareVersions("v0.3.0", "0.3.1") < 0)
        assertTrue(AppUpdater.compareVersions("v0.1.0-r3.1", "0.1.0") > 0)
        assertTrue(AppUpdater.compareVersions("v0.4.0", "0.3.9") > 0)
        assertTrue(AppUpdater.compareVersions("build-10", "build-9") > 0)
        assertEquals(0, AppUpdater.compareVersions("nightly", "0.3.1"))
    }

    @Test
    fun parseReleaseJsonSelectsNormalApkExtractsShaAndRejectsInvalidEntries() {
        val validJson = """
            {
              "tag_name": "v0.3.2",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/SiddiqUnknown/AgentDroid/releases/tag/v0.3.2",
              "assets": [
                {
                  "name": "AgentDroid-offlineTest.apk",
                  "size": 1000,
                  "browser_download_url": "https://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/AgentDroid-offlineTest.apk"
                },
                {
                  "name": "AgentDroid-debug.apk",
                  "size": 5990000,
                  "browser_download_url": "https://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/AgentDroid-debug.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "size": 90,
                  "browser_download_url": "https://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/SHA256SUMS.txt"
                }
              ]
            }
        """.trimIndent()

        val found = AppUpdater.parseReleaseJson(validJson, "0.3.1")
        assertNotNull(found)
        assertEquals("v0.3.2", found!!.tagName)
        assertEquals("0.3.2", found.versionName)
        assertEquals("AgentDroid-debug.apk", found.apkName)
        assertEquals(5_990_000L, found.apkSizeBytes)
        assertTrue(found.sha256SumsUrl!!.endsWith("SHA256SUMS.txt"))

        // Same or older version returns null
        assertNull(AppUpdater.parseReleaseJson(validJson, "0.3.2"))
        assertNull(AppUpdater.parseReleaseJson(validJson, "0.4.0"))

        // Draft / prerelease rejected
        assertNull(AppUpdater.parseReleaseJson(validJson.replace("\"draft\": false", "\"draft\": true"), "0.3.1"))
        assertNull(AppUpdater.parseReleaseJson(validJson.replace("\"prerelease\": false", "\"prerelease\": true"), "0.3.1"))

        // Untrusted host or HTTP rejected
        val evilHostJson = validJson.replace(
            "https://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/AgentDroid-debug.apk",
            "https://evil.example.com/AgentDroid-debug.apk",
        )
        assertNull(AppUpdater.parseReleaseJson(evilHostJson, "0.3.1"))

        val httpJson = validJson.replace(
            "https://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/AgentDroid-debug.apk",
            "http://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/AgentDroid-debug.apk",
        )
        assertNull(AppUpdater.parseReleaseJson(httpJson, "0.3.1"))
    }

    @Test
    fun parseExpectedSha256AndZipMagicValidateCorrectly() {
        val hex = "0123456789abcdef".repeat(4)
        val sums = """
            $hex  *AgentDroid-debug.apk
            ${"f".repeat(64)}  Other.apk
        """.trimIndent()
        assertEquals(hex, AppUpdater.parseExpectedSha256(sums, "AgentDroid-debug.apk"))
        assertNull(AppUpdater.parseExpectedSha256(sums, "Missing.apk"))

        assertTrue(AppUpdater.isZipMagic(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)))
        assertFalse(AppUpdater.isZipMagic("<!DOCTYPE html>".toByteArray()))
        assertFalse(AppUpdater.isZipMagic(byteArrayOf(0x50, 0x4B)))
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi", fontScale = 2.0f)
    fun mainActivityUpdateBannerRendersAndDismissesCleanlyAtNarrow2xFont() {
        val ctrl = Robolectric.buildActivity(MainActivity::class.java).create()
        val act = ctrl.get()
        act.updateCheckDisabledForTest = true
        act.availableUpdateOverrideForTest = AvailableUpdate(
            tagName = "v0.3.2",
            versionName = "0.3.2",
            apkUrl = "https://github.com/SiddiqUnknown/AgentDroid/releases/download/v0.3.2/AgentDroid-debug.apk",
            apkName = "AgentDroid-debug.apk",
            apkSizeBytes = 5_900_000L,
            sha256SumsUrl = null,
            releasePageUrl = "https://github.com/SiddiqUnknown/AgentDroid/releases/tag/v0.3.2",
        )
        ctrl.start().resume().visible()
        act.maybeCheckForUpdates()

        val card = act.findViewById<View>(R.id.updateBannerCard)
        val title = act.findViewById<TextView>(R.id.updateBannerTitle)
        assertEquals(View.VISIBLE, card.visibility)
        assertTrue(title.text.toString().contains("v0.3.2"))

        // Verify narrow 320dp + 2.0x font layout fits cleanly without horizontal overflow
        val dm = act.resources.displayMetrics
        val root = act.findViewById<View>(R.id.mainContentRoot)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        assertTrue("Banner width must stay inside 320dp root", card.right <= root.width)

        act.findViewById<ImageButton>(R.id.btnDismissUpdate).performClick()
        assertEquals(View.GONE, card.visibility)
    }
}
