package dev.agentdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic JVM unit tests executing production `PostHideCaptureGate` logic
 * across all 7 required R3 P0-1 freshness scenarios.
 */
class CaptureFreshnessTest {

    private class FakeFrame(override val timestampNs: Long) : PostHideCaptureGate.FrameBuffer {
        @Volatile
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    private class FakeReader(
        override val token: Long,
        initialFrames: List<FakeFrame> = emptyList(),
    ) : PostHideCaptureGate.ReaderHandle<FakeFrame> {
        private val queue = ArrayDeque<FakeFrame>(initialFrames)

        @Synchronized
        fun enqueue(frame: FakeFrame) {
            queue.addLast(frame)
        }

        @Synchronized
        override fun acquireNext(): FakeFrame? = if (queue.isEmpty()) null else queue.removeFirst()
    }

    private class Harness(
        private val timeoutMs: Long = 160L,
        private val onInstallFreshReader: (token: Long, reader: FakeReader, gate: PostHideCaptureGate<FakeFrame>) -> Unit = { _, _, _ -> },
    ) {
        val lock = Any()
        val stopped = AtomicBoolean(false)
        val hideSucceeds = AtomicBoolean(true)
        val hideCalls = AtomicLong(0L)
        val restoreCalls = AtomicLong(0L)
        val ingestedFrames = CopyOnWriteArrayList<Triple<Long, Long, Long>>() // (frameId, gen, ts)
        val createdReaders = CopyOnWriteArrayList<FakeReader>()
        val drainedFrames = CopyOnWriteArrayList<FakeFrame>()
        val nextFrameId = AtomicLong(100L)

        @Volatile
        var currentReader: FakeReader? = null

        lateinit var gate: PostHideCaptureGate<FakeFrame>

        init {
            gate = PostHideCaptureGate(
                captureLock = lock,
                driver = object : PostHideCaptureGate.CaptureDriver<FakeFrame> {
                    override fun isStopped(): Boolean = stopped.get()

                    override fun hideHudForCapture(): Boolean {
                        hideCalls.incrementAndGet()
                        return hideSucceeds.get()
                    }

                    override fun restoreHudAfterCapture() {
                        restoreCalls.incrementAndGet()
                    }

                    override fun drainCurrentReaderLocked(): Long {
                        val r = currentReader ?: return 0L
                        var maxTs = 0L
                        while (true) {
                            val f = r.acquireNext() ?: break
                            drainedFrames.add(f)
                            if (f.timestampNs > maxTs) maxTs = f.timestampNs
                            f.close()
                        }
                        return maxTs
                    }

                    override fun installFreshPostHideReaderLocked(
                        newReaderToken: Long,
                    ): PostHideCaptureGate.ReaderHandle<FakeFrame> {
                        val fresh = FakeReader(newReaderToken)
                        currentReader = fresh
                        createdReaders.add(fresh)
                        onInstallFreshReader(newReaderToken, fresh, gate)
                        return fresh
                    }

                    override fun currentReaderLocked(): PostHideCaptureGate.ReaderHandle<FakeFrame>? =
                        currentReader

                    override fun ingestLocked(
                        frame: FakeFrame,
                        frameGeneration: Long,
                        frameTimestampNs: Long,
                    ): Long {
                        val id = nextFrameId.incrementAndGet()
                        ingestedFrames.add(Triple(id, frameGeneration, frameTimestampNs))
                        return id
                    }
                },
                timeoutMs = timeoutMs,
                waitSliceMs = 10L,
            )
        }

        fun installInitialReader(vararg preQueuedFrames: FakeFrame): FakeReader {
            synchronized(lock) {
                val tok = gate.allocateReaderTokenLocked()
                val r = FakeReader(tok, preQueuedFrames.toList())
                currentReader = r
                createdReaders.add(r)
                return r
            }
        }
    }

    // 1. Stale first frame (queued before hide on very first capture)
    @Test
    fun scenario1_staleFirstFrameIsDrainedAndRejectedUntilFreshPostHideFrame() {
        val stalePreHide = FakeFrame(1_000L)
        val duplicateOfStale = FakeFrame(1_000L)
        val freshPostHide = FakeFrame(2_000L)

        val h = Harness { token, freshReader, gate ->
            Thread {
                Thread.sleep(15)
                // Producer emits duplicate of drained pre-hide timestamp -> MUST be discarded & closed!
                freshReader.enqueue(duplicateOfStale)
                gate.onImageAvailable(token)
                Thread.sleep(15)
                // Then emits strictly newer post-hide frame -> MUST be accepted!
                freshReader.enqueue(freshPostHide)
                gate.onImageAvailable(token)
            }.start()
        }
        h.installInitialReader(stalePreHide)

        val outcome = h.gate.captureOnce()
        assertTrue("Expected Captured, got $outcome", outcome is CaptureOutcome.Captured)
        val cap = outcome as CaptureOutcome.Captured
        assertEquals(2_000L, cap.frameTimestampNs)
        assertEquals(1L, cap.frameGeneration)
        assertTrue(cap.hudHideVerified)
        assertTrue("Pre-hide stale frame must be closed during drain", stalePreHide.closed)
        assertTrue("Duplicate timestamp frame must be closed and rejected", duplicateOfStale.closed)
        assertTrue("Accepted frame must be closed after ingest", freshPostHide.closed)
        assertEquals(1, h.ingestedFrames.size)
        assertEquals(2_000L, h.ingestedFrames[0].third)
        assertEquals(1L, h.restoreCalls.get())
    }

    // 2. Duplicate timestamp across captures
    @Test
    fun scenario2_duplicateTimestampIsRejectedAndTimesOutWithoutIngest() {
        val firstFrame = FakeFrame(5_000L)
        val dupFrame = FakeFrame(5_000L)
        var installCount = 0

        val h = Harness(timeoutMs = 120L) { token, freshReader, gate ->
            installCount += 1
            val currentInstall = installCount
            Thread {
                Thread.sleep(10)
                if (currentInstall == 1) {
                    freshReader.enqueue(firstFrame)
                } else {
                    freshReader.enqueue(dupFrame)
                }
                gate.onImageAvailable(token)
            }.start()
        }
        h.installInitialReader()

        val out1 = h.gate.captureOnce()
        assertTrue(out1 is CaptureOutcome.Captured)
        assertEquals(5_000L, (out1 as CaptureOutcome.Captured).frameTimestampNs)

        val out2 = h.gate.captureOnce()
        assertTrue("Duplicate timestamp must NOT be accepted, got $out2", out2 is CaptureOutcome.NoFrameYet)
        assertTrue("Duplicate buffer must still be closed", dupFrame.closed)
        assertEquals(1, h.ingestedFrames.size)
        assertEquals(2L, h.restoreCalls.get())
    }

    // 3. Delayed listener callback for an old buffer / old reader token
    @Test
    fun scenario3_delayedListenerForOldReaderTokenIsIgnored() {
        val oldFrame = FakeFrame(9_000L)
        lateinit var oldReader: FakeReader
        val freshFrame = FakeFrame(12_000L)
        val staleSignalFired = CountDownLatch(1)

        val h = Harness(timeoutMs = 200L) { token, freshReader, gate ->
            Thread {
                Thread.sleep(15)
                // Fire delayed OnImageAvailable for the OLD reader token!
                oldReader.enqueue(oldFrame)
                gate.onImageAvailable(oldReader.token)
                staleSignalFired.countDown()
                Thread.sleep(25)
                // Only after fresh reader gets its own post-hide frame should capture succeed.
                freshReader.enqueue(freshFrame)
                gate.onImageAvailable(token)
            }.start()
        }
        oldReader = h.installInitialReader()

        val outcome = h.gate.captureOnce()
        assertTrue(staleSignalFired.await(1, TimeUnit.SECONDS))
        assertTrue("Expected fresh frame after ignoring delayed old-reader signal, got $outcome", outcome is CaptureOutcome.Captured)
        val cap = outcome as CaptureOutcome.Captured
        assertEquals(12_000L, cap.frameTimestampNs)
        assertEquals(1, h.ingestedFrames.size)
    }

    // 4. Stale reader (concurrent resize/swap replaces active reader during wait)
    @Test
    fun scenario4_staleReaderReplacedDuringWaitFailsClosedWithoutTouchingOldReader() {
        val h = Harness(timeoutMs = 250L) { _, _, gate ->
            Thread {
                Thread.sleep(20)
                // Simulate concurrent display rotation swapping to a newer reader token under lock.
                synchronized(lockRef!!) {
                    val replacementToken = gate.allocateReaderTokenLocked()
                    currentReaderSetter!!(FakeReader(replacementToken))
                }
            }.start()
        }
        lockRef = h.lock
        currentReaderSetter = { r -> h.currentReader = r }
        h.installInitialReader()

        val outcome = h.gate.captureOnce()
        assertTrue("Stale reader must fail closed with HandoffFailed, got $outcome", outcome is CaptureOutcome.HandoffFailed)
        assertEquals(0, h.ingestedFrames.size)
        assertEquals(1L, h.restoreCalls.get())
    }

    // 5. Fresh post-hide frame succeeds cleanly
    @Test
    fun scenario5_freshPostHideFrameSucceedsAndRestoresHud() {
        val fresh = FakeFrame(42_000L)
        val h = Harness { token, freshReader, gate ->
            freshReader.enqueue(fresh)
            gate.onImageAvailable(token)
        }
        h.installInitialReader()

        val outcome = h.gate.captureOnce()
        assertTrue(outcome is CaptureOutcome.Captured)
        val cap = outcome as CaptureOutcome.Captured
        assertEquals(42_000L, cap.frameTimestampNs)
        assertEquals(1L, cap.frameGeneration)
        assertTrue(cap.hudHideVerified)
        assertTrue(fresh.closed)
        assertEquals(1L, h.hideCalls.get())
        assertEquals(1L, h.restoreCalls.get())
    }

    // 6. Timeout when producer emits no valid frame before deadline
    @Test
    fun scenario6_timeoutReturnsNoFrameYetWithZeroIngestAndRestoresHud() {
        val h = Harness(timeoutMs = 80L)
        h.installInitialReader()

        val outcome = h.gate.captureOnce()
        assertTrue("Expected NoFrameYet on timeout, got $outcome", outcome is CaptureOutcome.NoFrameYet)
        assertEquals(0, h.ingestedFrames.size)
        assertEquals(1L, h.hideCalls.get())
        assertEquals(1L, h.restoreCalls.get())
    }

    // 7. Repeated capture on static screen including after network stall
    @Test
    fun scenario7_repeatedCaptureOnStaticScreenAndAfterNetworkStallSucceedsViaFreshSurfaceBoundary() {
        val clock = AtomicLong(100_000L)
        val h = Harness(timeoutMs = 150L) { token, freshReader, gate ->
            // Every fresh surface attachment on the same VirtualDisplay causes SurfaceFlinger to
            // deliver a freshly composited frame with a strictly newer timestamp even on a static UI.
            val nextTs = clock.addAndGet(50_000L)
            freshReader.enqueue(FakeFrame(nextTs))
            gate.onImageAvailable(token)
        }
        h.installInitialReader()

        val c1 = h.gate.captureOnce() as CaptureOutcome.Captured
        assertEquals(1L, c1.frameGeneration)

        // Simulate a long network stall where old pre-hide frames accumulate in the previous reader.
        val stallFrame = FakeFrame(clock.addAndGet(5_000_000L))
        h.currentReader!!.enqueue(stallFrame)

        // Capture 2 after network stall MUST drain the stall buffer, install fresh boundary, and accept new frame.
        val c2 = h.gate.captureOnce() as CaptureOutcome.Captured
        assertTrue("Stall buffer must be drained and closed", stallFrame.closed)
        assertTrue("Post-stall timestamp must exceed drained stall timestamp", c2.frameTimestampNs > stallFrame.timestampNs)
        assertEquals(2L, c2.frameGeneration)

        // Capture 3 repeated on static screen also succeeds cleanly with strictly monotonic timestamp & gen.
        val c3 = h.gate.captureOnce() as CaptureOutcome.Captured
        assertTrue(c3.frameTimestampNs > c2.frameTimestampNs)
        assertEquals(3L, c3.frameGeneration)
        assertEquals(3, h.ingestedFrames.size)
        assertEquals(3L, h.restoreCalls.get())
    }

    @Test
    fun fastLatestWithoutHideGrabsNewestFrameClosesStaleAndSkipsDuplicate() {
        val h = Harness(timeoutMs = 80L)
        val initialReader = h.installInitialReader(FakeFrame(100L), FakeFrame(300L), FakeFrame(200L))

        val out1 = h.gate.captureLatestWithoutHide(fastWaitMs = 50L)
        assertTrue("Expected Captured, got $out1", out1 is CaptureOutcome.Captured)
        val cap1 = out1 as CaptureOutcome.Captured
        assertEquals(300L, cap1.frameTimestampNs)
        assertEquals(1L, cap1.frameGeneration)
        assertEquals(false, cap1.hudHideVerified)
        assertEquals(0L, h.hideCalls.get())
        assertEquals(1, h.ingestedFrames.size)

        // Duplicate/older timestamps return NoFrameYet without ingesting.
        initialReader.enqueue(FakeFrame(250L))
        initialReader.enqueue(FakeFrame(300L))
        h.gate.onImageAvailable(initialReader.token)
        val out2 = h.gate.captureLatestWithoutHide(fastWaitMs = 40L)
        assertTrue("Expected NoFrameYet for stale/duplicate fast frames, got $out2", out2 is CaptureOutcome.NoFrameYet)
        assertEquals(1, h.ingestedFrames.size)
    }

    @Test
    fun resolveRotatedDimensionsFixesStalePortraitBoundsAndRespectsTablets() {
        // Portrait-natural phone rotated 90 deg but WindowMetrics still reported portrait 1080x2460.
        assertEquals(2460 to 1080, ScreenCapture.resolveRotatedDimensions(1080, 2460, 1080, 2460, 90))
        assertEquals(2460 to 1080, ScreenCapture.resolveRotatedDimensions(1080, 2460, 1080, 2460, 270))
        // Already-rotated landscape metrics stay untouched.
        assertEquals(2460 to 1080, ScreenCapture.resolveRotatedDimensions(2460, 1080, 1080, 2460, 90))
        // Portrait 0/180 stays portrait; stale landscape flips back to portrait.
        assertEquals(1080 to 2460, ScreenCapture.resolveRotatedDimensions(1080, 2460, 1080, 2460, 0))
        assertEquals(1080 to 2460, ScreenCapture.resolveRotatedDimensions(2460, 1080, 1080, 2460, 180))
        // Landscape-natural tablet (2560x1600): rot=0 is landscape, rot=90 is portrait.
        assertEquals(2560 to 1600, ScreenCapture.resolveRotatedDimensions(2560, 1600, 2560, 1600, 0))
        assertEquals(1600 to 2560, ScreenCapture.resolveRotatedDimensions(2560, 1600, 2560, 1600, 90))
    }

    companion object {
        @Volatile
        private var lockRef: Any? = null

        @Volatile
        private var currentReaderSetter: ((FakeReader) -> Unit)? = null
    }
}
