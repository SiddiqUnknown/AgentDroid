package dev.agentdroid

import dev.agentdroid.uniffi.ActionTargetBinding
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.GlobalNavAction
import dev.agentdroid.uniffi.ScrollDirection
import dev.agentdroid.uniffi.UiRect
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic JVM unit tests executing production `DispatchGuard.validateBeforeSideEffect`
 * for generation checks, trajectory containment, and strict offline target package scoping.
 */
class DispatchGuardTest {

    private val fixturePkg = "dev.agentdroid.fixturetarget"
    private val fullBounds = UiRect(left = 0, top = 0, right = 320, bottom = 640)
    private val baseGeom = CaptureGeometry(
        width = 320,
        height = 640,
        rotationDegrees = 0,
        displayId = 0,
        contentVisible = true,
        geometryVerified = true,
    )

    private fun binding(pkg: String = fixturePkg, winId: Int = 1, dispId: Int = 0): ActionTargetBinding =
        ActionTargetBinding(
            sessionId = 1uL,
            epoch = 1uL,
            snapshotId = 1uL,
            windowId = winId,
            displayId = dispId,
            packageName = pkg,
            displayWidth = 320u,
            displayHeight = 640u,
            rotationDegrees = 0,
            nodeId = null,
            viewId = "",
            className = "",
            label = "",
            ancestorSignature = "",
            riskCategory = "allow",
            bounds = fullBounds,
            requireEditable = false,
            preferNodeClick = false,
        )

    private fun sig(pkg: String = fixturePkg, winId: Int = 1, dispId: Int = 0): WindowSignature =
        WindowSignature(windowId = winId, displayId = dispId, packageName = pkg)

    private val scrollDown = AgentAction.Scroll(
        direction = ScrollDirection.DOWN,
        startX = 160,
        startY = 464,
        endX = 160,
        endY = 304,
        durationMs = 350u,
    )

    @Test
    fun generationStopConsentAndIdentityChecksFailClosed() {
        val t = binding()
        val s = sig()

        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = true,
                sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = s,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = false,
                sessionGenerationMatches = false, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = s,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = false,
                sessionGenerationMatches = true, coordinatorGenerationMatches = false,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = s,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = false,
                sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = false, liveGeometry = baseGeom, liveSignature = s,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = false,
                sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom.copy(rotationDegrees = 90), liveSignature = s,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = false,
                sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(winId = 99),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, t, stopped = false,
                sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = null,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
    }

    @Test
    fun offlineScopeAllowsFixtureOpenAppAndRejectsForeignTargetsAndTrajectories() {
        val launcherSig = sig(pkg = "com.android.launcher3", winId = 5)
        // Explicit open_app(dev.agentdroid.fixturetarget) allowed from launcher.
        assertNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.OpenApp(fixturePkg), binding(pkg = "com.android.launcher3", winId = 5),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = launcherSig,
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        // open_app to any foreign app rejected.
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.OpenApp("com.other.app"), binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        // GlobalAction / Tap / TapNode / Scroll outside fixture package rejected.
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.GlobalAction(GlobalNavAction.BACK), binding(pkg = "fixture.other"),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(pkg = "fixture.other"),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.TapNode("#1", 100, 100), binding(pkg = "fixture.other"),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(pkg = "fixture.other"),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        // Thin foreign overlay strictly between midpoint (384) and end (304) rejected!
        val thinForeign = UiRect(left = 120, top = 340, right = 200, bottom = 360)
        assertTrue(DispatchGuard.rectIntersectsSegment(thinForeign, 160, 464, 160, 304))
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = listOf(thinForeign),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        // Scroll exiting split-screen active window bounds rejected!
        val splitBounds = UiRect(left = 0, top = 320, right = 320, bottom = 640)
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = splitBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = null, requiredTargetPackage = fixturePkg,
            ),
        )
        // HUD intersecting segment rejected!
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = emptyList(),
                hudBounds = UiRect(left = 140, top = 340, right = 180, bottom = 360),
                requiredTargetPackage = fixturePkg,
            ),
        )
    }

    @Test
    fun positiveFixtureActionsInsideVerifiedTargetWindowPass() {
        val foreignFarAway = listOf(UiRect(left = 0, top = 0, right = 80, bottom = 80))
        val hudCorner = UiRect(left = 260, top = 16, right = 316, bottom = 80)

        assertNull(
            DispatchGuard.validateBeforeSideEffect(
                scrollDown, binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = foreignFarAway,
                hudBounds = hudCorner, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.Swipe(160, 480, 160, 260, 300u), binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = foreignFarAway,
                hudBounds = hudCorner, requiredTargetPackage = fixturePkg,
            ),
        )
        assertNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.TapNode("#1", 160, 160), binding(),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = foreignFarAway,
                hudBounds = hudCorner, requiredTargetPackage = fixturePkg,
            ),
        )
    }

    @Test
    fun offlineDiagSelfPackageRejectedAndFixtureScopeEnforced() {
        val diagSelf = "dev.agentdroid.offlinediag"
        val foreignFarAway = listOf(UiRect(left = 0, top = 0, right = 80, bottom = 80))
        // Self package rejected for UI actions even if matching target binding.
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.TapNode("#1", 160, 160), binding(pkg = diagSelf),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(pkg = diagSelf),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = foreignFarAway,
                hudBounds = null, requiredTargetPackage = fixturePkg, selfPackage = diagSelf,
            ),
        )
        // Even without requiredTargetPackage, selfPackage cannot receive UI actions.
        assertNotNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.TapNode("#1", 160, 160), binding(pkg = diagSelf),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(pkg = diagSelf),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = foreignFarAway,
                hudBounds = null, requiredTargetPackage = null, selfPackage = diagSelf,
            ),
        )
        // Fixture target remains allowed under offlineDiag selfPackage guard.
        assertNull(
            DispatchGuard.validateBeforeSideEffect(
                AgentAction.TapNode("#1", 160, 160), binding(pkg = fixturePkg),
                stopped = false, sessionGenerationMatches = true, coordinatorGenerationMatches = true,
                consentGranted = true, liveGeometry = baseGeom, liveSignature = sig(pkg = fixturePkg),
                activeWindowBounds = fullBounds, foreignWindowAndOverlayRects = foreignFarAway,
                hudBounds = null, requiredTargetPackage = fixturePkg, selfPackage = diagSelf,
            ),
        )
    }
}
