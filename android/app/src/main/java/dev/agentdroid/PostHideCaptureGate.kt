package dev.agentdroid

import java.util.concurrent.atomic.AtomicLong

/**
 * Production post-hide capture freshness gate.
 *
 * Enforces:
 * - HUD hide handoff verification before touching capture buffers.
 * - Full drain & close of pre-hide queued buffers strictly inside `captureLock`.
 * - Fresh post-hide `ImageReader` surface boundary token on the same `VirtualDisplay`
 *   so old queued buffers cannot leak across the hide boundary and static screens /
 *   post-network-stall captures still receive a newly composited frame.
 * - Strict token matching (delayed callbacks from old readers are ignored; concurrent
 *   display resize/swap invalidates the active wait immediately).
 * - Strictly monotonic producer frame timestamp (`ts > 0 && ts > baselineTs`) without
 *   ever comparing `Choreographer`/`System.nanoTime()` against `Image.getTimestamp()`.
 */
class PostHideCaptureGate<T : PostHideCaptureGate.FrameBuffer>(
    private val captureLock: Any,
    private val driver: CaptureDriver<T>,
    private val timeoutMs: Long = 900L,
    private val waitSliceMs: Long = 25L,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    interface FrameBuffer : AutoCloseable {
        val timestampNs: Long
    }

    interface ReaderHandle<T : FrameBuffer> {
        val token: Long
        fun acquireNext(): T?
    }

    interface CaptureDriver<T : FrameBuffer> {
        fun isStopped(): Boolean
        fun hideHudForCapture(): Boolean
        fun restoreHudAfterCapture()

        /** Drains and closes all queued buffers on the current reader inside `captureLock`, returning max ts seen. */
        fun drainCurrentReaderLocked(): Long

        /**
         * Installs a fresh `ImageReader` bound to `newReaderToken` on the existing `VirtualDisplay`
         * inside `captureLock` and closes the previous reader inside `captureLock`.
         */
        fun installFreshPostHideReaderLocked(newReaderToken: Long): ReaderHandle<T>?

        /** Returns the currently active reader inside `captureLock` (detects concurrent swaps). */
        fun currentReaderLocked(): ReaderHandle<T>?

        /** Synchronously ingests the verified frame inside `captureLock` before `frame.close()`. */
        fun ingestLocked(frame: T, frameGeneration: Long, frameTimestampNs: Long): Long
    }

    private val signalLock = Object()
    private val nextReaderToken = AtomicLong(0L)

    @Volatile
    private var activeReaderToken: Long = 0L

    @Volatile
    private var activeReaderSignalCount: Long = 0L

    private var lastDeliveredTimestampNs: Long = 0L
    private var deliveredGeneration: Long = 0L

    /** Allocates and activates a new reader token under `captureLock` (used at startup and on resize). */
    fun allocateReaderTokenLocked(): Long {
        val token = nextReaderToken.incrementAndGet()
        synchronized(signalLock) {
            activeReaderToken = token
            activeReaderSignalCount = 0L
            signalLock.notifyAll()
        }
        return token
    }

    /** Called by `ImageReader.OnImageAvailableListener` bound to its specific `readerToken`. */
    fun onImageAvailable(readerToken: Long) {
        if (driver.isStopped()) return
        synchronized(signalLock) {
            if (readerToken == activeReaderToken) {
                activeReaderSignalCount += 1L
                signalLock.notifyAll()
            }
        }
    }

    /** Non-blocking wake when stop is requested (never acquires `captureLock`). */
    fun wakeOnStop() {
        synchronized(signalLock) {
            signalLock.notifyAll()
        }
    }

    fun captureOnce(): CaptureOutcome {
        if (driver.isStopped()) {
            return CaptureOutcome.HandoffFailed("Capture stopped")
        }

        if (!driver.hideHudForCapture()) {
            driver.restoreHudAfterCapture()
            return CaptureOutcome.HandoffFailed(
                "HUD hide handoff failed or timed out; refusing unverified capture",
            )
        }

        try {
            if (driver.isStopped()) {
                return CaptureOutcome.HandoffFailed("Capture stopped during HUD handoff")
            }

            val expectedToken: Long
            var baselineTs: Long
            synchronized(captureLock) {
                if (driver.isStopped()) {
                    return CaptureOutcome.HandoffFailed("Capture stopped before post-hide boundary")
                }
                val maxDrainedTs = driver.drainCurrentReaderLocked().coerceAtLeast(0L)
                baselineTs = maxOf(lastDeliveredTimestampNs, maxDrainedTs)
                expectedToken = allocateReaderTokenLocked()
                val installed = driver.installFreshPostHideReaderLocked(expectedToken)
                if (installed == null || installed.token != expectedToken) {
                    return CaptureOutcome.HandoffFailed(
                        "Failed to install fresh post-hide capture surface boundary",
                    )
                }
            }

            val deadlineMs = clockMs() + timeoutMs
            var lastObservedSignal = 0L

            while (true) {
                if (driver.isStopped()) {
                    return CaptureOutcome.HandoffFailed("Capture stopped while awaiting fresh frame")
                }

                // Wait for a post-hide OnImageAvailable signal matching `expectedToken`.
                val signalNow: Long
                synchronized(signalLock) {
                    while (!driver.isStopped() &&
                        activeReaderToken == expectedToken &&
                        activeReaderSignalCount <= lastObservedSignal
                    ) {
                        val remainingMs = deadlineMs - clockMs()
                        if (remainingMs <= 0L) break
                        try {
                            signalLock.wait(remainingMs.coerceAtMost(waitSliceMs))
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return CaptureOutcome.HandoffFailed("Interrupted awaiting post-hide frame")
                        }
                    }
                    signalNow = activeReaderSignalCount
                }

                if (driver.isStopped()) {
                    return CaptureOutcome.HandoffFailed("Capture stopped before frame acquire")
                }

                synchronized(captureLock) {
                    if (driver.isStopped()) {
                        return CaptureOutcome.HandoffFailed("Capture closed before frame acquire")
                    }
                    val currentReader = driver.currentReaderLocked()
                    if (currentReader == null ||
                        currentReader.token != expectedToken ||
                        activeReaderToken != expectedToken
                    ) {
                        return CaptureOutcome.HandoffFailed(
                            "Capture reader replaced or closed during post-hide wait",
                        )
                    }

                    if (signalNow > lastObservedSignal) {
                        lastObservedSignal = signalNow
                        // Drain all currently queued buffers on the fresh reader under lock,
                        // accepting ONLY a strictly newer positive producer timestamp.
                        while (true) {
                            val frame = currentReader.acquireNext() ?: break
                            try {
                                val ts = frame.timestampNs
                                if (ts <= 0L || ts <= baselineTs) {
                                    // Stale or duplicate producer timestamp: discard & keep waiting.
                                    continue
                                }
                                val nextGen = deliveredGeneration + 1L
                                val frameId = driver.ingestLocked(frame, nextGen, ts)
                                if (frameId > 0L) {
                                    lastDeliveredTimestampNs = ts
                                    deliveredGeneration = nextGen
                                    return CaptureOutcome.Captured(
                                        frameId = frameId,
                                        frameTimestampNs = ts,
                                        frameGeneration = nextGen,
                                        hudHideVerified = true,
                                    )
                                }
                                // Rust rejected frame (stopped/epoch mismatch/stale) -> fail closed.
                                return CaptureOutcome.HandoffFailed(
                                    "Native frame ingest rejected frame (gen=$nextGen)",
                                )
                            } finally {
                                try {
                                    frame.close()
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }

                if (clockMs() >= deadlineMs) {
                    return CaptureOutcome.NoFrameYet
                }
            }
        } finally {
            driver.restoreHudAfterCapture()
        }
    }

    /**
     * Fast path for continuous no-hide game/landscape capture: reuses the existing ImageReader
     * without recreating it or blinking the HUD. Drains queued buffers to ingest ONLY the newest
     * frame whose timestamp exceeds `lastDeliveredTimestampNs`.
     */
    fun captureLatestWithoutHide(fastWaitMs: Long = 180L): CaptureOutcome {
        if (driver.isStopped()) {
            return CaptureOutcome.HandoffFailed("Capture stopped")
        }

        val expectedToken: Long
        val initialSignal: Long
        synchronized(captureLock) {
            if (driver.isStopped()) {
                return CaptureOutcome.HandoffFailed("Capture stopped")
            }
            val reader = driver.currentReaderLocked()
                ?: return CaptureOutcome.HandoffFailed("No active capture reader")
            expectedToken = reader.token
            initialSignal = synchronized(signalLock) { activeReaderSignalCount }
            val immediate = drainAndIngestNewestLocked(reader)
            if (immediate != null) return immediate
        }

        val deadlineMs = clockMs() + fastWaitMs.coerceAtLeast(0L)
        synchronized(signalLock) {
            while (!driver.isStopped() &&
                activeReaderToken == expectedToken &&
                activeReaderSignalCount <= initialSignal
            ) {
                val remainingMs = deadlineMs - clockMs()
                if (remainingMs <= 0L) break
                try {
                    signalLock.wait(remainingMs.coerceAtMost(waitSliceMs))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return CaptureOutcome.HandoffFailed("Interrupted awaiting fast frame")
                }
            }
        }

        if (driver.isStopped()) {
            return CaptureOutcome.HandoffFailed("Capture stopped before fast frame acquire")
        }
        synchronized(captureLock) {
            if (driver.isStopped()) {
                return CaptureOutcome.HandoffFailed("Capture closed before fast frame acquire")
            }
            val reader = driver.currentReaderLocked()
            if (reader == null || reader.token != expectedToken || activeReaderToken != expectedToken) {
                return CaptureOutcome.HandoffFailed("Capture reader replaced during fast wait")
            }
            return drainAndIngestNewestLocked(reader) ?: CaptureOutcome.NoFrameYet
        }
    }

    private fun drainAndIngestNewestLocked(reader: ReaderHandle<T>): CaptureOutcome? {
        var newest: T? = null
        var newestTs = lastDeliveredTimestampNs
        while (true) {
            val frame = reader.acquireNext() ?: break
            val ts = frame.timestampNs
            if (ts > 0L && ts > newestTs) {
                try {
                    newest?.close()
                } catch (_: Exception) {
                }
                newest = frame
                newestTs = ts
            } else {
                try {
                    frame.close()
                } catch (_: Exception) {
                }
            }
        }
        val selected = newest ?: return null
        return try {
            val nextGen = deliveredGeneration + 1L
            val frameId = driver.ingestLocked(selected, nextGen, newestTs)
            if (frameId > 0L) {
                lastDeliveredTimestampNs = newestTs
                deliveredGeneration = nextGen
                CaptureOutcome.Captured(
                    frameId = frameId,
                    frameTimestampNs = newestTs,
                    frameGeneration = nextGen,
                    hudHideVerified = false,
                )
            } else {
                CaptureOutcome.HandoffFailed("Native frame ingest rejected fast frame (gen=$nextGen)")
            }
        } finally {
            try {
                selected.close()
            } catch (_: Exception) {
            }
        }
    }
}
