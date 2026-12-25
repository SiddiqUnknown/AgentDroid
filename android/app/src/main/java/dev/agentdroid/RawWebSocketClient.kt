package dev.agentdroid

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal pure-JDK RFC 6455 WebSocket client (zero third-party dependencies).
 *
 * Security invariants:
 * - When `allowLocalTestHost == false`, strictly enforces `wss://` to `generativelanguage.googleapis.com`.
 * - Sends `x-goog-api-key` strictly in the HTTP Upgrade header (never in the URL, never logged).
 * - Hard-caps incoming frame and fragmented message payloads at 8 MiB.
 */
class RawWebSocketClient(
    private val host: String,
    private val port: Int,
    private val path: String,
    private val useTls: Boolean,
    private val headers: Map<String, String>,
    private val allowLocalTestHost: Boolean = false,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 0,
    private val onTextMessage: (String) -> Unit,
    private val onClosed: (code: Int, reason: String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val rng = SecureRandom()

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var outputStream: OutputStream? = null

    @Volatile
    private var readerThread: Thread? = null

    fun isOpen(): Boolean = !closed.get() && socket != null && socket?.isClosed == false

    fun connect() {
        validateTarget()
        val rawSocket = Socket()
        rawSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        rawSocket.tcpNoDelay = true
        if (readTimeoutMs > 0) {
            rawSocket.soTimeout = readTimeoutMs
        }

        val activeSocket: Socket = if (useTls) {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            ssl.soTimeout = readTimeoutMs
            ssl.startHandshake()
            ssl
        } else {
            rawSocket
        }

        try {
            val input = BufferedInputStream(activeSocket.getInputStream())
            val output = activeSocket.getOutputStream()
            performUpgradeHandshake(input, output)
            socket = activeSocket
            outputStream = output

            val thread = Thread(
                { readLoop(input) },
                "AgentDroid-WS-Read",
            ).apply {
                isDaemon = true
                start()
            }
            readerThread = thread
        } catch (e: Exception) {
            try {
                activeSocket.close()
            } catch (_: Exception) {
            }
            closed.set(true)
            throw e
        }
    }

    fun sendText(text: String): Boolean {
        if (closed.get()) return false
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        return sendFrame(OPCODE_TEXT, payload)
    }

    fun close(code: Int = 1000, reason: String = "") {
        if (!closed.compareAndSet(false, true)) return
        try {
            val reasonBytes = reason.take(64).toByteArray(StandardCharsets.UTF_8)
            val body = ByteArray(2 + reasonBytes.size)
            body[0] = ((code ushr 8) and 0xFF).toByte()
            body[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, body, 2, reasonBytes.size)
            sendRawFrame(OPCODE_CLOSE, body)
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        outputStream = null
    }

    private fun validateTarget() {
        val cleanHost = host.trim().lowercase(Locale.ROOT)
        if (cleanHost.isEmpty()) {
            throw IllegalArgumentException("WebSocket host must not be empty")
        }
        if (path.contains("?") && path.lowercase(Locale.ROOT).contains("key=")) {
            throw IllegalArgumentException("Refusing API key in WebSocket URL query string")
        }
        if (allowLocalTestHost) {
            val isLoopback = cleanHost == "127.0.0.1" || cleanHost == "localhost"
            if (!isLoopback && !(useTls && cleanHost == OFFICIAL_GEMINI_HOST)) {
                throw SecurityException("Local test WebSocket only permits loopback or official host")
            }
        } else if (!useTls || cleanHost != OFFICIAL_GEMINI_HOST) {
            throw SecurityException("Refusing WebSocket connection outside wss://$OFFICIAL_GEMINI_HOST")
        }
    }

    private fun performUpgradeHandshake(input: InputStream, output: OutputStream) {
        val nonce = ByteArray(16)
        rng.nextBytes(nonce)
        val wsKey = Base64.getEncoder().encodeToString(nonce)
        val expectedAccept = computeAcceptKey(wsKey)

        val hostHeader = if ((useTls && port == 443) || (!useTls && port == 80)) host else "$host:$port"
        val sb = StringBuilder(512)
        sb.append("GET ").append(path).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(hostHeader).append("\r\n")
        sb.append("Upgrade: websocket\r\n")
        sb.append("Connection: Upgrade\r\n")
        sb.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
        sb.append("Sec-WebSocket-Version: 13\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")

        output.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()

        val statusLine = readAsciiLine(input)
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        var acceptHeader: String? = null
        var upgradeOk = false
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(input)
            if (line.isEmpty()) break
            headerCount += 1
            if (headerCount > 128) throw IOException("Too many WebSocket handshake headers")
            val sep = line.indexOf(':')
            if (sep <= 0) continue
            val name = line.substring(0, sep).trim().lowercase(Locale.ROOT)
            val value = line.substring(sep + 1).trim()
            when (name) {
                "sec-websocket-accept" -> acceptHeader = value
                "upgrade" -> upgradeOk = value.equals("websocket", ignoreCase = true)
            }
        }

        if (statusCode != 101) {
            throw IOException("WebSocket upgrade rejected (HTTP $statusCode)")
        }
        if (!upgradeOk || acceptHeader != expectedAccept) {
            throw IOException("Invalid WebSocket upgrade response headers")
        }
    }

    private fun readLoop(input: InputStream) {
        var fragOpcode = -1
        var fragBuffer: ByteArrayOutputStream? = null
        try {
            while (!closed.get()) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break

                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()

                when (len) {
                    126L -> {
                        val h = readUnsignedByte(input)
                        val l = readUnsignedByte(input)
                        len = ((h shl 8) or l).toLong()
                    }
                    127L -> {
                        var ext = 0L
                        repeat(8) {
                            ext = (ext shl 8) or readUnsignedByte(input).toLong()
                        }
                        len = ext
                    }
                }
                if (len < 0L || len > MAX_FRAME_BYTES.toLong()) {
                    throw IOException("WebSocket frame exceeded safety limit ($len bytes)")
                }

                val maskKey = if (masked) readFully(input, 4) else null
                val payload = readFully(input, len.toInt())
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }

                when (opcode) {
                    OPCODE_PING -> sendFrame(OPCODE_PONG, payload)
                    OPCODE_PONG -> Unit
                    OPCODE_CLOSE -> {
                        val code = if (payload.size >= 2) {
                            ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                        } else {
                            1000
                        }
                        val reason = if (payload.size > 2) {
                            String(payload, 2, payload.size - 2, StandardCharsets.UTF_8).take(120)
                        } else {
                            ""
                        }
                        if (closed.compareAndSet(false, true)) {
                            try {
                                socket?.close()
                            } catch (_: Exception) {
                            }
                            onClosed(code, reason)
                        }
                        return
                    }
                    OPCODE_TEXT, OPCODE_BINARY -> {
                        if (fin) {
                            val text = String(payload, StandardCharsets.UTF_8)
                            onTextMessage(text)
                        } else {
                            fragOpcode = opcode
                            fragBuffer = ByteArrayOutputStream(payload.size).apply {
                                write(payload)
                            }
                        }
                    }
                    OPCODE_CONT -> {
                        val buf = fragBuffer ?: continue
                        if (buf.size() + payload.size > MAX_FRAME_BYTES) {
                            throw IOException("Fragmented WebSocket message exceeded safety limit")
                        }
                        buf.write(payload)
                        if (fin) {
                            val full = buf.toByteArray()
                            fragBuffer = null
                            if (fragOpcode == OPCODE_TEXT || fragOpcode == OPCODE_BINARY) {
                                onTextMessage(String(full, StandardCharsets.UTF_8))
                            }
                            fragOpcode = -1
                        }
                    }
                }
            }
            if (closed.compareAndSet(false, true)) {
                onClosed(1006, "Connection closed")
            }
        } catch (e: Exception) {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                onError(e.message?.take(120) ?: "WebSocket read failed")
            }
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        if (closed.get()) return false
        return try {
            sendRawFrame(opcode, payload)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sendRawFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            val out = outputStream ?: throw IOException("WebSocket output closed")
            val mask = ByteArray(4)
            rng.nextBytes(mask)

            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len <= 125 -> header.write(0x80 or len)
                len <= 65_535 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((l ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            header.write(mask)
            val maskedPayload = ByteArray(len)
            for (i in 0 until len) {
                maskedPayload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            out.write(header.toByteArray())
            out.write(maskedPayload)
            out.flush()
        }
    }

    private fun readAsciiLine(input: InputStream): String {
        val sb = StringBuilder(128)
        while (sb.length < 4096) {
            val c = input.read()
            if (c < 0) throw EOFException("Unexpected EOF during WebSocket handshake")
            if (c == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(c.toChar())
        }
        throw IOException("WebSocket handshake line too long")
    }

    private fun readUnsignedByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF reading WebSocket frame")
        return b and 0xFF
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read < 0) throw EOFException("Unexpected EOF reading WebSocket payload")
            offset += read
        }
        return buf
    }

    companion object {
        const val OFFICIAL_GEMINI_HOST = "generativelanguage.googleapis.com"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_FRAME_BYTES = 8 * 1024 * 1024

        private const val OPCODE_CONT = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA

        fun computeAcceptKey(wsKey: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((wsKey + WS_GUID).toByteArray(StandardCharsets.ISO_8859_1))
            return Base64.getEncoder().encodeToString(digest)
        }
    }
}
