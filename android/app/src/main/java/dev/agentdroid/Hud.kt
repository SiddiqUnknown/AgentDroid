package dev.agentdroid

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
    private var activeConfirmId: String? = null

    @Volatile
    private var lastBounds: UiRect? = null

    fun currentBounds(): UiRect? = lastBounds

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    fun show(initialStatus: String) {
        runOnMain {
            if (rootView != null) {
                statusText?.text = initialStatus
                return@runOnMain
            }
            if (!Settings.canDrawOverlays(context)) {
                return@runOnMain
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

            windowManager.addView(view, params)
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
        }
    }

    fun updateStatus(status: String, showResume: Boolean = false) {
        runOnMain {
            statusText?.text = status
            resumeBtn?.visibility = if (showResume) View.VISIBLE else View.GONE
            if (!showResume) {
                // Keep confirm card untouched unless explicitly cleared.
            }
            updateBoundsLocked()
        }
    }

    fun showConfirmation(request: ConfirmationRequest) {
        runOnMain {
            activeConfirmId = request.confirmId
            statusText?.text = "Waiting Confirm"
            resumeBtn?.visibility = View.GONE
            confirmSummary?.text = request.summary
            confirmReason?.text = request.reason
            confirmCard?.visibility = View.VISIBLE
            rootView?.post { updateBoundsLocked() }
        }
    }

    fun hideConfirmation() {
        runOnMain {
            activeConfirmId = null
            confirmCard?.visibility = View.GONE
            rootView?.post { updateBoundsLocked() }
        }
    }

    /**
     * Temporarily hides the HUD view while acquiring a screen frame so the agent never sees
     * or misclicks its own overlay.
     */
    fun setHiddenForCaptureSync(hidden: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            latch.countDown()
        }
        latch.await(150, TimeUnit.MILLISECONDS)
    }

    fun dismiss() {
        runOnMain {
            activeConfirmId = null
            rootView?.let { v ->
                try {
                    windowManager.removeView(v)
                } catch (_: Exception) {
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
        if (v.visibility != View.VISIBLE || v.width <= 0 || v.height <= 0) {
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
}
