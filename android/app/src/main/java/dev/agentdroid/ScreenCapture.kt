package dev.agentdroid

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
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

    // Serializes Image/DirectByteBuffer JNI usage against ImageReader.close() and surface swaps.
    private val lock = Any()
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private var callbackRegistered = false
    private var displayListenerRegistered = false
    private var virtualDisplay: VirtualDisplay? = null
    private var currentReader: AndroidReaderHandle? = null

    @Volatile
    private var activeHudForCapture: Hud? = null

    @Volatile
    private var activeSessionIdForCapture: Long = 0L

    @Volatile
    private var activeSessionEpochForCapture: Long = 0L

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

    private var pendingRotationRecheck: Runnable? = null

    private class AndroidImageBuffer(val image: Image) : PostHideCaptureGate.FrameBuffer {
        override val timestampNs: Long
            get() = image.timestamp

        override fun close() {
            image.close()
        }
    }

    private class AndroidReaderHandle(
        override val token: Long,
        val reader: ImageReader,
    ) : PostHideCaptureGate.ReaderHandle<AndroidImageBuffer> {
        override fun acquireNext(): AndroidImageBuffer? = try {
            reader.acquireNextImage()?.let { AndroidImageBuffer(it) }
        } catch (_: Exception) {
            null
        }
    }

    private val captureGate: PostHideCaptureGate<AndroidImageBuffer> = PostHideCaptureGate(
        captureLock = lock,
        driver = object : PostHideCaptureGate.CaptureDriver<AndroidImageBuffer> {
            override fun isStopped(): Boolean = stopping.get() || closed.get()

            override fun hideHudForCapture(): Boolean {
                val hud = activeHudForCapture ?: return true
                return hud.setHiddenForCaptureSync(true).verified
            }

            override fun restoreHudAfterCapture() {
                activeHudForCapture?.setHiddenForCaptureSync(false)
            }

            override fun drainCurrentReaderLocked(): Long {
                val handle = currentReader ?: return 0L
                var maxTs = 0L
                while (true) {
                    val img = handle.acquireNext() ?: break
                    try {
                        if (img.timestampNs > maxTs) {
                            maxTs = img.timestampNs
                        }
                    } finally {
                        try {
                            img.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                return maxTs
            }

            override fun installFreshPostHideReaderLocked(
                newReaderToken: Long,
            ): PostHideCaptureGate.ReaderHandle<AndroidImageBuffer>? {
                if (stopping.get() || closed.get()) return null
                val vd = virtualDisplay ?: return null
                val w = displayWidth
                val h = displayHeight
                if (w <= 0 || h <= 0) return null

                val oldHandle = currentReader
                val newReader = try {
                    ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                } catch (_: Exception) {
                    return null
                }
                newReader.setOnImageAvailableListener(
                    { captureGate.onImageAvailable(newReaderToken) },
                    captureHandler,
                )
                try {
                    // Swap surface on the SINGLE existing VirtualDisplay so old pre-hide buffers
                    // cannot leak and SurfaceFlinger produces a fresh post-hide frame even on a
                    // static screen or after a network stall.
                    vd.setSurface(newReader.surface)
                } catch (_: Exception) {
                    try {
                        newReader.setOnImageAvailableListener(null, null)
                        newReader.close()
                    } catch (_: Exception) {
                    }
                    return null
                }

                val newHandle = AndroidReaderHandle(newReaderToken, newReader)
                currentReader = newHandle
                try {
                    oldHandle?.reader?.setOnImageAvailableListener(null, null)
                    oldHandle?.reader?.close()
                } catch (_: Exception) {
                }
                return newHandle
            }

            override fun currentReaderLocked(): PostHideCaptureGate.ReaderHandle<AndroidImageBuffer>? =
                currentReader

            override fun ingestLocked(
                frame: AndroidImageBuffer,
                frameGeneration: Long,
                frameTimestampNs: Long,
            ): Long {
                val image = frame.image
                val plane = image.planes[0]
                return NativeFrame.ingestForSession(
                    directByteBuffer = plane.buffer,
                    width = image.width,
                    height = image.height,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                    sessionId = activeSessionIdForCapture,
                    sessionEpoch = activeSessionEpochForCapture,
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
                    frameGeneration = frameGeneration,
                    frameTimestampNs = frameTimestampNs,
                )
            }
        },
    )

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
        return wOk && hOk && virtualDisplay != null && currentReader != null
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
                val metrics = readDisplayMetrics()
                if (metrics.width != displayWidth ||
                    metrics.height != displayHeight ||
                    metrics.rotationDegrees != rotationDegrees
                ) {
                    resizeSingleVirtualDisplay(metrics, observedContentW = width, observedContentH = height)
                    return
                }
                val ready: Boolean
                val shouldRecheckRotation: Boolean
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
                    shouldRecheckRotation = !geometryVerified && width == displayHeight && height == displayWidth
                }
                if (shouldRecheckRotation) {
                    scheduleRotationSettleRecheck(attempt = 1)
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

                val initialToken = captureGate.allocateReaderTokenLocked()
                val reader = ImageReader.newInstance(metrics.width, metrics.height, PixelFormat.RGBA_8888, 2)
                reader.setOnImageAvailableListener(
                    { captureGate.onImageAvailable(initialToken) },
                    captureHandler,
                )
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
                        reader.setOnImageAvailableListener(null, null)
                        reader.close()
                    } catch (_: Exception) {
                    }
                    throw e
                }
                currentReader = AndroidReaderHandle(initialToken, reader)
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

    private fun scheduleRotationSettleRecheck(attempt: Int) {
        if (stopping.get() || closed.get() || attempt > MAX_ROTATION_RECHECK_ATTEMPTS) return
        val runnable = Runnable {
            if (stopping.get() || closed.get()) return@Runnable
            synchronized(lock) {
                pendingRotationRecheck = null
            }
            val metrics = readDisplayMetrics()
            if (metrics.width != displayWidth ||
                metrics.height != displayHeight ||
                metrics.rotationDegrees != rotationDegrees
            ) {
                resizeSingleVirtualDisplay(metrics)
            } else if (!geometryVerified && attempt < MAX_ROTATION_RECHECK_ATTEMPTS) {
                scheduleRotationSettleRecheck(attempt + 1)
            }
        }
        synchronized(lock) {
            pendingRotationRecheck?.let { captureHandler.removeCallbacks(it) }
            pendingRotationRecheck = runnable
        }
        captureHandler.postDelayed(runnable, ROTATION_RECHECK_DELAY_MS)
    }

    private fun cancelPendingRotationRecheckLocked() {
        pendingRotationRecheck?.let { captureHandler.removeCallbacks(it) }
        pendingRotationRecheck = null
    }

    /**
     * Reconfigures the SINGLE existing VirtualDisplay using `resize()` + `setSurface()` with a
     * serialized ImageReader swap and new reader token. NEVER calls `createVirtualDisplay()` twice.
     */
    private fun resizeSingleVirtualDisplay(
        metrics: MetricsSnapshot,
        observedContentW: Int? = null,
        observedContentH: Int? = null,
    ) {
        var changed = false
        var ready = false
        synchronized(lock) {
            if (stopping.get() || closed.get()) return
            cancelPendingRotationRecheckLocked()
            val vd = virtualDisplay ?: return
            val oldHandle = currentReader

            val newToken = captureGate.allocateReaderTokenLocked()
            val newReader = ImageReader.newInstance(metrics.width, metrics.height, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener(
                { captureGate.onImageAvailable(newToken) },
                captureHandler,
            )
            try {
                vd.resize(metrics.width, metrics.height, metrics.dpi)
                vd.setSurface(newReader.surface)
            } catch (e: Exception) {
                try {
                    newReader.setOnImageAvailableListener(null, null)
                    newReader.close()
                } catch (_: Exception) {
                }
                geometryVerified = false
                throw e
            }

            currentReader = AndroidReaderHandle(newToken, newReader)
            try {
                oldHandle?.reader?.setOnImageAvailableListener(null, null)
                oldHandle?.reader?.close()
            } catch (_: Exception) {
            }

            displayWidth = metrics.width
            displayHeight = metrics.height
            displayDpi = metrics.dpi
            rotationDegrees = metrics.rotationDegrees
            val useObserved = observedContentW != null && observedContentH != null &&
                kotlin.math.abs(observedContentW - metrics.width) * 100 <= metrics.width * 2 &&
                kotlin.math.abs(observedContentH - metrics.height) * 100 <= metrics.height * 2
            capturedContentWidth = if (useObserved) observedContentW!! else metrics.width
            capturedContentHeight = if (useObserved) observedContentH!! else metrics.height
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
     * Non-blocking stop notification: immediately prevents new capture/JNI ingest and wakes
     * any waiting post-hide reader without contending on `lock`.
     */
    fun markStopping() {
        stopping.set(true)
        synchronized(lock) {
            cancelPendingRotationRecheckLocked()
        }
        captureGate.wakeOnStop()
    }

    fun captureAndIngest(sessionId: Long, sessionEpoch: Long, hud: Hud?): CaptureOutcome {
        activeSessionIdForCapture = sessionId
        activeSessionEpochForCapture = sessionEpoch
        activeHudForCapture = hud
        return try {
            captureGate.captureOnce()
        } finally {
            activeHudForCapture = null
        }
    }

    fun captureFastLatestNoHide(sessionId: Long, sessionEpoch: Long): CaptureOutcome {
        activeSessionIdForCapture = sessionId
        activeSessionEpochForCapture = sessionEpoch
        activeHudForCapture = null
        return try {
            val fast = captureGate.captureLatestWithoutHide(fastWaitMs = 180L)
            if (fast is CaptureOutcome.NoFrameYet && !stopping.get() && !closed.get()) {
                captureGate.captureOnce()
            } else {
                fast
            }
        } finally {
            activeHudForCapture = null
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
        cancelPendingRotationRecheckLocked()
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
            currentReader?.reader?.setOnImageAvailableListener(null, null)
            currentReader?.reader?.close()
        } catch (_: Exception) {
        }
        currentReader = null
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
        // Prefer Display.getRealMetrics() because it reads live logical dimensions from
        // DisplayManagerGlobal rather than a background Service's stale maximumWindowMetrics.
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(dm)
        var rawW = dm.widthPixels
        var rawH = dm.heightPixels
        if ((rawW <= 0 || rawH <= 0) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        }
        val mode = display?.mode
        val (resolvedW, resolvedH) = resolveRotatedDimensions(
            rawWidth = rawW,
            rawHeight = rawH,
            physicalWidth = mode?.physicalWidth ?: 0,
            physicalHeight = mode?.physicalHeight ?: 0,
            rotationDegrees = rotDeg,
        )
        return MetricsSnapshot(resolvedW.coerceAtLeast(1), resolvedH.coerceAtLeast(1), dpi, rotDeg)
    }

    companion object {
        private const val ROTATION_RECHECK_DELAY_MS = 100L
        private const val MAX_ROTATION_RECHECK_ATTEMPTS = 8

        internal fun resolveRotatedDimensions(
            rawWidth: Int,
            rawHeight: Int,
            physicalWidth: Int,
            physicalHeight: Int,
            rotationDegrees: Int,
        ): Pair<Int, Int> {
            if (rawWidth <= 0 || rawHeight <= 0) {
                return rawWidth.coerceAtLeast(1) to rawHeight.coerceAtLeast(1)
            }
            if (physicalWidth > 0 && physicalHeight > 0 && physicalWidth != physicalHeight && rawWidth != rawHeight) {
                val naturalLandscape = physicalWidth > physicalHeight
                val expectedLandscape = if (rotationDegrees == 90 || rotationDegrees == 270) {
                    !naturalLandscape
                } else {
                    naturalLandscape
                }
                if ((rawWidth > rawHeight) != expectedLandscape) {
                    return rawHeight to rawWidth
                }
            }
            return rawWidth to rawHeight
        }
    }
}
