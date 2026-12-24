package dev.agentdroid

import dev.agentdroid.uniffi.UiRect
import dev.agentdroid.uniffi.UiWindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive table tests for `WindowClassifier` and privacy-safe `LocalDiagnostic` formatting.
 */
class WindowDiagnosticsTest {

    private val okCaps = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = true)
    private val fullBounds = UiRect(0, 0, 1080, 2400)

    private fun appWin(
        id: Int = 10,
        disp: Int = 0,
        active: Boolean = true,
        pkg: String = "dev.agentdroid.fixturetarget",
        rootPresent: Boolean = true,
        rootThrew: Boolean = false,
        title: String = "Fixture Target",
        bounds: UiRect = fullBounds,
    ) = ObservedWindowInfo(
        kind = UiWindowKind.APPLICATION,
        windowId = id,
        displayId = disp,
        isActive = active,
        isFocused = active,
        layer = 1,
        bounds = bounds,
        rootPresent = rootPresent,
        rootThrewException = rootThrew,
        rootPackage = pkg,
        windowTitle = title,
        rootChildCount = 2,
    )

    private fun sysWin(
        title: String = "StatusBar",
        bounds: UiRect = UiRect(0, 0, 1080, 80),
        children: Int = 1,
    ) = ObservedWindowInfo(
        kind = UiWindowKind.SYSTEM,
        windowId = 1,
        displayId = 0,
        isActive = false,
        isFocused = false,
        layer = 10,
        bounds = bounds,
        rootPresent = true,
        rootThrewException = false,
        rootPackage = "com.android.systemui",
        windowTitle = title,
        rootChildCount = children,
    )

    @Test
    fun classifyTableCoversAllSubcausesAndProtectedPriority() {
        data class Case(
            val name: String,
            val expected: DiagCode,
            val connected: Boolean = true,
            val caps: AccessibilityCapabilityBits = okCaps,
            val threw: Boolean = false,
            val empty: Boolean = false,
            val selfPkg: String = "dev.agentdroid.offlinediag",
            val windows: List<ObservedWindowInfo> = listOf(appWin()),
            val nodeProt: DiagCode? = null,
            val expectSig: Boolean = false,
        )

        val cases = listOf(
            Case("OK", DiagCode.OK, expectSig = true),
            Case("A11Y_DISCONNECTED", DiagCode.A11Y_DISCONNECTED, connected = false),
            Case("CAP_NO_CNT", DiagCode.CAP_NO_CNT, caps = AccessibilityCapabilityBits(true, false)),
            Case("CAP_NO_WIN", DiagCode.CAP_NO_WIN, caps = AccessibilityCapabilityBits(false, true)),
            Case("WIN_EXC", DiagCode.WIN_EXC, threw = true),
            Case("WIN_EMPTY", DiagCode.WIN_EMPTY, empty = true, windows = emptyList()),
            Case("WIN_ZERO_APP", DiagCode.WIN_ZERO_APP, windows = listOf(sysWin(), appWin(active = false))),
            Case("WIN_MULTI_APP", DiagCode.WIN_MULTI_APP, windows = listOf(appWin(id = 10), appWin(id = 11))),
            Case("ROOT_EXC", DiagCode.ROOT_EXC, windows = listOf(appWin(rootThrew = true))),
            Case("ROOT_NULL", DiagCode.ROOT_NULL, windows = listOf(appWin(rootPresent = false))),
            Case("WIN_NEG_ID", DiagCode.WIN_NEG_ID, windows = listOf(appWin(id = -1))),
            Case("DISP_MISMATCH", DiagCode.DISP_MISMATCH, windows = listOf(appWin(disp = 2))),
            Case("PKG_EMPTY", DiagCode.PKG_EMPTY, windows = listOf(appWin(pkg = "  "))),
            Case("PKG_SELF_OFFLINETEST", DiagCode.PKG_SELF, selfPkg = "dev.agentdroid.offlinetest", windows = listOf(appWin(pkg = "dev.agentdroid.offlinetest"))),
            Case("PKG_SELF_OFFLINEDIAG", DiagCode.PKG_SELF, selfPkg = "dev.agentdroid.offlinediag", windows = listOf(appWin(pkg = "dev.agentdroid.offlinediag"))),
            Case("PROT_CRED_WINDOW", DiagCode.PROT_CRED, windows = listOf(sysWin(title = "Biometric prompt"), appWin(active = false))),
            Case("PROT_SYS_SHADE", DiagCode.PROT_SYS_SHADE, windows = listOf(sysWin(title = "Notification shade", bounds = fullBounds, children = 4))),
            // Protected ALWAYS overrides capability loss, empty list, multi-app, self-package, and root null!
            Case("PROT_NODE_BEATS_CAP_AND_WIN", DiagCode.PROT_CRED, caps = AccessibilityCapabilityBits(false, false), threw = true, empty = true, windows = emptyList(), nodeProt = DiagCode.PROT_CRED),
            Case("PROT_SHADE_BEATS_MULTI_APP", DiagCode.PROT_SYS_SHADE, windows = listOf(appWin(id = 10), appWin(id = 11), sysWin(title = "Notification shade", bounds = fullBounds))),
            Case("PROT_LOCKSCREEN_RETURNS_CRED", DiagCode.PROT_CRED, windows = listOf(appWin(id = 10), appWin(id = 11), sysWin(title = "Lockscreen", bounds = fullBounds))),
        )

        for (c in cases) {
            val res = WindowClassifier.classify(
                serviceConnected = c.connected,
                capabilities = c.caps,
                windowsThrewException = c.threw,
                windowsNullOrEmpty = c.empty,
                expectedDisplayId = 0,
                displayHeightPx = 2400,
                selfPackage = c.selfPkg,
                observedWindows = c.windows,
                nodeProtectedCode = c.nodeProt,
            )
            assertEquals("case=${c.name}", c.expected, res.code)
            if (c.expectSig) {
                assertNotNull("case=${c.name}", res.signature)
            } else {
                assertNull("case=${c.name}", res.signature)
            }
        }
    }

    @Test
    fun diagnosticFormattingPlacesCodeFirstAndLeaksZeroSensitiveStrings() {
        val diag = LocalDiagnostic(
            phase = DiagPhase.PRE,
            code = DiagCode.WIN_ZERO_APP,
            capabilities = AccessibilityCapabilityBits(retrieveWindows = true, retrieveContent = false),
            counts = WindowCategoryCounts(activeApp = 0, overlay = 1, system = 2),
        )
        val notif = diag.formatNotification()
        assertTrue("code must lead notification: $notif", notif.startsWith("PRE:WIN_ZERO_APP rw=1 rc=0 app=0 ovl=1 sys=2"))

        // Parsing untrusted core reason strings discards ALL arbitrary text/package/ID/key/command data.
        val tainted = "STEP:PROT_CRED com.secret.bank OTP=998877 id/secret_pin cmd='send 500' AIzaFAKEKEY1234567890"
        val parsed = LocalDiagnostic.fromCoreReason(
            tainted,
            AccessibilityCapabilityBits(true, true),
            WindowCategoryCounts(1, 0, 1),
        )
        assertEquals(DiagPhase.STEP, parsed.phase)
        assertEquals(DiagCode.PROT_CRED, parsed.code)
        val outputs = listOf(
            parsed.formatCompact(),
            parsed.formatNotification(),
            parsed.formatSummaryLine(),
            parsed.formatHudLabel("Paused"),
        )
        for (out in outputs) {
            assertFalse(out.contains("com.secret.bank"))
            assertFalse(out.contains("998877"))
            assertFalse(out.contains("secret_pin"))
            assertFalse(out.contains("send 500"))
            assertFalse(out.contains("AIzaFAKEKEY"))
        }

        // Unknown raw reason maps strictly to allowlisted STEP_PAUSED_UNKNOWN.
        val unknown = LocalDiagnostic.fromCoreReason("Raw exception com.secret.bank user-text")
        assertEquals(DiagCode.STEP_PAUSED_UNKNOWN, unknown.code)
        assertFalse(unknown.formatNotification().contains("com.secret.bank"))
        assertFalse(unknown.formatNotification().contains("user-text"))
    }
}
