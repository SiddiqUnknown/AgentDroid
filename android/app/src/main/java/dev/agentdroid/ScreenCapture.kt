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

class ScreenCapture(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionRevoked: (reason: String) -> Unit,
) {
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val captureThread = HandlerThread("AgentDroid-Capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private val lock = Any()
    private val closed = AtomicBoolean(false)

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

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed.get()) {
                onProjectionRevoked("Screen capture permission was stopped or revoked.")
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            capturedContentWidth = width
            capturedContentHeight = height
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            capturedContentVisible = isVisible
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && !closed.get()) {
                val (w, h, _, rot) = readDisplayMetrics()
                if (w != displayWidth || h != displayHeight || rot != rotationDegrees) {
                    recreateSurface()
                }
            }
        }
    }

    fun start() {
        synchronized(lock) {
            if (closed.get()) return
            // Android 14 requires registering MediaProjection.Callback before createVirtualDisplay.
            mediaProjection.registerCallback(projectionCallback, captureHandler)
            displayManager.registerDisplayListener(displayListener, captureHandler)
            createSurfaceLocked()
        }
    }

    private fun recreateSurface() {
        synchronized(lock) {
            if (closed.get()) return
            releaseSurfaceLocked()
            createSurfaceLocked()
        }
    }

    private fun createSurfaceLocked() {
        val (w, h, dpi, rot) = readDisplayMetrics()
        displayWidth = w
        displayHeight = h
        displayDpi = dpi
        rotationDegrees = rot
        if (capturedContentWidth == 0 || capturedContentHeight == 0) {
            capturedContentWidth = w
            capturedContentHeight = h
        }

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val vd = mediaProjection.createVirtualDisplay(
            "AgentDroidCapture",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler,
        )
        imageReader = reader
        virtualDisplay = vd
    }

    private fun releaseSurfaceLocked() {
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
    }

    /**
     * Acquires the latest RGBA frame, passes its DirectByteBuffer synchronously to Rust via JNI,
     * and closes the Image immediately in `finally` BEFORE returning (never holds Bitmap history).
     * Returns positive frameId on success, or null if no frame is available yet.
     */
    fun captureAndIngest(sessionId: Long, hud: Hud?): Long? {
        if (closed.get()) return null

        // Hide HUD briefly so the captured frame excludes our own overlay.
        hud?.setHiddenForCaptureSync(true)
        try {
            // Allow one compositor frame (~50ms) so the surface reflects hidden HUD.
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return null
            }
            if (closed.get()) return null

            val reader = synchronized(lock) { imageReader } ?: return null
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

                val contentW = if (capturedContentVisible && capturedContentWidth > 0) {
                    capturedContentWidth
                } else {
                    displayWidth
                }
                val contentH = if (capturedContentVisible && capturedContentHeight > 0) {
                    capturedContentHeight
                } else {
                    displayHeight
                }

                val frameId = NativeFrame.ingestForSession(
                    directByteBuffer = buffer,
                    width = imgW,
                    height = imgH,
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    sessionId = sessionId,
                    rotationDegrees = rotationDegrees,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    contentLeft = 0,
                    contentTop = 0,
                    contentWidth = contentW,
                    contentHeight = contentH,
                )
                return if (frameId > 0L) frameId else null
            } finally {
                // Always release the Image back to ImageReader immediately before any HTTP work.
                image.close()
            }
        } finally {
            hud?.setHiddenForCaptureSync(false)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            try {
                displayManager.unregisterDisplayListener(displayListener)
            } catch (_: Exception) {
            }
            try {
                mediaProjection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            releaseSurfaceLocked()
            try {
                mediaProjection.stop()
            } catch (_: Exception) {
            }
        }
        captureThread.quitSafely()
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
