package dev.agentdroid

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import dev.agentdroid.uniffi.ActionExecutionResult
import dev.agentdroid.uniffi.AgentAction
import dev.agentdroid.uniffi.AgentException
import dev.agentdroid.uniffi.ConfirmationRequest
import dev.agentdroid.uniffi.ResolveOutcome
import dev.agentdroid.uniffi.Session
import dev.agentdroid.uniffi.StepOutcome
import dev.agentdroid.uniffi.UiRect
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class LiveFunctionCall(
    val id: String,
    val name: String,
    val argsJson: String,
)

sealed class LiveServerEvent {
    object SetupComplete : LiveServerEvent()
    data class AudioChunk(val base64Pcm24k: String) : LiveServerEvent()
    object Interrupted : LiveServerEvent()
    object TurnComplete : LiveServerEvent()
    data class InteractionStatus(val status: String) : LiveServerEvent()
    data class ToolCalls(val calls: List<LiveFunctionCall>) : LiveServerEvent()
    data class GoAway(val timeLeft: String) : LiveServerEvent()
    data class Error(val code: Int, val message: String) : LiveServerEvent()
}

/**
 * Pure JVM-testable protocol encoder/decoder for Gemini Live `BidiGenerateContent` WebSocket API.
 */
object GeminiLiveProtocol {
    const val DEFAULT_LIVE_MODEL = "gemini-live-1"
    const val DEFAULT_VOICE_NAME = "Fola"
    const val WS_PATH = "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    fun resolveLiveModel(savedModel: String): String {
        val clean = savedModel.trim()
        return if (clean.lowercase().contains("live")) clean else DEFAULT_LIVE_MODEL
    }

    fun buildSetupMessage(
        model: String = DEFAULT_LIVE_MODEL,
        voiceName: String = DEFAULT_VOICE_NAME,
        thinkingLevel: String = KeyStoreVault.DEFAULT_LIVE_THINKING_LEVEL,
        memoryPrompt: String = "",
        installedAppsHint: String = "",
        gameModeEnabled: Boolean = false,
    ): String {
        val cleanModel = model.trim().removePrefix("models/").ifEmpty { DEFAULT_LIVE_MODEL }
        val normThinking = KeyStoreVault.normalizeLiveThinkingLevel(thinkingLevel)
        val useThinking = normThinking != KeyStoreVault.THINKING_MINIMAL
        val systemBuilder = StringBuilder(
            """
            Kamu adalah AgentDroid, asisten suara real-time yang PUNYA akses langsung untuk mengontrol layar HP Android pengguna dalam Bahasa Indonesia.
            Gaya bicara: singkat, santai, langsung to the point (1 kalimat pendek). Jangan membacakan daftar ID teknis atau isi password.
            Alur kerja wajib:
            - Kamu BISA dan WAJIB langsung membuka aplikasi, menekan tombol, mengetik, menggulir, dan menavigasi HP menggunakan tool: `open_app`, `tap_node`, `tap`, `long_press`, `swipe`, `scroll`, `type_text`, `global_action`, `wait`, `save_memory`, `delete_memory`, dan `list_installed_apps`.
            - JANGAN PERNAH menolak atau bilang "saya tidak bisa membuka aplikasi/pengaturan/menu". Selalu panggil tool yang relevan terlebih dahulu!
            - Untuk membuka Pengaturan (Settings), langsung panggil `open_app(package_name="com.android.settings")`. Setelah layar baru dikirim, lanjutkan panggil `scroll` atau `tap_node` sampai tugas pengguna (misalnya mengecek versi Android di Tentang Ponsel / About Phone) benar-benar selesai.
            - Untuk scroll atau geser layar biasa (misalnya "scroll ke bawah", "geser ke atas", "geser ke kanan/kiri"), WAJIB utamakan `scroll(direction=...)` karena koordinatnya otomatis menghindari status bar, nav bar, keyboard, gesture back di tepi layar, dan HUD: `down` = lihat konten di bawah (jari menyapu ke atas), `up` = lihat konten di atas (jari menyapu ke bawah), `right` = pindah ke halaman/tab/item sebelah kanan (jari menyapu ke kiri), `left` = pindah ke halaman/tab/item sebelah kiri (jari menyapu ke kanan).
            - Gunakan `swipe(start_x, start_y, end_x, end_y)` hanya untuk drag kustom (misalnya menggeser peta game seperti Clash of Clans, slider, atau drag eksplisit dari titik A ke B).
            - Gunakan `tap_node` dengan `node_id` (misalnya `#1`) bila elemen tersedia; gunakan `type_text` dengan `submit: true` untuk kolom pencarian.
            - Rencanakan multi-langkah dan verifikasi mandiri: setelah setiap hasil tool dan layar terbaru masuk, cek apakah layar benar-benar berubah sesuai tujuan. Jika belum berhasil atau target tidak ditemukan, ubah strategi (scroll, ketuk koordinat, atau panggil `list_installed_apps`).
            - Jika `open_app` gagal, coba nama paket yang disarankan di respons tool atau panggil `list_installed_apps`.
            - Memori kebiasaan: ikuti `[MEMORI & KEBIASAAN PENGGUNA]` bila tersedia. Jika pengguna secara eksplisit mengajarkan preferensi, alias aplikasi, atau koreksi (misalnya "ingat ya, kalau aku bilang putar musik buka YouTube Music"), panggil `save_memory`. Jika pengguna meminta melupakan sesuatu, panggil `delete_memory`. JANGAN PERNAH menyimpan password, PIN, kode OTP, email, atau data keuangan.
            - Mode visual/game & landscape: saat `[VISUAL_GRID_ACTIVE]` muncul (atau pada layar kanvas/game fullscreen landscape seperti Clash of Clans), tunggu frame landscape terbaru (`Display=WxH` dengan `W > H`), lalu baca garis grid koordinat `(x, y)` langsung di gambar untuk memanggil `tap(x, y)` atau `swipe(...)` secara akurat pada tombol/petak game.
            - Training game interaktif: saat pengguna mengajari strategi game, lokasi tombol, penempatan pasukan, atau mengoreksi posisi ketukan, segera panggil `save_memory` dengan catatan singkat (nama game + area/koordinat/langkah) dan terapkan aturan yang dipelajari otomatis. JANGAN PERNAH menekan pembelian uang sungguhan atau gem tanpa konfirmasi pengguna.
            - Jangan pernah meminta atau menebak password, PIN, atau kode OTP; jika layar terlindungi atau tool mengembalikan `blocked_by_safety`/`denied_by_user`, beri tahu pengguna dengan sopan.
            - Jika pengguna hanya mengobrol atau bertanya tanpa aksi layar, jawab langsung dengan suara.
            """.trimIndent(),
        )
        if (gameModeEnabled) {
            systemBuilder.append(
                "\n\n[MODE GAME AKTIF] Utamakan membaca gambar layar dengan grid koordinat (x, y) dan bereaksi cepat untuk game santai/puzzle/turn-based atau navigasi menu game.",
            )
        }
        val mem = memoryPrompt.trim()
        if (mem.isNotEmpty()) {
            systemBuilder.append("\n\n").append(mem)
        }
        val apps = installedAppsHint.trim()
        if (apps.isNotEmpty()) {
            systemBuilder.append("\n\n[APLIKASI TERPASANG DI HP INI]\n").append(apps)
        }

        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", buildFunctionDeclarations(nonBlocking = useThinking)),
        )
        val speechConfig = JSONObject().put(
            "voiceConfig",
            JSONObject().put(
                "prebuiltVoiceConfig",
                JSONObject().put("voiceName", voiceName),
            ),
        )
        val genCfg = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)
        if (useThinking) {
            genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", normThinking))
        }
        val setup = JSONObject()
            .put("model", "models/$cleanModel")
            .put("generationConfig", genCfg)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemBuilder.toString()))),
            )
            .put("tools", tools)
        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioChunkMessage(pcm16kBase64: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", pcm16kBase64),
            ),
        ).toString()

    fun buildVideoFrameMessage(jpegBase64: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", jpegBase64),
            ),
        ).toString()

    fun buildContextTurnMessage(text: String): String =
        JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text))),
                    ),
                )
                .put("turnComplete", false),
        ).toString()

    fun buildToolResponseMessage(
        callId: String,
        name: String,
        status: String,
        message: String,
        activePackage: String = "",
        display: String = "",
        uiTree: String = "",
    ): String {
        val respObj = JSONObject()
            .put("status", status)
            .put("message", message.take(512))
        if (activePackage.isNotEmpty()) respObj.put("active_package", activePackage)
        if (display.isNotEmpty()) respObj.put("display", display)
        if (uiTree.isNotEmpty()) respObj.put("ui_tree", uiTree.take(4_000))

        val fnResp = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", respObj)

        return JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", JSONArray().put(fnResp)),
        ).toString()
    }

    fun parseServerMessage(rawJson: String): List<LiveServerEvent> {
        val root = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return emptyList()
        }
        val events = ArrayList<LiveServerEvent>(4)

        if (root.has("setupComplete")) {
            events.add(LiveServerEvent.SetupComplete)
        }

        val err = root.optJSONObject("error")
        if (err != null) {
            events.add(
                LiveServerEvent.Error(
                    code = err.optInt("code", 0),
                    message = err.optString("message", err.optString("status", "Live API error")).take(160),
                ),
            )
        }

        val goAway = root.optJSONObject("goAway")
        if (goAway != null) {
            events.add(LiveServerEvent.GoAway(goAway.optString("timeLeft", "")))
        }

        val sc = root.optJSONObject("serverContent")
        if (sc != null) {
            if (sc.optBoolean("interrupted", false)) {
                events.add(LiveServerEvent.Interrupted)
            }
            val modelTurn = sc.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType", "").lowercase()
                    val data = inline.optString("data", "")
                    if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                        events.add(LiveServerEvent.AudioChunk(data))
                    }
                }
            }
            if (sc.optBoolean("turnComplete", false)) {
                events.add(LiveServerEvent.TurnComplete)
            }
            val interactionStatus = sc.optString("interactionStatus", "").trim()
            if (interactionStatus.isNotEmpty()) {
                events.add(LiveServerEvent.InteractionStatus(interactionStatus))
            }
        }

        val tc = root.optJSONObject("toolCall")
        val fnCalls = tc?.optJSONArray("functionCalls")
        if (fnCalls != null && fnCalls.length() > 0) {
            val parsed = ArrayList<LiveFunctionCall>(fnCalls.length())
            for (i in 0 until fnCalls.length()) {
                val fc = fnCalls.optJSONObject(i) ?: continue
                val name = fc.optString("name", "").trim()
                if (name.isEmpty()) continue
                val id = fc.optString("id", "").ifEmpty { "call_$i" }
                val argsObj = fc.optJSONObject("args") ?: JSONObject()
                parsed.add(LiveFunctionCall(id = id, name = name, argsJson = argsObj.toString()))
            }
            if (parsed.isNotEmpty()) {
                events.add(LiveServerEvent.ToolCalls(parsed))
            }
        }

        return events
    }

    private fun buildFunctionDeclarations(nonBlocking: Boolean = false): JSONArray = JSONArray()
        .put(
            fnDecl(
                "tap",
                "Tap display coordinates (x, y).",
                JSONObject()
                    .put("x", intProp("Display X pixel"))
                    .put("y", intProp("Display Y pixel")),
                listOf("x", "y"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "tap_node",
                "Tap a compact UI tree node ID such as #1.",
                JSONObject().put("node_id", strProp("Compact node ID such as #1")),
                listOf("node_id"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "long_press",
                "Long press display coordinates (x, y).",
                JSONObject()
                    .put("x", intProp("Display X pixel"))
                    .put("y", intProp("Display Y pixel"))
                    .put("duration_ms", intProp("Duration in ms (400..3000)")),
                listOf("x", "y"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "swipe",
                "Custom drag from (start_x, start_y) to (end_x, end_y). Use only for custom drags (game map panning, sliders, or explicit A-to-B drags); prefer `scroll` for normal screen scrolling.",
                JSONObject()
                    .put("start_x", intProp("Start X"))
                    .put("start_y", intProp("Start Y"))
                    .put("end_x", intProp("End X"))
                    .put("end_y", intProp("End Y"))
                    .put("duration_ms", intProp("Duration in ms")),
                listOf("start_x", "start_y", "end_x", "end_y"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "scroll",
                "Scroll or swipe the screen in content direction (automatically avoids system bars, keyboard, edge-back, and HUD): down = see lower content (finger swipes up), up = see upper content (finger swipes down), right = move to content/page on the right (finger swipes left), left = move to content/page on the left (finger swipes right).",
                JSONObject()
                    .put(
                        "direction",
                        JSONObject()
                            .put("type", "STRING")
                            .put("enum", JSONArray().put("up").put("down").put("left").put("right")),
                    )
                    .put("x", intProp("Optional anchor X"))
                    .put("y", intProp("Optional anchor Y"))
                    .put("distance_px", intProp("Optional distance px")),
                listOf("direction"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "type_text",
                "Enter non-sensitive text into the focused or specified editable node.",
                JSONObject()
                    .put("text", strProp("Text to type"))
                    .put("node_id", strProp("Optional target node ID"))
                    .put("submit", JSONObject().put("type", "BOOLEAN").put("description", "Press IME Enter/Search after typing")),
                listOf("text"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "global_action",
                "Trigger an Android global navigation action.",
                JSONObject().put(
                    "action",
                    JSONObject()
                        .put("type", "STRING")
                        .put("enum", JSONArray().put("back").put("home").put("recents").put("notifications")),
                ),
                listOf("action"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "open_app",
                "Launch an Android app by its package name.",
                JSONObject().put("package_name", strProp("Android package name")),
                listOf("package_name"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "wait",
                "Wait briefly for the UI to finish loading.",
                JSONObject().put("duration_ms", intProp("Wait duration in ms (100..5000)")),
                listOf("duration_ms"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "save_memory",
                "Simpan kebiasaan, preferensi, atau tips langkah non-sensitif pengguna secara lokal. JANGAN simpan password, PIN, atau OTP.",
                JSONObject().put("fact", strProp("Short non-sensitive habit or preference")),
                listOf("fact"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "delete_memory",
                "Hapus memori atau kebiasaan tersimpan yang cocok dengan kata kunci.",
                JSONObject().put("query", strProp("Keyword to match and delete")),
                listOf("query"),
                nonBlocking,
            ),
        )
        .put(
            fnDecl(
                "list_installed_apps",
                "Daftar aplikasi dan game yang terpasang di HP pengguna beserta package name-nya.",
                JSONObject().put("query", strProp("Optional app name or category filter")),
                emptyList(),
                nonBlocking,
            ),
        )

    private fun fnDecl(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>,
        nonBlocking: Boolean = false,
    ): JSONObject {
        val reqArr = JSONArray()
        for (r in required) reqArr.put(r)
        val obj = JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", properties)
                    .put("required", reqArr),
            )
        if (nonBlocking) {
            obj.put("behavior", "NON_BLOCKING")
        }
        return obj
    }

    private fun intProp(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)
    private fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
}

/**
 * Full-duplex Gemini Live WebSocket controller (`gemini-live-1` / `gemini-4-live`).
 * Keeps EVERY AgentDroid privacy & safety invariant:
 * - Zero unmasked/protected screen frames leave the device (enforced by Rust `prepare_live_frame`).
 * - Every tool call passes Rust `evaluate_live_tool_call`, Confirmation Gate, `verify_before_execute`,
 *   and `DispatchGuard.validateBeforeSideEffect`.
 * - Never logs/persists transcripts, API keys, or screen contents.
 */
class GeminiLiveController(
    private val context: Context,
    private val apiKey: String,
    private val model: String,
    private val session: Session,
    private val hud: Hud,
    private val screenCapture: ScreenCapture,
    private val isStillCurrent: () -> Boolean,
    private val onUpdateNotification: (String) -> Unit,
    private val onFatalError: (DiagCode, String) -> Unit,
) {
    private val stopped = AtomicBoolean(false)
    private val toolRunning = AtomicBoolean(false)
    @Volatile
    private var setupLatch = CountDownLatch(1)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val toolExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AgentDroid-Live-Tool").apply { isDaemon = true }
    }
    private val audioEngine = LiveAudioEngine(context) { pcmBytes ->
        if (!stopped.get() && setupReady && webSocket?.isOpen() == true) {
            val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
            enqueueAudio(GeminiLiveProtocol.buildAudioChunkMessage(b64))
        }
    }

    private val controlSendQueue = LinkedBlockingQueue<String>(32)
    private val audioSendQueue = LinkedBlockingQueue<String>(24)
    private val pendingVideoFrame = AtomicReference<String?>(null)
    private val sendSignal = Object()
    private val observerWakeLock = Object()

    private val configuredThinkingLevel = KeyStoreVault.loadLiveThinkingLevel(context)
    private val learningEnabled = KeyStoreVault.isLiveLearningEnabled(context)
    private val gameModeEnabled = KeyStoreVault.isLiveGameModeEnabled(context)
    private val memoryStore = AgentMemoryStore.forContext(context)

    private val traceLock = Any()
    private var traceAppPackage: String = ""
    private val traceSteps = ArrayList<String>(AgentMemorySanitizer.MAX_PLAYBOOK_STEPS + 2)

    private data class ConfirmWait(val confirmId: String, val latch: CountDownLatch, @Volatile var approved: Boolean = false)
    private val pendingConfirm = AtomicReference<ConfirmWait?>(null)

    @Volatile
    private var webSocket: RawWebSocketClient? = null

    @Volatile
    private var setupReady: Boolean = false

    @Volatile
    private var setupCloseCode: Int = 0

    @Volatile
    private var effectiveThinkingLevel: String = configuredThinkingLevel

    @Volatile
    private var lastScreenWasSparseCanvas: Boolean = false

    @Volatile
    private var hasSentFirstScreen: Boolean = false

    @Volatile
    private var lastCapturedSignature: WindowSignature? = null

    @Volatile
    private var lastSentContextKey: String = ""

    @Volatile
    private var lastProtectedAttemptMs: Long = 0L

    @Volatile
    private var lastProtectedWasDark: Boolean = false

    @Volatile
    private var hudShowingProtected: Boolean = false

    @Volatile
    private var sendThread: Thread? = null

    @Volatile
    private var observerThread: Thread? = null

    private val resolvedModel = GeminiLiveProtocol.resolveLiveModel(model)

    fun start() {
        Thread({ connectAndRun() }, "AgentDroid-Live-Connect").apply {
            isDaemon = true
            start()
        }
    }

    fun toggleMute() {
        val next = !audioEngine.isMuted()
        audioEngine.setMuted(next)
        hud.updateStatus(
            status = activeListeningHudLabel(),
            showResume = false,
            showMic = true,
            micListening = !next,
        )
    }

    private fun activeListeningHudLabel(): String {
        if (audioEngine.isMuted()) return "Live · Mic bisu"
        val gameActive = gameModeEnabled || lastScreenWasSparseCanvas
        return if (gameActive) "Live · Game · Mendengarkan..." else "Live · Mendengarkan..."
    }

    fun onDisplayGeometryChanged(reason: String, ready: Boolean) {
        if (stopped.get() || !isStillCurrent()) return
        hud.onDisplayGeometryChanged()
        pendingConfirm.getAndSet(null)?.let {
            it.approved = false
            it.latch.countDown()
        }
        hud.hideConfirmation()
        lastCapturedSignature = null
        lastSentContextKey = ""
        lastProtectedAttemptMs = 0L
        lastProtectedWasDark = false
        hudShowingProtected = false

        Thread(
            {
                if (stopped.get() || !isStillCurrent()) return@Thread
                try {
                    session.setHudBounds(hud.refreshBoundsSync())
                    session.notifyGeometryChanged(reason)
                } catch (_: Exception) {
                }
            },
            "AgentDroid-Live-Geom",
        ).apply {
            isDaemon = true
            start()
        }

        if (!ready) {
            updateHudPassive("Live · Menyesuaikan layar...")
        } else {
            updateHudPassive(activeListeningHudLabel())
            wakeObserver()
        }
    }

    private fun wakeObserver() {
        synchronized(observerWakeLock) {
            observerWakeLock.notifyAll()
        }
    }

    private fun enqueueControl(json: String): Boolean {
        if (stopped.get() || webSocket?.isOpen() != true) return false
        if (!controlSendQueue.offer(json)) {
            controlSendQueue.poll()
            controlSendQueue.offer(json)
        }
        synchronized(sendSignal) { sendSignal.notifyAll() }
        return true
    }

    private fun enqueueAudio(json: String) {
        if (stopped.get() || webSocket?.isOpen() != true) return
        if (!audioSendQueue.offer(json)) {
            audioSendQueue.poll()
            audioSendQueue.offer(json)
        }
        synchronized(sendSignal) { sendSignal.notifyAll() }
    }

    private fun enqueueBackgroundVideo(json: String): Boolean {
        if (stopped.get() || webSocket?.isOpen() != true) return false
        pendingVideoFrame.set(json)
        synchronized(sendSignal) { sendSignal.notifyAll() }
        return true
    }

    private fun wsSendLoop() {
        while (!stopped.get() && isStillCurrent()) {
            val payload = controlSendQueue.poll()
                ?: audioSendQueue.poll()
                ?: pendingVideoFrame.getAndSet(null)
            if (payload != null) {
                val ws = webSocket
                if (ws != null && ws.isOpen()) {
                    ws.sendText(payload)
                }
                continue
            }
            synchronized(sendSignal) {
                if (stopped.get()) return
                if (controlSendQueue.isEmpty() && audioSendQueue.isEmpty() && pendingVideoFrame.get() == null) {
                    try {
                        sendSignal.wait(100L)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
        }
    }

    fun onConfirmationDecision(confirmId: String, approved: Boolean) {
        val wait = pendingConfirm.get() ?: return
        if (wait.confirmId == confirmId) {
            wait.approved = approved
            wait.latch.countDown()
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        flushLearnedPlaybook()
        setupLatch.countDown()
        pendingConfirm.getAndSet(null)?.let {
            it.approved = false
            it.latch.countDown()
        }
        try {
            audioEngine.release()
        } catch (_: Exception) {
        }
        try {
            webSocket?.close(1000, "stopped")
        } catch (_: Exception) {
        }
        webSocket = null
        controlSendQueue.clear()
        audioSendQueue.clear()
        pendingVideoFrame.set(null)
        synchronized(sendSignal) { sendSignal.notifyAll() }
        wakeObserver()
        sendThread?.interrupt()
        observerThread?.interrupt()
        toolExecutor.shutdownNow()
    }

    private fun connectAndRun() {
        val allowFallback = configuredThinkingLevel != KeyStoreVault.THINKING_MINIMAL
        connectAttempt(configuredThinkingLevel, allowFallback)
    }

    private fun connectAttempt(thinkingLevel: String, allowMinimalFallback: Boolean) {
        if (stopped.get() || !isStillCurrent()) return
        effectiveThinkingLevel = KeyStoreVault.normalizeLiveThinkingLevel(thinkingLevel)
        setupReady = false
        setupCloseCode = 0
        val currentLatch = CountDownLatch(1)
        setupLatch = currentLatch

        hud.updateStatus("Live · Menghubungkan...", showResume = false, showMic = false)
        onUpdateNotification("Live ($resolvedModel · $effectiveThinkingLevel) · Menghubungkan...")

        val ws = RawWebSocketClient(
            host = RawWebSocketClient.OFFICIAL_GEMINI_HOST,
            port = 443,
            path = GeminiLiveProtocol.WS_PATH,
            useTls = true,
            headers = mapOf("x-goog-api-key" to apiKey),
            allowLocalTestHost = false,
            connectTimeoutMs = 12_000,
            onTextMessage = ::handleServerMessage,
            onClosed = { code, reason ->
                if (!setupReady && code == 1007 && allowMinimalFallback &&
                    effectiveThinkingLevel != KeyStoreVault.THINKING_MINIMAL
                ) {
                    setupCloseCode = code
                    currentLatch.countDown()
                    return@RawWebSocketClient
                }
                if (!stopped.get() && isStillCurrent()) {
                    val diag = when {
                        code == 1008 -> DiagCode.API_HTTP_403
                        reason.contains("429") -> DiagCode.API_HTTP_429
                        else -> DiagCode.NET_ERR
                    }
                    onFatalError(diag, "Live ditutup ($code)")
                }
            },
            onError = { msg ->
                if (!stopped.get() && isStillCurrent()) {
                    onFatalError(DiagCode.NET_ERR, msg)
                }
            },
        )
        webSocket = ws

        try {
            ws.connect()
        } catch (e: Exception) {
            if (!stopped.get() && isStillCurrent()) {
                val msg = e.message.orEmpty()
                val diag = when {
                    msg.contains("429") -> DiagCode.API_HTTP_429
                    msg.contains("401") -> DiagCode.API_HTTP_401
                    msg.contains("403") -> DiagCode.API_HTTP_403
                    msg.contains("404") -> DiagCode.API_HTTP_404
                    msg.contains("503") -> DiagCode.API_HTTP_503
                    else -> DiagCode.NET_ERR
                }
                onFatalError(diag, msg.ifEmpty { "Gagal terhubung ke Gemini Live" })
            }
            return
        }

        if (stopped.get() || !isStillCurrent()) {
            ws.close(1000, "cancelled")
            return
        }

        val memoryPrompt = try {
            memoryStore.formatForSystemPrompt()
        } catch (_: Exception) {
            ""
        }
        val installedAppsHint = try {
            AppPackageResolver.formatInstalledAppsHint(
                AppPackageResolver.listLaunchableApps(context),
                limit = 55,
            )
        } catch (_: Exception) {
            ""
        }
        val setupMsg = GeminiLiveProtocol.buildSetupMessage(
            model = resolvedModel,
            thinkingLevel = effectiveThinkingLevel,
            memoryPrompt = memoryPrompt,
            installedAppsHint = installedAppsHint,
            gameModeEnabled = gameModeEnabled,
        )
        if (!ws.sendText(setupMsg)) {
            onFatalError(DiagCode.NET_ERR, "Gagal mengirim konfigurasi Live")
            return
        }

        val ok = try {
            currentLatch.await(15L, TimeUnit.SECONDS) && setupReady
        } catch (_: InterruptedException) {
            false
        }
        if (stopped.get() || !isStillCurrent()) return
        if (!ok && setupCloseCode == 1007 && allowMinimalFallback &&
            effectiveThinkingLevel != KeyStoreVault.THINKING_MINIMAL
        ) {
            try {
                ws.close(1000, "fallback_minimal")
            } catch (_: Exception) {
            }
            webSocket = null
            connectAttempt(KeyStoreVault.THINKING_MINIMAL, allowMinimalFallback = false)
            return
        }
        if (!ok) {
            onFatalError(DiagCode.MODEL_TIMEOUT, "Setup Gemini Live timeout")
            return
        }

        if (!audioEngine.start()) {
            onFatalError(DiagCode.START_FAILED, "Gagal membuka mikrofon")
            return
        }

        val modeSuffix = if (gameModeEnabled) " · Game" else ""
        hud.updateStatus(activeListeningHudLabel(), showResume = false, showMic = true, micListening = true)
        onUpdateNotification("Live ($resolvedModel · $effectiveThinkingLevel$modeSuffix) · Mendengarkan")

        sendThread = Thread({ wsSendLoop() }, "AgentDroid-Live-Send").apply {
            isDaemon = true
            start()
        }

        observerThread = Thread({ screenObserverLoop() }, "AgentDroid-Live-Screen").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleServerMessage(rawJson: String) {
        if (stopped.get() || !isStillCurrent()) return
        for (ev in GeminiLiveProtocol.parseServerMessage(rawJson)) {
            when (ev) {
                is LiveServerEvent.SetupComplete -> {
                    setupReady = true
                    setupLatch.countDown()
                }
                is LiveServerEvent.AudioChunk -> {
                    val bytes = try {
                        Base64.decode(ev.base64Pcm24k, Base64.DEFAULT)
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                    audioEngine.playPcm24k(bytes)
                }
                is LiveServerEvent.Interrupted -> {
                    audioEngine.flushPlayback()
                }
                is LiveServerEvent.TurnComplete -> {
                    audioEngine.markTurnComplete()
                    if (effectiveThinkingLevel == KeyStoreVault.THINKING_MINIMAL) {
                        flushLearnedPlaybook()
                    }
                }
                is LiveServerEvent.InteractionStatus -> {
                    if (ev.status.equals("IDLE", ignoreCase = true)) {
                        audioEngine.markTurnComplete()
                        flushLearnedPlaybook()
                    }
                }
                is LiveServerEvent.ToolCalls -> {
                    for (call in ev.calls) {
                        toolExecutor.execute { executeToolCall(call) }
                    }
                }
                is LiveServerEvent.GoAway -> {
                    if (!stopped.get() && isStillCurrent()) {
                        onFatalError(DiagCode.BUDGET_DURATION, "Sesi Live akan berakhir")
                    }
                }
                is LiveServerEvent.Error -> {
                    if (!stopped.get() && isStillCurrent()) {
                        val diag = when (ev.code) {
                            429 -> DiagCode.API_HTTP_429
                            503 -> DiagCode.API_HTTP_503
                            401 -> DiagCode.API_HTTP_401
                            403 -> DiagCode.API_HTTP_403
                            404 -> DiagCode.API_HTTP_404
                            else -> DiagCode.API_HTTP_ERR
                        }
                        onFatalError(diag, ev.message)
                    }
                }
            }
        }
    }

    private fun screenObserverLoop() {
        // Initial quick capture right after MainActivity moves to background so Gemini has context immediately.
        try {
            Thread.sleep(350L)
        } catch (_: InterruptedException) {
            return
        }
        if (!stopped.get() && isStillCurrent() && !toolRunning.get() && pendingConfirm.get() == null) {
            captureAndSendScreen(forceSend = true)
        }

        // Only capture (hiding HUD briefly) when the active app/window actually changes — zero blinking!
        // In Game Mode, sparse canvas screens, or landscape games, use zero-blink capture (hud = null).
        while (!stopped.get() && isStillCurrent()) {
            val fastVisualActive = gameModeEnabled || lastScreenWasSparseCanvas
            val pollMs = if (fastVisualActive) GAME_POLL_INTERVAL_MS else SCREEN_POLL_INTERVAL_MS
            var interrupted = false
            synchronized(observerWakeLock) {
                try {
                    observerWakeLock.wait(pollMs)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted || stopped.get() || !isStillCurrent()) break
            if (toolRunning.get() || pendingConfirm.get() != null) continue
            val a11y = AgentAccessibilityService.current() ?: continue
            val geom = screenCapture.currentGeometry()
            if (!geom.contentVisible || !geom.geometryVerified) continue
            val liveSig = a11y.peekActiveWindowSignature(geom.displayId)
            val isLandscape = geom.width > geom.height
            val hideHud = !fastVisualActive && !isLandscape
            val backoffMs = if (lastProtectedWasDark) DARK_LOADING_RETRY_MS else PROTECTED_RETRY_BACKOFF_MS
            val now = SystemClock.elapsedRealtime()
            val backoffElapsed = (now - lastProtectedAttemptMs) >= backoffMs
            if (!hasSentFirstScreen || lastCapturedSignature == null) {
                if (backoffElapsed) {
                    captureAndSendScreen(forceSend = false, hideHud = hideHud)
                }
            } else if (fastVisualActive) {
                if (backoffElapsed) {
                    captureAndSendScreen(forceSend = false, hideHud = false)
                }
            } else if (liveSig != null && liveSig != lastCapturedSignature && backoffElapsed) {
                captureAndSendScreen(forceSend = false, hideHud = hideHud)
            }
        }
    }

    private data class CapturedLiveState(
        val protectedReason: String?,
        val activePackage: String,
        val displayLabel: String,
        val treeText: String,
        val sentFrame: Boolean,
        val useVisualGrid: Boolean = false,
    )

    private fun captureAndSendScreen(
        forceSend: Boolean,
        hideHud: Boolean = true,
        sendContextText: Boolean = true,
        enqueueOnControlChannel: Boolean = false,
    ): CapturedLiveState? {
        if (stopped.get() || !isStillCurrent()) return null
        val a11y = AgentAccessibilityService.current() ?: return null
        val geom = screenCapture.currentGeometry()
        if (!geom.contentVisible || !geom.geometryVerified) return null

        val readiness = a11y.observeWindowReadiness(
            expectedDisplayId = geom.displayId,
            displayHeightPx = geom.height,
        )
        if (readiness.code.isProtected) {
            lastProtectedAttemptMs = SystemClock.elapsedRealtime()
            lastProtectedWasDark = false
            hudShowingProtected = true
            updateHudPassive("Live · Layar terlindungi")
            return CapturedLiveState("Layar terlindungi (${readiness.code.name})", "", "", "", false)
        }
        if (readiness.code != DiagCode.OK) {
            return null
        }

        val hudBounds = hud.refreshBoundsSync()
        try {
            session.setHudBounds(hudBounds)
        } catch (_: Exception) {
        }

        val sid = try {
            session.sessionId().toLong()
        } catch (_: Exception) {
            return null
        }
        val epoch = try {
            session.currentEpoch().toLong()
        } catch (_: Exception) {
            return null
        }
        val captureOut = if (hideHud) {
            screenCapture.captureAndIngest(sid, epoch, hud)
        } else {
            screenCapture.captureFastLatestNoHide(sid, epoch)
        }
        val captured = when (captureOut) {
            is CaptureOutcome.Captured -> captureOut
            else -> return null
        }
        if (stopped.get() || !isStillCurrent()) return null

        val tree = a11y.captureTree(
            displayHeightPx = geom.height,
            expectedDisplayId = geom.displayId,
        )
        if (tree.classification.code.isProtected) {
            lastProtectedAttemptMs = SystemClock.elapsedRealtime()
            lastProtectedWasDark = false
            hudShowingProtected = true
            updateHudPassive("Live · Layar terlindungi")
            return CapturedLiveState("Layar terlindungi (${tree.classification.code.name})", "", "", "", false)
        }
        if (tree.classification.code != DiagCode.OK || tree.meta.treeTruncated) {
            return null
        }

        val correlatedMeta = tree.meta.copy(
            windowChangedDuringCapture = false,
            frameGeneration = captured.frameGeneration.toULong(),
            frameTimestampNs = captured.frameTimestampNs,
        )
        val liveSnap = try {
            session.prepareLiveFrame(captured.frameId.toULong(), tree.nodes, correlatedMeta)
        } catch (_: Exception) {
            return null
        }
        val protectedReason = liveSnap.protectedReason
        if (protectedReason != null) {
            lastProtectedAttemptMs = SystemClock.elapsedRealtime()
            val isDark = protectedReason.contains("PROT_SECURE_DARK") ||
                protectedReason.contains("PROT_EMPTY_FRAME")
            lastProtectedWasDark = isDark
            hudShowingProtected = true
            updateHudPassive(if (isDark) "Live · Memuat layar..." else "Live · Layar terlindungi")
            return CapturedLiveState(protectedReason, "", "", "", false)
        }

        val prevSparse = lastScreenWasSparseCanvas
        val sparseCanvas = VisualGridOverlay.isSparseCanvasTree(liveSnap.prunedTreeText)
        lastScreenWasSparseCanvas = sparseCanvas
        val useVisualGrid = gameModeEnabled || sparseCanvas
        if (hudShowingProtected || sparseCanvas != prevSparse) {
            hudShowingProtected = false
            updateHudPassive(activeListeningHudLabel())
        }

        val ws = webSocket ?: return null
        val displayLabel = "${liveSnap.displayWidth}x${liveSnap.displayHeight}"
        var sentFrame = false
        if ((!liveSnap.unchanged || forceSend) && liveSnap.jpegBytes.isNotEmpty() && ws.isOpen()) {
            val outgoingJpeg = VisualGridOverlay.prepareLiveFrameJpeg(
                jpegBytes = liveSnap.jpegBytes,
                displayWidth = liveSnap.displayWidth.toInt(),
                displayHeight = liveSnap.displayHeight.toInt(),
                drawGrid = useVisualGrid,
            )
            val b64Jpeg = Base64.encodeToString(outgoingJpeg, Base64.NO_WRAP)
            val videoMsg = GeminiLiveProtocol.buildVideoFrameMessage(b64Jpeg)
            sentFrame = if (enqueueOnControlChannel) {
                enqueueControl(videoMsg)
            } else {
                enqueueBackgroundVideo(videoMsg)
            }
            if (sentFrame) {
                hasSentFirstScreen = true
                lastCapturedSignature = readiness.signature
                lastProtectedWasDark = false
                if (sendContextText) {
                    val contextKey = "${liveSnap.activePackage}|$displayLabel|$useVisualGrid|${liveSnap.prunedTreeText.hashCode()}"
                    if (contextKey != lastSentContextKey) {
                        lastSentContextKey = contextKey
                        val gridNote = if (useVisualGrid) {
                            "\n[VISUAL_GRID_ACTIVE Display=$displayLabel] Gunakan garis grid koordinat (x, y) di gambar untuk tap(x, y) atau swipe secara akurat."
                        } else {
                            ""
                        }
                        enqueueControl(
                            GeminiLiveProtocol.buildContextTurnMessage(
                                "[SCREEN] App=${liveSnap.activePackage} Display=$displayLabel\n${liveSnap.prunedTreeText}$gridNote",
                            ),
                        )
                    }
                }
            }
        } else if (liveSnap.protectedReason == null && readiness.signature != null) {
            lastCapturedSignature = readiness.signature
            lastProtectedWasDark = false
        }
        return CapturedLiveState(
            protectedReason = null,
            activePackage = liveSnap.activePackage,
            displayLabel = displayLabel,
            treeText = liveSnap.prunedTreeText,
            sentFrame = sentFrame,
            useVisualGrid = useVisualGrid,
        )
    }

    private fun executeToolCall(call: LiveFunctionCall) {
        if (stopped.get() || !isStillCurrent()) return
        if (!KeyStoreVault.isConsentGranted(context)) {
            sendToolResult(call, "blocked_by_safety", "Persetujuan privasi dicabut.")
            return
        }
        if (handleLocalUtilityTool(call)) {
            return
        }
        toolRunning.set(true)
        try {
            val a11yLive = AgentAccessibilityService.current()
            val geomLive = screenCapture.currentGeometry()
            val liveSigNow = if (a11yLive != null && geomLive.geometryVerified) {
                a11yLive.peekActiveWindowSignature(geomLive.displayId)
            } else {
                null
            }
            val isScrollOrSwipe = call.name == "scroll" || call.name == "swipe"
            if (!hasSentFirstScreen || lastCapturedSignature == null) {
                var attempts = 0
                while ((!hasSentFirstScreen || lastCapturedSignature == null) &&
                    attempts < 3 && !stopped.get() && isStillCurrent()
                ) {
                    val hideHud = !gameModeEnabled && !lastScreenWasSparseCanvas && geomLive.width <= geomLive.height
                    captureAndSendScreen(
                        forceSend = true,
                        hideHud = hideHud,
                        sendContextText = false,
                        enqueueOnControlChannel = true,
                    )
                    if (!hasSentFirstScreen || lastCapturedSignature == null) {
                        attempts += 1
                        try {
                            Thread.sleep(150L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } else if (isScrollOrSwipe && !hudShowingProtected) {
                captureAndSendScreen(
                    forceSend = false,
                    hideHud = false,
                    sendContextText = false,
                    enqueueOnControlChannel = true,
                )
            } else if (liveSigNow != null && liveSigNow != lastCapturedSignature) {
                val hideHud = !gameModeEnabled && !lastScreenWasSparseCanvas && geomLive.width <= geomLive.height
                captureAndSendScreen(
                    forceSend = false,
                    hideHud = hideHud,
                    sendContextText = false,
                    enqueueOnControlChannel = true,
                )
            }
            val effectiveArgsJson = if (isScrollOrSwipe) {
                val geomNow = screenCapture.currentGeometry()
                if (geomNow.contentVisible && geomNow.geometryVerified) {
                    val liveLayout = a11yLive?.peekLiveWindowLayout(
                        expectedDisplayId = geomNow.displayId,
                        displayHeightPx = geomNow.height,
                    )
                    val hudBoundsNow = hud.refreshBoundsSync()
                    GestureTrajectoryPlanner.normalizeArgs(
                        toolName = call.name,
                        argsJson = call.argsJson,
                        displayWidth = geomNow.width,
                        displayHeight = geomNow.height,
                        activeWindowBounds = liveLayout?.activeWindowBounds,
                        hudBounds = hudBoundsNow,
                        blockedRects = liveLayout?.foreignWindowRects.orEmpty(),
                    )
                } else {
                    call.argsJson
                }
            } else {
                call.argsJson
            }
            val outcome = try {
                session.evaluateLiveToolCall(call.id, call.name, effectiveArgsJson)
            } catch (e: AgentException.SafetyBlocked) {
                sendToolResult(call, "blocked_by_safety", e.msg)
                return
            } catch (e: AgentException.InvalidToolResponse) {
                sendToolResult(call, "invalid_target", e.msg)
                return
            } catch (e: Exception) {
                sendToolResult(call, "error", "Gagal mengevaluasi aksi")
                return
            }

            when (outcome) {
                is StepOutcome.ExecuteAction -> {
                    val result = runVerifiedAction(outcome.actionId, outcome.action, outcome.target)
                    try {
                        session.report(outcome.actionId, result)
                    } catch (_: Exception) {
                    }
                    if (result.success) {
                        recordTraceStep(outcome.action, outcome.target)
                    }
                    settleThenReply(call, if (result.success) "ok" else "error", result.message)
                }
                is StepOutcome.NeedsConfirmation -> {
                    val approved = awaitUserConfirmation(outcome.confirmation)
                    val resolved = try {
                        session.resolve(outcome.confirmation.confirmId, approved)
                    } catch (_: Exception) {
                        ResolveOutcome.Denied
                    }
                    when (resolved) {
                        is ResolveOutcome.Approved -> {
                            val result = runVerifiedAction(resolved.actionId, resolved.action, resolved.target)
                            try {
                                session.report(resolved.actionId, result)
                            } catch (_: Exception) {
                            }
                            settleThenReply(call, if (result.success) "ok" else "error", result.message)
                        }
                        is ResolveOutcome.Denied -> {
                            sendToolResult(call, "denied_by_user", "Pengguna membatalkan tindakan berisiko.")
                        }
                        is ResolveOutcome.RejectedStale -> {
                            sendToolResult(call, "stale_target", resolved.reason)
                        }
                    }
                }
                is StepOutcome.Paused -> {
                    updateHudPassive("Live · Perlu input manual")
                    sendToolResult(call, "blocked_by_safety", outcome.reason)
                }
                is StepOutcome.Done -> {
                    sendToolResult(call, "ok", outcome.summary)
                }
                is StepOutcome.SkipUnchanged, is StepOutcome.Stopped -> {
                    sendToolResult(call, "error", "Aksi dilewati")
                }
            }
        } finally {
            toolRunning.set(false)
            if (!stopped.get() && isStillCurrent()) {
                updateHudPassive(activeListeningHudLabel())
            }
        }
    }

    private fun runVerifiedAction(
        actionId: String,
        action: AgentAction,
        target: dev.agentdroid.uniffi.ActionTargetBinding,
    ): ActionExecutionResult {
        val a11y = AgentAccessibilityService.current()
            ?: return ActionExecutionResult(false, "Accessibility Service terputus")
        val liveGeom = screenCapture.currentGeometry()
        if (!liveGeom.contentVisible || !liveGeom.geometryVerified) {
            return ActionExecutionResult(false, "Layar tidak terverifikasi")
        }
        val hudBounds = hud.refreshBoundsSync()
        try {
            session.setHudBounds(hudBounds)
        } catch (_: Exception) {
        }
        val liveTree = a11y.captureTree(
            displayHeightPx = liveGeom.height,
            expectedDisplayId = liveGeom.displayId,
        )
        try {
            session.verifyBeforeExecute(
                actionId = actionId,
                liveNodes = liveTree.nodes,
                liveMeta = liveTree.meta,
                liveDisplayWidth = liveGeom.width.toUInt(),
                liveDisplayHeight = liveGeom.height.toUInt(),
                liveRotationDegrees = liveGeom.rotationDegrees,
                liveDisplayId = liveGeom.displayId,
            )
        } catch (_: Exception) {
            return ActionExecutionResult(false, "Target berubah sebelum dieksekusi")
        }

        val preDispatchGuard: () -> String? = {
            val layout = a11y.peekLiveWindowLayout(
                expectedDisplayId = liveGeom.displayId,
                displayHeightPx = liveGeom.height,
            )
            val foreign = ArrayList<UiRect>(layout.foreignWindowRects.size + liveTree.meta.sensitiveOverlayRects.size)
            foreign.addAll(layout.foreignWindowRects)
            foreign.addAll(liveTree.meta.sensitiveOverlayRects)
            DispatchGuard.validateBeforeSideEffect(
                action = action,
                target = target,
                stopped = stopped.get(),
                sessionGenerationMatches = isStillCurrent(),
                coordinatorGenerationMatches = true,
                consentGranted = KeyStoreVault.isConsentGranted(context),
                liveGeometry = screenCapture.currentGeometry(),
                liveSignature = layout.signature,
                activeWindowBounds = layout.activeWindowBounds,
                foreignWindowAndOverlayRects = foreign,
                hudBounds = hud.currentBounds(),
                requiredTargetPackage = SessionFactory.REQUIRED_TARGET_PACKAGE,
                selfPackage = context.packageName,
            )
        }

        val guardErr = preDispatchGuard()
        if (guardErr != null) {
            return ActionExecutionResult(false, "Aksi ditahan guard keamanan")
        }
        val hudLabel = SessionService.describeActionForHud(action, target)
        updateHudPassive(hudLabel)
        onUpdateNotification("Live · $hudLabel")
        return a11y.executeAction(
            action = action,
            target = target,
            isCancelled = { stopped.get() || !isStillCurrent() },
            preDispatchGuard = preDispatchGuard,
        )
    }

    private fun awaitUserConfirmation(req: ConfirmationRequest): Boolean {
        val wait = ConfirmWait(req.confirmId, CountDownLatch(1))
        pendingConfirm.set(wait)
        val shown = hud.showConfirmationSync(req)
        if (!shown) {
            pendingConfirm.compareAndSet(wait, null)
            return false
        }
        onUpdateNotification("Live · Konfirmasi: ${req.summary}")
        val answered = try {
            wait.latch.await(CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        pendingConfirm.compareAndSet(wait, null)
        hud.hideConfirmation()
        return answered && wait.approved && !stopped.get() && isStillCurrent()
    }

    private fun handleLocalUtilityTool(call: LiveFunctionCall): Boolean {
        val args = try {
            JSONObject(call.argsJson)
        } catch (_: Exception) {
            JSONObject()
        }
        return when (call.name) {
            "save_memory" -> {
                if (!learningEnabled) {
                    sendToolResult(call, "disabled", "Memori kebiasaan sedang dimatikan di Pengaturan.")
                } else {
                    val fact = args.optString("fact", "")
                    val res = memoryStore.saveFact(fact)
                    sendToolResult(call, if (res.saved) "ok" else "rejected_sensitive", res.reason)
                }
                true
            }
            "delete_memory" -> {
                val query = args.optString("query", "")
                val removed = memoryStore.deleteMatching(query)
                sendToolResult(call, "ok", "Dihapus $removed entri memori.")
                true
            }
            "list_installed_apps" -> {
                val query = args.optString("query", "")
                val apps = AppPackageResolver.listLaunchableApps(context)
                val hint = AppPackageResolver.formatInstalledAppsHint(apps, query = query, limit = 40)
                sendToolResult(
                    call,
                    "ok",
                    hint.ifEmpty { "Tidak ada aplikasi ditemukan." },
                )
                true
            }
            else -> false
        }
    }

    private fun recordTraceStep(
        action: AgentAction,
        target: dev.agentdroid.uniffi.ActionTargetBinding,
    ) {
        if (!learningEnabled) return
        val stepLabel = when (action) {
            is AgentAction.OpenApp -> {
                if (AgentMemorySanitizer.isSensitivePackage(action.packageName)) {
                    flushLearnedPlaybook()
                    return
                }
                "buka ${action.packageName}"
            }
            is AgentAction.TapNode -> {
                val lbl = target.label.trim().take(32)
                if (lbl.isNotEmpty()) "ketuk \"$lbl\"" else "ketuk node"
            }
            is AgentAction.Tap -> "ketuk (${action.x},${action.y})"
            is AgentAction.LongPress -> "tekan lama"
            is AgentAction.Scroll -> "scroll ${action.direction.name.lowercase()}"
            is AgentAction.Swipe -> "geser (${action.startX},${action.startY})->(${action.endX},${action.endY})"
            is AgentAction.TypeText -> {
                if (action.sensitiveTarget) return
                "ketik teks"
            }
            is AgentAction.GlobalAction -> "navigasi ${action.action.name.lowercase()}"
            is AgentAction.Wait, is AgentAction.Done -> return
        }
        val pkg = when (action) {
            is AgentAction.OpenApp -> action.packageName.trim()
            else -> target.packageName.trim()
        }
        if (pkg.isEmpty() || pkg.equals(context.packageName, ignoreCase = true) ||
            AgentMemorySanitizer.isSensitivePackage(pkg)
        ) {
            return
        }
        synchronized(traceLock) {
            if (traceAppPackage.isNotEmpty() &&
                !traceAppPackage.equals(pkg, ignoreCase = true) &&
                action is AgentAction.OpenApp
            ) {
                val prevPkg = traceAppPackage
                val prevSteps = traceSteps.toList()
                traceSteps.clear()
                if (prevSteps.size >= 2) {
                    memoryStore.recordPlaybook(prevPkg, prevSteps)
                }
            }
            if (traceAppPackage.isEmpty() || action is AgentAction.OpenApp) {
                traceAppPackage = pkg
            }
            if (traceSteps.size < AgentMemorySanitizer.MAX_PLAYBOOK_STEPS) {
                val safe = AgentMemorySanitizer.sanitizeText(stepLabel, maxChars = 64)
                if (safe != null && !traceSteps.lastOrNull().equals(safe, ignoreCase = true)) {
                    traceSteps.add(safe)
                }
            }
        }
    }

    private fun flushLearnedPlaybook() {
        if (!learningEnabled) return
        val snapshot: Pair<String, List<String>>? = synchronized(traceLock) {
            if (traceAppPackage.isEmpty() || traceSteps.size < 2) {
                traceSteps.clear()
                traceAppPackage = ""
                null
            } else {
                val pair = traceAppPackage to traceSteps.toList()
                traceSteps.clear()
                traceAppPackage = ""
                pair
            }
        }
        if (snapshot != null) {
            try {
                memoryStore.recordPlaybook(snapshot.first, snapshot.second)
            } catch (_: Exception) {
            }
        }
    }

    private fun settleThenReply(call: LiveFunctionCall, status: String, message: String) {
        val fastVisualActive = gameModeEnabled || lastScreenWasSparseCanvas
        val isScrollOrSwipe = call.name == "scroll" || call.name == "swipe"
        val settleMs = when {
            call.name == "open_app" -> 700L
            fastVisualActive && isScrollOrSwipe -> 240L
            fastVisualActive -> 180L
            isScrollOrSwipe -> 500L
            else -> 350L
        }
        try {
            Thread.sleep(settleMs)
        } catch (_: InterruptedException) {
        }
        val geomNow = screenCapture.currentGeometry()
        val hideHud = !fastVisualActive && geomNow.width <= geomNow.height
        val after = captureAndSendScreen(
            forceSend = true,
            hideHud = hideHud,
            sendContextText = false,
            enqueueOnControlChannel = true,
        )
        val uiTree = if (after != null && after.useVisualGrid) {
            "[VISUAL_GRID_ACTIVE Display=${after.displayLabel}]\n${after.treeText}"
        } else {
            after?.treeText.orEmpty()
        }
        sendToolResult(
            call = call,
            status = status,
            message = message,
            activePackage = after?.activePackage.orEmpty(),
            display = after?.displayLabel.orEmpty(),
            uiTree = uiTree,
        )
    }

    private fun sendToolResult(
        call: LiveFunctionCall,
        status: String,
        message: String,
        activePackage: String = "",
        display: String = "",
        uiTree: String = "",
    ) {
        if (!stopped.get() && webSocket?.isOpen() == true) {
            enqueueControl(
                GeminiLiveProtocol.buildToolResponseMessage(
                    callId = call.id,
                    name = call.name,
                    status = status,
                    message = message,
                    activePackage = activePackage,
                    display = display,
                    uiTree = uiTree,
                ),
            )
        }
    }

    private fun updateHudPassive(text: String) {
        mainHandler.post {
            if (!stopped.get() && isStillCurrent() && pendingConfirm.get() == null) {
                hud.updateStatus(
                    status = text,
                    showResume = false,
                    showMic = true,
                    micListening = !audioEngine.isMuted(),
                )
            }
        }
    }

    companion object {
        private const val SCREEN_POLL_INTERVAL_MS = 1_500L
        private const val GAME_POLL_INTERVAL_MS = 1_000L
        private const val DARK_LOADING_RETRY_MS = 1_200L
        private const val PROTECTED_RETRY_BACKOFF_MS = 6_000L
        private const val CONFIRM_TIMEOUT_MS = 30_000L
    }
}
