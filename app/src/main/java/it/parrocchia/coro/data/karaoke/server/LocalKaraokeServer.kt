package it.parrocchia.coro.data.karaoke.server

import android.content.Context
import it.parrocchia.coro.domain.karaoke.KaraokeProtocolCodec
import it.parrocchia.coro.domain.karaoke.KaraokeTransport
import it.parrocchia.coro.domain.karaoke.KaraokeTransportCallbacks
import it.parrocchia.coro.domain.karaoke.ServerPongMessage
import it.parrocchia.coro.domain.karaoke.ServerWelcomeMessage
import it.parrocchia.coro.domain.karaoke.SessionStateMessage
import it.parrocchia.coro.domain.karaoke.SyncTickMessage
import it.parrocchia.coro.domain.karaoke.TYPE_HELLO
import it.parrocchia.coro.domain.karaoke.TYPE_PING
import it.parrocchia.coro.domain.karaoke.TrackDataMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Server HTTP + WebSocket (RFC 6455) leggero in puro Kotlin su [ServerSocket]:
 * - zero dipendenze esterne, avvio/arresto istantanei, APK più leggero;
 * - serve la PWA offline da `assets/karaoke_web/` e gestisce lo stream JSON v1 su `/ws`.
 */
class LocalKaraokeServer(
    private val context: Context? = null,
    private val host: String = "0.0.0.0",
    private val assetProvider: (String) -> ByteArray? = { path ->
        runCatching { context?.assets?.open("karaoke_web/$path")?.use { it.readBytes() } }.getOrNull()
    }
) : KaraokeTransport {

    private var serverSocket: ServerSocket? = null
    private var serverScope: CoroutineScope? = null
    private var callbacks: KaraokeTransportCallbacks? = null
    private val sessions = ConcurrentHashMap<String, WsClientConnection>()

    @Volatile
    private var sessionToken: String = ""

    @Volatile
    private var lastSessionState: SessionStateMessage? = null

    @Volatile
    private var lastTrackData: TrackDataMessage? = null

    @Volatile
    private var lastSyncTick: SyncTickMessage? = null

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _activeClientIds = MutableStateFlow<Set<String>>(emptySet())
    override val activeClientIds: StateFlow<Set<String>> = _activeClientIds.asStateFlow()

    override fun setCallbacks(callbacks: KaraokeTransportCallbacks?) {
        this.callbacks = callbacks
    }

    override suspend fun start(port: Int, sessionToken: String): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                stopInternal()
                this@LocalKaraokeServer.sessionToken = sessionToken.trim().uppercase()

                val sock = bindServerSocket(port)
                val boundPort = sock.localPort
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                serverSocket = sock
                serverScope = scope
                _isRunning.value = true

                scope.launch {
                    while (isActive && !sock.isClosed) {
                        val clientSocket = runCatching { sock.accept() }.getOrNull() ?: break
                        scope.launch {
                            handleIncomingSocket(clientSocket)
                        }
                    }
                }
                boundPort
            }.onFailure {
                _isRunning.value = false
            }
        }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        stopInternal()
    }

    private fun stopInternal() {
        val currentSocket = serverSocket
        val currentScope = serverScope
        serverSocket = null
        serverScope = null

        val snapshot = sessions.values.toList()
        sessions.clear()
        _activeClientIds.value = emptySet()
        for (conn in snapshot) {
            runCatching { conn.closeWithReason(1001, "Server fermato") }
        }
        runCatching { currentSocket?.close() }
        currentScope?.cancel()
        _isRunning.value = false
    }

    override suspend fun updateSessionToken(sessionToken: String) {
        this.sessionToken = sessionToken.trim().uppercase()
    }

    override suspend fun broadcastSessionState(message: SessionStateMessage) {
        lastSessionState = message
        broadcastJson(KaraokeProtocolCodec.encodeSessionState(message))
    }

    override suspend fun broadcastTrackData(message: TrackDataMessage) {
        lastTrackData = message
        broadcastJson(KaraokeProtocolCodec.encodeTrackData(message))
    }

    override suspend fun broadcastSyncTick(message: SyncTickMessage) {
        lastSyncTick = message
        broadcastJson(KaraokeProtocolCodec.encodeSyncTick(message))
    }

    override suspend fun disconnectClient(clientId: String, reason: String) =
        withContext(Dispatchers.IO) {
            val conn = sessions.remove(clientId) ?: return@withContext
            publishActiveClients()
            runCatching {
                conn.sendText(
                    KaraokeProtocolCodec.encodeWelcome(
                        ServerWelcomeMessage(accepted = false, reason = reason)
                    )
                )
                conn.closeWithReason(1008, reason)
            }
            Unit
        }

    private suspend fun handleIncomingSocket(socket: Socket) {
        var keepOpenForWs = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HTTP_HEADER_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val request = readHttpRequest(input) ?: return
            val path = request.path.substringBefore('?')
            val upgrade = request.headers["upgrade"]?.lowercase()
            val wsKey = request.headers["sec-websocket-key"]

            if (path == "/ws" && upgrade == "websocket" && !wsKey.isNullOrBlank()) {
                val accept = computeWebSocketAccept(wsKey.trim())
                val response = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: $accept\r\n\r\n")
                }
                output.write(response.toByteArray(Charsets.US_ASCII))
                output.flush()
                socket.soTimeout = 0 // Connessioni WS idle aperte durante la Messa
                keepOpenForWs = true
                handleWebSocketClient(WsClientConnection(socket, input, output))
            } else {
                serveHttpRoute(output, path)
            }
        } catch (_: Exception) {
            // Chiusura o richiesta malformata dal client
        } finally {
            if (!keepOpenForWs) {
                runCatching { socket.close() }
            }
        }
    }

    private fun serveHttpRoute(output: OutputStream, path: String) {
        when (path) {
            "/api/health" -> writeHttpResponse(
                output = output,
                status = "200 OK",
                contentType = "application/json; charset=utf-8",
                body = """{"status":"ok","v":1}""".toByteArray(Charsets.UTF_8)
            )
            "/" -> serveAsset(output, "index.html", "text/html; charset=utf-8")
            "/app.js" -> serveAsset(output, "app.js", "application/javascript; charset=utf-8")
            "/styles.css" -> serveAsset(output, "styles.css", "text/css; charset=utf-8")
            "/manifest.json" -> serveAsset(output, "manifest.json", "application/manifest+json; charset=utf-8")
            "/icon.svg" -> serveAsset(output, "icon.svg", "image/svg+xml")
            else -> writeHttpResponse(
                output = output,
                status = "404 Not Found",
                contentType = "text/plain; charset=utf-8",
                body = "Not Found".toByteArray(Charsets.UTF_8)
            )
        }
    }

    private fun serveAsset(output: OutputStream, assetName: String, contentType: String) {
        val bytes = assetProvider(assetName)
        if (bytes != null) {
            writeHttpResponse(output, "200 OK", contentType, bytes)
        } else {
            writeHttpResponse(
                output = output,
                status = "404 Not Found",
                contentType = "text/plain; charset=utf-8",
                body = "Asset non trovato: $assetName".toByteArray(Charsets.UTF_8)
            )
        }
    }

    private fun writeHttpResponse(
        output: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray
    ) {
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private suspend fun handleWebSocketClient(conn: WsClientConnection) {
        var authenticatedClientId: String? = null
        try {
            while (!conn.isClosed) {
                val frame = conn.readFrame() ?: break
                when (frame.opcode) {
                    OPCODE_CLOSE -> break
                    OPCODE_PING -> conn.sendFrame(OPCODE_PONG, frame.payload)
                    OPCODE_PONG -> Unit
                    OPCODE_TEXT -> {
                        val text = String(frame.payload, Charsets.UTF_8)
                        val msgType = KaraokeProtocolCodec.extractMessageType(text)

                        if (authenticatedClientId == null) {
                            if (msgType != TYPE_HELLO) {
                                conn.sendText(
                                    KaraokeProtocolCodec.encodeWelcome(
                                        ServerWelcomeMessage(accepted = false, reason = "Handshake richiesto.")
                                    )
                                )
                                conn.closeWithReason(1002, "Expected HELLO")
                                return
                            }
                            val hello = KaraokeProtocolCodec.decodeHello(text)
                            if (hello == null || hello.clientId.isBlank()) {
                                conn.sendText(
                                    KaraokeProtocolCodec.encodeWelcome(
                                        ServerWelcomeMessage(accepted = false, reason = "Messaggio HELLO non valido.")
                                    )
                                )
                                conn.closeWithReason(1002, "Invalid HELLO")
                                return
                            }
                            val authResult = callbacks?.onClientAuthenticate(hello, sessionToken)
                            if (authResult != null && !authResult.accepted) {
                                conn.sendText(
                                    KaraokeProtocolCodec.encodeWelcome(
                                        ServerWelcomeMessage(
                                            accepted = false,
                                            reason = authResult.reason ?: "Accesso non autorizzato."
                                        )
                                    )
                                )
                                conn.closeWithReason(1008, "Unauthorized")
                                return
                            }

                            authenticatedClientId = hello.clientId
                            val previous = sessions.put(hello.clientId, conn)
                            if (previous != null && previous !== conn) {
                                runCatching { previous.closeWithReason(1000, "Replaced") }
                            }
                            publishActiveClients()

                            conn.sendText(
                                KaraokeProtocolCodec.encodeWelcome(
                                    ServerWelcomeMessage(accepted = true, role = hello.role)
                                )
                            )
                            lastSessionState?.let { conn.sendText(KaraokeProtocolCodec.encodeSessionState(it)) }
                            lastTrackData?.let { conn.sendText(KaraokeProtocolCodec.encodeTrackData(it)) }
                            lastSyncTick?.let { conn.sendText(KaraokeProtocolCodec.encodeSyncTick(it)) }
                        } else if (msgType == TYPE_PING) {
                            val ping = KaraokeProtocolCodec.decodePing(text)
                            if (ping != null) {
                                conn.sendText(
                                    KaraokeProtocolCodec.encodePong(
                                        ServerPongMessage(clientEpochMs = ping.clientEpochMs)
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Disconnessione client improvvisa
        } finally {
            runCatching { conn.closeSocket() }
            val id = authenticatedClientId
            if (id != null && sessions[id] === conn) {
                sessions.remove(id)
                publishActiveClients()
                callbacks?.onClientDisconnected(id)
            }
        }
    }

    private suspend fun broadcastJson(payload: String) = withContext(Dispatchers.IO) {
        if (sessions.isEmpty()) return@withContext
        val deadClients = mutableListOf<String>()
        for ((id, conn) in sessions) {
            val ok = runCatching { conn.sendText(payload) }.isSuccess
            if (!ok) {
                deadClients += id
                runCatching { conn.closeSocket() }
            }
        }
        if (deadClients.isNotEmpty()) {
            for (id in deadClients) {
                sessions.remove(id)
            }
            publishActiveClients()
        }
    }

    private fun publishActiveClients() {
        _activeClientIds.value = sessions.keys.toSet()
    }

    private data class HttpRequest(val path: String, val headers: Map<String, String>)
    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private class WsClientConnection(
        private val socket: Socket,
        private val input: InputStream,
        private val output: OutputStream
    ) {
        private val writeLock = Any()

        val isClosed: Boolean
            get() = socket.isClosed

        fun sendText(text: String) {
            sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
        }

        fun sendFrame(opcode: Int, payload: ByteArray) {
            synchronized(writeLock) {
                output.write(0x80 or (opcode and 0x0F))
                val len = payload.size
                when {
                    len < 126 -> output.write(len)
                    len <= 65535 -> {
                        output.write(126)
                        output.write((len shr 8) and 0xFF)
                        output.write(len and 0xFF)
                    }
                    else -> {
                        output.write(127)
                        val longLen = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            output.write(((longLen ushr shift) and 0xFFL).toInt())
                        }
                    }
                }
                if (payload.isNotEmpty()) {
                    output.write(payload)
                }
                output.flush()
            }
        }

        fun readFrame(): WsFrame? {
            val b0 = input.read()
            if (b0 < 0) return null
            val opcode = b0 and 0x0F
            val b1 = input.read()
            if (b1 < 0) return null
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                length = ((hi shl 8) or lo).toLong()
            } else if (length == 127L) {
                length = 0L
                repeat(8) {
                    val b = input.read()
                    if (b < 0) return null
                    length = (length shl 8) or b.toLong()
                }
            }
            if (length < 0L || length > MAX_WS_PAYLOAD_BYTES) return null

            val maskKey = if (masked) {
                val m = ByteArray(4)
                if (!readFully(input, m)) return null
                m
            } else {
                null
            }
            val payload = ByteArray(length.toInt())
            if (payload.isNotEmpty() && !readFully(input, payload)) return null
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }
            return WsFrame(opcode, payload)
        }

        fun closeWithReason(code: Int, reason: String) {
            runCatching {
                val reasonBytes = reason.toByteArray(Charsets.UTF_8)
                val payload = ByteArray(2 + reasonBytes.size)
                payload[0] = ((code shr 8) and 0xFF).toByte()
                payload[1] = (code and 0xFF).toByte()
                System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
                sendFrame(OPCODE_CLOSE, payload)
            }
            closeSocket()
        }

        fun closeSocket() {
            runCatching { socket.close() }
        }

        private fun readFully(stream: InputStream, buffer: ByteArray): Boolean {
            var offset = 0
            while (offset < buffer.size) {
                val n = stream.read(buffer, offset, buffer.size - offset)
                if (n < 0) return false
                offset += n
            }
            return true
        }
    }

    private fun bindServerSocket(preferredPort: Int): ServerSocket {
        if (preferredPort <= 0) {
            return openBoundSocket(0)
        }
        for (candidate in preferredPort..(preferredPort + PORT_FALLBACK_RANGE)) {
            if (candidate > 65535) break
            try {
                return openBoundSocket(candidate)
            } catch (_: BindException) {
                // Porta già in uso: prova la successiva
            }
        }
        return openBoundSocket(0)
    }

    private fun openBoundSocket(port: Int): ServerSocket =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(host, port), 50)
        }

    companion object {
        private const val PORT_FALLBACK_RANGE = 15
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HTTP_HEADER_TIMEOUT_MS = 5_000
        private const val MAX_WS_PAYLOAD_BYTES = 128 * 1024L
        private const val MAX_HTTP_HEADER_BYTES = 16 * 1024
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA

        private fun computeWebSocketAccept(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        private fun readHttpRequest(input: InputStream): HttpRequest? {
            val buffer = ByteArrayOutputStream()
            var matched = 0
            while (matched < 4 && buffer.size() < MAX_HTTP_HEADER_BYTES) {
                val b = input.read()
                if (b < 0) return null
                buffer.write(b)
                matched = when {
                    (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                    (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
            }
            if (matched < 4) return null

            val headerText = buffer.toString(Charsets.US_ASCII.name())
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return null

            val requestParts = lines.first().split(' ')
            if (requestParts.size < 2) return null
            val path = requestParts[1]

            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val colon = lines[i].indexOf(':')
                if (colon > 0) {
                    val name = lines[i].substring(0, colon).trim().lowercase()
                    val value = lines[i].substring(colon + 1).trim()
                    headers[name] = value
                }
            }
            return HttpRequest(path = path, headers = headers)
        }
    }
}
