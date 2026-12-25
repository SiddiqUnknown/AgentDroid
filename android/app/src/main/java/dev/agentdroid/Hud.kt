package dev.agentdroid

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.agentdroid.uniffi.ConfirmationRequest
import dev.agentdroid.uniffi.UiRect
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

data class HudCaptureHandoff(
    val verified: Boolean,
    val commitTimestampNs: Long,
)

class Hud(
    private val context: Context,
    private val onStopRequested: () -> Unit,
    private val onResumeRequested: () -> Unit,
    private val onConfirmationDecision: (confirmId: String, approved: Boolean) -> Unit,
    private val onBoundsChanged: (UiRect?) -> Unit,
    private val onMicRequested: (() -> Unit)? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var pillView: LinearLayout? = null
    private var statusDot: ImageView? = null
    private var statusText: TextView? = null
    private var stopBtn: Button? = null
    private var resumeBtn: Button? = null
    private var micBtn: Button? = null
    private var confirmCard: LinearLayout? = null
    private var confirmHeader: View? = null
    private var confirmDetailsScroll: MaxHeightScrollView? = null
    private var confirmSummary: TextView? = null
    private var confirmReason: TextView? = null
    private var confirmActionsRow: View? = null
    private var confirmBtn: Button? = null
    private var cancelBtn: Button? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var pillUserX: Int = 0
    private var pillUserY: Int = 0

    @Volatile
    private var dismissed = false

    @Volatile
    private var activeConfirmId: String? = null

    @Volatile
    private var lastBounds: UiRect? = null

    fun currentBounds(): UiRect? = lastBounds

    /**
     * Attaches the overlay HUD synchronously and returns true ONLY if the overlay view was
     * successfully added to WindowManager (so callers can roll back partial startup cleanly).
     */
    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show(initialStatus: String): Boolean {
        val result = AtomicBoolean(false)
        val ok = runOnMainSync(800L) {
            if (dismissed) {
                result.set(false)
                return@runOnMainSync
            }
            if (rootView != null) {
                statusText?.text = initialStatus
                updateBoundsLocked()
                result.set(true)
                return@runOnMainSync
            }
            if (!Settings.canDrawOverlays(context)) {
                result.set(false)
                return@runOnMainSync
            }

            val view = LayoutInflater.from(context).inflate(R.layout.hud_overlay, null)
            view.filterTouchesWhenObscured = true

            val pView = view.findViewById<LinearLayout>(R.id.hudPill)
            val sDot = view.findViewById<ImageView>(R.id.hudStatusDot)
            val sText = view.findViewById<TextView>(R.id.hudStatusText)
            val sBtn = view.findViewById<Button>(R.id.hudStopBtn)
            val rBtn = view.findViewById<Button>(R.id.hudResumeBtn)
            val mBtn = view.findViewById<Button>(R.id.hudMicBtn)
            val cCard = view.findViewById<LinearLayout>(R.id.hudConfirmCard)
            val cHead = view.findViewById<View>(R.id.hudConfirmHeader)
            val cScroll = view.findViewById<MaxHeightScrollView>(R.id.hudConfirmDetailsScroll)
            val cSum = view.findViewById<TextView>(R.id.hudConfirmSummary)
            val cReas = view.findViewById<TextView>(R.id.hudConfirmReason)
            val cActions = view.findViewById<View>(R.id.hudConfirmActionsRow)
            val cBtn = view.findViewById<Button>(R.id.hudConfirmBtn)
            val xBtn = view.findViewById<Button>(R.id.hudCancelBtn)

            val secureTouchGuard = View.OnTouchListener { _, event -> isTouchObscured(event) }
            listOf<View>(view, sBtn, rBtn, mBtn, cCard, cScroll, cBtn, xBtn).forEach { target ->
                target.filterTouchesWhenObscured = true
                target.setOnTouchListener(secureTouchGuard)
            }
            pView.filterTouchesWhenObscured = true
            sText.filterTouchesWhenObscured = true

            val density = context.resources.displayMetrics.density
            val dragSlopPx = (8f * density).toInt()
            var downRawX = 0f
            var downRawY = 0f
            var downParamX = 0
            var downParamY = 0
            var dragging = false
            val dragListener = View.OnTouchListener { _, event ->
                if (isTouchObscured(event)) return@OnTouchListener true
                if (activeConfirmId != null) return@OnTouchListener false
                val lp = layoutParams ?: return@OnTouchListener false
                val rView = rootView ?: return@OnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        downParamX = lp.x
                        downParamY = lp.y
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (downRawY - event.rawY).toInt()
                        if (!dragging && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                            dragging = true
                        }
                        if (dragging) {
                            val (safeW, safeH, topInset, bottomInset) = readSafeViewportInsets()
                            val edgePad = (8f * density).toInt()
                            val halfMaxX = ((safeW - rView.width) / 2 - edgePad).coerceAtLeast(0)
                            val maxY = (safeH - rView.height - topInset - edgePad).coerceAtLeast(bottomInset + edgePad)
                            lp.x = (downParamX + dx).coerceIn(-halfMaxX, halfMaxX)
                            lp.y = (downParamY + dy).coerceIn(bottomInset + edgePad, maxY)
                            pillUserX = lp.x
                            pillUserY = lp.y
                            try {
                                windowManager.updateViewLayout(rView, lp)
                            } catch (_: Exception) {
                            }
                            updateBoundsLocked()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        true
                    }
                    else -> false
                }
            }
            pView.setOnTouchListener(dragListener)
            sText.setOnTouchListener(dragListener)

            sText.text = initialStatus
            sBtn.setOnClickListener {
                onStopRequested()
            }
            rBtn.setOnClickListener {
                rBtn.visibility = View.GONE
                onResumeRequested()
            }
            mBtn.setOnClickListener {
                onMicRequested?.invoke()
            }
            cBtn.setOnClickListener {
                val cid = activeConfirmId ?: return@setOnClickListener
                activeConfirmId = null
                cCard.visibility = View.GONE
                updateBoundsLocked()
                onConfirmationDecision(cid, true)
            }
            xBtn.setOnClickListener {
                val cid = activeConfirmId ?: return@setOnClickListener
                activeConfirmId = null
                cCard.visibility = View.GONE
                updateBoundsLocked()
                onConfirmationDecision(cid, false)
            }

            val (_, _, _, bottomInset) = readSafeViewportInsets()
            val defaultBottomOffset = bottomInset + (72f * density).toInt()
            pillUserX = 0
            pillUserY = defaultBottomOffset

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = pillUserX
                y = pillUserY
            }

            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateBoundsLocked()
            }

            try {
                windowManager.addView(view, params)
            } catch (_: Exception) {
                result.set(false)
                return@runOnMainSync
            }

            rootView = view
            pillView = pView
            statusDot = sDot
            statusText = sText
            stopBtn = sBtn
            resumeBtn = rBtn
            micBtn = mBtn
            confirmCard = cCard
            confirmHeader = cHead
            confirmDetailsScroll = cScroll
            confirmSummary = cSum
            confirmReason = cReas
            confirmActionsRow = cActions
            confirmBtn = cBtn
            cancelBtn = xBtn
            layoutParams = params
            view.post { updateBoundsLocked() }
            result.set(true)
        }
        return ok && result.get()
    }

    fun updateStatus(
        status: String,
        showResume: Boolean = false,
        resumeButtonLabel: String = "Resume",
        showMic: Boolean = false,
        micListening: Boolean = false,
    ) {
        runOnMain {
            if (dismissed) return@runOnMain
            statusText?.text = status
            val localizedLabel = when (resumeButtonLabel) {
                "Retry" -> context.getString(R.string.hud_action_retry)
                "Resume" -> context.getString(R.string.hud_action_resume)
                else -> resumeButtonLabel
            }
            resumeBtn?.text = localizedLabel
            resumeBtn?.visibility = if (showResume) View.VISIBLE else View.GONE
            // Keep at most 2 buttons side-by-side in the pill row so narrow 320dp + 2.0x font never crushes.
            val displayMic = !showResume && showMic
            micBtn?.text = context.getString(
                if (micListening) R.string.hud_action_mic_stop else R.string.hud_action_mic,
            )
            micBtn?.setBackgroundResource(
                if (micListening) R.drawable.bg_hud_btn_mic_active else R.drawable.bg_hud_btn_mic,
            )
            micBtn?.setTextColor(
                context.getColor(if (micListening) R.color.status_info_text else R.color.text_primary),
            )
            micBtn?.visibility = if (displayMic) View.VISIBLE else View.GONE
            val warnState = showResume || (displayMic && !micListening)
            statusDot?.setImageResource(
                if (warnState) R.drawable.ic_status_dot_warn else R.drawable.ic_status_dot_live,
            )
            updateBoundsLocked()
        }
    }

    /**
     * Synchronously displays the Confirm/Cancel card inside a safe scrollable max height and
     * verifies post-layout button viability (STOP, Cancel, Confirm visible, >= 48dp, spaced,
     * filterTouchesWhenObscured, and strictly inside safe viewport). Returns false (fail-closed)
     * if layout cannot settle safely or any control is clipped/unusable.
     */
    fun showConfirmationSync(request: ConfirmationRequest): Boolean {
        val density = context.resources.displayMetrics.density
        val minTouchPx = (48f * density).toInt()
        val minGapPx = (16f * density).toInt()
        val sideMarginPx = (16f * density).toInt()
        val bottomMarginPx = (12f * density).toInt()
        val topPaddingPx = (8f * density).toInt()
        val prepared = AtomicBoolean(false)
        val layoutLatch = CountDownLatch(1)
        val listenerRef = AtomicReference<ViewTreeObserver.OnGlobalLayoutListener?>(null)
        val targetViewportW = AtomicReference(0)
        val targetViewportH = AtomicReference(0)
        val targetTopOffset = AtomicReference(0)
        val mainThreadDirectResult = AtomicBoolean(false)
        val ranDirectlyOnMain = Looper.myLooper() == Looper.getMainLooper()

        val ok = runOnMainSync(800L) {
            if (dismissed || !Settings.canDrawOverlays(context)) {
                return@runOnMainSync
            }
            val root = rootView
            val pill = pillView
            val card = confirmCard
            val header = confirmHeader
            val detailsScroll = confirmDetailsScroll
            val actionsRow = confirmActionsRow
            val sBtn = stopBtn
            val cBtn = confirmBtn
            val xBtn = cancelBtn
            val lp = layoutParams
            if (root == null || pill == null || card == null || header == null ||
                detailsScroll == null || actionsRow == null || sBtn == null ||
                cBtn == null || xBtn == null || lp == null || !root.isAttachedToWindow
            ) {
                return@runOnMainSync
            }

            val (safeW, safeH, topInset) = readSafeViewport()
            val maxCardW = context.resources.getDimensionPixelSize(R.dimen.hud_confirm_width)
            val cardW = minOf(maxCardW, (safeW - sideMarginPx).coerceAtLeast(minTouchPx * 2 + minGapPx))
            val safeTopOffset = topInset + topPaddingPx
            targetViewportW.set(safeW)
            targetViewportH.set(safeH)
            targetTopOffset.set(safeTopOffset)

            pill.layoutParams = pill.layoutParams.apply { width = cardW }
            card.layoutParams = card.layoutParams.apply { width = cardW }

            activeConfirmId = request.confirmId
            root.visibility = View.VISIBLE
            statusText?.text = context.getString(R.string.hud_waiting_confirm)
            statusDot?.setImageResource(R.drawable.ic_status_dot_warn)
            resumeBtn?.visibility = View.GONE
            micBtn?.visibility = View.GONE
            confirmSummary?.text = request.summary
            confirmReason?.text = RiskCategoryLocalizer.formatForHud(request.riskCategory, request.reason)
            card.visibility = View.VISIBLE
            detailsScroll.scrollTo(0, 0)

            val wSpec = View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY)
            val uSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            pill.measure(wSpec, uSpec)
            header.measure(wSpec, uSpec)
            actionsRow.measure(wSpec, uSpec)
            val rootExtras = root.paddingTop + root.paddingBottom +
                ((card.layoutParams as? LinearLayout.LayoutParams)?.topMargin ?: 0)
            val scrollMarginTop = (detailsScroll.layoutParams as? LinearLayout.LayoutParams)?.topMargin ?: 0
            val actionsMarginTop = (actionsRow.layoutParams as? LinearLayout.LayoutParams)?.topMargin ?: 0
            val cardChrome = card.paddingTop + card.paddingBottom +
                header.measuredHeight + actionsRow.measuredHeight +
                scrollMarginTop + actionsMarginTop + rootExtras
            detailsScroll.maxHeightPx = HudLayoutGuard.computeSafeDetailsMaxHeightPx(
                viewportHeightPx = safeH,
                pillHeightPx = pill.measuredHeight,
                cardChromeHeightPx = cardChrome,
                topOffsetPx = safeTopOffset,
                bottomMarginPx = bottomMarginPx,
            )

            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.x = 0
            lp.y = safeTopOffset
            try {
                windowManager.updateViewLayout(root, lp)
            } catch (_: Exception) {
                activeConfirmId = null
                card.visibility = View.GONE
                return@runOnMainSync
            }

            if (ranDirectlyOnMain) {
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(safeW, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(safeH, View.MeasureSpec.AT_MOST),
                )
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                val viable = root.isAttachedToWindow &&
                    HudLayoutGuard.verifyPostLayoutControls(
                        root = root,
                        stopBtn = sBtn,
                        cancelBtn = xBtn,
                        confirmBtn = cBtn,
                        detailsScroll = detailsScroll,
                        viewportWidthPx = safeW,
                        viewportHeightPx = safeH,
                        topOffsetPx = safeTopOffset,
                        minTouchPx = minTouchPx,
                        minButtonGapPx = minGapPx,
                    )
                if (!viable) {
                    activeConfirmId = null
                    card.visibility = View.GONE
                    updateBoundsLocked()
                }
                mainThreadDirectResult.set(viable)
                prepared.set(true)
                return@runOnMainSync
            }

            val vto = root.viewTreeObserver
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                val cur = listenerRef.getAndSet(null)
                if (cur != null && root.viewTreeObserver.isAlive) {
                    root.viewTreeObserver.removeOnGlobalLayoutListener(cur)
                }
                layoutLatch.countDown()
            }
            listenerRef.set(listener)
            if (vto.isAlive) {
                vto.addOnGlobalLayoutListener(listener)
            } else {
                listenerRef.set(null)
                layoutLatch.countDown()
            }
            prepared.set(true)
            root.requestLayout()
        }

        if (!ok || !prepared.get()) {
            return false
        }
        if (ranDirectlyOnMain) {
            return mainThreadDirectResult.get()
        }

        val layoutSettled = try {
            layoutLatch.await(450L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        val verified = AtomicBoolean(false)
        val verifyOk = runOnMainSync(300L) {
            val root = rootView
            val card = confirmCard
            val detailsScroll = confirmDetailsScroll
            val sBtn = stopBtn
            val cBtn = confirmBtn
            val xBtn = cancelBtn
            val staleListener = listenerRef.getAndSet(null)
            if (staleListener != null && root != null && root.viewTreeObserver.isAlive) {
                root.viewTreeObserver.removeOnGlobalLayoutListener(staleListener)
            }
            if (!layoutSettled || dismissed || root == null || card == null || detailsScroll == null ||
                sBtn == null || cBtn == null || xBtn == null || !root.isAttachedToWindow
            ) {
                activeConfirmId = null
                card?.visibility = View.GONE
                updateBoundsLocked()
                return@runOnMainSync
            }
            val viable = root.visibility == View.VISIBLE &&
                card.visibility == View.VISIBLE &&
                HudLayoutGuard.verifyPostLayoutControls(
                    root = root,
                    stopBtn = sBtn,
                    cancelBtn = xBtn,
                    confirmBtn = cBtn,
                    detailsScroll = detailsScroll,
                    viewportWidthPx = targetViewportW.get(),
                    viewportHeightPx = targetViewportH.get(),
                    topOffsetPx = targetTopOffset.get(),
                    minTouchPx = minTouchPx,
                    minButtonGapPx = minGapPx,
                )
            if (!viable) {
                activeConfirmId = null
                card.visibility = View.GONE
            }
            updateBoundsLocked()
            verified.set(viable)
        }
        return verifyOk && verified.get()
    }

    private data class SafeViewportInsets(
        val safeWidth: Int,
        val safeHeight: Int,
        val topInset: Int,
        val bottomInset: Int,
    )

    private fun readSafeViewportInsets(): SafeViewportInsets {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val ime = metrics.windowInsets.getInsets(WindowInsets.Type.ime())
            val bottom = maxOf(insets.bottom, ime.bottom)
            val safeW = (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1)
            val safeH = (metrics.bounds.height() - insets.top - bottom).coerceAtLeast(1)
            SafeViewportInsets(safeW, safeH, insets.top, bottom)
        } else {
            val dm = context.resources.displayMetrics
            val fallbackTop = (24f * dm.density).toInt()
            val fallbackBottom = (48f * dm.density).toInt()
            SafeViewportInsets(
                dm.widthPixels.coerceAtLeast(1),
                (dm.heightPixels - fallbackTop).coerceAtLeast(1),
                fallbackTop,
                fallbackBottom,
            )
        }
    }

    private fun readSafeViewport(): Triple<Int, Int, Int> {
        val v = readSafeViewportInsets()
        return Triple(v.safeWidth, v.safeHeight, v.topInset)
    }

    fun hideConfirmation() {
        runOnMain {
            activeConfirmId = null
            confirmCard?.visibility = View.GONE
            val root = rootView
            val pill = pillView
            val lp = layoutParams
            if (root != null && lp != null && root.isAttachedToWindow) {
                val pillW = context.resources.getDimensionPixelSize(R.dimen.hud_pill_width)
                pill?.layoutParams = pill?.layoutParams?.apply { width = pillW }
                lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                lp.x = pillUserX
                lp.y = pillUserY
                try {
                    windowManager.updateViewLayout(root, lp)
                } catch (_: Exception) {
                }
            }
            rootView?.post { updateBoundsLocked() }
        }
    }

    /**
     * Synchronously reads fresh screen coordinates of the HUD view so Rust always receives
     * up-to-date HUD exclusion bounds before capture/step.
     */
    fun refreshBoundsSync(): UiRect? {
        val out = AtomicReference<UiRect?>(lastBounds)
        runOnMainSync(250L) {
            updateBoundsLocked()
            out.set(lastBounds)
        }
        return out.get()
    }

    /**
     * Temporarily hides or restores the HUD view while acquiring a screen frame.
     * Waits for the UI thread hide pass via Choreographer before returning `verified = true`;
     * note that Choreographer alone does NOT prove SurfaceFlinger composition — actual frame
     * freshness is verified in `PostHideCaptureGate` via a drained post-hide ImageReader surface
     * boundary and strictly monotonic producer `Image.getTimestamp()`.
     */
    fun setHiddenForCaptureSync(hidden: Boolean): HudCaptureHandoff {
        if (dismissed) {
            return HudCaptureHandoff(verified = false, commitTimestampNs = 0L)
        }
        val commitNs = AtomicLong(0L)
        val verified = AtomicBoolean(false)

        if (!hidden) {
            val ok = runOnMainSync(250L) {
                if (dismissed) return@runOnMainSync
                val v = rootView
                if (v != null && v.isAttachedToWindow) {
                    v.visibility = View.VISIBLE
                    updateBoundsLocked()
                    commitNs.set(System.nanoTime())
                    verified.set(true)
                }
            }
            return HudCaptureHandoff(verified = ok && verified.get(), commitTimestampNs = commitNs.get())
        }

        val frameLatch = CountDownLatch(1)
        val posted = mainHandler.post {
            if (dismissed) {
                frameLatch.countDown()
                return@post
            }
            val v = rootView
            if (v == null || !v.isAttachedToWindow) {
                frameLatch.countDown()
                return@post
            }
            v.visibility = View.INVISIBLE
            v.invalidate()
            try {
                Choreographer.getInstance().postFrameCallback { frameTimeNanos ->
                    commitNs.set(frameTimeNanos)
                    verified.set(!dismissed && v.visibility == View.INVISIBLE)
                    frameLatch.countDown()
                }
            } catch (_: Exception) {
                frameLatch.countDown()
            }
        }
        if (!posted) {
            return HudCaptureHandoff(verified = false, commitTimestampNs = 0L)
        }
        val awaited = try {
            frameLatch.await(600L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return HudCaptureHandoff(
            verified = awaited && verified.get(),
            commitTimestampNs = commitNs.get(),
        )
    }

    fun dismiss() {
        dismissed = true
        runOnMain {
            activeConfirmId = null
            rootView?.let { v ->
                try {
                    windowManager.removeViewImmediate(v)
                } catch (_: Exception) {
                    try {
                        windowManager.removeView(v)
                    } catch (_: Exception) {
                    }
                }
            }
            rootView = null
            pillView = null
            statusDot = null
            statusText = null
            stopBtn = null
            resumeBtn = null
            micBtn = null
            confirmCard = null
            confirmHeader = null
            confirmDetailsScroll = null
            confirmSummary = null
            confirmReason = null
            confirmActionsRow = null
            confirmBtn = null
            cancelBtn = null
            layoutParams = null
            lastBounds = null
            onBoundsChanged(null)
        }
    }

    private fun updateBoundsLocked() {
        val v = rootView ?: return
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || v.width <= 0 || v.height <= 0) {
            return
        }
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val rect = UiRect(
            left = loc[0],
            top = loc[1],
            right = loc[0] + v.width,
            bottom = loc[1] + v.height,
        )
        if (rect != lastBounds) {
            lastBounds = rect
            onBoundsChanged(rect)
        }
    }

    private fun isTouchObscured(event: MotionEvent): Boolean {
        val obscured = (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0
        val partial = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
        } else {
            false
        }
        return obscured || partial
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun runOnMainSync(timeoutMs: Long, block: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return true
        }
        val latch = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
