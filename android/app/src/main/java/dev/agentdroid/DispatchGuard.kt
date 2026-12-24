package dev.agentdroid

import dev.agentdroid.uniffi.ActionTargetBinding
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.UiRect

/**
 * Pure, JVM-testable pre-side-effect dispatch guard enforced immediately before EVERY OS
 * side effect (`dispatchGesture`, `ACTION_CLICK`, `ACTION_SCROLL_*`, `ACTION_SET_TEXT`,
 * `performGlobalAction`, `openApp`) across both normal actions and post-Confirm paths.
 */
object DispatchGuard {

    fun rectContainsPoint(r: UiRect, x: Int, y: Int): Boolean =
        r.right > r.left && r.bottom > r.top && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom

    /**
     * Exact integer intersection test between a closed line segment `(x0, y0) -> (x1, y1)`
     * and a closed rectangle `r` (zero floating-point rounding error).
     */
    fun rectIntersectsSegment(r: UiRect, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        if (r.right <= r.left || r.bottom <= r.top) return false
        if (maxOf(x0, x1) < r.left || minOf(x0, x1) > r.right ||
            maxOf(y0, y1) < r.top || minOf(y0, y1) > r.bottom
        ) {
            return false
        }
        if (rectContainsPoint(r, x0, y0) || rectContainsPoint(r, x1, y1)) return true

        val ax = x0.toLong()
        val ay = y0.toLong()
        val bx = x1.toLong()
        val by = y1.toLong()
        val left = r.left.toLong()
        val top = r.top.toLong()
        val right = r.right.toLong()
        val bottom = r.bottom.toLong()

        return segmentsIntersect(ax, ay, bx, by, left, top, right, top) ||
            segmentsIntersect(ax, ay, bx, by, right, top, right, bottom) ||
            segmentsIntersect(ax, ay, bx, by, right, bottom, left, bottom) ||
            segmentsIntersect(ax, ay, bx, by, left, bottom, left, top)
    }

    /**
     * Returns `null` if safe to dispatch right now, or a concrete rejection reason if any
     * session/coordinator generation, live window/display/package identity, trajectory bound,
     * foreign window/overlay intersection, or offline target scope check fails.
     */
    fun validateBeforeSideEffect(
        action: AgentAction,
        target: ActionTargetBinding,
        stopped: Boolean,
        sessionGenerationMatches: Boolean,
        coordinatorGenerationMatches: Boolean,
        consentGranted: Boolean,
        liveGeometry: CaptureGeometry,
        liveSignature: WindowSignature?,
        activeWindowBounds: UiRect?,
        foreignWindowAndOverlayRects: List<UiRect>,
        hudBounds: UiRect?,
        requiredTargetPackage: String?,
        selfPackage: String? = null,
    ): String? {
        if (stopped || !sessionGenerationMatches) {
            return "Session stopped or generation superseded"
        }
        if (!coordinatorGenerationMatches) {
            return "Geometry/coordinator generation changed before side effect"
        }
        if (!consentGranted) {
            return "Privacy consent revoked"
        }

        if (action is AgentAction.Wait || action is AgentAction.Done) {
            return null
        }

        if (action is AgentAction.OpenApp) {
            if (requiredTargetPackage != null &&
                !action.packageName.equals(requiredTargetPackage, ignoreCase = true)
            ) {
                return "Offline variant restricts open_app strictly to $requiredTargetPackage"
            }
            return null
        }

        if (action is AgentAction.GlobalAction) {
            if (requiredTargetPackage != null &&
                (liveSignature == null ||
                    !liveSignature.packageName.equals(requiredTargetPackage, ignoreCase = true))
            ) {
                return "Offline variant refused global action outside $requiredTargetPackage"
            }
            return null
        }

        // All UI actions require live geometry + display/window/package identity match.
        if (!liveGeometry.contentVisible || !liveGeometry.geometryVerified) {
            return "Live capture geometry/visibility unverified before side effect"
        }
        if (liveGeometry.displayId != target.displayId ||
            liveGeometry.width != target.displayWidth.toInt() ||
            liveGeometry.height != target.displayHeight.toInt() ||
            liveGeometry.rotationDegrees != target.rotationDegrees
        ) {
            return "Live display geometry or rotation changed before side effect"
        }
        if (liveSignature == null) {
            return "Missing verified live active application window signature before side effect"
        }
        if (target.windowId < 0 ||
            liveSignature.windowId != target.windowId ||
            liveSignature.displayId != target.displayId ||
            target.packageName.isEmpty() ||
            !liveSignature.packageName.equals(target.packageName, ignoreCase = true)
        ) {
            return "Live window/display/package mismatch before side effect"
        }

        if (selfPackage != null &&
            (target.packageName.equals(selfPackage, ignoreCase = true) ||
                liveSignature.packageName.equals(selfPackage, ignoreCase = true))
        ) {
            return "Self package window cannot receive UI actions"
        }

        if (requiredTargetPackage != null) {
            if (!target.packageName.equals(requiredTargetPackage, ignoreCase = true) ||
                !liveSignature.packageName.equals(requiredTargetPackage, ignoreCase = true)
            ) {
                return "Offline variant refused UI action outside $requiredTargetPackage"
            }
        }

        val segment: IntArray? = when (action) {
            is AgentAction.Swipe -> intArrayOf(action.startX, action.startY, action.endX, action.endY)
            is AgentAction.Scroll -> intArrayOf(action.startX, action.startY, action.endX, action.endY)
            else -> null
        }
        if (segment != null) {
            val sx = segment[0]
            val sy = segment[1]
            val ex = segment[2]
            val ey = segment[3]
            if (activeWindowBounds == null ||
                !rectContainsPoint(activeWindowBounds, sx, sy) ||
                !rectContainsPoint(activeWindowBounds, ex, ey)
            ) {
                return "Gesture trajectory exits verified active target window bounds before dispatch"
            }
            if (hudBounds != null && rectIntersectsSegment(hudBounds, sx, sy, ex, ey)) {
                return "Gesture trajectory intersects HUD bounds before dispatch"
            }
            for (rect in foreignWindowAndOverlayRects) {
                if (rectIntersectsSegment(rect, sx, sy, ex, ey)) {
                    return "Trajectory intersects foreign window or overlay before dispatch"
                }
            }
        }

        return null
    }

    private fun orient(ax: Long, ay: Long, bx: Long, by: Long, cx: Long, cy: Long): Int {
        val cross = (bx - ax).toDouble() * (cy - ay).toDouble() - (by - ay).toDouble() * (cx - ax).toDouble()
        return when {
            cross > 0.0 -> 1
            cross < 0.0 -> -1
            else -> {
                // Disambiguate rare large-coordinate ties using exact BigInteger-free split check.
                val lhs = (bx - ax) * (cy - ay)
                val rhs = (by - ay) * (cx - ax)
                lhs.compareTo(rhs)
            }
        }
    }

    private fun pointOnSegment(px: Long, py: Long, ax: Long, ay: Long, bx: Long, by: Long): Boolean =
        px in minOf(ax, bx)..maxOf(ax, bx) && py in minOf(ay, by)..maxOf(ay, by)

    private fun segmentsIntersect(
        ax: Long,
        ay: Long,
        bx: Long,
        by: Long,
        cx: Long,
        cy: Long,
        dx: Long,
        dy: Long,
    ): Boolean {
        val o1 = orient(ax, ay, bx, by, cx, cy)
        val o2 = orient(ax, ay, bx, by, dx, dy)
        val o3 = orient(cx, cy, dx, dy, ax, ay)
        val o4 = orient(cx, cy, dx, dy, bx, by)

        if (o1 != o2 && o3 != o4) return true
        if (o1 == 0 && pointOnSegment(cx, cy, ax, ay, bx, by)) return true
        if (o2 == 0 && pointOnSegment(dx, dy, ax, ay, bx, by)) return true
        if (o3 == 0 && pointOnSegment(ax, ay, cx, cy, dx, dy)) return true
        if (o4 == 0 && pointOnSegment(bx, by, cx, cy, dx, dy)) return true
        return false
    }
}
