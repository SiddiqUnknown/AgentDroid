package dev.agentdroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class GeminiLiveProtocolTest {

    @Test
    fun resolveLiveModelDefaultsToGeminiLive1AndHonorsGemini4Live() {
        assertEquals("gemini-live-1", GeminiLiveProtocol.resolveLiveModel(""))
        assertEquals("gemini-live-1", GeminiLiveProtocol.resolveLiveModel("gemini-3.8-flash"))
        assertEquals("gemini-live-1", GeminiLiveProtocol.resolveLiveModel("gemini-3.1-flash-lite"))
        assertEquals("gemini-4-live", GeminiLiveProtocol.resolveLiveModel("gemini-4-live"))
        assertEquals("gemini-live-1", GeminiLiveProtocol.resolveLiveModel("gemini-live-1"))
    }

    @Test
    fun setupPayloadDefaultsToMinimalInstantResponseAndIncludesGameTrainingRules() {
        val raw = GeminiLiveProtocol.buildSetupMessage()
        val root = JSONObject(raw)
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))

        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Fola",
            genCfg.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName"),
        )
        assertFalse(genCfg.has("thinkingConfig"))

        val decls = setup.getJSONArray("tools")
            .getJSONObject(0)
            .getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map {
            val d = decls.getJSONObject(it)
            assertFalse(d.has("behavior"))
            d.getString("name")
        }.toSet()
        assertEquals(
            setOf(
                "tap", "tap_node", "long_press", "swipe", "scroll", "type_text",
                "global_action", "open_app", "wait",
                "save_memory", "delete_memory", "list_installed_apps",
            ),
            names,
        )
        val sysText = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(sysText.contains("com.android.settings"))
        assertTrue(sysText.contains("open_app"))
        assertTrue(sysText.contains("JANGAN PERNAH menolak"))
        assertTrue(sysText.contains("save_memory"))
        assertTrue(sysText.contains("VISUAL_GRID_ACTIVE"))
        assertTrue(sysText.contains("Clash of Clans"))
        assertTrue(sysText.contains("Training game interaktif"))
        assertTrue(sysText.contains("jari menyapu ke atas"))
        assertTrue(sysText.contains("jari menyapu ke kiri"))
        val scrollDecl = (0 until decls.length()).map { decls.getJSONObject(it) }.first { it.getString("name") == "scroll" }
        assertTrue(scrollDecl.getString("description").contains("finger swipes up"))
        val swipeDecl = (0 until decls.length()).map { decls.getJSONObject(it) }.first { it.getString("name") == "swipe" }
        assertTrue(swipeDecl.getString("description").contains("custom drags"))
    }

    @Test
    fun setupPayloadLowThinkingUsesUppercaseAndAll12NonBlockingTools() {
        val raw = GeminiLiveProtocol.buildSetupMessage(thinkingLevel = KeyStoreVault.THINKING_LOW)
        val setup = JSONObject(raw).getJSONObject("setup")
        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("LOW", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(12, decls.length())
        for (i in 0 until decls.length()) {
            assertEquals("NON_BLOCKING", decls.getJSONObject(i).getString("behavior"))
        }
    }

    @Test
    fun buildToolResponseMessageCapsUiTreeAt4000Chars() {
        val hugeTree = "x".repeat(9_000)
        val msg = GeminiLiveProtocol.buildToolResponseMessage(
            callId = "c99",
            name = "tap",
            status = "ok",
            message = "Tapped",
            activePackage = "com.supercell.clashofclans",
            display = "2460x1080",
            uiTree = hugeTree,
        )
        val resp = JSONObject(msg)
            .getJSONObject("toolResponse")
            .getJSONArray("functionResponses")
            .getJSONObject(0)
            .getJSONObject("response")
        assertEquals(4_000, resp.getString("ui_tree").length)
    }

    @Test
    fun setupPayloadMinimalOmitsThinkingConfigAndBehavior() {
        val raw = GeminiLiveProtocol.buildSetupMessage(thinkingLevel = KeyStoreVault.THINKING_MINIMAL)
        val setup = JSONObject(raw).getJSONObject("setup")
        val genCfg = setup.getJSONObject("generationConfig")
        assertFalse(genCfg.has("thinkingConfig"))
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        for (i in 0 until decls.length()) {
            assertFalse(decls.getJSONObject(i).has("behavior"))
        }
    }

    @Test
    fun setupPayloadMediumInjectsMemoryAppsAndGameMode() {
        val raw = GeminiLiveProtocol.buildSetupMessage(
            thinkingLevel = "medium",
            memoryPrompt = "[MEMORI & KEBIASAAN PENGGUNA]\n- Putar musik pakai YouTube Music",
            installedAppsHint = "YouTube Music (com.google.android.apps.youtube.music)",
            gameModeEnabled = true,
        )
        val setup = JSONObject(raw).getJSONObject("setup")
        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("MEDIUM", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        val sysText = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(sysText.contains("YouTube Music"))
        assertTrue(sysText.contains("[APLIKASI TERPASANG DI HP INI]"))
        assertTrue(sysText.contains("[MODE GAME AKTIF]"))
    }

    @Test
    fun parseServerMessagesHandlesSetupAudioInterruptedStatusAndToolCalls() {
        val ev1 = GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        assertEquals(1, ev1.size)
        assertTrue(ev1[0] is LiveServerEvent.SetupComplete)

        val ev2 = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"interrupted":true,"turnComplete":true,"interactionStatus":"IDLE","modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAA"}}]},"outputTranscription":{"text":"Halo"}}}""",
        )
        assertTrue(ev2.any { it is LiveServerEvent.Interrupted })
        assertTrue(ev2.any { it is LiveServerEvent.TurnComplete })
        val status = ev2.filterIsInstance<LiveServerEvent.InteractionStatus>().single()
        assertEquals("IDLE", status.status)
        val chunk = ev2.filterIsInstance<LiveServerEvent.AudioChunk>().single()
        assertEquals("AAAA", chunk.base64Pcm24k)

        val evStatus = GeminiLiveProtocol.parseServerMessage(
            """{"serverContent":{"interactionStatus":"IN_PROGRESS"}}""",
        )
        assertEquals("IN_PROGRESS", evStatus.filterIsInstance<LiveServerEvent.InteractionStatus>().single().status)

        val ev3 = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"open_app","args":{"package_name":"com.whatsapp"}}]}}""",
        )
        val tc = ev3.filterIsInstance<LiveServerEvent.ToolCalls>().single()
        assertEquals(1, tc.calls.size)
        assertEquals("c1", tc.calls[0].id)
        assertEquals("open_app", tc.calls[0].name)
        assertTrue(tc.calls[0].argsJson.contains("com.whatsapp"))
    }

    @Test
    fun rawWebSocketClientEnforcesHostGuard() {
        val bad = RawWebSocketClient(
            host = "evil.example.com",
            port = 443,
            path = GeminiLiveProtocol.WS_PATH,
            useTls = true,
            headers = mapOf("x-goog-api-key" to "FAKE"),
            allowLocalTestHost = false,
            onTextMessage = {},
            onClosed = { _, _ -> },
            onError = {},
        )
        try {
            bad.connect()
            fail("Expected SecurityException for non-official host")
        } catch (_: SecurityException) {
            // Expected fail-closed guard.
        }
    }

    @Test
    fun rawWebSocketClientRoundTripsTextBinaryPingAndCloseOnLoopbackServer() {
        val server = ServerSocket(0)
        val port = server.localPort
        val receivedFromClient = AtomicReference<String>("")
        val sawPong = CountDownLatch(1)
        val sawText = CountDownLatch(1)
        val sawBinary = CountDownLatch(1)
        val sawClose = CountDownLatch(1)
        val seenHeader = AtomicReference<String>("")

        val srvThread = Thread {
            server.accept().use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                var wsKey = ""
                while (true) {
                    val line = readLine(input)
                    if (line.isEmpty()) break
                    if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                        wsKey = line.substringAfter(':').trim()
                    }
                    if (line.startsWith("x-goog-api-key:", ignoreCase = true)) {
                        seenHeader.set(line.substringAfter(':').trim())
                    }
                }
                val accept = RawWebSocketClient.computeAcceptKey(wsKey)
                val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                out.write(resp.toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()

                // Read masked client text frame.
                val clientMsg = readClientFrame(input)
                receivedFromClient.set(String(clientMsg.second, StandardCharsets.UTF_8))

                // Send server PING (0x9).
                writeServerFrame(out, 0x9, "hi".toByteArray(StandardCharsets.UTF_8))
                val pong = readClientFrame(input)
                if (pong.first == 0xA && String(pong.second, StandardCharsets.UTF_8) == "hi") {
                    sawPong.countDown()
                }

                // Send server TEXT (0x1) and BINARY (0x2) frames.
                writeServerFrame(out, 0x1, """{"setupComplete":{}}""".toByteArray(StandardCharsets.UTF_8))
                writeServerFrame(out, 0x2, """{"serverContent":{"turnComplete":true}}""".toByteArray(StandardCharsets.UTF_8))

                // Send server CLOSE (0x8) with code 1000.
                writeServerFrame(out, 0x8, byteArrayOf(0x03, 0xE8.toByte()))
            }
        }.apply {
            isDaemon = true
            start()
        }

        val client = RawWebSocketClient(
            host = "127.0.0.1",
            port = port,
            path = "/ws/test",
            useTls = false,
            headers = mapOf("x-goog-api-key" to "TEST_KEY_123"),
            allowLocalTestHost = true,
            onTextMessage = { msg ->
                if (msg.contains("setupComplete")) sawText.countDown()
                if (msg.contains("turnComplete")) sawBinary.countDown()
            },
            onClosed = { code, _ ->
                if (code == 1000) sawClose.countDown()
            },
            onError = { fail("Unexpected WS error: $it") },
        )

        client.connect()
        assertTrue(client.sendText("""{"ping":1}"""))
        assertTrue(sawPong.await(5, TimeUnit.SECONDS))
        assertTrue(sawText.await(5, TimeUnit.SECONDS))
        assertTrue(sawBinary.await(5, TimeUnit.SECONDS))
        assertTrue(sawClose.await(5, TimeUnit.SECONDS))
        assertEquals("TEST_KEY_123", seenHeader.get())
        assertEquals("""{"ping":1}""", receivedFromClient.get())
        srvThread.join(3_000)
        server.close()
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) break
            if (c == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun readClientFrame(input: InputStream): Pair<Int, ByteArray> {
        val b0 = input.read()
        val b1 = input.read()
        val opcode = b0 and 0x0F
        val len = b1 and 0x7F
        val mask = ByteArray(4) { input.read().toByte() }
        val data = ByteArray(len) { i -> (input.read() xor (mask[i and 3].toInt() and 0xFF)).toByte() }
        return opcode to data
    }

    private fun writeServerFrame(out: java.io.OutputStream, opcode: Int, payload: ByteArray) {
        out.write(0x80 or opcode)
        out.write(payload.size)
        out.write(payload)
        out.flush()
    }
}
