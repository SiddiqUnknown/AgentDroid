package dev.agentdroid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

data class GridSpec(
    val cols: Int,
    val rows: Int,
    val xTicks: List<Int>,
    val yTicks: List<Int>,
)

/**
 * Draws a light display-coordinate grid onto an ALREADY privacy-masked JPEG from Rust
 * `prepare_live_frame` so Gemini Live can tap canvas/game controls precisely without
 * ever showing the grid on the user's screen.
 */
object VisualGridOverlay {
    private const val SPARSE_NODE_THRESHOLD = 3
    const val DEFAULT_LIVE_MAX_EDGE_PX = 768
    private const val LIVE_JPEG_QUALITY = 65
    private const val GRID_JPEG_QUALITY = 68

    fun isSparseCanvasTree(prunedTreeText: String): Boolean {
        val nodeCount = prunedTreeText.lineSequence().count { it.trimStart().startsWith("#") }
        return nodeCount <= SPARSE_NODE_THRESHOLD
    }

    fun computeGridSpec(displayWidth: Int, displayHeight: Int): GridSpec {
        val isLandscape = displayWidth > displayHeight
        val cols = if (isLandscape) 6 else 4
        val rows = if (isLandscape) 4 else 6
        val xTicks = (1 until cols).map { (displayWidth * it) / cols }
        val yTicks = (1 until rows).map { (displayHeight * it) / rows }
        return GridSpec(cols = cols, rows = rows, xTicks = xTicks, yTicks = yTicks)
    }

    fun prepareLiveFrameJpeg(
        jpegBytes: ByteArray,
        displayWidth: Int,
        displayHeight: Int,
        drawGrid: Boolean,
        maxEdgePx: Int = DEFAULT_LIVE_MAX_EDGE_PX,
    ): ByteArray {
        if (jpegBytes.isEmpty()) return jpegBytes
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        var working: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
                ?: return jpegBytes

            val srcW = decoded.width
            val srcH = decoded.height
            if (srcW <= 0 || srcH <= 0) return jpegBytes

            val maxSrc = max(srcW, srcH)
            val safeMaxEdge = maxEdgePx.coerceAtLeast(160)
            val base = if (maxSrc > safeMaxEdge) {
                val scale = safeMaxEdge.toFloat() / maxSrc.toFloat()
                val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
                val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, dstW, dstH, true).also { scaled = it }
            } else {
                decoded
            }

            working = if (!drawGrid || base.isMutable) {
                base
            } else {
                base.copy(Bitmap.Config.ARGB_8888, true) ?: return jpegBytes
            }

            if (drawGrid && displayWidth > 0 && displayHeight > 0) {
                val bmpW = working.width
                val bmpH = working.height
                val canvas = Canvas(working)
                val spec = computeGridSpec(displayWidth, displayHeight)
                val strokePx = max(1.5f, bmpW / 480f)
                val textSizePx = max(16f, bmpW / 32f)

                val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(120, 94, 234, 212)
                    strokeWidth = strokePx
                    style = Paint.Style.STROKE
                }
                val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(185, 11, 17, 23)
                    style = Paint.Style.FILL
                }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = textSizePx
                    isFakeBoldText = true
                }

                val padX = textSizePx * 0.35f
                val padY = textSizePx * 0.2f
                val fm = textPaint.fontMetrics
                val textH = fm.descent - fm.ascent

                for (xTick in spec.xTicks) {
                    val px = (xTick.toFloat() * bmpW.toFloat()) / displayWidth.toFloat()
                    canvas.drawLine(px, 0f, px, bmpH.toFloat(), linePaint)
                    val label = xTick.toString()
                    val tw = textPaint.measureText(label)
                    val left = (px - tw / 2f - padX).coerceIn(2f, (bmpW - tw - padX * 2f - 2f).coerceAtLeast(2f))
                    val top = 4f
                    val rect = RectF(left, top, left + tw + padX * 2f, top + textH + padY * 2f)
                    canvas.drawRoundRect(rect, 6f, 6f, pillPaint)
                    canvas.drawText(label, rect.left + padX, rect.top + padY - fm.ascent, textPaint)
                }

                for (yTick in spec.yTicks) {
                    val py = (yTick.toFloat() * bmpH.toFloat()) / displayHeight.toFloat()
                    canvas.drawLine(0f, py, bmpW.toFloat(), py, linePaint)
                    val label = yTick.toString()
                    val tw = textPaint.measureText(label)
                    val top = (py - (textH + padY * 2f) / 2f).coerceIn(
                        textH + padY * 2f + 8f,
                        (bmpH - textH - padY * 2f - 2f).coerceAtLeast(textH + padY * 2f + 8f),
                    )
                    val rect = RectF(4f, top, 4f + tw + padX * 2f, top + textH + padY * 2f)
                    canvas.drawRoundRect(rect, 6f, 6f, pillPaint)
                    canvas.drawText(label, rect.left + padX, rect.top + padY - fm.ascent, textPaint)
                }

                val badge = "GRID ${displayWidth}x${displayHeight}"
                val bw = textPaint.measureText(badge)
                val bLeft = (bmpW - bw - padX * 2f - 6f).coerceAtLeast(4f)
                val bRect = RectF(bLeft, 4f, bLeft + bw + padX * 2f, 4f + textH + padY * 2f)
                canvas.drawRoundRect(bRect, 6f, 6f, pillPaint)
                canvas.drawText(badge, bRect.left + padX, bRect.top + padY - fm.ascent, textPaint)
            }

            val quality = if (drawGrid) GRID_JPEG_QUALITY else LIVE_JPEG_QUALITY
            val out = ByteArrayOutputStream(minOf(jpegBytes.size, 64 * 1024) + 2048)
            if (working.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                val compressed = out.toByteArray()
                if (!drawGrid && compressed.size >= jpegBytes.size) jpegBytes else compressed
            } else {
                jpegBytes
            }
        } catch (_: Exception) {
            jpegBytes
        } finally {
            if (working != null && working !== scaled && working !== decoded && !working.isRecycled) {
                working.recycle()
            }
            if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (decoded != null && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    fun drawCoordinateGrid(
        jpegBytes: ByteArray,
        displayWidth: Int,
        displayHeight: Int,
    ): ByteArray = prepareLiveFrameJpeg(
        jpegBytes = jpegBytes,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        drawGrid = true,
        maxEdgePx = DEFAULT_LIVE_MAX_EDGE_PX,
    )
}
