package dev.agentdroid

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure JVM-testable parser & Indonesian error mapper for voice commands.
 */
object VoiceCommandParser {
    private val STOP_PHRASES = setOf(
        "stop",
        "berhenti",
        "hentikan",
        "batal",
        "batalkan",
        "stop agen",
        "berhenti agen",
        "hentikan agen",
        "stop agent",
        "berhenti sekarang",
        "stop sekarang",
        "cancel",
        "quit",
        "exit",
    )

    fun isStopCommand(transcript: String): Boolean {
        val normalized = transcript
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return normalized in STOP_PHRASES
    }

    fun sanitizeForTts(raw: String, maxChars: Int = 240): String {
        val clean = raw
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (clean.length <= maxChars) clean else clean.substring(0, maxChars).trimEnd()
    }

    fun mapSpeechErrorToIndonesian(errorCode: Int): String = when (errorCode) {
        SpeechRecognizer.ERROR_AUDIO -> "Gagal merekam audio dari mikrofon."
        SpeechRecognizer.ERROR_CLIENT -> "Permintaan pengenalan suara dibatalkan."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Izin mikrofon (RECORD_AUDIO) belum diberikan."
        SpeechRecognizer.ERROR_NETWORK -> "Koneksi jaringan diperlukan untuk pengenalan suara."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Batas waktu jaringan pengenalan suara habis."
        SpeechRecognizer.ERROR_NO_MATCH -> "Suara tidak terdengar jelas. Coba ucapkan lagi."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Layanan suara sedang sibuk. Coba sebentar lagi."
        SpeechRecognizer.ERROR_SERVER -> "Server pengenalan suara mengalami gangguan."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Tidak ada suara terdeteksi."
        else -> "Pengenalan suara gagal (kode $errorCode)."
    }
}

/**
 * Pure-platform Android STT + TTS wrapper for DeskDive-style voice commands in Indonesian.
 *
 * Guarantees:
 * - All `SpeechRecognizer` calls run strictly on the main thread.
 * - Uses only Android OS `SpeechRecognizer` / `TextToSpeech` (zero extra dependencies).
 * - Never persists or logs spoken transcripts.
 * - Barge-in: starting STT immediately stops any active TTS playback.
 */
class VoiceController(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val destroyed = AtomicBoolean(false)

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeak: String? = null

    @Volatile
    var isListening: Boolean = false
        private set

    fun startListening(
        onStateChanged: (listening: Boolean) -> Unit,
        onPartialText: (String) -> Unit,
        onFinalText: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        runOnMain {
            if (destroyed.get()) return@runOnMain
            if (!hasRecordAudioPermission(appContext)) {
                onError("Izin mikrofon (RECORD_AUDIO) belum diberikan.")
                return@runOnMain
            }
            if (!isSpeechRecognitionAvailable(appContext)) {
                onError("Layanan pengenalan suara tidak tersedia di perangkat ini.")
                return@runOnMain
            }

            // Barge-in: stop speaking before opening the microphone.
            stopSpeakingOnMain()
            destroyRecognizerOnMain()

            val sr = try {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            } catch (_: Exception) {
                onError("Tidak dapat memulai pengenalan suara di perangkat ini.")
                return@runOnMain
            }
            recognizer = sr
            var deliveredTerminal = false

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    onStateChanged(true)
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    isListening = false
                    onStateChanged(false)
                }

                override fun onError(error: Int) {
                    isListening = false
                    onStateChanged(false)
                    if (!deliveredTerminal) {
                        deliveredTerminal = true
                        onError(VoiceCommandParser.mapSpeechErrorToIndonesian(error))
                    }
                    destroyRecognizerOnMain()
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    onStateChanged(false)
                    if (deliveredTerminal) return
                    deliveredTerminal = true
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    destroyRecognizerOnMain()
                    if (text.isNotEmpty()) {
                        onFinalText(text)
                    } else {
                        onError("Suara tidak terdengar jelas. Coba ucapkan lagi.")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) {
                        onPartialText(text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "id-ID")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            }

            try {
                isListening = true
                onStateChanged(true)
                sr.startListening(intent)
            } catch (_: Exception) {
                isListening = false
                onStateChanged(false)
                destroyRecognizerOnMain()
                onError("Gagal mengaktifkan mikrofon.")
            }
        }
    }

    fun stopListening() {
        runOnMain {
            isListening = false
            try {
                recognizer?.stopListening()
            } catch (_: Exception) {
            }
        }
    }

    fun cancelListening() {
        runOnMain {
            isListening = false
            destroyRecognizerOnMain()
        }
    }

    fun speak(rawText: String) {
        if (destroyed.get() || !KeyStoreVault.isVoiceTtsEnabled(appContext)) return
        val clean = VoiceCommandParser.sanitizeForTts(rawText)
        if (clean.isEmpty()) return
        runOnMain {
            if (destroyed.get()) return@runOnMain
            if (tts == null) {
                pendingSpeak = clean
                tts = try {
                    TextToSpeech(appContext) { status ->
                        mainHandler.post {
                            if (destroyed.get()) return@post
                            if (status == TextToSpeech.SUCCESS) {
                                configureIndonesianVoiceOnMain()
                                ttsReady = true
                                val queued = pendingSpeak
                                pendingSpeak = null
                                if (!queued.isNullOrEmpty() && !isListening) {
                                    speakNowOnMain(queued)
                                }
                            } else {
                                ttsReady = false
                                pendingSpeak = null
                            }
                        }
                    }
                } catch (_: Exception) {
                    pendingSpeak = null
                    null
                }
                return@runOnMain
            }
            if (!ttsReady) {
                pendingSpeak = clean
                return@runOnMain
            }
            speakNowOnMain(clean)
        }
    }

    fun stopSpeaking() {
        runOnMain {
            stopSpeakingOnMain()
        }
    }

    fun speakThenDestroy(rawText: String, delayMs: Long = 3_500L) {
        cancelListening()
        if (destroyed.get() ||
            !KeyStoreVault.isVoiceTtsEnabled(appContext) ||
            VoiceCommandParser.sanitizeForTts(rawText).isEmpty()
        ) {
            destroy()
            return
        }
        speak(rawText)
        mainHandler.postDelayed({ destroy() }, delayMs)
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        runOnMain {
            isListening = false
            pendingSpeak = null
            destroyRecognizerOnMain()
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Exception) {
            }
            tts = null
            ttsReady = false
        }
    }

    private fun configureIndonesianVoiceOnMain() {
        val engine = tts ?: return
        val idLocale = Locale("id", "ID")
        val res = try {
            engine.setLanguage(idLocale)
        } catch (_: Exception) {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            try {
                engine.setLanguage(Locale.getDefault())
            } catch (_: Exception) {
            }
        }
    }

    private fun speakNowOnMain(text: String) {
        try {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "agentdroid_tts_${System.nanoTime()}")
        } catch (_: Exception) {
        }
    }

    private fun stopSpeakingOnMain() {
        pendingSpeak = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    private fun destroyRecognizerOnMain() {
        val sr = recognizer
        recognizer = null
        if (sr != null) {
            try {
                sr.cancel()
            } catch (_: Exception) {
            }
            try {
                sr.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        fun isSpeechRecognitionAvailable(context: Context): Boolean = try {
            SpeechRecognizer.isRecognitionAvailable(context)
        } catch (_: Exception) {
            false
        }

        fun hasRecordAudioPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}
