package dev.agentdroid

import dev.agentdroid.uniffi.UiRect
import dev.agentdroid.uniffi.UiWindowKind

/**
 * Pure JVM-testable interactive window snapshot and deterministic privacy-first classifier.
 *
 * Priority order:
 * 1. Protected windows/overlays/nodes (ALWAYS highest priority, fail-closed, never retried).
 * 2. Effective runtime accessibility flags/capabilities (`retrieveContent`, `retrieveWindows`).
 * 3. Window list failures (`WIN_EXC`, `WIN_EMPTY`).
 * 4. Active application window sub-causes (`WIN_ZERO_APP`, `WIN_MULTI_APP`, `ROOT_EXC`,
 *    `ROOT_NULL`, `WIN_NEG_ID`, `DISP_MISMATCH`, `PKG_EMPTY`, `PKG_SELF`).
 */
data class ObservedWindowInfo(
    val kind: UiWindowKind,
    val windowId: Int,
    val displayId: Int,
    val isActive: Boolean,
    val isFocused: Boolean,
    val layer: Int,
    val bounds: UiRect,
    val rootPresent: Boolean,
    val rootThrewException: Boolean,
    val rootPackage: String,
    val windowTitle: String,
    val rootChildCount: Int,
)

data class WindowClassification(
    val code: DiagCode,
    val signature: WindowSignature?,
    val activeWindowBounds: UiRect?,
    val activeWindowLayer: Int,
    val activeAppWindowCount: Int,
    val capabilities: AccessibilityCapabilityBits,
    val counts: WindowCategoryCounts,
)

object WindowClassifier {

    private val CREDENTIAL_MARKERS = arrayOf(
        "keyguard",
        "lockscreen",
        "lock screen",
        "biometric",
        "credential",
        "autofill",
        "passkey",
        "fingerprint",
        "face unlock",
    )

    private fun hasCredentialMarker(titleLower: String): Boolean =
        CREDENTIAL_MARKERS.any { titleLower.contains(it) }

    fun classify(
        serviceConnected: Boolean,
        capabilities: AccessibilityCapabilityBits,
        windowsThrewException: Boolean,
        windowsNullOrEmpty: Boolean,
        expectedDisplayId: Int,
        displayHeightPx: Int,
        selfPackage: String,
        observedWindows: List<ObservedWindowInfo>,
        nodeProtectedCode: DiagCode? = null,
    ): WindowClassification {
        val activeApps = observedWindows.filter {
            it.isActive && it.kind == UiWindowKind.APPLICATION
        }
        val overlayCount = observedWindows.count {
            it.kind == UiWindowKind.INPUT_METHOD ||
                it.kind == UiWindowKind.ACCESSIBILITY_OVERLAY ||
                it.kind == UiWindowKind.SPLIT_SCREEN_DIVIDER
        }
        val systemCount = observedWindows.count { it.kind == UiWindowKind.SYSTEM }
        val counts = WindowCategoryCounts(
            activeApp = activeApps.size,
            overlay = overlayCount,
            system = systemCount,
        )

        fun result(
            code: DiagCode,
            signature: WindowSignature? = null,
            activeBounds: UiRect? = null,
            activeLayer: Int = 0,
        ): WindowClassification = WindowClassification(
            code = code,
            signature = signature,
            activeWindowBounds = activeBounds,
            activeWindowLayer = activeLayer,
            activeAppWindowCount = activeApps.size,
            capabilities = capabilities,
            counts = counts,
        )

        // 1. Protected ALWAYS takes priority over capability/enumeration/window-count failures.
        if (nodeProtectedCode != null && nodeProtectedCode.isProtected) {
            return result(nodeProtectedCode)
        }
        for (w in observedWindows) {
            val isSelf = selfPackage.isNotEmpty() && w.rootPackage.equals(selfPackage, ignoreCase = true)
            if (isSelf) continue
            val titleLow = w.windowTitle.lowercase()
            val height = (w.bounds.bottom - w.bounds.top)
            val width = (w.bounds.right - w.bounds.left)
            if (width <= 0 || height <= 0) continue

            if (hasCredentialMarker(titleLow)) {
                return result(DiagCode.PROT_CRED)
            }
            if (w.kind == UiWindowKind.SYSTEM && displayHeightPx > 0) {
                val isFullScreenSystem = height >= (displayHeightPx * 80) / 100
                val isNotificationOrLock = titleLow.contains("notification") ||
                    titleLow.contains("lock") ||
                    titleLow.contains("shade")
                val isActiveSystemUiOverlay = w.rootPackage.equals("com.android.systemui", ignoreCase = true) &&
                    w.rootChildCount > 0 &&
                    (w.isActive || w.isFocused)
                if (isFullScreenSystem && (isNotificationOrLock || isActiveSystemUiOverlay)) {
                    return result(DiagCode.PROT_SYS_SHADE)
                }
            }
        }

        // 2. Effective runtime service state & capability/flag bits.
        if (!serviceConnected) {
            return result(DiagCode.A11Y_DISCONNECTED)
        }
        if (!capabilities.retrieveContent) {
            return result(DiagCode.CAP_NO_CNT)
        }
        if (!capabilities.retrieveWindows) {
            return result(DiagCode.CAP_NO_WIN)
        }

        // 3. Interactive window list failures.
        if (windowsThrewException) {
            return result(DiagCode.WIN_EXC)
        }
        if (windowsNullOrEmpty) {
            return result(DiagCode.WIN_EMPTY)
        }

        // 4. Specific active application window checks.
        if (activeApps.isEmpty()) {
            return result(DiagCode.WIN_ZERO_APP)
        }
        if (activeApps.size > 1) {
            return result(DiagCode.WIN_MULTI_APP)
        }

        val w = activeApps[0]
        if (w.rootThrewException) {
            return result(DiagCode.ROOT_EXC)
        }
        if (!w.rootPresent) {
            return result(DiagCode.ROOT_NULL)
        }
        if (w.windowId < 0) {
            return result(DiagCode.WIN_NEG_ID)
        }
        if (w.displayId < 0 || w.displayId != expectedDisplayId) {
            return result(DiagCode.DISP_MISMATCH)
        }
        val pkg = w.rootPackage.trim()
        if (pkg.isEmpty()) {
            return result(DiagCode.PKG_EMPTY)
        }
        if (selfPackage.isNotEmpty() && pkg.equals(selfPackage, ignoreCase = true)) {
            return result(DiagCode.PKG_SELF)
        }

        val validBounds = if (w.bounds.right > w.bounds.left && w.bounds.bottom > w.bounds.top) {
            w.bounds
        } else {
            null
        }
        return result(
            code = DiagCode.OK,
            signature = WindowSignature(
                windowId = w.windowId,
                displayId = w.displayId,
                packageName = pkg,
            ),
            activeBounds = validBounds,
            activeLayer = w.layer,
        )
    }
}
