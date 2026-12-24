package dev.agentdroid

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.agentdroid.uniffi.ActionExecutionResult
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.GlobalNavAction
import dev.agentdroid.uniffi.RawUiNode
import dev.agentdroid.uniffi.ScrollDirection
import dev.agentdroid.uniffi.UiRect
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AgentAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef.set(this)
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
            SessionService.requestEmergencyStop("Stopped via hardware Volume key")
            return true
        }
        return super.onKeyEvent(event)
    }

    /**
     * Collects a point-in-time snapshot of the active window's Accessibility tree and releases
     * every AccessibilityNodeInfo before returning.
     */
    fun captureRawNodes(maxNodes: Int = 240): List<RawUiNode> {
        val root = rootInActiveWindow ?: return emptyList()
        val result = ArrayList<RawUiNode>(64)
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, UInt?>>()
        queue.add(root to null)
        var nextIndex = 0u

        try {
            while (queue.isNotEmpty() && result.size < maxNodes) {
                val (node, parentIndex) = queue.removeFirst()
                val myIndex = nextIndex
                nextIndex += 1u
                try {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val inputType = node.inputType
                    val passwordVariation = isPasswordInputType(inputType)
                    val isPwd = node.isPassword || passwordVariation
                    val isSens = isPwd || (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            node.isRequestInitialAccessibilityFocus
                        )

                    result.add(
                        RawUiNode(
                            index = myIndex,
                            parentIndex = parentIndex,
                            packageName = node.packageName?.toString().orEmpty(),
                            className = node.className?.toString().orEmpty(),
                            viewId = node.viewIdResourceName.orEmpty(),
                            text = if (isPwd) "" else node.text?.toString().orEmpty(),
                            contentDesc = node.contentDescription?.toString().orEmpty(),
                            bounds = UiRect(
                                left = rect.left,
                                top = rect.top,
                                right = rect.right,
                                bottom = rect.bottom,
                            ),
                            clickable = node.isClickable,
                            editable = node.isEditable,
                            scrollable = node.isScrollable,
                            visible = node.isVisibleToUser,
                            focused = node.isFocused,
                            password = isPwd,
                            sensitive = isSens,
                        ),
                    )

                    val childCount = node.childCount
                    for (i in 0 until childCount) {
                        if (result.size + queue.size >= maxNodes) break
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
        return result
    }

    fun executeAction(
        action: AgentAction,
        isCancelled: () -> Boolean,
    ): ActionExecutionResult {
        if (isCancelled()) {
            return ActionExecutionResult(success = false, message = "Cancelled before execution")
        }
        return when (action) {
            is AgentAction.Tap -> dispatchPointGesture(action.x, action.y, 70L)
            is AgentAction.TapNode -> dispatchPointGesture(action.x, action.y, 70L)
            is AgentAction.LongPress -> dispatchPointGesture(
                action.x,
                action.y,
                action.durationMs.toLong().coerceIn(400L, 3000L),
            )
            is AgentAction.Swipe -> dispatchSwipeGesture(
                action.startX,
                action.startY,
                action.endX,
                action.endY,
                action.durationMs.toLong().coerceIn(100L, 2000L),
            )
            is AgentAction.Scroll -> executeScroll(action)
            is AgentAction.TypeText -> executeTypeText(action)
            is AgentAction.GlobalAction -> executeGlobalAction(action.action)
            is AgentAction.OpenApp -> executeOpenApp(action.packageName)
            is AgentAction.Wait -> executeWait(action.durationMs.toLong(), isCancelled)
            is AgentAction.Done -> ActionExecutionResult(success = true, message = action.summary)
        }
    }

    private fun dispatchPointGesture(x: Int, y: Int, durationMs: Long): ActionExecutionResult {
        if (x < 0 || y < 0) {
            return ActionExecutionResult(success = false, message = "Negative gesture coordinates")
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchAndAwaitGesture(GestureDescription.Builder().addStroke(stroke).build(), durationMs + 1500L)
    }

    private fun dispatchSwipeGesture(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long,
    ): ActionExecutionResult {
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchAndAwaitGesture(GestureDescription.Builder().addStroke(stroke).build(), durationMs + 1500L)
    }

    private fun dispatchAndAwaitGesture(
        gesture: GestureDescription,
        timeoutMs: Long,
    ): ActionExecutionResult {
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

        val finished = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return when {
            !finished -> ActionExecutionResult(success = false, message = "Gesture callback timed out")
            completed.get() -> ActionExecutionResult(success = true, message = "Gesture completed")
            cancelled.get() -> ActionExecutionResult(success = false, message = "Gesture cancelled by system")
            else -> ActionExecutionResult(success = false, message = "Gesture ended without completion")
        }
    }

    private fun executeScroll(action: AgentAction.Scroll): ActionExecutionResult {
        val dist = action.distancePx.coerceIn(80, 1600)
        val half = dist / 2
        // Natural touch scroll: "down" swipes finger upward to reveal content lower down.
        val (sx, sy, ex, ey) = when (action.direction) {
            ScrollDirection.DOWN -> arrayOf(action.x, action.y + half, action.x, (action.y - half).coerceAtLeast(1))
            ScrollDirection.UP -> arrayOf(action.x, (action.y - half).coerceAtLeast(1), action.x, action.y + half)
            ScrollDirection.RIGHT -> arrayOf(action.x + half, action.y, (action.x - half).coerceAtLeast(1), action.y)
            ScrollDirection.LEFT -> arrayOf((action.x - half).coerceAtLeast(1), action.y, action.x + half, action.y)
        }
        return dispatchSwipeGesture(sx, sy, ex, ey, 350L)
    }

    private fun executeTypeText(action: AgentAction.TypeText): ActionExecutionResult {
        if (action.sensitiveTarget) {
            return ActionExecutionResult(
                success = false,
                message = "Refused typing into sensitive target",
            )
        }

        // If coordinates were provided, focus the field first.
        val tx = action.targetX
        val ty = action.targetY
        if (tx != null && ty != null) {
            dispatchPointGesture(tx, ty, 60L)
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
            }
        }

        val target = findEditableNode(tx, ty)
            ?: return ActionExecutionResult(
                success = false,
                message = "No focused or editable text field found",
            )

        try {
            if (target.isPassword || isPasswordInputType(target.inputType)) {
                return ActionExecutionResult(
                    success = false,
                    message = "Refused typing into password field",
                )
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return ActionExecutionResult(success = true, message = "Text entered via ACTION_SET_TEXT")
            }

            // Fallback to clipboard paste ONLY for verified non-sensitive text, then immediately clear clipboard.
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("agentdroid_input", action.text))
            val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            clearClipboard(cm)

            return if (pasted) {
                ActionExecutionResult(success = true, message = "Text entered via non-sensitive paste fallback")
            } else {
                ActionExecutionResult(success = false, message = "Failed to set text on target field")
            }
        } finally {
            @Suppress("DEPRECATION")
            try {
                target.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun clearClipboard(cm: ClipboardManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: Exception) {
        }
    }

    private fun findEditableNode(targetX: Int?, targetY: Int?): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            @Suppress("DEPRECATION")
            root.recycle()
            return focused
        }
        if (focused != null) {
            @Suppress("DEPRECATION")
            focused.recycle()
        }

        var match: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            var keep = false
            try {
                if (node.isEditable && node.isVisibleToUser) {
                    if (targetX != null && targetY != null) {
                        val rect = Rect()
                        node.getBoundsInScreen(rect)
                        if (rect.contains(targetX, targetY)) {
                            match = node
                            keep = true
                            break
                        }
                    } else if (match == null) {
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

    private fun executeGlobalAction(action: GlobalNavAction): ActionExecutionResult {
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

    private fun executeOpenApp(targetPackage: String): ActionExecutionResult {
        if (targetPackage.equals(packageName, ignoreCase = true)) {
            return ActionExecutionResult(
                success = false,
                message = "Blocked opening AgentDroid itself",
            )
        }
        val launch = packageManager.getLaunchIntentForPackage(targetPackage)
            ?: return ActionExecutionResult(
                success = false,
                message = "App package not found or not launchable: $targetPackage",
            )
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(launch)
            ActionExecutionResult(success = true, message = "Launched $targetPackage")
        } catch (e: Exception) {
            ActionExecutionResult(success = false, message = "Failed to launch $targetPackage: ${e.message}")
        }
    }

    private fun executeWait(durationMs: Long, isCancelled: () -> Boolean): ActionExecutionResult {
        val capped = durationMs.coerceIn(100L, 5000L)
        val deadline = System.currentTimeMillis() + capped
        while (System.currentTimeMillis() < deadline) {
            if (isCancelled()) {
                return ActionExecutionResult(success = false, message = "Wait cancelled")
            }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                return ActionExecutionResult(success = false, message = "Wait interrupted")
            }
        }
        return ActionExecutionResult(success = true, message = "Waited ${capped}ms")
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
        private val instanceRef = AtomicReference<AgentAccessibilityService?>(null)

        fun current(): AgentAccessibilityService? = instanceRef.get()

        fun isConnected(): Boolean = instanceRef.get() != null
    }
}
