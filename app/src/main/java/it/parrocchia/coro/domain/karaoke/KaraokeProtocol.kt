package it.parrocchia.coro.domain.karaoke

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
enum class KaraokeRole {
    CHOIR,
    ASSEMBLY
}

@Serializable
enum class KaraokeSessionMode {
    ACTIVE,
    BLACKOUT
}

@Serializable
data class ClientHelloMessage(
    val type: String = TYPE_HELLO,
    val v: Int = PROTOCOL_VERSION,
    val clientId: String,
    val token: String,
    val displayName: String,
    val section: String? = null,
    val role: KaraokeRole = KaraokeRole.CHOIR
)

@Serializable
data class ClientPingMessage(
    val type: String = TYPE_PING,
    val v: Int = PROTOCOL_VERSION,
    val clientEpochMs: Long
)

@Serializable
data class ServerWelcomeMessage(
    val type: String = TYPE_WELCOME,
    val v: Int = PROTOCOL_VERSION,
    val accepted: Boolean,
    val reason: String? = null,
    val role: KaraokeRole = KaraokeRole.CHOIR,
    val serverEpochMs: Long = System.currentTimeMillis()
)

@Serializable
data class SessionStateMessage(
    val type: String = TYPE_SESSION_STATE,
    val v: Int = PROTOCOL_VERSION,
    val mode: KaraokeSessionMode = KaraokeSessionMode.ACTIVE,
    val phaseLabel: String = "",
    val nextTrackTitle: String = "",
    val nextPhaseLabel: String = ""
)

@Serializable
data class TrackDataMessage(
    val type: String = TYPE_TRACK_DATA,
    val v: Int = PROTOCOL_VERSION,
    val songId: Long,
    val title: String,
    val phaseLabel: String,
    val lyricsMode: LyricsMode,
    val lyricsSource: LyricsSource = LyricsSource.NONE,
    val offsetMs: Long = 0L,
    val startOffsetMs: Long = 0L,
    val durationMs: Long = 0L,
    val lines: List<LyricsLine> = emptyList()
)

@Serializable
data class SyncTickMessage(
    val type: String = TYPE_SYNC_TICK,
    val v: Int = PROTOCOL_VERSION,
    val status: String,
    val songId: Long? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val serverEpochMs: Long = System.currentTimeMillis(),
    val playbackRate: Float = 1.0f
)

@Serializable
data class ServerPongMessage(
    val type: String = TYPE_PONG,
    val v: Int = PROTOCOL_VERSION,
    val clientEpochMs: Long,
    val serverEpochMs: Long = System.currentTimeMillis()
)

const val PROTOCOL_VERSION = 1
const val TYPE_HELLO = "HELLO"
const val TYPE_PING = "PING"
const val TYPE_WELCOME = "WELCOME"
const val TYPE_SESSION_STATE = "SESSION_STATE"
const val TYPE_TRACK_DATA = "TRACK_DATA"
const val TYPE_SYNC_TICK = "SYNC_TICK"
const val TYPE_PONG = "PONG"

object KaraokeProtocolCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun extractMessageType(rawJson: String): String? =
        runCatching {
            json.parseToJsonElement(rawJson)
                .jsonObject["type"]
                ?.jsonPrimitive
                ?.content
        }.getOrNull()

    fun encodeWelcome(msg: ServerWelcomeMessage): String = json.encodeToString(msg)
    fun encodeSessionState(msg: SessionStateMessage): String = json.encodeToString(msg)
    fun encodeTrackData(msg: TrackDataMessage): String = json.encodeToString(msg)
    fun encodeSyncTick(msg: SyncTickMessage): String = json.encodeToString(msg)
    fun encodePong(msg: ServerPongMessage): String = json.encodeToString(msg)
    fun encodeHello(msg: ClientHelloMessage): String = json.encodeToString(msg)
    fun encodePing(msg: ClientPingMessage): String = json.encodeToString(msg)

    fun decodeHello(rawJson: String): ClientHelloMessage? =
        runCatching { json.decodeFromString<ClientHelloMessage>(rawJson) }.getOrNull()

    fun decodePing(rawJson: String): ClientPingMessage? =
        runCatching { json.decodeFromString<ClientPingMessage>(rawJson) }.getOrNull()

    fun decodeWelcome(rawJson: String): ServerWelcomeMessage? =
        runCatching { json.decodeFromString<ServerWelcomeMessage>(rawJson) }.getOrNull()

    fun decodeSessionState(rawJson: String): SessionStateMessage? =
        runCatching { json.decodeFromString<SessionStateMessage>(rawJson) }.getOrNull()

    fun decodeTrackData(rawJson: String): TrackDataMessage? =
        runCatching { json.decodeFromString<TrackDataMessage>(rawJson) }.getOrNull()

    fun decodeSyncTick(rawJson: String): SyncTickMessage? =
        runCatching { json.decodeFromString<SyncTickMessage>(rawJson) }.getOrNull()

    fun decodePong(rawJson: String): ServerPongMessage? =
        runCatching { json.decodeFromString<ServerPongMessage>(rawJson) }.getOrNull()
}
