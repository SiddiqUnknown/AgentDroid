package dev.agentdroid

import dev.agentdroid.uniffi.UiRect
import dev.agentdroid.uniffi.UiWindowKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.hypot

@RunWith(RobolectricTestRunner::class)
class GestureTrajectoryPlannerTest {

    private fun segmentFromScroll(json: String): IntArray {
        val o = JSONObject(json)
        val dir = o.getString("direction")
        val cx = o.getInt("x")
        val cy = o.getInt("y")
        val dist = o.getInt("distance_px")
        assertEquals(0, dist % 2)
        val half = dist / 2
        return when (dir) {
            "down" -> intArrayOf(cx, cy + half, cx, cy - half)
            "up" -> intArrayOf(cx, cy - half, cx, cy + half)
            "right" -> intArrayOf(cx + half, cy, cx - half, cy)
            "left" -> intArrayOf(cx - half, cy, cx + half, cy)
            else -> error("unexpected direction $dir")
        }
    }

    private fun assertClearsObstacles(seg: IntArray, w: Int, h: Int, obstacles: List<UiRect>, hud: UiRect?) {
        assertTrue("start out of bounds", seg[0] in 0 until w && seg[1] in 0 until h)
        assertTrue("end out of bounds", seg[2] in 0 until w && seg[3] in 0 until h)
        for (obs in obstacles) {
            assertFalse("segment hits obstacle $obs", DispatchGuard.rectIntersectsSegment(obs, seg[0], seg[1], seg[2], seg[3]))
        }
        if (hud != null) {
            assertFalse("segment hits HUD $hud", DispatchGuard.rectIntersectsSegment(hud, seg[0], seg[1], seg[2], seg[3]))
        }
    }

    @Test
    fun portraitDefaultScrollDownAndUpClearBarsEdgeBackAndBottomHud() {
        val statusBar = UiRect(0, 0, 1080, 100)
        val navBar = UiRect(0, 2320, 1080, 2400)
        val bottomHud = UiRect(240, 2060, 840, 2240)
        val obstacles = listOf(statusBar, navBar)

        for (dir in listOf("down", "up")) {
            val out = GestureTrajectoryPlanner.normalizeArgs(
                toolName = "scroll",
                argsJson = """{"direction":"$dir"}""",
                displayWidth = 1080,
                displayHeight = 2400,
                activeWindowBounds = UiRect(0, 0, 1080, 2400),
                hudBounds = bottomHud,
                blockedRects = obstacles,
            )
            val parsed = JSONObject(out)
            val dist = parsed.getInt("distance_px")
            val seg = segmentFromScroll(out)
            assertTrue("expected decisive scroll distance, got $dist", dist in 900..1150)
            assertTrue("must clear left/right edge-back", seg[0] in 48..1031)
            assertClearsObstacles(seg, 1080, 2400, obstacles, bottomHud)
        }
    }

    @Test
    fun landscapeScrollClearsTopCenterHudAndEdgeBack() {
        val statusBar = UiRect(0, 0, 2400, 60)
        val topHud = UiRect(900, 80, 1500, 210)
        val obstacles = listOf(statusBar)

        val downOut = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "scroll",
            argsJson = """{"direction":"down"}""",
            displayWidth = 2400,
            displayHeight = 1080,
            activeWindowBounds = UiRect(0, 0, 2400, 1080),
            hudBounds = topHud,
            blockedRects = obstacles,
        )
        val downSeg = segmentFromScroll(downOut)
        assertClearsObstacles(downSeg, 2400, 1080, obstacles, topHud)
        assertTrue(JSONObject(downOut).getInt("distance_px") >= 350)

        val rightOut = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "scroll",
            argsJson = """{"direction":"right"}""",
            displayWidth = 2400,
            displayHeight = 1080,
            activeWindowBounds = UiRect(0, 0, 2400, 1080),
            hudBounds = topHud,
            blockedRects = obstacles,
        )
        val rightSeg = segmentFromScroll(rightOut)
        assertClearsObstacles(rightSeg, 2400, 1080, obstacles, topHud)
        assertTrue("horizontal scroll must travel decisively", JSONObject(rightOut).getInt("distance_px") >= 1000)
        assertTrue("must stay clear of edge-back", rightSeg[0] in 48..2351 && rightSeg[2] in 48..2351)
    }

    @Test
    fun centerDraggedHudSelectsLargestUnobstructedVerticalBand() {
        val centerHud = UiRect(240, 1300, 840, 1480)
        val out = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "scroll",
            argsJson = """{"direction":"down","x":540,"y":1380}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = UiRect(0, 0, 1080, 2400),
            hudBounds = centerHud,
            blockedRects = emptyList(),
        )
        val seg = segmentFromScroll(out)
        assertClearsObstacles(seg, 1080, 2400, emptyList(), centerHud)
        assertTrue("upper band should be chosen over smaller lower band", seg[1] < centerHud.top && seg[3] < centerHud.top)
    }

    @Test
    fun openImeKeyboardKeepsScrollAboveKeyboard() {
        val ime = UiRect(0, 1450, 1080, 2400)
        val out = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "scroll",
            argsJson = """{"direction":"down"}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = UiRect(0, 0, 1080, 2400),
            hudBounds = null,
            blockedRects = listOf(ime),
        )
        val seg = segmentFromScroll(out)
        assertClearsObstacles(seg, 1080, 2400, listOf(ime), null)
        assertTrue(seg[1] < ime.top && seg[3] < ime.top)
    }

    @Test
    fun splitScreenActiveBoundsContainsScrollAndSwipe() {
        val split = UiRect(0, 1200, 1080, 2400)
        val scrollOut = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "scroll",
            argsJson = """{"direction":"down","distance_px":1400}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = split,
            hudBounds = null,
            blockedRects = emptyList(),
        )
        val sSeg = segmentFromScroll(scrollOut)
        assertTrue(sSeg[1] in split.top until split.bottom && sSeg[3] in split.top until split.bottom)

        val swipeOut = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "swipe",
            argsJson = """{"start_x":5,"start_y":100,"end_x":1075,"end_y":2395}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = split,
            hudBounds = null,
            blockedRects = emptyList(),
        )
        val sw = JSONObject(swipeOut)
        assertTrue(sw.getInt("start_y") >= split.top && sw.getInt("end_y") < split.bottom)
        assertTrue(sw.getInt("duration_ms") in 220..420)
    }

    @Test
    fun rawSwipeInsideHudOrEdgeIsRecentredPreservingDirectionAndClampsDuration() {
        val topBar = UiRect(0, 0, 1080, 110)
        val out = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "swipe",
            argsJson = """{"start_x":100,"start_y":20,"end_x":900,"end_y":20}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = UiRect(0, 0, 1080, 2400),
            hudBounds = null,
            blockedRects = listOf(topBar),
        )
        val o = JSONObject(out)
        assertTrue(o.getInt("end_x") > o.getInt("start_x"))
        val len = hypot((o.getInt("end_x") - o.getInt("start_x")).toDouble(), (o.getInt("end_y") - o.getInt("start_y")).toDouble())
        assertTrue("re-centered horizontal swipe must stay decisive, got $len", len >= 80.0)
        assertTrue(o.getInt("duration_ms") in 220..420)

        val clampedDur = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "swipe",
            argsJson = """{"start_x":500,"start_y":1600,"end_x":500,"end_y":700,"duration_ms":100}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = UiRect(0, 0, 1080, 2400),
            hudBounds = null,
            blockedRects = emptyList(),
        )
        assertEquals(160, JSONObject(clampedDur).getInt("duration_ms"))

        val highDur = GestureTrajectoryPlanner.normalizeArgs(
            toolName = "swipe",
            argsJson = """{"start_x":500,"start_y":1600,"end_x":500,"end_y":700,"duration_ms":9999}""",
            displayWidth = 1080,
            displayHeight = 2400,
            activeWindowBounds = UiRect(0, 0, 1080, 2400),
            hudBounds = null,
            blockedRects = emptyList(),
        )
        assertEquals(2000, JSONObject(highDur).getInt("duration_ms"))
    }

    @Test
    fun invalidOrUnrelatedArgsPassThroughUnchanged() {
        val badDir = """{"direction":"diagonal"}"""
        assertEquals(badDir, GestureTrajectoryPlanner.normalizeArgs("scroll", badDir, 1080, 2400, null, null, emptyList()))
        val missingSwipe = """{"start_x":100}"""
        assertEquals(missingSwipe, GestureTrajectoryPlanner.normalizeArgs("swipe", missingSwipe, 1080, 2400, null, null, emptyList()))
        val tap = """{"x":100,"y":200}"""
        assertEquals(tap, GestureTrajectoryPlanner.normalizeArgs("tap", tap, 1080, 2400, null, null, emptyList()))
    }

    @Test
    fun ignorableSystemOverlayWindowMatchesHiOsGhostsAndRejectsRealProtectedWindows() {
        // Invisible HiOS ghost NotificationShade -> ignorable
        assertTrue(
            AgentAccessibilityService.isIgnorableSystemOverlayWindow(
                winKind = UiWindowKind.SYSTEM,
                winActive = false,
                winFocused = false,
                rootPresent = true,
                rootVisible = false,
                rootChildCount = 3,
                rootPkg = "com.android.systemui",
                winTitle = "NotificationShade",
                windowHeightPx = 2400,
                displayHeightPx = 2400,
            ),
        )
        // Transparent fullscreen non-shade system overlay -> ignorable
        assertTrue(
            AgentAccessibilityService.isIgnorableSystemOverlayWindow(
                winKind = UiWindowKind.SYSTEM,
                winActive = false,
                winFocused = false,
                rootPresent = true,
                rootVisible = true,
                rootChildCount = 1,
                rootPkg = "com.transsion.multiwindow",
                winTitle = "EdgePanel",
                windowHeightPx = 2400,
                displayHeightPx = 2400,
            ),
        )
        // Real visible NotificationShade / lockscreen / active SystemUI -> NOT ignorable
        assertFalse(
            AgentAccessibilityService.isIgnorableSystemOverlayWindow(
                winKind = UiWindowKind.SYSTEM,
                winActive = false,
                winFocused = false,
                rootPresent = true,
                rootVisible = true,
                rootChildCount = 4,
                rootPkg = "com.android.systemui",
                winTitle = "NotificationShade",
                windowHeightPx = 2400,
                displayHeightPx = 2400,
            ),
        )
        assertFalse(
            AgentAccessibilityService.isIgnorableSystemOverlayWindow(
                winKind = UiWindowKind.SYSTEM,
                winActive = true,
                winFocused = false,
                rootPresent = true,
                rootVisible = true,
                rootChildCount = 2,
                rootPkg = "com.android.systemui",
                winTitle = "Panel",
                windowHeightPx = 2400,
                displayHeightPx = 2400,
            ),
        )
        // Short status/nav bar -> NOT ignorable
        assertFalse(
            AgentAccessibilityService.isIgnorableSystemOverlayWindow(
                winKind = UiWindowKind.SYSTEM,
                winActive = false,
                winFocused = false,
                rootPresent = true,
                rootVisible = true,
                rootChildCount = 2,
                rootPkg = "com.android.systemui",
                winTitle = "StatusBar",
                windowHeightPx = 100,
                displayHeightPx = 2400,
            ),
        )
        // Non-system windows -> NEVER ignorable
        for (kind in listOf(
            UiWindowKind.APPLICATION,
            UiWindowKind.INPUT_METHOD,
            UiWindowKind.ACCESSIBILITY_OVERLAY,
            UiWindowKind.SPLIT_SCREEN_DIVIDER,
        )) {
            assertFalse(
                AgentAccessibilityService.isIgnorableSystemOverlayWindow(
                    winKind = kind,
                    winActive = false,
                    winFocused = false,
                    rootPresent = true,
                    rootVisible = false,
                    rootChildCount = 0,
                    rootPkg = "com.example.app",
                    winTitle = "",
                    windowHeightPx = 2400,
                    displayHeightPx = 2400,
                ),
            )
        }
    }
}
