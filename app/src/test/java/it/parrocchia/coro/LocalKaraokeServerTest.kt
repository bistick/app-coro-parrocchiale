package it.parrocchia.coro

import it.parrocchia.coro.data.karaoke.server.LocalKaraokeServer
import it.parrocchia.coro.domain.karaoke.ClientHelloMessage
import it.parrocchia.coro.domain.karaoke.ClientPingMessage
import it.parrocchia.coro.domain.karaoke.KaraokeClientAuthResult
import it.parrocchia.coro.domain.karaoke.KaraokeProtocolCodec
import it.parrocchia.coro.domain.karaoke.KaraokeTransportCallbacks
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.SessionStateMessage
import it.parrocchia.coro.domain.karaoke.SyncTickMessage
import it.parrocchia.coro.domain.karaoke.TrackDataMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64

class LocalKaraokeServerTest {

    private class MinimalWsClient(host: String, port: Int, path: String) : AutoCloseable {
        private val socket = Socket(host, port).apply { soTimeout = 4_000 }
        private val input: InputStream = BufferedInputStream(socket.getInputStream())
        private val output: OutputStream = socket.getOutputStream()

        init {
            val key = Base64.getEncoder().encodeToString("coro-test-key-16".toByteArray(Charsets.US_ASCII))
            val handshake = buildString {
                append("GET $path HTTP/1.1\r\n")
                append("Host: $host:$port\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $key\r\n")
                append("Sec-WebSocket-Version: 13\r\n\r\n")
            }
            output.write(handshake.toByteArray(Charsets.US_ASCII))
            output.flush()
            val headerBytes = ByteArrayOutputStream()
            var prev = 0
            var matched = 0
            while (matched < 4) {
                val b = input.read()
                if (b < 0) error("WebSocket handshake closed unexpectedly")
                headerBytes.write(b)
                matched = when {
                    (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                    (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                prev = b
            }
            val responseHeader = headerBytes.toString(Charsets.US_ASCII.name())
            check(responseHeader.startsWith("HTTP/1.1 101")) { "Unexpected WS response: $responseHeader" }
        }

        fun sendText(text: String) {
            val payload = text.toByteArray(Charsets.UTF_8)
            val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
            val frame = ByteArrayOutputStream()
            frame.write(0x81) // FIN + text frame
            when {
                payload.size < 126 -> frame.write(0x80 or payload.size)
                payload.size <= 65535 -> {
                    frame.write(0x80 or 126)
                    frame.write((payload.size shr 8) and 0xFF)
                    frame.write(payload.size and 0xFF)
                }
                else -> error("Payload too large for test helper")
            }
            frame.write(mask)
            for (i in payload.indices) {
                frame.write(payload[i].toInt() xor mask[i % 4].toInt())
            }
            output.write(frame.toByteArray())
            output.flush()
        }

        fun readText(): String {
            while (true) {
                val b0 = input.read()
                if (b0 < 0) error("Stream closed")
                val opcode = b0 and 0x0F
                val b1 = input.read()
                if (b1 < 0) error("Stream closed")
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val hi = input.read()
                    val lo = input.read()
                    len = ((hi shl 8) or lo).toLong()
                } else if (len == 127L) {
                    len = 0L
                    repeat(8) { len = (len shl 8) or input.read().toLong() }
                }
                val maskKey = if (masked) ByteArray(4) { input.read().toByte() } else null
                val data = ByteArray(len.toInt())
                var read = 0
                while (read < data.size) {
                    val n = input.read(data, read, data.size - read)
                    if (n < 0) error("Truncated WS frame")
                    read += n
                }
                if (maskKey != null) {
                    for (i in data.indices) {
                        data[i] = (data[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                }
                if (opcode == 0x1) {
                    return String(data, Charsets.UTF_8)
                } else if (opcode == 0x8) {
                    error("Server closed WS")
                }
            }
        }

        override fun close() {
            runCatching {
                val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
                output.write(byteArrayOf(0x88.toByte(), 0x80.toByte(), mask[0], mask[1], mask[2], mask[3]))
                output.flush()
            }
            runCatching { socket.close() }
        }
    }

    private fun httpGet(port: Int, path: String): Pair<Int, String> {
        val conn = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun localServer_servesHealthAssetsAndWebSocketHandshakeReplayPing() = runBlocking {
        withTimeout(15_000L) {
        val server = LocalKaraokeServer(
            host = "127.0.0.1",
            assetProvider = { path ->
                when (path) {
                    "index.html" -> "<html>Coro</html>".toByteArray(Charsets.UTF_8)
                    "app.js" -> "console.log('ok')".toByteArray(Charsets.UTF_8)
                    "styles.css" -> "body{}".toByteArray(Charsets.UTF_8)
                    "manifest.json" -> "{}".toByteArray(Charsets.UTF_8)
                    "icon.svg" -> "<svg/>".toByteArray(Charsets.UTF_8)
                    else -> null
                }
            }
        )
        server.setCallbacks(object : KaraokeTransportCallbacks {
            override suspend fun onClientAuthenticate(
                hello: ClientHelloMessage,
                currentSessionToken: String
            ): KaraokeClientAuthResult =
                if (hello.token == currentSessionToken) {
                    KaraokeClientAuthResult(true, normalizedName = hello.displayName)
                } else {
                    KaraokeClientAuthResult(false, reason = "Bad token")
                }

            override suspend fun onClientDisconnected(clientId: String) = Unit
        })

        val boundPort = server.start(port = 0, sessionToken = "JOIN99").getOrThrow()
        assertTrue(boundPort > 0)
        assertTrue(server.isRunning.value)

        try {
            assertEquals(200, httpGet(boundPort, "/api/health").first)
            assertTrue(httpGet(boundPort, "/").second.contains("Coro"))
            assertEquals(200, httpGet(boundPort, "/app.js").first)
            assertEquals(200, httpGet(boundPort, "/styles.css").first)
            assertEquals(200, httpGet(boundPort, "/manifest.json").first)
            assertEquals(200, httpGet(boundPort, "/icon.svg").first)
            assertEquals(404, httpGet(boundPort, "/nonexistent").first)
            server.disconnectClient("unknown-client", "Not connected")

            // Pre-populate state for replay upon connect
            server.broadcastSessionState(SessionStateMessage(phaseLabel = "Ingresso", nextTrackTitle = "Gloria"))
            server.broadcastTrackData(
                TrackDataMessage(songId = 1L, title = "Ingresso", phaseLabel = "Ingresso", lyricsMode = LyricsMode.NONE)
            )
            server.broadcastSyncTick(SyncTickMessage(status = "PLAYING", songId = 1L, positionMs = 500L))

            // 1. Rejected unauthorized client
            MinimalWsClient("127.0.0.1", boundPort, "/ws").use { badWs ->
                badWs.sendText(
                    KaraokeProtocolCodec.encodeHello(
                        ClientHelloMessage(clientId = "bad", token = "WRONG", displayName = "X")
                    )
                )
                val rejectMsg = badWs.readText()
                assertFalse(KaraokeProtocolCodec.decodeWelcome(rejectMsg)!!.accepted)
            }

            // 2. Non-HELLO first frame rejected
            MinimalWsClient("127.0.0.1", boundPort, "/ws").use { protoWs ->
                protoWs.sendText(KaraokeProtocolCodec.encodePing(ClientPingMessage(clientEpochMs = 1L)))
                val rejectMsg = protoWs.readText()
                assertFalse(KaraokeProtocolCodec.decodeWelcome(rejectMsg)!!.accepted)
            }

            // 3. Valid client handshake, replay, ping/pong, broadcast, disconnect
            MinimalWsClient("127.0.0.1", boundPort, "/ws").use { ws ->
                ws.sendText(
                    KaraokeProtocolCodec.encodeHello(
                        ClientHelloMessage(clientId = "ws-1", token = "JOIN99", displayName = "Paolo")
                    )
                )
                val welcome = KaraokeProtocolCodec.decodeWelcome(ws.readText())!!
                assertTrue(welcome.accepted)
                val replay1 = ws.readText()
                val replay2 = ws.readText()
                val replay3 = ws.readText()
                val allReplays = listOf(replay1, replay2, replay3)
                assertTrue(allReplays.any { it.contains("SESSION_STATE") })
                assertTrue(allReplays.any { it.contains("TRACK_DATA") })
                assertTrue(allReplays.any { it.contains("SYNC_TICK") })
                assertTrue("ws-1" in server.activeClientIds.value)

                ws.sendText(KaraokeProtocolCodec.encodePing(ClientPingMessage(clientEpochMs = 123L)))
                val pong = KaraokeProtocolCodec.decodePong(ws.readText())!!
                assertEquals(123L, pong.clientEpochMs)

                server.updateSessionToken("NEWTOK")
                server.broadcastSyncTick(SyncTickMessage(status = "FADING_OUT", songId = 1L, positionMs = 900L))
                assertTrue(ws.readText().contains("FADING_OUT"))

                server.disconnectClient("ws-1", "Test kick")
                delay(100L)
                assertFalse("ws-1" in server.activeClientIds.value)
            }
        } finally {
            server.stop()
        }
        assertFalse(server.isRunning.value)
        }
    }

    @Test
    fun localServer_fallsBackToNextFreePortWhenPreferredPortIsInUse() = runBlocking {
        ServerSocket().use { blocker ->
            blocker.reuseAddress = false
            blocker.bind(InetSocketAddress("127.0.0.1", 0))
            val occupiedPort = blocker.localPort
            val server = LocalKaraokeServer(host = "127.0.0.1")
            try {
                val boundPort = server.start(port = occupiedPort, sessionToken = "FALLBK").getOrThrow()
                assertTrue(boundPort > 0)
                assertTrue(boundPort != occupiedPort)
                assertEquals(200, httpGet(boundPort, "/api/health").first)
            } finally {
                server.stop()
            }
        }
    }
}
