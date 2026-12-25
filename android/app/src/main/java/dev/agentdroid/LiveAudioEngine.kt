package dev.agentdroid

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Pure-platform full-duplex PCM audio bridge for Gemini Live `BidiGenerateContent`:
 * - Input: 16 kHz, 16-bit LE mono PCM (`100 ms` = `3,200 bytes` per chunk).
 * - Output: 24 kHz, 16-bit LE mono PCM via a bounded queue + dedicated blocking writer thread
 *   into a 1-second AudioTrack buffer (eliminates dropped chunks / stuttering).
 * - Speakerphone echo protection: suppresses sending mic frames while speaking (+ 350 ms tail)
 *   unless a wired/Bluetooth headset is connected (allowing full-duplex barge-in on headsets).
 */
class LiveAudioEngine(
    context: Context,
    private val onPcm16kChunk: (ByteArray) -> Unit,
) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val isPlayingAudio = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(PLAYBACK_QUEUE_CAPACITY)

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var aec: AcousticEchoCanceler? = null

    @Volatile
    private var ns: NoiseSuppressor? = null

    @Volatile
    private var lastPlaybackEndElapsedMs: Long = 0L

    @Volatile
    private var leadingAudioPending: Boolean = true

    @Volatile
    private var recordThread: Thread? = null

    @Volatile
    private var playbackThread: Thread? = null

    private val trackLock = Any()

    fun isMuted(): Boolean = muted.get()

    fun setMuted(mute: Boolean) {
        muted.set(mute)
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (released.get() || !running.compareAndSet(false, true)) return false

        val minInBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val inBufSize = max(minInBuf, INPUT_CHUNK_BYTES * 4)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                inBufSize,
            )
        } catch (_: Exception) {
            running.set(false)
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            running.set(false)
            return false
        }

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.also {
                    it.enabled = true
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.also {
                    it.enabled = true
                }
            }
        } catch (_: Exception) {
        }

        val minOutBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // 400 ms 24 kHz 16-bit mono buffer (19,200 bytes) for snappier voice turnaround.
        val outBufSize = max(minOutBuf, (OUTPUT_SAMPLE_RATE_HZ * 2 * 2) / 5)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(outBufSize)
                .build()
        } catch (_: Exception) {
            null
        }
        if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
            audioTrack = track
            try {
                track.play()
            } catch (_: Exception) {
            }
        } else {
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }

        audioRecord = record
        try {
            record.startRecording()
        } catch (_: Exception) {
            release()
            return false
        }

        playbackThread = Thread(
            { playbackLoop() },
            "AgentDroid-LiveAudio-Out",
        ).apply {
            isDaemon = true
            start()
        }

        recordThread = Thread(
            { captureLoop(record) },
            "AgentDroid-LiveAudio-In",
        ).apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun captureLoop(record: AudioRecord) {
        val buf = ByteArray(INPUT_CHUNK_BYTES)
        while (running.get() && !released.get()) {
            val n = try {
                record.read(buf, 0, buf.size)
            } catch (_: Exception) {
                break
            }
            if (n <= 0) continue
            if (muted.get()) continue
            if (!isHeadsetConnected() &&
                (isPlayingAudio.get() || playbackQueue.isNotEmpty() || isWithinEchoSuppressionWindow())
            ) {
                continue
            }
            val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
            onPcm16kChunk(chunk)
        }
    }

    private fun playbackLoop() {
        while (running.get() && !released.get()) {
            val chunk = try {
                playbackQueue.poll(100L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            if (released.get() || !running.get()) break

            isPlayingAudio.set(true)
            val chunkMs = (chunk.size * 1000L) / (OUTPUT_SAMPLE_RATE_HZ * 2L)
            synchronized(trackLock) {
                val track = audioTrack
                if (track != null) {
                    try {
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            track.play()
                        }
                        lastPlaybackEndElapsedMs = max(
                            lastPlaybackEndElapsedMs,
                            SystemClock.elapsedRealtime(),
                        ) + chunkMs
                        track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                        lastPlaybackEndElapsedMs = max(
                            lastPlaybackEndElapsedMs,
                            SystemClock.elapsedRealtime(),
                        )
                    } catch (_: Exception) {
                    }
                }
            }
            if (playbackQueue.isEmpty()) {
                isPlayingAudio.set(false)
            }
        }
        isPlayingAudio.set(false)
    }

    private fun isHeadsetConnected(): Boolean {
        return try {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outputs.any { dev ->
                when (dev.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    -> true
                    else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isWithinEchoSuppressionWindow(): Boolean =
        SystemClock.elapsedRealtime() < lastPlaybackEndElapsedMs + ECHO_TAIL_SUPPRESSION_MS

    fun playPcm24k(pcmBytes: ByteArray) {
        if (released.get() || pcmBytes.isEmpty()) return
        if (leadingAudioPending && isLeadingSilenceChunk(pcmBytes)) return
        leadingAudioPending = false
        if (!playbackQueue.offer(pcmBytes)) {
            playbackQueue.poll()
            playbackQueue.offer(pcmBytes)
        }
    }

    fun flushPlayback() {
        leadingAudioPending = true
        playbackQueue.clear()
        isPlayingAudio.set(false)
        lastPlaybackEndElapsedMs = 0L
        synchronized(trackLock) {
            val track = audioTrack ?: return
            try {
                track.pause()
                track.flush()
                track.play()
            } catch (_: Exception) {
            }
        }
    }

    fun markTurnComplete() {
        leadingAudioPending = true
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        running.set(false)
        playbackQueue.clear()
        isPlayingAudio.set(false)
        playbackThread?.interrupt()
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            aec?.release()
        } catch (_: Exception) {
        }
        aec = null
        try {
            ns?.release()
        } catch (_: Exception) {
        }
        ns = null
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        synchronized(trackLock) {
            try {
                audioTrack?.stop()
            } catch (_: Exception) {
            }
            try {
                audioTrack?.release()
            } catch (_: Exception) {
            }
            audioTrack = null
        }
    }

    companion object {
        const val INPUT_SAMPLE_RATE_HZ = 16_000
        const val OUTPUT_SAMPLE_RATE_HZ = 24_000
        const val INPUT_CHUNK_BYTES = 3_200 // 100 ms of 16 kHz 16-bit LE mono PCM
        private const val ECHO_TAIL_SUPPRESSION_MS = 180L
        private const val PLAYBACK_QUEUE_CAPACITY = 256

        internal fun isLeadingSilenceChunk(bytes: ByteArray): Boolean =
            bytes.size <= 4 && bytes.all { it == 0.toByte() }
    }
}
