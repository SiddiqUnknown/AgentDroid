package dev.agentdroid

import android.view.View

/**
 * Pure, testable safe-height math and post-layout control viability verifier for the HUD
 * confirmation overlay. If any decision button or STOP is clipped, undersized, obscured,
 * or overlapping after layout, confirmation MUST fail closed.
 */
object HudLayoutGuard {

    private const val MAX_DETAILS_VIEWPORT_FRACTION = 0.42f

    fun computeSafeDetailsMaxHeightPx(
        viewportHeightPx: Int,
        pillHeightPx: Int,
        cardChromeHeightPx: Int,
        topOffsetPx: Int,
        bottomMarginPx: Int,
    ): Int {
        val available = (viewportHeightPx - topOffsetPx - bottomMarginPx - pillHeightPx - cardChromeHeightPx)
            .coerceAtLeast(0)
        val cappedByFraction = (viewportHeightPx * MAX_DETAILS_VIEWPORT_FRACTION).toInt().coerceAtLeast(0)
        return minOf(available, cappedByFraction)
    }

    fun relativeTop(root: View, descendant: View): Int? {
        var top = 0
        var current: View? = descendant
        while (current != null && current !== root) {
            top += current.top
            current = current.parent as? View
        }
        return if (current === root) top else null
    }

    fun relativeLeft(root: View, descendant: View): Int? {
        var left = 0
        var current: View? = descendant
        while (current != null && current !== root) {
            left += current.left
            current = current.parent as? View
        }
        return if (current === root) left else null
    }

    fun verifyPostLayoutControls(
        root: View,
        stopBtn: View,
        cancelBtn: View,
        confirmBtn: View,
        detailsScroll: View,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        topOffsetPx: Int,
        minTouchPx: Int,
        minButtonGapPx: Int,
    ): Boolean {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return false
        if (root.width <= 0 || root.height <= 0) return false
        if (topOffsetPx < 0 || topOffsetPx + root.height > viewportHeightPx + 1) return false
        if (detailsScroll.visibility != View.VISIBLE || detailsScroll.height <= 0) return false

        val buttons = listOf(stopBtn, cancelBtn, confirmBtn)
        for (btn in buttons) {
            if (btn.visibility != View.VISIBLE || !btn.isEnabled || !btn.isClickable) return false
            if (!btn.filterTouchesWhenObscured) return false
            if (btn.width < minTouchPx - 2 || btn.height < minTouchPx - 2) return false
            val l = relativeLeft(root, btn) ?: return false
            val t = relativeTop(root, btn) ?: return false
            val r = l + btn.width
            val b = t + btn.height
            if (l < -1 || r > viewportWidthPx + 1) return false
            if (topOffsetPx + t < -1 || topOffsetPx + b > viewportHeightPx + 1) return false
        }

        val cancelLeft = relativeLeft(root, cancelBtn) ?: return false
        val confirmLeft = relativeLeft(root, confirmBtn) ?: return false
        val cancelRight = cancelLeft + cancelBtn.width
        if (confirmLeft - cancelRight < minButtonGapPx - 2) return false

        return true
    }
}
