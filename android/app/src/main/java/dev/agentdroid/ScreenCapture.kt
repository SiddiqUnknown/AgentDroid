package dev.agentdroid

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class CaptureGeometry(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val displayId: Int,
    val contentVisible: Boolean,
    val geometryVerified: Boolean,
)

sealed class CaptureOutcome {
    data class Captured(
        val frameId: Long,
        val frameTimestampNs: Long,
        val frameGeneration: Long,
        val hudHideVerified: Boolean,
    ) : CaptureOutcome()

    object NoFrameYet : CaptureOutcome()

    data class HandoffFailed(val reason: String) : CaptureOutcome()
}

class ScreenCapture(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionRevoked: (reason: String) -> Unit,
    private val onGeometryChanged: (reason: String, geometryReady: Boolean) -> Unit,
) {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val captureThread = HandlerThread("AgentDroid-Capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    // Serializes Image/DirectByteBuffer JNI usage against ImageReader.close() and resize/surface swaps.
    private val lock = Any()
    private val frameSignalLock = Object()
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val availableFrameGeneration = AtomicLong(0L)

    private var callbackRegistered = false
    private var displayListenerRegistered = false
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var lastDeliveredTimestampNs: Long = 0L

    @Volatile
    private var displayWidth: Int = 0

    @Volatile
    private var displayHeight: Int = 0

    @Volatile
    private var displayDpi: Int = DisplayMetrics.DENSITY_DEFAULT

    @Volatile
    private var rotationDegrees: Int = 0

    @Volatile
    private var capturedContentWidth: Int = 0

    @Volatile
    private var capturedContentHeight: Int = 0

    @Volatile
    private var capturedContentVisible: Boolean = true

    @Volatile
    private var geometryVerified: Boolean = false

    private val imageAvailableListener = ImageReader.OnImageAvailableListener {
        if (!stopping.get() && !closed.get()) {
            availableFrameGeneration.incrementAndGet()
            synchronized(frameSignalLock) {
                frameSignalLock.notifyAll()
            }
        }
    }

    private fun computeGeometryVerifiedLocked(
        dispW: Int,
        dispH: Int,
        contentW: Int,
        contentH: Int,
        visible: Boolean,
    ): Boolean {
        if (!visible || dispW <= 0 || dispH <= 0 || contentW <= 0 || contentH <= 0) {
            return false
        }
        if (dispW != dispH && contentW != contentH && (dispW > dispH) != (contentW > contentH)) {
            return false
        }
        val wOk = kotlin.math.abs(contentW - dispW) * 100 <= dispW * 2
        val hOk = kotlin.math.abs(contentH - dispH) * 100 <= dispH * 2
        return wOk && hOk && virtualDisplay != null && imageReader != null
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!stopping.get() && !closed.get()) {
                onProjectionRevoked("Screen capture permission was stopped or revoked.")
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (stopping.get() || closed.get()) return
            try {
                val ready: Boolean
                synchronized(lock) {
                    capturedContentWidth = width
                    capturedContentHeight = height
                    geometryVerified = computeGeometryVerifiedLocked(
                        displayWidth,
                        displayHeight,
                        capturedContentWidth,
                        capturedContentHeight,
                        capturedContentVisible,
                    )
                    ready = geometryVerified
                }
                onGeometryChanged("Captured content resized to ${width}x${height}", ready)
            } catch (e: Exception) {
                onProjectionRevoked("Captured content resize error: ${e.message}")
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (stopping.get() || closed.get()) return
            try {
                val ready: Boolean
                val msg: String
                synchronized(lock) {
                    capturedContentVisible = isVisible
                    if (!isVisible) {
                        geometryVerified = false
                        ready = false
                        msg = "Captured content became invisible (app-only or occluded projection)"
                    } else {
                        // Re-read current default display metrics and re-verify geometry before
                        // restoring safe status after visibility returns.
                        val metrics = readDisplayMetrics()
                        displayWidth = metrics.width
                        displayHeight = metrics.height
                        displayDpi = metrics.dpi
                        rotationDegrees = metrics.rotationDegrees
                        geometryVerified = computeGeometryVerifiedLocked(
                            displayWidth,
                            displayHeight,
                            capturedContentWidth,
                            capturedContentHeight,
                            true,
                        )
                        ready = geometryVerified
                        msg = if (ready) {
                            "Captured content visibility restored and geometry re-verified"
                        } else {
                            "Captured content visibility restored but geometry remains unverified (${capturedContentWidth}x${capturedContentHeight} vs ${displayWidth}x${displayHeight})"
                        }
                    }
                }
                onGeometryChanged(msg, ready)
            } catch (e: Exception) {
                onProjectionRevoked("Captured visibility callback error: ${e.message}")
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || stopping.get() || closed.get()) return
            try {
                val metrics = readDisplayMetrics()
                if (metrics.width != displayWidth ||
                    metrics.height != displayHeight ||
                    metrics.rotationDegrees != rotationDegrees
                ) {
                    resizeSingleVirtualDisplay(metrics)
                }
            } catch (e: Exception) {
                onProjectionRevoked("Display change reconfiguration failed: ${e.message}")
            }
        }
    }

    fun start() {
        synchronized(lock) {
            if (stopping.get() || closed.get()) return
            try {
                // Android 14 requires registering MediaProjection.Callback BEFORE createVirtualDisplay.
                mediaProjection.registerCallback(projectionCallback, captureHandler)
                callbackRegistered = true
                displayManager.registerDisplayListener(displayListener, captureHandler)
                displayListenerRegistered = true

                val metrics = readDisplayMetrics()
                displayWidth = metrics.width
                displayHeight = metrics.height
                displayDpi = metrics.dpi
                rotationDegrees = metrics.rotationDegrees
                capturedContentWidth = metrics.width
                capturedContentHeight = metrics.height
                capturedContentVisible = true

                val reader = ImageReader.newInstance(metrics.width, metrics.height, PixelFormat.RGBA_8888, 2)
                reader.setOnImageAvailableListener(imageAvailableListener, captureHandler)
                val vd = try {
                    mediaProjection.createVirtualDisplay(
                        "AgentDroidCapture",
                        metrics.width,
                        metrics.height,
                        metrics.dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        reader.surface,
                        null,
                        captureHandler,
                    )
                } catch (e: Exception) {
                    try {
                        reader.close()
                    } catch (_: Exception) {
                    }
                    throw e
                }
                imageReader = reader
                virtualDisplay = vd
                geometryVerified = computeGeometryVerifiedLocked(
                    displayWidth,
                    displayHeight,
                    capturedContentWidth,
                    capturedContentHeight,
                    capturedContentVisible,
                )
            } catch (e: Exception) {
                cleanupLocked()
                captureThread.quitSafely()
                throw e
            }
        }
    }

    /**
     * Reconfigures the SINGLE existing VirtualDisplay using `resize()` + `setSurface()` with a
     * serialized ImageReader swap. NEVER calls `mediaProjection.createVirtualDisplay()` a second time.
     */
    private fun resizeSingleVirtualDisplay(metrics: MetricsSnapshot) {
        var changed = false
        var ready = false
        synchronized(lock) {
            if (stopping.get() || closed.get()) return
            val vd = virtualDisplay ?: return
            val oldReader = imageReader

            val newReader = ImageReader.newInstance(metrics.width, metrics.height, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener(imageAvailableListener, captureHandler)
            try {
                vd.resize(metrics.width, metrics.height, metrics.dpi)
                vd.setSurface(newReader.surface)
            } catch (e: Exception) {
                try {
                    newReader.close()
                } catch (_: Exception) {
                }
                geometryVerified = false
                throw e
            }

            imageReader = newReader
            try {
                oldReader?.setOnImageAvailableListener(null, null)
                oldReader?.close()
            } catch (_: Exception) {
            }

            displayWidth = metrics.width
            displayHeight = metrics.height
            displayDpi = metrics.dpi
            rotationDegrees = metrics.rotationDegrees
            capturedContentWidth = metrics.width
            capturedContentHeight = metrics.height
            lastDeliveredTimestampNs = 0L
            geometryVerified = computeGeometryVerifiedLocked(
                displayWidth,
                displayHeight,
                capturedContentWidth,
                capturedContentHeight,
                capturedContentVisible,
            )
            ready = geometryVerified
            changed = true
        }
        if (changed) {
            onGeometryChanged(
                "Display changed to ${metrics.width}x${metrics.height} (rot=${metrics.rotationDegrees})",
                ready,
            )
        }
    }

    fun currentGeometry(): CaptureGeometry = synchronized(lock) {
        CaptureGeometry(
            width = displayWidth,
            height = displayHeight,
            rotationDegrees = rotationDegrees,
            displayId = Display.DEFAULT_DISPLAY,
            contentVisible = capturedContentVisible,
            geometryVerified = geometryVerified,
        )
    }

    /**
     * Non-blocking stop notification: immediately prevents any new capture/JNI ingest from starting
     * and wakes any waiting frame signal without blocking on the capture lock.
     */
    fun markStopping() {
        stopping.set(true)
        synchronized(frameSignalLock) {
            frameSignalLock.notifyAll()
        }
    }

    /**
     * Synchronizes HUD hide handoff via Choreographer commit timestamp, waits for a fresh frame
     * generation / timestamp rather than relying only on a fixed 50ms sleep, and runs synchronous
     * JNI ingest strictly inside `synchronized(lock)` so `Image`/`DirectByteBuffer` can NEVER
     * outlive `ImageReader.close()` or surface swaps.
     */
    fun captureAndIngest(sessionId: Long, sessionEpoch: Long, hud: Hud?): CaptureOutcome {
        if (stopping.get() || closed.get()) {
            return CaptureOutcome.HandoffFailed("Capture stopped")
        }

        val genBeforeHide = availableFrameGeneration.get()
        val handoff = hud?.setHiddenForCaptureSync(true)
            ?: HudCaptureHandoff(verified = true, commitTimestampNs = System.nanoTime())
        if (!handoff.verified) {
            hud?.setHiddenForCaptureSync(false)
            return CaptureOutcome.HandoffFailed(
                "HUD hide handoff failed or timed out; refusing unverified capture",
            )
        }

        try {
            if (stopping.get() || closed.get()) {
                return CaptureOutcome.HandoffFailed("Capture stopped during HUD handoff")
            }

            // Wait on ImageReader's OnImageAvailableListener for a new compositor frame generated
            // after the HUD hide commit (bounded 220ms wait instead of blind 50ms sleep).
            val waitDeadlineNs = System.nanoTime() + 220_000_000L
            synchronized(frameSignalLock) {
                while (!stopping.get() &&
                    !closed.get() &&
                    availableFrameGeneration.get() <= genBeforeHide
                ) {
                    val remainingMs = (waitDeadlineNs - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) break
                    try {
                        frameSignalLock.wait(remainingMs.coerceAtMost(40L))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return CaptureOutcome.HandoffFailed("Interrupted waiting for post-hide frame")
                    }
                }
            }
            if (stopping.get() || closed.get()) {
                return CaptureOutcome.HandoffFailed("Capture stopped before frame acquire")
            }

            synchronized(lock) {
                if (stopping.get() || closed.get()) {
                    return CaptureOutcome.HandoffFailed("Capture closed before acquire")
                }
                val reader = imageReader ?: return CaptureOutcome.NoFrameYet
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return CaptureOutcome.NoFrameYet

                try {
                    val frameTsNs = image.timestamp
                    val currentGen = availableFrameGeneration.get()
                    val postHideVerified = (currentGen > genBeforeHide) ||
                        (frameTsNs >= handoff.commitTimestampNs) ||
                        (lastDeliveredTimestampNs == 0L && frameTsNs > 0L)

                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val imgW = image.width
                    val imgH = image.height
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride

                    val frameId = NativeFrame.ingestForSession(
                        directByteBuffer = buffer,
                        width = imgW,
                        height = imgH,
                        rowStride = rowStride,
                        pixelStride = pixelStride,
                        sessionId = sessionId,
                        sessionEpoch = sessionEpoch,
                        displayId = Display.DEFAULT_DISPLAY,
                        rotationDegrees = rotationDegrees,
                        displayWidth = displayWidth,
                        displayHeight = displayHeight,
                        contentLeft = 0,
                        contentTop = 0,
                        contentWidth = capturedContentWidth,
                        contentHeight = capturedContentHeight,
                        contentVisible = capturedContentVisible,
                        geometryVerified = geometryVerified,
                    )
                    return if (frameId > 0L) {
                        lastDeliveredTimestampNs = frameTsNs
                        CaptureOutcome.Captured(
                            frameId = frameId,
                            frameTimestampNs = frameTsNs,
                            frameGeneration = currentGen,
                            hudHideVerified = postHideVerified,
                        )
                    } else {
                        CaptureOutcome.NoFrameYet
                    }
                } finally {
                    // Always close Image strictly inside `synchronized(lock)` before releasing lock.
                    try {
                        image.close()
                    } catch (_: Exception) {
                    }
                }
            }
        } finally {
            hud?.setHiddenForCaptureSync(false)
        }
    }

    fun close() {
        markStopping()
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            cleanupLocked()
        }
        captureThread.quitSafely()
    }

    private fun cleanupLocked() {
        if (displayListenerRegistered) {
            try {
                displayManager.unregisterDisplayListener(displayListener)
            } catch (_: Exception) {
            }
            displayListenerRegistered = false
        }
        if (callbackRegistered) {
            try {
                mediaProjection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            callbackRegistered = false
        }
        try {
            virtualDisplay?.setSurface(null)
        } catch (_: Exception) {
        }
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        try {
            mediaProjection.stop()
        } catch (_: Exception) {
        }
    }

    private data class MetricsSnapshot(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val rotationDegrees: Int,
    )

    private fun readDisplayMetrics(): MetricsSnapshot {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotDeg = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val dpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            MetricsSnapshot(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), dpi, rotDeg)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display?.getRealMetrics(dm)
            MetricsSnapshot(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1), dpi, rotDeg)
        }
    }
}
