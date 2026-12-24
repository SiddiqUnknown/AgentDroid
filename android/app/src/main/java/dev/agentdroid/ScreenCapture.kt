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

data class CaptureGeometry(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val displayId: Int,
    val contentVisible: Boolean,
    val geometryVerified: Boolean,
)

class ScreenCapture(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionRevoked: (reason: String) -> Unit,
    private val onGeometryChanged: (reason: String) -> Unit,
) {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val captureThread = HandlerThread("AgentDroid-Capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    // Serializes Image/DirectByteBuffer JNI usage against ImageReader.close() and resize/surface swaps.
    private val lock = Any()
    private val stopping = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private var callbackRegistered = false
    private var displayListenerRegistered = false
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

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

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!stopping.get() && !closed.get()) {
                onProjectionRevoked("Screen capture permission was stopped or revoked.")
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (stopping.get() || closed.get()) return
            try {
                synchronized(lock) {
                    capturedContentWidth = width
                    capturedContentHeight = height
                    // Mark geometry unverified if reported captured content diverges from full default display.
                    geometryVerified = width > 0 && height > 0 &&
                        displayWidth > 0 && displayHeight > 0 &&
                        kotlin.math.abs(width - displayWidth) * 100 <= displayWidth * 2 &&
                        kotlin.math.abs(height - displayHeight) * 100 <= displayHeight * 2
                }
                onGeometryChanged("Captured content resized to ${width}x${height}")
            } catch (e: Exception) {
                onProjectionRevoked("Captured content resize error: ${e.message}")
            }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (stopping.get() || closed.get()) return
            try {
                synchronized(lock) {
                    capturedContentVisible = isVisible
                    if (!isVisible) {
                        geometryVerified = false
                    }
                }
                if (!isVisible) {
                    onGeometryChanged("Captured content became invisible (app-only or occluded projection)")
                }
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
                geometryVerified = metrics.width > 0 && metrics.height > 0

                val reader = ImageReader.newInstance(metrics.width, metrics.height, PixelFormat.RGBA_8888, 2)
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
            } catch (e: Exception) {
                cleanupLocked()
                captureThread.quitSafely()
                throw e
            }
        }
    }

    /**
     * Reconfigures the SINGLE existing VirtualDisplay using `resize()` + `setSurface()` with a
     * serialized ImageReader swap. NEVER calls `mediaProjection.createVirtualDisplay()` a second time
     * (which throws SecurityException on Android 14).
     */
    private fun resizeSingleVirtualDisplay(metrics: MetricsSnapshot) {
        var changed = false
        synchronized(lock) {
            if (stopping.get() || closed.get()) return
            val vd = virtualDisplay ?: return
            val oldReader = imageReader

            val newReader = ImageReader.newInstance(metrics.width, metrics.height, PixelFormat.RGBA_8888, 2)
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
                oldReader?.close()
            } catch (_: Exception) {
            }

            displayWidth = metrics.width
            displayHeight = metrics.height
            displayDpi = metrics.dpi
            rotationDegrees = metrics.rotationDegrees
            capturedContentWidth = metrics.width
            capturedContentHeight = metrics.height
            geometryVerified = capturedContentVisible && metrics.width > 0 && metrics.height > 0
            changed = true
        }
        if (changed) {
            onGeometryChanged(
                "Display changed to ${metrics.width}x${metrics.height} (rot=${metrics.rotationDegrees})",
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
     * without waiting on the capture lock. Call `close()` separately for resource teardown.
     */
    fun markStopping() {
        stopping.set(true)
    }

    /**
     * Acquires the latest RGBA frame and runs synchronous JNI ingest strictly inside `synchronized(lock)`
     * so `Image` and its `DirectByteBuffer` can NEVER outlive `ImageReader.close()` or surface swaps.
     */
    fun captureAndIngest(sessionId: Long, sessionEpoch: Long, hud: Hud?): Long? {
        if (stopping.get() || closed.get()) return null

        // Hide HUD briefly so the captured frame excludes our own overlay.
        hud?.setHiddenForCaptureSync(true)
        try {
            // Allow one compositor frame (~50ms) so the surface reflects hidden HUD.
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            if (stopping.get() || closed.get()) return null

            synchronized(lock) {
                if (stopping.get() || closed.get()) return null
                val reader = imageReader ?: return null
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return null

                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val imgW = image.width
                    val imgH = image.height
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride

                    // Pass exact visibility & captured content dimensions without faking display size
                    // when visibility == false.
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
                    return if (frameId > 0L) frameId else null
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
        stopping.set(true)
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
