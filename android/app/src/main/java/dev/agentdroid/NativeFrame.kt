package dev.agentdroid

import java.nio.ByteBuffer

object NativeFrame {
    init {
        System.loadLibrary("agentdroid_core")
    }

    /**
     * Synchronous direct-buffer RGBA ingest bound to the active Rust session.
     * The native code borrows the DirectByteBuffer slice synchronously and never
     * retains the pointer after returning.
     */
    @JvmStatic
    external fun ingest(
        directByteBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): Long

    /**
     * Synchronous direct-buffer RGBA ingest with explicit session ID, monotonic epoch,
     * display ID, rotation, visibility, and Android 14 MediaProjection content bounds.
     * Rust validates `(sessionId, sessionEpoch, !stopped)` atomically under the frame store lock.
     */
    @JvmStatic
    external fun ingestForSession(
        directByteBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        sessionId: Long,
        sessionEpoch: Long,
        displayId: Int,
        rotationDegrees: Int,
        displayWidth: Int,
        displayHeight: Int,
        contentLeft: Int,
        contentTop: Int,
        contentWidth: Int,
        contentHeight: Int,
        contentVisible: Boolean,
        geometryVerified: Boolean,
        frameGeneration: Long,
        frameTimestampNs: Long,
    ): Long
}
