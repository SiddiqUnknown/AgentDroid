package dev.agentdroid

import dev.agentdroid.uniffi.UiRect
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure JVM-testable scroll/swipe planner that keeps trajectories inside the verified active window,
 * away from Android 14 edge-back zones, system bars, IME keyboards, foreign windows, and HUD.
 */
object GestureTrajectoryPlanner {

    private const val MIN_USABLE_SPAN_PX = 160
    private const val MIN_REMAINDER_PX = 80
    private const val MIN_CROSS_AXIS_PX = 120
    private const val OBSTACLE_PAD_PX = 16
    private const val SCROLL_END_PAD_PX = 16
    private const val MIN_GESTURE_PX = 80
    private const val MAX_GESTURE_PX = 2000

    enum class AxisBias {
        VERTICAL,
        HORIZONTAL,
        BALANCED,
    }

    fun computeSafeContentRect(
        displayWidth: Int,
        displayHeight: Int,
        activeWindowBounds: UiRect?,
        hudBounds: UiRect?,
        blockedRects: List<UiRect>,
        axisBias: AxisBias = AxisBias.BALANCED,
    ): UiRect? {
        if (displayWidth < MIN_REMAINDER_PX || displayHeight < MIN_REMAINDER_PX) return null
        val maxX = displayWidth - 1
        val maxY = displayHeight - 1
        val base = activeWindowBounds ?: UiRect(0, 0, displayWidth, displayHeight)
        var cur = UiRect(
            left = base.left.coerceIn(0, maxX),
            top = base.top.coerceIn(0, maxY),
            right = base.right.coerceIn(0, maxX),
            bottom = base.bottom.coerceIn(0, maxY),
        )
        if (cur.right - cur.left < MIN_REMAINDER_PX || cur.bottom - cur.top < MIN_REMAINDER_PX) {
            return null
        }

        val edgeX = (displayWidth * 0.08f).toInt().coerceIn(48, 110)
        val edgeTop = (displayHeight * 0.06f).toInt().coerceIn(48, 140)
        val edgeBottom = (displayHeight * 0.06f).toInt().coerceIn(48, 140)

        val insetLeft = maxOf(cur.left, edgeX)
        val insetRight = minOf(cur.right, maxX - edgeX)
        if (insetRight - insetLeft >= MIN_USABLE_SPAN_PX) {
            cur = cur.copy(left = insetLeft, right = insetRight)
        }
        val insetTop = maxOf(cur.top, edgeTop)
        val insetBottom = minOf(cur.bottom, maxY - edgeBottom)
        if (insetBottom - insetTop >= MIN_USABLE_SPAN_PX) {
            cur = cur.copy(top = insetTop, bottom = insetBottom)
        }

        val obstacles = if (hudBounds != null) blockedRects + hudBounds else blockedRects
        for (raw in obstacles) {
            if (raw.right <= raw.left || raw.bottom <= raw.top) continue
            val obsLeft = (raw.left - OBSTACLE_PAD_PX).coerceAtLeast(0)
            val obsTop = (raw.top - OBSTACLE_PAD_PX).coerceAtLeast(0)
            val obsRight = (raw.right + OBSTACLE_PAD_PX).coerceAtMost(maxX)
            val obsBottom = (raw.bottom + OBSTACLE_PAD_PX).coerceAtMost(maxY)
            if (obsRight < cur.left || obsLeft > cur.right || obsBottom < cur.top || obsTop > cur.bottom) {
                continue
            }

            val candidates = ArrayList<UiRect>(4)
            addIfUsable(candidates, cur.left, cur.top, cur.right, obsTop - 1)
            addIfUsable(candidates, cur.left, obsBottom + 1, cur.right, cur.bottom)
            addIfUsable(candidates, cur.left, cur.top, obsLeft - 1, cur.bottom)
            addIfUsable(candidates, obsRight + 1, cur.top, cur.right, cur.bottom)

            if (candidates.isEmpty()) return null
            cur = pickBestCandidate(candidates, axisBias, cur.right - cur.left, cur.bottom - cur.top)
        }
        return cur
    }

    fun normalizeArgs(
        toolName: String,
        argsJson: String,
        displayWidth: Int,
        displayHeight: Int,
        activeWindowBounds: UiRect?,
        hudBounds: UiRect?,
        blockedRects: List<UiRect>,
    ): String {
        if (toolName != "scroll" && toolName != "swipe") return argsJson
        val root = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return argsJson
        }
        return when (toolName) {
            "scroll" -> normalizeScroll(root, argsJson, displayWidth, displayHeight, activeWindowBounds, hudBounds, blockedRects)
            "swipe" -> normalizeSwipe(root, argsJson, displayWidth, displayHeight, activeWindowBounds, hudBounds, blockedRects)
            else -> argsJson
        }
    }

    private fun normalizeScroll(
        root: JSONObject,
        rawArgsJson: String,
        displayWidth: Int,
        displayHeight: Int,
        activeWindowBounds: UiRect?,
        hudBounds: UiRect?,
        blockedRects: List<UiRect>,
    ): String {
        val dir = root.optString("direction", "").trim().lowercase()
        if (dir !in VALID_SCROLL_DIRS) return rawArgsJson
        val vertical = dir == "up" || dir == "down"
        val safe = computeSafeContentRect(
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            activeWindowBounds = activeWindowBounds,
            hudBounds = hudBounds,
            blockedRects = blockedRects,
            axisBias = if (vertical) AxisBias.VERTICAL else AxisBias.HORIZONTAL,
        ) ?: return rawArgsJson

        val safeW = safe.right - safe.left
        val safeH = safe.bottom - safe.top
        val maxFit = (((if (vertical) safeH else safeW) - SCROLL_END_PAD_PX).coerceAtMost(MAX_GESTURE_PX)) and 1.inv()
        if (maxFit < MIN_GESTURE_PX) return rawArgsJson

        val rawDist = optFiniteInt(root, "distance_px")
        val dist = if (rawDist != null) {
            rawDist.coerceIn(MIN_GESTURE_PX, maxFit) and 1.inv()
        } else {
            val target = if (vertical) {
                (safeH * 0.54f).toInt().coerceIn(minOf(220, maxFit), minOf(1250, maxFit))
            } else {
                (safeW * 0.68f).toInt().coerceIn(minOf(220, maxFit), minOf(1200, maxFit))
            }
            (target and 1.inv()).coerceAtLeast(MIN_GESTURE_PX)
        }
        val half = dist / 2
        val rawX = optFiniteInt(root, "x") ?: ((safe.left + safe.right) / 2)
        val rawY = optFiniteInt(root, "y") ?: ((safe.top + safe.bottom) / 2)

        val minCx = if (vertical) safe.left else safe.left + half
        val maxCx = if (vertical) safe.right else safe.right - half
        val minCy = if (vertical) safe.top + half else safe.top
        val maxCy = if (vertical) safe.bottom - half else safe.bottom
        if (minCx > maxCx || minCy > maxCy) return rawArgsJson

        return JSONObject()
            .put("direction", dir)
            .put("x", rawX.coerceIn(minCx, maxCx))
            .put("y", rawY.coerceIn(minCy, maxCy))
            .put("distance_px", dist)
            .toString()
    }

    private fun normalizeSwipe(
        root: JSONObject,
        rawArgsJson: String,
        displayWidth: Int,
        displayHeight: Int,
        activeWindowBounds: UiRect?,
        hudBounds: UiRect?,
        blockedRects: List<UiRect>,
    ): String {
        val startX = optFiniteInt(root, "start_x") ?: return rawArgsJson
        val startY = optFiniteInt(root, "start_y") ?: return rawArgsJson
        val endX = optFiniteInt(root, "end_x") ?: return rawArgsJson
        val endY = optFiniteInt(root, "end_y") ?: return rawArgsJson

        val origDx = (endX - startX).toDouble()
        val origDy = (endY - startY).toDouble()
        val origLen = hypot(origDx, origDy)
        if (origLen < 1.0) return rawArgsJson

        val bias = if (abs(origDy) >= abs(origDx)) AxisBias.VERTICAL else AxisBias.HORIZONTAL
        val safe = computeSafeContentRect(
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            activeWindowBounds = activeWindowBounds,
            hudBounds = hudBounds,
            blockedRects = blockedRects,
            axisBias = bias,
        ) ?: return rawArgsJson

        var sx = startX.coerceIn(safe.left, safe.right)
        var sy = startY.coerceIn(safe.top, safe.bottom)
        var ex = endX.coerceIn(safe.left, safe.right)
        var ey = endY.coerceIn(safe.top, safe.bottom)

        if (origLen >= MIN_GESTURE_PX && hypot((ex - sx).toDouble(), (ey - sy).toDouble()) < MIN_GESTURE_PX) {
            val ux = origDx / origLen
            val uy = origDy / origLen
            val centerX = (safe.left + safe.right) / 2.0
            val centerY = (safe.top + safe.bottom) / 2.0
            val halfSpanX = (safe.right - safe.left) / 2.0
            val halfSpanY = (safe.bottom - safe.top) / 2.0
            val maxHalfX = if (abs(ux) > 1e-6) halfSpanX / abs(ux) else Double.POSITIVE_INFINITY
            val maxHalfY = if (abs(uy) > 1e-6) halfSpanY / abs(uy) else Double.POSITIVE_INFINITY
            val maxHalf = minOf(maxHalfX, maxHalfY)
            val desiredHalf = minOf(origLen / 2.0, maxHalf)
            sx = (centerX - ux * desiredHalf).roundToInt().coerceIn(safe.left, safe.right)
            sy = (centerY - uy * desiredHalf).roundToInt().coerceIn(safe.top, safe.bottom)
            ex = (centerX + ux * desiredHalf).roundToInt().coerceIn(safe.left, safe.right)
            ey = (centerY + uy * desiredHalf).roundToInt().coerceIn(safe.top, safe.bottom)
        }

        val finalLen = hypot((ex - sx).toDouble(), (ey - sy).toDouble())
        val rawDur = optFiniteInt(root, "duration_ms")
        val durationMs = if (rawDur != null) {
            rawDur.coerceIn(160, 2000)
        } else {
            (180 + (finalLen / 8.0).toInt()).coerceIn(220, 420)
        }

        return JSONObject()
            .put("start_x", sx)
            .put("start_y", sy)
            .put("end_x", ex)
            .put("end_y", ey)
            .put("duration_ms", durationMs)
            .toString()
    }

    private fun addIfUsable(out: MutableList<UiRect>, left: Int, top: Int, right: Int, bottom: Int) {
        if (right - left >= MIN_REMAINDER_PX && bottom - top >= MIN_REMAINDER_PX) {
            out.add(UiRect(left, top, right, bottom))
        }
    }

    private fun pickBestCandidate(
        candidates: List<UiRect>,
        axisBias: AxisBias,
        curWidth: Int,
        curHeight: Int,
    ): UiRect = when (axisBias) {
        AxisBias.VERTICAL -> {
            val minW = maxOf(MIN_CROSS_AXIS_PX, (curWidth * 0.45f).toInt())
            val pool = candidates.filter { it.right - it.left >= minW }
            if (pool.isNotEmpty()) {
                pool.maxBy { r ->
                    val w = (r.right - r.left).toLong()
                    val h = (r.bottom - r.top).toLong()
                    h * 1_000_000L + (w * h)
                }
            } else {
                candidates.maxBy { r -> (r.right - r.left).toLong() * (r.bottom - r.top).toLong() }
            }
        }
        AxisBias.HORIZONTAL -> {
            val minH = maxOf(MIN_CROSS_AXIS_PX, (curHeight * 0.45f).toInt())
            val pool = candidates.filter { it.bottom - it.top >= minH }
            if (pool.isNotEmpty()) {
                pool.maxBy { r ->
                    val w = (r.right - r.left).toLong()
                    val h = (r.bottom - r.top).toLong()
                    w * 1_000_000L + (w * h)
                }
            } else {
                candidates.maxBy { r -> (r.right - r.left).toLong() * (r.bottom - r.top).toLong() }
            }
        }
        AxisBias.BALANCED -> candidates.maxBy { r ->
            (r.right - r.left).toLong() * (r.bottom - r.top).toLong()
        }
    }

    private fun optFiniteInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key)
        if (v !is Number) return null
        val d = v.toDouble()
        if (!d.isFinite()) return null
        return d.roundToInt()
    }

    private val VALID_SCROLL_DIRS = setOf("up", "down", "left", "right")
}
