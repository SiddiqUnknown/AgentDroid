package dev.agentdroid

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.agentdroid.uniffi.ActionExecutionResult
import dev.agentdroid.uniffi.ActionTargetBinding
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.GlobalNavAction
import dev.agentdroid.uniffi.RawUiNode
import dev.agentdroid.uniffi.ScrollDirection
import dev.agentdroid.uniffi.UiRect
import dev.agentdroid.uniffi.UiTreeMeta
import dev.agentdroid.uniffi.UiWindowKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class WindowSignature(
    val windowId: Int,
    val displayId: Int,
    val packageName: String,
)

data class LiveWindowLayout(
    val signature: WindowSignature?,
    val activeWindowBounds: UiRect?,
    val foreignWindowRects: List<UiRect>,
)

data class CapturedTree(
    val nodes: List<RawUiNode>,
    val meta: UiTreeMeta,
    val classification: WindowClassification,
)

class AgentAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        ensureRuntimeServiceFlags()
        instanceRef.set(this)
    }

    /**
     * Ensures required runtime AccessibilityServiceInfo flags are active on devices/ROMs where
     * XML metadata alone could be partially cleared or overridden on bind.
     */
    private fun ensureRuntimeServiceFlags() {
        try {
            val info = serviceInfo ?: return
            val required = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            if ((info.flags and required) != required) {
                info.flags = info.flags or required
                serviceInfo = info
            }
        } catch (_: Exception) {
        }
    }

    fun readEffectiveCapabilities(): AccessibilityCapabilityBits {
        val info = try {
            serviceInfo
        } catch (_: Exception) {
            null
        }
        val retrieveWindows = info != null &&
            (info.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
        val retrieveContent = info != null &&
            (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT) != 0
        return AccessibilityCapabilityBits(
            retrieveWindows = retrieveWindows,
            retrieveContent = retrieveContent,
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Nodes are queried on demand during active session steps; never retain AccessibilityNodeInfo.
    }

    override fun onInterrupt() {
        // No continuous TTS/feedback state to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instanceRef.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instanceRef.compareAndSet(this, null)
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) &&
            SessionService.isRunning()
        ) {
            SessionService.requestEmergencyStop(
                LocalDiagnostic(DiagPhase.STOP, DiagCode.USER_STOP_VOL),
            )
            return true
        }
        return super.onKeyEvent(event)
    }

    fun observeWindowReadiness(
        expectedDisplayId: Int = Display.DEFAULT_DISPLAY,
        displayHeightPx: Int = 0,
    ): WindowClassification {
        val caps = readEffectiveCapabilities()
        var threw = false
        val winList = try {
            windows
        } catch (_: Exception) {
            threw = true
            null
        }
        val empty = !threw && winList.isNullOrEmpty()
        val observed = ArrayList<ObservedWindowInfo>(winList?.size ?: 0)
        if (!winList.isNullOrEmpty()) {
            for (w in winList) {
                try {
                    val kind = mapWindowKind(w.type)
                    val winId = w.id
                    val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        w.displayId
                    } else {
                        Display.DEFAULT_DISPLAY
                    }
                    val wr = Rect()
                    w.getBoundsInScreen(wr)
                    var rootThrew = false
                    val root = try {
                        w.root
                    } catch (_: Exception) {
                        rootThrew = true
                        null
                    }
                    val rootPresent = root != null
                    var rootChildCount = 0
                    var rootVisible = false
                    val pkg = try {
                        rootChildCount = root?.childCount ?: 0
                        rootVisible = root?.isVisibleToUser ?: false
                        root?.packageName?.toString().orEmpty().trim()
                    } finally {
                        @Suppress("DEPRECATION")
                        try {
                            root?.recycle()
                        } catch (_: Exception) {
                        }
                    }
                    if (kind == UiWindowKind.SYSTEM && !w.isActive && !w.isFocused && rootPresent && !rootVisible) {
                        continue
                    }
                    observed.add(
                        ObservedWindowInfo(
                            kind = kind,
                            windowId = winId,
                            displayId = dispId,
                            isActive = w.isActive,
                            isFocused = w.isFocused,
                            layer = w.layer,
                            bounds = UiRect(wr.left, wr.top, wr.right, wr.bottom),
                            rootPresent = rootPresent,
                            rootThrewException = rootThrew,
                            rootPackage = pkg,
                            windowTitle = capStr(w.title?.toString().orEmpty(), 128),
                            rootChildCount = rootChildCount,
                        ),
                    )
                } finally {
                    @Suppress("DEPRECATION")
                    try {
                        w.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return WindowClassifier.classify(
            serviceConnected = instanceRef.get() === this,
            capabilities = caps,
            windowsThrewException = threw,
            windowsNullOrEmpty = empty,
            expectedDisplayId = expectedDisplayId,
            displayHeightPx = displayHeightPx,
            selfPackage = packageName,
            observedWindows = observed,
        )
    }

    /**
     * Point-in-time verified active application window signature used before and after frame
     * capture. Returns non-null ONLY when interactive window enumeration yields EXACTLY ONE
     * active application window with non-null root, valid windowId >= 0, non-empty non-self
     * packageName, and displayId matching `expectedDisplayId`.
     */
    fun peekActiveWindowSignature(expectedDisplayId: Int = Display.DEFAULT_DISPLAY): WindowSignature? =
        observeWindowReadiness(expectedDisplayId = expectedDisplayId).signature

    /**
     * Lightweight point-in-time snapshot of the verified active window signature, its screen
     * bounds, and all non-self foreign/overlay window rects used right before every OS side effect.
     */
    fun peekLiveWindowLayout(expectedDisplayId: Int = Display.DEFAULT_DISPLAY): LiveWindowLayout {
        val winList = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (winList.isNullOrEmpty()) {
            return LiveWindowLayout(null, null, emptyList())
        }

        data class WinEntry(
            val kind: UiWindowKind,
            val id: Int,
            val dispId: Int,
            val layer: Int,
            val rect: UiRect,
            val isSelf: Boolean,
        )

        val entries = ArrayList<WinEntry>(winList.size)
        var found: WindowSignature? = null
        var activeBounds: UiRect? = null
        var activeLayer = 0
        var activeAppCount = 0

        for (w in winList) {
            try {
                val kind = mapWindowKind(w.type)
                val winId = w.id
                val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    w.displayId
                } else {
                    Display.DEFAULT_DISPLAY
                }
                val layer = w.layer
                val wr = Rect()
                w.getBoundsInScreen(wr)
                val uiRect = UiRect(wr.left, wr.top, wr.right, wr.bottom)
                val root = try {
                    w.root
                } catch (_: Exception) {
                    null
                }
                val pkg = try {
                    root?.packageName?.toString().orEmpty().trim()
                } finally {
                    @Suppress("DEPRECATION")
                    try {
                        root?.recycle()
                    } catch (_: Exception) {
                    }
                }
                val isSelf = pkg.equals(packageName, ignoreCase = true)
                if (wr.width() > 0 && wr.height() > 0) {
                    entries.add(WinEntry(kind, winId, dispId, layer, uiRect, isSelf))
                }
                if (w.isActive && kind == UiWindowKind.APPLICATION) {
                    activeAppCount += 1
                    if (activeAppCount == 1 &&
                        root != null &&
                        winId >= 0 &&
                        dispId == expectedDisplayId &&
                        pkg.isNotEmpty() &&
                        !isSelf
                    ) {
                        found = WindowSignature(windowId = winId, displayId = dispId, packageName = pkg)
                        activeBounds = if (wr.width() > 0 && wr.height() > 0) uiRect else null
                        activeLayer = layer
                    } else {
                        found = null
                        activeBounds = null
                    }
                }
            } finally {
                @Suppress("DEPRECATION")
                try {
                    w.recycle()
                } catch (_: Exception) {
                }
            }
        }

        val activeId = if (activeAppCount == 1) found?.windowId ?: -1 else -1
        val activeDisp = if (activeAppCount == 1) found?.displayId ?: -1 else -1
        val foreign = ArrayList<UiRect>()
        for (e in entries) {
            if (e.isSelf) continue
            val isForeign = e.kind != UiWindowKind.APPLICATION ||
                (activeId >= 0 && e.id != activeId && (e.layer >= activeLayer || e.dispId != activeDisp))
            if (isForeign) {
                foreign.add(e.rect)
            }
        }
        return if (activeAppCount == 1) {
            LiveWindowLayout(found, activeBounds, foreign)
        } else {
            LiveWindowLayout(null, null, foreign)
        }
    }

    /**
     * Captures ALL interactive windows (not just a truncated 240-node `rootInActiveWindow`) so
     * status bar, heads-up notifications, IME soft keyboard, credential/autofill overlays, and
     * multi-window layers are inspected, masked, or fail-closed paused cleanly.
     */
    fun captureTree(
        maxNodes: Int = 2500,
        displayHeightPx: Int = 0,
        expectedDisplayId: Int = Display.DEFAULT_DISPLAY,
    ): CapturedTree {
        val caps = readEffectiveCapabilities()
        val result = ArrayList<RawUiNode>(128)
        val sensitiveOverlayRects = ArrayList<UiRect>()
        val observedWindows = ArrayList<ObservedWindowInfo>()
        data class WindowRecord(
            val kind: UiWindowKind,
            val id: Int,
            val dispId: Int,
            val layer: Int,
            val rect: UiRect,
            val isSelf: Boolean,
        )
        val windowRecords = ArrayList<WindowRecord>()
        var nextIndex = 0u
        var treeTruncated = false
        var windowsInspected = 0u
        var windowsThrew = false
        var windowsNullOrEmpty = false
        var activeRootMissingOrThrew = false

        val interactiveWindows: List<AccessibilityWindowInfo> = try {
            val list = windows
            if (list.isNullOrEmpty()) {
                windowsNullOrEmpty = true
                emptyList()
            } else {
                // Always traverse active APPLICATION window(s) FIRST so background/SystemUI
                // windows can never exhaust the node budget or cause false TREE_TRUNCATED pauses.
                list.sortedBy { w ->
                    if (w.isActive && w.type == AccessibilityWindowInfo.TYPE_APPLICATION) 0 else 1
                }
            }
        } catch (_: Exception) {
            windowsThrew = true
            emptyList()
        }

        if (interactiveWindows.isNotEmpty()) {
            val activeBudget = minOf(2000, maxNodes)
            val secondaryBudget = minOf(250, maxNodes)
            for (win in interactiveWindows) {
                try {
                    windowsInspected += 1u
                    val winKind = mapWindowKind(win.type)
                    val winId = win.id
                    val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        win.displayId
                    } else {
                        Display.DEFAULT_DISPLAY
                    }
                    val winActive = win.isActive
                    val winFocused = win.isFocused
                    val winLayer = win.layer
                    val winTitle = capStr(win.title?.toString().orEmpty(), 128)
                    val wRect = Rect()
                    win.getBoundsInScreen(wRect)
                    val uiWinRect = UiRect(wRect.left, wRect.top, wRect.right, wRect.bottom)

                    var rootThrew = false
                    val root = try {
                        win.root
                    } catch (_: Exception) {
                        rootThrew = true
                        if (winActive && winKind == UiWindowKind.APPLICATION) {
                            activeRootMissingOrThrew = true
                        }
                        null
                    }
                    if (root == null && winActive && winKind == UiWindowKind.APPLICATION) {
                        activeRootMissingOrThrew = true
                    }
                    val rootChildCount = root?.childCount ?: 0
                    val rootVisible = root?.isVisibleToUser ?: false
                    val rootPkg = capStr(root?.packageName?.toString().orEmpty().trim(), 160)

                    // Skip invisible ghost system windows (e.g., HiOS NotificationShade mViewVisibility=0x4).
                    if (winKind == UiWindowKind.SYSTEM && !winActive && !winFocused && root != null && !rootVisible) {
                        continue
                    }

                    observedWindows.add(
                        ObservedWindowInfo(
                            kind = winKind,
                            windowId = winId,
                            displayId = dispId,
                            isActive = winActive,
                            isFocused = winFocused,
                            layer = winLayer,
                            bounds = uiWinRect,
                            rootPresent = root != null,
                            rootThrewException = rootThrew,
                            rootPackage = rootPkg,
                            windowTitle = winTitle,
                            rootChildCount = rootChildCount,
                        ),
                    )

                    // Skip our own app/HUD window from overlay masking; HUD bounds are masked separately.
                    val isSelfWin = rootPkg.equals(packageName, ignoreCase = true)
                    val isFullScreenSystem = winKind == UiWindowKind.SYSTEM &&
                        displayHeightPx > 0 &&
                        wRect.height() >= (displayHeightPx * 80) / 100
                    val isShadeOrProtectedTitle = winTitle.lowercase().let {
                        it.contains("notification") ||
                            it.contains("lock") ||
                            it.contains("shade") ||
                            it.contains("keyguard") ||
                            it.contains("biometric") ||
                            it.contains("credential") ||
                            it.contains("autofill")
                    }
                    val isActiveSystemUi = rootPkg.equals("com.android.systemui", ignoreCase = true) &&
                        rootChildCount > 0 &&
                        (winActive || winFocused)
                    val isTransparentNonShadeSystem = isFullScreenSystem &&
                        !isShadeOrProtectedTitle &&
                        !isActiveSystemUi

                    if (wRect.width() > 0 && wRect.height() > 0 && !isTransparentNonShadeSystem) {
                        windowRecords.add(
                            WindowRecord(winKind, winId, dispId, winLayer, uiWinRect, isSelfWin),
                        )
                    }

                    if (!isSelfWin && wRect.width() > 0 && wRect.height() > 0) {
                        when (winKind) {
                            UiWindowKind.INPUT_METHOD,
                            UiWindowKind.ACCESSIBILITY_OVERLAY,
                            -> sensitiveOverlayRects.add(uiWinRect)
                            UiWindowKind.SYSTEM -> {
                                if (!isFullScreenSystem) {
                                    // Status bar, nav bar, heads-up notification banner -> mask in JPEG.
                                    sensitiveOverlayRects.add(uiWinRect)
                                }
                            }
                            else -> Unit
                        }
                    }

                    if (root != null) {
                        val isActiveAppWin = winActive && winKind == UiWindowKind.APPLICATION
                        val winCap = if (isTransparentNonShadeSystem) {
                            // Never traverse transparent full-screen HiOS overlays (e.g. multiwindow),
                            // otherwise Rust's tree.rs marks 100% of the screen as sensitive (PROT_INSUFF_AREA).
                            0
                        } else if (isActiveAppWin) {
                            activeBudget
                        } else {
                            minOf(secondaryBudget, (maxNodes - result.size).coerceAtLeast(0))
                        }
                        if (winCap > 0) {
                            val traverseResult = traverseWindowRoot(
                                root = root,
                                winId = winId,
                                dispId = dispId,
                                winKind = winKind,
                                winActive = winActive,
                                winFocused = winFocused,
                                winLayer = winLayer,
                                winTitle = winTitle,
                                winBounds = uiWinRect,
                                result = result,
                                startIndex = nextIndex,
                                maxNodes = result.size + winCap,
                            )
                            nextIndex = traverseResult.nextIndex
                            if (isActiveAppWin && traverseResult.truncated) {
                                treeTruncated = true
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            try {
                                root.recycle()
                            } catch (_: Exception) {
                            }
                        }
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    try {
                        win.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val nodeProtectedCode = detectProtectedNodeCode(result, packageName)
        val classification = WindowClassifier.classify(
            serviceConnected = instanceRef.get() === this,
            capabilities = caps,
            windowsThrewException = windowsThrew,
            windowsNullOrEmpty = windowsNullOrEmpty,
            expectedDisplayId = expectedDisplayId,
            displayHeightPx = displayHeightPx,
            selfPackage = packageName,
            observedWindows = observedWindows,
            nodeProtectedCode = nodeProtectedCode,
        )

        val sig = classification.signature
        val activeWindowId = sig?.windowId ?: -1
        val activeDisplayId = sig?.displayId ?: -1
        val activePackage = sig?.packageName.orEmpty()
        val activeWindowBounds = classification.activeWindowBounds
        val activeWindowLayer = classification.activeWindowLayer
        val activeAppWindowCount = classification.activeAppWindowCount.toUInt()
        val windowEnumerationComplete = !windowsThrew && !windowsNullOrEmpty && !activeRootMissingOrThrew
        val protectedWindowDetected = classification.code.isProtected
        val protectedWindowReason = if (protectedWindowDetected) {
            "STEP:${classification.code.name} ${classification.code.shortMessage}"
        } else {
            ""
        }

        val foreignWindowRects = ArrayList<UiRect>()
        for (rec in windowRecords) {
            if (rec.isSelf) continue
            val isForeign = rec.kind != UiWindowKind.APPLICATION ||
                (activeWindowId >= 0 && rec.id != activeWindowId &&
                    (rec.layer >= activeWindowLayer || rec.dispId != activeDisplayId))
            if (isForeign) {
                foreignWindowRects.add(rec.rect)
            }
        }

        val meta = UiTreeMeta(
            activeWindowId = activeWindowId,
            activeDisplayId = activeDisplayId,
            activePackage = activePackage,
            activeAppWindowCount = activeAppWindowCount,
            treeTruncated = treeTruncated,
            windowsInspected = windowsInspected,
            windowEnumerationComplete = windowEnumerationComplete,
            provenanceVerified = windowEnumerationComplete && classification.code == DiagCode.OK,
            protectedWindowDetected = protectedWindowDetected,
            protectedWindowReason = protectedWindowReason,
            sensitiveOverlayRects = sensitiveOverlayRects,
            activeWindowBounds = activeWindowBounds,
            foreignWindowRects = foreignWindowRects,
            windowChangedDuringCapture = false,
            frameGeneration = 0uL,
            frameTimestampNs = 0L,
        )
        return CapturedTree(nodes = result, meta = meta, classification = classification)
    }

    private fun detectProtectedNodeCode(nodes: List<RawUiNode>, selfPackage: String): DiagCode? {
        val sysMarkers = arrayOf(
            "keyguard",
            "lockscreen",
            "biometric",
            "fingerprint",
            "faceunlock",
            "credential",
            "autofill",
            "passkey",
            "notification_shade",
            "status_bar_expanded",
        )
        for (node in nodes) {
            // Hidden or zero-area SystemUI nodes (e.g. collapsed notification_shade / keyguard
            // containers present on Android 14 / HiOS) must NOT trigger false PROT_CRED pauses.
            if (!node.visible || node.bounds.right <= node.bounds.left || node.bounds.bottom <= node.bounds.top) {
                continue
            }
            if (node.packageName.equals(selfPackage, ignoreCase = true)) continue
            val pkgLow = node.packageName.lowercase()
            val titleLow = node.windowTitle.lowercase()
            val idLow = node.viewId.lowercase()
            val clsLow = node.className.lowercase()
            val isSysOrGms = pkgLow.contains("systemui") ||
                pkgLow == "android" ||
                pkgLow.contains("biometric") ||
                pkgLow.contains("gms") ||
                node.windowKind == UiWindowKind.SYSTEM ||
                node.windowKind == UiWindowKind.ACCESSIBILITY_OVERLAY
            if (isSysOrGms && sysMarkers.any { titleLow.contains(it) || idLow.contains(it) || clsLow.contains(it) }) {
                return DiagCode.PROT_CRED
            }
            if (titleLow.contains("biometric") ||
                titleLow.contains("passkey") ||
                titleLow.contains("autofill") ||
                titleLow.contains("credential manager")
            ) {
                return DiagCode.PROT_CRED
            }
        }
        return null
    }

    private data class TraverseResult(val nextIndex: UInt, val truncated: Boolean)

    private fun traverseWindowRoot(
        root: AccessibilityNodeInfo,
        winId: Int,
        dispId: Int,
        winKind: UiWindowKind,
        winActive: Boolean,
        winFocused: Boolean,
        winLayer: Int,
        winTitle: String,
        winBounds: UiRect,
        result: ArrayList<RawUiNode>,
        startIndex: UInt,
        maxNodes: Int,
    ): TraverseResult {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, UInt?>>()
        queue.add(root to null)
        var nextIndex = startIndex
        var truncated = false

        try {
            while (queue.isNotEmpty()) {
                if (result.size >= maxNodes) {
                    truncated = true
                    break
                }
                val (node, parentIndex) = queue.removeFirst()
                try {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val inputType = node.inputType
                    val passwordVariation = isPasswordInputType(inputType)
                    val isPwd = node.isPassword || passwordVariation
                    val isSens = isPwd || (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            node.isAccessibilityDataSensitive
                        )
                    val isVisible = node.isVisibleToUser
                    val childCount = node.childCount

                    // Skip invisible zero-child non-sensitive leaf nodes so they don't waste the budget.
                    if (!isVisible && childCount == 0 && !isPwd && !isSens) {
                        continue
                    }

                    val myIndex = nextIndex
                    nextIndex += 1u

                    result.add(
                        RawUiNode(
                            index = myIndex,
                            parentIndex = parentIndex,
                            windowId = winId,
                            displayId = dispId,
                            windowKind = winKind,
                            windowActive = winActive,
                            windowFocused = winFocused,
                            windowLayer = winLayer,
                            windowTitle = winTitle,
                            packageName = capStr(node.packageName?.toString().orEmpty(), 160),
                            className = capStr(node.className?.toString().orEmpty(), 160),
                            viewId = capStr(node.viewIdResourceName.orEmpty(), 160),
                            text = if (isPwd) "" else capStr(node.text?.toString().orEmpty(), 256),
                            contentDesc = if (isPwd) "" else capStr(node.contentDescription?.toString().orEmpty(), 256),
                            bounds = clampNodeBoundsToWindow(
                                nodeBounds = UiRect(
                                    left = rect.left,
                                    top = rect.top,
                                    right = rect.right,
                                    bottom = rect.bottom,
                                ),
                                winBounds = winBounds,
                                winKind = winKind,
                            ),
                            clickable = node.isClickable,
                            editable = node.isEditable,
                            scrollable = node.isScrollable,
                            visible = isVisible,
                            focused = node.isFocused,
                            password = isPwd,
                            sensitive = isSens,
                        ),
                    )

                    for (i in 0 until childCount) {
                        if (result.size + queue.size >= maxNodes) {
                            truncated = true
                            break
                        }
                        val child = node.getChild(i)
                        if (child != null) {
                            queue.add(child to myIndex)
                        }
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    try {
                        node.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                val (remaining, _) = queue.removeFirst()
                @Suppress("DEPRECATION")
                try {
                    remaining.recycle()
                } catch (_: Exception) {
                }
            }
        }
        return TraverseResult(nextIndex = nextIndex, truncated = truncated)
    }

    fun executeAction(
        action: AgentAction,
        target: ActionTargetBinding,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String? = { null },
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before execution")
        }
        preDispatchGuard()?.let { reason ->
            return ActionExecutionResult(success = false, message = "Blocked before dispatch: $reason")
        }
        return when (action) {
            is AgentAction.Tap -> dispatchPointGesture(action.x, action.y, 70L, isCancelled, preDispatchGuard)
            is AgentAction.TapNode -> executeTapNode(action, target, isCancelled, preDispatchGuard)
            is AgentAction.LongPress -> dispatchPointGesture(
                action.x,
                action.y,
                action.durationMs.toLong().coerceIn(400L, 3000L),
                isCancelled,
                preDispatchGuard,
            )
            is AgentAction.Swipe -> dispatchSwipeGesture(
                action.startX,
                action.startY,
                action.endX,
                action.endY,
                action.durationMs.toLong().coerceIn(100L, 2000L),
                isCancelled,
                preDispatchGuard,
            )
            is AgentAction.Scroll -> executeScroll(action, target, isCancelled, preDispatchGuard)
            is AgentAction.TypeText -> executeTypeText(action, target, isCancelled, preDispatchGuard)
            is AgentAction.GlobalAction -> executeGlobalAction(action.action, isCancelled, preDispatchGuard)
            is AgentAction.OpenApp -> executeOpenApp(action.packageName, isCancelled, preDispatchGuard)
            is AgentAction.Wait -> executeWait(action.durationMs.toLong(), isCancelled)
            is AgentAction.Done -> ActionExecutionResult(success = true, message = action.summary)
        }
    }

    /**
     * Prefers direct `ACTION_SCROLL_FORWARD` / `ACTION_SCROLL_BACKWARD` on a bound live scrollable
     * node inside the exact verified target window/package, falling back to the Rust-validated
     * gesture trajectory with a final `preDispatchGuard()` right before `dispatchGesture`.
     */
    private fun executeScroll(
        action: AgentAction.Scroll,
        target: ActionTargetBinding,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        val scrollActionId = when (action.direction) {
            ScrollDirection.DOWN -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            ScrollDirection.UP -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> 0
        }
        if (scrollActionId != 0 && target.windowId >= 0 && target.packageName.isNotEmpty()) {
            val liveNode = findBoundLiveNode(target, requireEditable = false)
            if (liveNode != null) {
                var cur: AccessibilityNodeInfo? = liveNode
                var depth = 0
                while (cur != null && depth < 4) {
                    try {
                        val sameWin = cur.windowId == target.windowId
                        val samePkg = cur.packageName?.toString().orEmpty()
                            .equals(target.packageName, ignoreCase = true)
                        val supportsScroll = cur.isScrollable ||
                            cur.actionList.any { it.id == scrollActionId }
                        if (sameWin && samePkg && supportsScroll && !isNodeLiveSensitive(cur)) {
                            if (isCancelled()) {
                                return ActionExecutionResult(success = false, message = "Cancelled before ACTION_SCROLL")
                            }
                            preDispatchGuard()?.let { reason ->
                                return ActionExecutionResult(success = false, message = "Blocked before ACTION_SCROLL: $reason")
                            }
                            if (cur.performAction(scrollActionId)) {
                                return ActionExecutionResult(
                                    success = true,
                                    message = "Performed direct ACTION_SCROLL (${action.direction})",
                                )
                            }
                            break
                        }
                        val next = cur.parent
                        @Suppress("DEPRECATION")
                        try {
                            cur.recycle()
                        } catch (_: Exception) {
                        }
                        cur = next
                        depth += 1
                    } catch (_: Exception) {
                        @Suppress("DEPRECATION")
                        try {
                            cur.recycle()
                        } catch (_: Exception) {
                        }
                        cur = null
                    }
                }
                if (cur != null) {
                    @Suppress("DEPRECATION")
                    try {
                        cur.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return dispatchSwipeGesture(
            action.startX,
            action.startY,
            action.endX,
            action.endY,
            action.durationMs.toLong().coerceIn(100L, 2000L),
            isCancelled,
            preDispatchGuard,
        )
    }

    /**
     * Executes TapNode via direct `ACTION_CLICK` on the live validated AccessibilityNodeInfo when
     * supported, falling back to coordinate gesture ONLY if the live node exists, does not support
     * ACTION_CLICK, and still passes cancellation, `preDispatchGuard()`, and bounds checks.
     */
    private fun executeTapNode(
        action: AgentAction.TapNode,
        target: ActionTargetBinding,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before tap_node")
        }
        val liveNode = findBoundLiveNode(target, requireEditable = false)
            ?: return ActionExecutionResult(
                success = false,
                message = "Target node ${action.nodeId} no longer matches live Accessibility tree",
            )
        try {
            if (isNodeLiveSensitive(liveNode)) {
                return ActionExecutionResult(
                    success = false,
                    message = "Refused tapping sensitive live node",
                )
            }
            if (isCancelled()) {
                return ActionExecutionResult(success = false, message = "Cancelled before ACTION_CLICK")
            }

            // Try direct ACTION_CLICK on the live node itself if clickable / supports ACTION_CLICK.
            val supportsClick = liveNode.isClickable ||
                liveNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (supportsClick) {
                preDispatchGuard()?.let { reason ->
                    return ActionExecutionResult(success = false, message = "Blocked before ACTION_CLICK: $reason")
                }
                if (liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return ActionExecutionResult(
                        success = true,
                        message = "Performed direct ACTION_CLICK on ${action.nodeId}",
                    )
                }
            }

            // Check immediate clickable parent inside the exact same window/package if child is non-clickable label.
            var parent = liveNode.parent
            var depth = 0
            while (parent != null && depth < 3) {
                try {
                    val sameWindow = target.windowId < 0 || parent.windowId == target.windowId
                    val samePkg = target.packageName.isEmpty() ||
                        parent.packageName?.toString().orEmpty() == target.packageName
                    if (sameWindow && samePkg && !isNodeLiveSensitive(parent) && parent.isClickable) {
                        if (isCancelled()) {
                            return ActionExecutionResult(success = false, message = "Cancelled before parent ACTION_CLICK")
                        }
                        preDispatchGuard()?.let { reason ->
                            return ActionExecutionResult(success = false, message = "Blocked before parent ACTION_CLICK: $reason")
                        }
                        if (parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return ActionExecutionResult(
                                success = true,
                                message = "Performed direct ACTION_CLICK on clickable parent of ${action.nodeId}",
                            )
                        }
                        break
                    }
                    val next = parent.parent
                    @Suppress("DEPRECATION")
                    try {
                        parent.recycle()
                    } catch (_: Exception) {
                    }
                    parent = next
                    depth += 1
                } catch (_: Exception) {
                    @Suppress("DEPRECATION")
                    try {
                        parent.recycle()
                    } catch (_: Exception) {
                    }
                    parent = null
                }
            }
            if (parent != null) {
                @Suppress("DEPRECATION")
                try {
                    parent.recycle()
                } catch (_: Exception) {
                }
            }

            // Fallback to gesture ONLY when live node is still present & contains validated coordinates.
            val rect = Rect()
            liveNode.getBoundsInScreen(rect)
            if (!rect.contains(action.x, action.y)) {
                return ActionExecutionResult(
                    success = false,
                    message = "Live node bounds shifted away from validated coordinates",
                )
            }
            return dispatchPointGesture(action.x, action.y, 70L, isCancelled, preDispatchGuard)
        } finally {
            @Suppress("DEPRECATION")
            try {
                liveNode.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun dispatchPointGesture(
        x: Int,
        y: Int,
        durationMs: Long,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before gesture dispatch")
        }
        if (x < 0 || y < 0) {
            return ActionExecutionResult(success = false, message = "Negative gesture coordinates")
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchAndAwaitGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            durationMs + 1500L,
            isCancelled,
            preDispatchGuard,
        )
    }

    private fun dispatchSwipeGesture(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before swipe dispatch")
        }
        if (startX < 0 || startY < 0 || endX < 0 || endY < 0) {
            return ActionExecutionResult(success = false, message = "Negative swipe coordinates")
        }
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchAndAwaitGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            durationMs + 1500L,
            isCancelled,
            preDispatchGuard,
        )
    }

    /**
     * Dispatches a gesture via AccessibilityService and awaits completion in short cancellable slices.
     * Note: once Android OS accepts `dispatchGesture()`, the OS compositor/input pipeline may still
     * finish the already-dispatched stroke even if Stop is pressed mid-stroke; subsequent actions
     * are immediately blocked.
     */
    private fun dispatchAndAwaitGesture(
        gesture: GestureDescription,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before dispatchGesture")
        }
        preDispatchGuard()?.let { reason ->
            return ActionExecutionResult(success = false, message = "Blocked before dispatchGesture: $reason")
        }
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    cancelled.set(true)
                    latch.countDown()
                }
            },
            mainHandler,
        )

        if (!dispatched) {
            return ActionExecutionResult(
                success = false,
                message = "AccessibilityService rejected dispatchGesture",
            )
        }

        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (isCancelled()) {
                return ActionExecutionResult(
                    success = false,
                    message = "Cancelled while awaiting gesture completion",
                )
            }
            try {
                if (latch.await(50L, TimeUnit.MILLISECONDS)) {
                    break
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ActionExecutionResult(
                    success = false,
                    message = "Interrupted while awaiting gesture completion",
                )
            }
        }

        return when {
            completed.get() -> ActionExecutionResult(success = true, message = "Gesture completed")
            cancelled.get() -> ActionExecutionResult(success = false, message = "Gesture cancelled by system")
            else -> ActionExecutionResult(success = false, message = "Gesture callback timed out")
        }
    }

    /**
     * Safe TypeText execution:
     * - Requires matching live editable non-sensitive node bound to `target`
     * - Never blindly taps non-editable coordinates
     * - Never falls back to arbitrary focused fields
     * - Never uses system clipboard paste
     * - Never swallows InterruptedException and re-checks cancellation before every side effect
     */
    private fun executeTypeText(
        action: AgentAction.TypeText,
        target: ActionTargetBinding,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (action.sensitiveTarget) {
            return ActionExecutionResult(
                success = false,
                message = "Refused typing into sensitive target",
            )
        }
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before type_text")
        }

        val liveTarget = findBoundLiveNode(target, requireEditable = true)
            ?: return ActionExecutionResult(
                success = false,
                message = "Bound live editable text field not found or changed",
            )

        try {
            if (!liveTarget.isEditable || isNodeLiveSensitive(liveTarget)) {
                return ActionExecutionResult(
                    success = false,
                    message = "Refused typing into non-editable or sensitive field",
                )
            }

            if (!liveTarget.isFocused) {
                if (isCancelled()) {
                    return ActionExecutionResult(success = false, message = "Cancelled before focus")
                }
                preDispatchGuard()?.let { reason ->
                    return ActionExecutionResult(success = false, message = "Blocked before focus: $reason")
                }
                val focused = liveTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                    liveTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!focused) {
                    return ActionExecutionResult(
                        success = false,
                        message = "Failed to focus verified editable field",
                    )
                }
                // Cancellable short settle wait; never swallow InterruptedException.
                val waitEnd = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(80L)
                while (System.nanoTime() < waitEnd) {
                    if (isCancelled()) {
                        return ActionExecutionResult(success = false, message = "Cancelled during focus settle")
                    }
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return ActionExecutionResult(success = false, message = "Interrupted during focus settle")
                    }
                }
                liveTarget.refresh()
                if (!liveTarget.isEditable || isNodeLiveSensitive(liveTarget)) {
                    return ActionExecutionResult(
                        success = false,
                        message = "Live field became sensitive or non-editable after focus",
                    )
                }
            }

            if (isCancelled()) {
                return ActionExecutionResult(success = false, message = "Cancelled before ACTION_SET_TEXT")
            }
            preDispatchGuard()?.let { reason ->
                return ActionExecutionResult(success = false, message = "Blocked before ACTION_SET_TEXT: $reason")
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
            }
            if (!liveTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return ActionExecutionResult(
                    success = false,
                    message = "ACTION_SET_TEXT failed on verified editable field (clipboard paste disabled)",
                )
            }
            if (action.submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (isCancelled()) {
                    return ActionExecutionResult(success = false, message = "Cancelled before IME submit")
                }
                preDispatchGuard()?.let { reason ->
                    return ActionExecutionResult(success = false, message = "Blocked before IME submit: $reason")
                }
                val submitted = liveTarget.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id,
                )
                return ActionExecutionResult(
                    success = true,
                    message = if (submitted) {
                        "Text entered and submitted via ACTION_IME_ENTER"
                    } else {
                        "Text entered via ACTION_SET_TEXT (IME Enter unavailable; tap submit button if needed)"
                    },
                )
            }
            return ActionExecutionResult(success = true, message = "Text entered via ACTION_SET_TEXT")
        } finally {
            @Suppress("DEPRECATION")
            try {
                liveTarget.recycle()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Locates the exact live AccessibilityNodeInfo matching `target` (windowId, packageName,
     * viewId, className, bounds within 12px tolerance, and editability/label constraints).
     */
    private fun findBoundLiveNode(
        target: ActionTargetBinding,
        requireEditable: Boolean,
    ): AccessibilityNodeInfo? {
        val roots = ArrayList<AccessibilityNodeInfo>()
        val winList = try {
            windows ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        if (winList.isNotEmpty()) {
            for (w in winList) {
                try {
                    val kind = mapWindowKind(w.type)
                    val dispOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        w.displayId == target.displayId
                    } else {
                        true
                    }
                    val winOk = target.windowId < 0 || w.id == target.windowId
                    if (kind == UiWindowKind.APPLICATION && dispOk && winOk) {
                        w.root?.let { roots.add(it) }
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    try {
                        w.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            rootInActiveWindow?.let { roots.add(it) }
        }

        var match: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.add(it) }

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            var keep = false
            try {
                if (node.isVisibleToUser && (!requireEditable || node.isEditable)) {
                    val pkg = node.packageName?.toString().orEmpty()
                    if (!pkg.equals(packageName, ignoreCase = true) && matchesTargetBinding(node, target, requireEditable)) {
                        match = node
                        keep = true
                        break
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            } finally {
                if (!keep) {
                    @Suppress("DEPRECATION")
                    try {
                        node.recycle()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        while (queue.isNotEmpty()) {
            @Suppress("DEPRECATION")
            try {
                queue.removeFirst().recycle()
            } catch (_: Exception) {
            }
        }
        return match
    }

    private fun matchesTargetBinding(
        node: AccessibilityNodeInfo,
        target: ActionTargetBinding,
        requireEditable: Boolean,
    ): Boolean {
        if (target.windowId >= 0 && node.windowId != target.windowId) return false
        val pkg = node.packageName?.toString().orEmpty()
        if (target.packageName.isNotEmpty() && pkg != target.packageName) return false
        if (target.viewId.isNotEmpty() && node.viewIdResourceName.orEmpty() != target.viewId) return false
        if (target.className.isNotEmpty()) {
            val shortCls = node.className?.toString().orEmpty().substringAfterLast('.')
            if (!shortCls.equals(target.className, ignoreCase = true)) return false
        }
        if (!requireEditable && target.label.isNotEmpty()) {
            val liveText = truncateUtf8Bytes(capStr(node.text?.toString().orEmpty(), 256), 256).trim()
            val liveDesc = truncateUtf8Bytes(capStr(node.contentDescription?.toString().orEmpty(), 256), 256).trim()
            val liveLabel = liveText.ifEmpty { liveDesc }
            if (!liveLabel.equals(target.label, ignoreCase = true)) return false
        }
        val expectedBounds = target.bounds
        if (expectedBounds != null) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (kotlin.math.abs(r.left - expectedBounds.left) > MAX_BOUNDS_DRIFT_PX ||
                kotlin.math.abs(r.top - expectedBounds.top) > MAX_BOUNDS_DRIFT_PX ||
                kotlin.math.abs(r.right - expectedBounds.right) > MAX_BOUNDS_DRIFT_PX ||
                kotlin.math.abs(r.bottom - expectedBounds.bottom) > MAX_BOUNDS_DRIFT_PX
            ) {
                return false
            }
        }
        return true
    }

    private fun isNodeLiveSensitive(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword || isPasswordInputType(node.inputType)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            node.isAccessibilityDataSensitive
        ) {
            return true
        }
        val combined = buildString {
            append(node.viewIdResourceName.orEmpty())
            append(' ')
            append(node.text?.toString().orEmpty())
            append(' ')
            append(node.contentDescription?.toString().orEmpty())
        }.lowercase()
        return LIVE_SENSITIVE_MARKERS.any { combined.contains(it) }
    }

    private fun executeGlobalAction(
        action: GlobalNavAction,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before global action")
        }
        preDispatchGuard()?.let { reason ->
            return ActionExecutionResult(success = false, message = "Blocked before global action: $reason")
        }
        val code = when (action) {
            GlobalNavAction.BACK -> GLOBAL_ACTION_BACK
            GlobalNavAction.HOME -> GLOBAL_ACTION_HOME
            GlobalNavAction.RECENTS -> GLOBAL_ACTION_RECENTS
            GlobalNavAction.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
        }
        val ok = performGlobalAction(code)
        return ActionExecutionResult(
            success = ok,
            message = if (ok) "Performed global action $action" else "Global action $action failed",
        )
    }

    private fun executeOpenApp(
        targetPackage: String,
        isCancelled: () -> Boolean,
        preDispatchGuard: () -> String?,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before open_app")
        }
        if (targetPackage.equals(packageName, ignoreCase = true)) {
            return ActionExecutionResult(
                success = false,
                message = "Blocked opening AgentDroid itself",
            )
        }
        val requiredPkg = SessionFactory.REQUIRED_TARGET_PACKAGE
        if (requiredPkg != null && !targetPackage.equals(requiredPkg, ignoreCase = true)) {
            return ActionExecutionResult(
                success = false,
                message = "Offline variant restricts open_app strictly to $requiredPkg",
            )
        }

        var resolvedPackage = targetPackage
        var launch = packageManager.getLaunchIntentForPackage(targetPackage)
        if (launch == null && requiredPkg == null) {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val installed = try {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(mainIntent, 0).mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty()) return@mapNotNull null
                    val label = try {
                        ri.loadLabel(packageManager)?.toString().orEmpty().trim()
                    } catch (_: Exception) {
                        ""
                    }
                    AppPackageResolver.InstalledApp(pkg, label)
                }
            } catch (_: Exception) {
                emptyList()
            }
            when (val res = AppPackageResolver.resolveBestPackage(targetPackage, installed, packageName)) {
                is AppPackageResolver.Resolution.ExactMatch -> {
                    resolvedPackage = res.packageName
                    launch = packageManager.getLaunchIntentForPackage(resolvedPackage)
                }
                is AppPackageResolver.Resolution.Resolved -> {
                    resolvedPackage = res.packageName
                    launch = packageManager.getLaunchIntentForPackage(resolvedPackage)
                }
                is AppPackageResolver.Resolution.NotFound -> {
                    val hint = if (res.suggestions.isNotEmpty()) {
                        " Try one of: ${res.suggestions.joinToString(", ")}"
                    } else {
                        ""
                    }
                    return ActionExecutionResult(
                        success = false,
                        message = "App package not found or not launchable: $targetPackage.$hint",
                    )
                }
            }
        }

        if (launch == null) {
            return ActionExecutionResult(
                success = false,
                message = "App package not found or not launchable: $targetPackage",
            )
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before startActivity")
        }
        preDispatchGuard()?.let { reason ->
            return ActionExecutionResult(success = false, message = "Blocked before startActivity: $reason")
        }
        return try {
            startActivity(launch)
            ActionExecutionResult(success = true, message = "Launched $resolvedPackage")
        } catch (e: Exception) {
            ActionExecutionResult(success = false, message = "Failed to launch $resolvedPackage: ${e.message}")
        }
    }

    private fun executeWait(durationMs: Long, isCancelled: () -> Boolean): ActionExecutionResult {
        val capped = durationMs.coerceIn(100L, 5000L)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(capped)
        while (System.nanoTime() < deadline) {
            if (isCancelled()) {
                return ActionExecutionResult(success = false, message = "Wait cancelled")
            }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ActionExecutionResult(success = false, message = "Wait interrupted")
            }
        }
        return ActionExecutionResult(success = true, message = "Waited ${capped}ms")
    }

    private fun mapWindowKind(type: Int): UiWindowKind = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> UiWindowKind.APPLICATION
        AccessibilityWindowInfo.TYPE_SYSTEM -> UiWindowKind.SYSTEM
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> UiWindowKind.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> UiWindowKind.ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> UiWindowKind.SPLIT_SCREEN_DIVIDER
        else -> UiWindowKind.UNKNOWN
    }

    private fun capStr(s: String, maxChars: Int): String =
        if (s.length <= maxChars) s else s.substring(0, maxChars)

    private fun truncateUtf8Bytes(s: String, maxBytes: Int): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return s
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end -= 1
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val cls = inputType and InputType.TYPE_MASK_CLASS
        return (cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) || (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    companion object {
        private const val MAX_BOUNDS_DRIFT_PX = 24
        private val LIVE_SENSITIVE_MARKERS = listOf(
            "password",
            "kata sandi",
            "passcode",
            "kode otp",
            "otp",
            "verification code",
            "kode verifikasi",
            "security code",
            "kode keamanan",
            "kode pin",
            "cvv",
            "cvc",
            "seed phrase",
            "recovery phrase",
            "api key",
            "biometric",
        )

        private val instanceRef = AtomicReference<AgentAccessibilityService?>(null)

        fun current(): AgentAccessibilityService? = instanceRef.get()

        fun isConnected(): Boolean = instanceRef.get() != null

        internal fun clampNodeBoundsToWindow(
            nodeBounds: UiRect,
            winBounds: UiRect,
            winKind: UiWindowKind,
        ): UiRect {
            if (winKind == UiWindowKind.APPLICATION ||
                winBounds.right <= winBounds.left ||
                winBounds.bottom <= winBounds.top
            ) {
                return nodeBounds
            }
            val clampedLeft = nodeBounds.left.coerceIn(winBounds.left, winBounds.right)
            val clampedTop = nodeBounds.top.coerceIn(winBounds.top, winBounds.bottom)
            val clampedRight = nodeBounds.right.coerceIn(clampedLeft, winBounds.right)
            val clampedBottom = nodeBounds.bottom.coerceIn(clampedTop, winBounds.bottom)
            return UiRect(clampedLeft, clampedTop, clampedRight, clampedBottom)
        }
    }
}
