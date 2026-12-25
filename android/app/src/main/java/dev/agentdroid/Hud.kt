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
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.agentdroid.uniffi.ConfirmationRequest
import dev.agentdroid.uniffi.UiRect
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var statusText: TextView? = null
    private var stopBtn: Button? = null
    private var resumeBtn: Button? = null
    private var confirmCard: LinearLayout? = null
    private var confirmSummary: TextView? = null
    private var confirmReason: TextView? = null
    private var confirmBtn: Button? = null
    private var cancelBtn: Button? = null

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

            val sText = view.findViewById<TextView>(R.id.hudStatusText)
            val sBtn = view.findViewById<Button>(R.id.hudStopBtn)
            val rBtn = view.findViewById<Button>(R.id.hudResumeBtn)
            val cCard = view.findViewById<LinearLayout>(R.id.hudConfirmCard)
            val cSum = view.findViewById<TextView>(R.id.hudConfirmSummary)
            val cReas = view.findViewById<TextView>(R.id.hudConfirmReason)
            val cBtn = view.findViewById<Button>(R.id.hudConfirmBtn)
            val xBtn = view.findViewById<Button>(R.id.hudCancelBtn)

            val secureTouchGuard = View.OnTouchListener { _, event -> isTouchObscured(event) }
            listOf<View>(view, sBtn, rBtn, cCard, cBtn, xBtn).forEach { target ->
                target.filterTouchesWhenObscured = true
                target.setOnTouchListener(secureTouchGuard)
            }

            sText.text = initialStatus
            sBtn.setOnClickListener {
                onStopRequested()
            }
            rBtn.setOnClickListener {
                rBtn.visibility = View.GONE
                onResumeRequested()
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

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 16
                y = 64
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
            statusText = sText
            stopBtn = sBtn
            resumeBtn = rBtn
            confirmCard = cCard
            confirmSummary = cSum
            confirmReason = cReas
            confirmBtn = cBtn
            cancelBtn = xBtn
            view.post { updateBoundsLocked() }
            result.set(true)
        }
        return ok && result.get()
    }

    fun updateStatus(
        status: String,
        showResume: Boolean = false,
        resumeButtonLabel: String = "Resume",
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
            updateBoundsLocked()
        }
    }

    /**
     * Synchronously displays the Confirm/Cancel card and returns true ONLY when the HUD overlay
     * is verifiably attached and visible (and overlay permission is still granted).
     * If this returns false, SessionService MUST fail closed instead of hanging in WaitingConfirm.
     */
    fun showConfirmationSync(request: ConfirmationRequest): Boolean {
        val shown = AtomicBoolean(false)
        val ok = runOnMainSync(800L) {
            if (dismissed || !Settings.canDrawOverlays(context)) {
                shown.set(false)
                return@runOnMainSync
            }
            val root = rootView
            val card = confirmCard
            if (root == null || card == null || !root.isAttachedToWindow) {
                shown.set(false)
                return@runOnMainSync
            }
            activeConfirmId = request.confirmId
            root.visibility = View.VISIBLE
            statusText?.text = context.getString(R.string.hud_waiting_confirm)
            resumeBtn?.visibility = View.GONE
            confirmSummary?.text = request.summary
            confirmReason?.text = request.reason
            card.visibility = View.VISIBLE
            root.requestLayout()
            updateBoundsLocked()
            shown.set(
                root.isAttachedToWindow &&
                    root.visibility == View.VISIBLE &&
                    card.visibility == View.VISIBLE,
            )
        }
        return ok && shown.get()
    }

    fun hideConfirmation() {
        runOnMain {
            activeConfirmId = null
            confirmCard?.visibility = View.GONE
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
            frameLatch.await(300L, TimeUnit.MILLISECONDS)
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
            statusText = null
            stopBtn = null
            resumeBtn = null
            confirmCard = null
            confirmSummary = null
            confirmReason = null
            confirmBtn = null
            cancelBtn = null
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
