package it.parrocchia.coro.data.karaoke

import it.parrocchia.coro.audio.PlaybackState
import it.parrocchia.coro.audio.PlaybackStatus
import it.parrocchia.coro.data.db.CoroDao
import it.parrocchia.coro.data.db.KaraokeClientEntity
import it.parrocchia.coro.data.db.MassPlanWithPhases
import it.parrocchia.coro.data.db.SongEntity
import it.parrocchia.coro.data.karaoke.server.NetworkAddressResolver
import it.parrocchia.coro.domain.karaoke.ClientHelloMessage
import it.parrocchia.coro.domain.karaoke.KaraokeClientAuthResult
import it.parrocchia.coro.domain.karaoke.KaraokeClientInfo
import it.parrocchia.coro.domain.karaoke.KaraokeServerUiState
import it.parrocchia.coro.domain.karaoke.KaraokeSessionMode
import it.parrocchia.coro.domain.karaoke.KaraokeTransport
import it.parrocchia.coro.domain.karaoke.KaraokeTransportCallbacks
import it.parrocchia.coro.domain.karaoke.SessionStateMessage
import it.parrocchia.coro.domain.karaoke.SyncTickMessage
import it.parrocchia.coro.domain.karaoke.TrackDataMessage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.math.abs

/**
 * Coordina la sessione Karaoke Live osservando [playbackStateFlow] (ignorando le anteprime!)
 * e la scaletta attiva, emettendo eventi v1 su [KaraokeTransport] e gestendo pairing/revoca client.
 */
class KaraokeSessionCoordinator(
    private val dao: CoroDao,
    private val lyricsResolver: LyricsResolver,
    private val transport: KaraokeTransport,
    private val playbackStateFlow: StateFlow<PlaybackState>,
    private val activeMassPlanFlow: Flow<MassPlanWithPhases?>,
    private val ipResolver: () -> String = { NetworkAddressResolver.resolveLocalIpv4Address() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onStartService: (connected: Int, blackout: Boolean, joinUrl: String) -> Unit = { _, _, _ -> },
    private val onUpdateService: (connected: Int, blackout: Boolean, joinUrl: String) -> Unit = { _, _, _ -> },
    private val onStopService: () -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : KaraokeTransportCallbacks {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val secureRandom = SecureRandom()

    private val _uiState = MutableStateFlow(
        KaraokeServerUiState(sessionToken = generateSessionToken())
    )
    val uiState: StateFlow<KaraokeServerUiState> = _uiState.asStateFlow()

    private var currentActivePlan: MassPlanWithPhases? = null
    private var lastBroadcastTrackKey: String? = null
    private var lastBroadcastSongId: Long? = null
    private var lastBroadcastStatus: PlaybackStatus? = null
    private var lastTickSentMs: Long = 0L
    private var lastTickPositionMs: Long = 0L
    private var lastSessionStateSent: SessionStateMessage? = null
    private var sessionCollectorsJob: Job? = null

    init {
        transport.setCallbacks(this)
    }

    private fun startSessionCollectors() {
        sessionCollectorsJob?.cancel()
        sessionCollectorsJob = scope.launch {
            launch {
                combine(
                    dao.observeKaraokeClients(),
                    transport.activeClientIds
                ) { persisted, connectedIds ->
                    val list = persisted.map { entity ->
                        KaraokeClientInfo(
                            clientId = entity.clientId,
                            displayName = entity.displayName,
                            section = entity.section,
                            isConnected = entity.clientId in connectedIds,
                            isAllowed = entity.isAllowed,
                            lastSeenAtMs = entity.lastSeenAtMs
                        )
                    }.sortedWith(
                        compareByDescending<KaraokeClientInfo> { it.isConnected }
                            .thenByDescending { it.isAllowed }
                            .thenByDescending { it.lastSeenAtMs }
                    )
                    list to connectedIds.size
                }.collect { (clients, connectedCount) ->
                    val prev = _uiState.value
                    _uiState.update { it.copy(clients = clients, connectedCount = connectedCount) }
                    if (prev.isRunning && prev.connectedCount != connectedCount) {
                        onUpdateService(connectedCount, prev.isBlackout, prev.joinUrl.orEmpty())
                    }
                }
            }

            launch {
                activeMassPlanFlow.collect { plan ->
                    currentActivePlan = plan
                    if (_uiState.value.isRunning) {
                        emitSessionStateIfChanged(playbackStateFlow.value)
                    }
                }
            }

            launch {
                playbackStateFlow.collect { state ->
                    if (!_uiState.value.isRunning) return@collect
                    if (state.isPreview) return@collect // Anteprime in cuffia mai inviate ai coristi!
                    handleLivePlaybackState(state)
                }
            }
        }
    }

    fun close() {
        sessionCollectorsJob?.cancel()
        sessionCollectorsJob = null
        scope.cancel()
    }

    suspend fun startServer(port: Int = KaraokeServerUiState.DEFAULT_PORT): Result<Int> {
        val token = _uiState.value.sessionToken.ifBlank { generateSessionToken() }
        val result = transport.start(port, token)
        result.onSuccess { boundPort ->
            val host = ipResolver()
            val joinUrl = buildJoinUrl(host, boundPort, token)
            _uiState.update {
                it.copy(
                    isRunning = true,
                    port = boundPort,
                    hostAddress = host,
                    joinUrl = joinUrl,
                    sessionToken = token,
                    errorMessage = null
                )
            }
            lastBroadcastTrackKey = null
            lastBroadcastStatus = null
            lastSessionStateSent = null
            startSessionCollectors()
            onStartService(_uiState.value.connectedCount, _uiState.value.isBlackout, joinUrl)

            val liveSnap = playbackStateFlow.value.takeUnless { it.isPreview } ?: PlaybackState()
            emitSessionStateIfChanged(liveSnap)
            handleLivePlaybackState(liveSnap, forceTick = true)
        }.onFailure { err ->
            _uiState.update {
                it.copy(
                    isRunning = false,
                    errorMessage = err.message ?: "Impossibile avviare il server Karaoke"
                )
            }
        }
        return result
    }

    suspend fun stopServer() {
        sessionCollectorsJob?.cancel()
        sessionCollectorsJob = null
        transport.stop()
        onStopService()
        lastBroadcastTrackKey = null
        lastBroadcastSongId = null
        lastBroadcastStatus = null
        lastSessionStateSent = null
        _uiState.update {
            it.copy(
                isRunning = false,
                isBlackout = false,
                connectedCount = 0
            )
        }
    }

    suspend fun toggleBlackout(enabled: Boolean) {
        _uiState.update { it.copy(isBlackout = enabled) }
        val s = _uiState.value
        if (s.isRunning) {
            onUpdateService(s.connectedCount, enabled, s.joinUrl.orEmpty())
            val liveSnap = playbackStateFlow.value.takeUnless { it.isPreview } ?: PlaybackState()
            emitSessionStateIfChanged(liveSnap, force = true)
        }
    }

    suspend fun regenerateSessionToken() {
        val newToken = generateSessionToken()
        transport.updateSessionToken(newToken)
        _uiState.update { current ->
            val updatedUrl = if (current.hostAddress != null) {
                buildJoinUrl(current.hostAddress, current.port, newToken)
            } else {
                null
            }
            current.copy(sessionToken = newToken, joinUrl = updatedUrl)
        }
        val s = _uiState.value
        if (s.isRunning) {
            onUpdateService(s.connectedCount, s.isBlackout, s.joinUrl.orEmpty())
        }
    }

    suspend fun setClientAllowed(clientId: String, allowed: Boolean) {
        dao.setKaraokeClientAllowed(clientId, allowed)
        if (!allowed) {
            transport.disconnectClient(clientId, "Dispositivo sospeso dalla regia.")
        }
    }

    suspend fun removeClient(clientId: String) {
        transport.disconnectClient(clientId, "Dispositivo rimosso dalla regia.")
        dao.deleteKaraokeClient(clientId)
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    suspend fun refreshSongLyricsIfActive(songId: Long) {
        if (!_uiState.value.isRunning) return
        val liveState = playbackStateFlow.value
        if (liveState.isPreview) return
        if (liveState.songId == songId || lastBroadcastSongId == songId) {
            lastBroadcastTrackKey = null
            handleLivePlaybackState(liveState, forceTick = true)
        }
    }

    override suspend fun onClientAuthenticate(
        hello: ClientHelloMessage,
        currentSessionToken: String
    ): KaraokeClientAuthResult {
        val cleanName = hello.displayName.trim().take(40)
        if (cleanName.isBlank()) {
            return KaraokeClientAuthResult(accepted = false, reason = "Inserisci il tuo nome.")
        }

        val providedToken = hello.token.trim().uppercase()
        val providedHash = sha256Hex(providedToken)
        val existing = dao.getKaraokeClientById(hello.clientId)

        if (existing != null && !existing.isAllowed) {
            return KaraokeClientAuthResult(accepted = false, reason = "Dispositivo bloccato dalla regia.")
        }

        val matchesCurrentSession = providedToken == currentSessionToken.trim().uppercase()
        val matchesPairedToken = existing != null && existing.tokenHash == providedHash

        if (!matchesCurrentSession && !matchesPairedToken) {
            return KaraokeClientAuthResult(
                accepted = false,
                reason = "Codice sessione non valido o scaduto. Scansiona il QR code."
            )
        }

        dao.upsertKaraokeClient(
            KaraokeClientEntity(
                clientId = hello.clientId,
                displayName = cleanName,
                section = hello.section?.trim()?.takeIf { it.isNotBlank() }?.take(30),
                tokenHash = if (matchesCurrentSession) sha256Hex(currentSessionToken.trim().uppercase()) else providedHash,
                isAllowed = true,
                lastSeenAtMs = clockMs()
            )
        )
        return KaraokeClientAuthResult(accepted = true, normalizedName = cleanName)
    }

    override suspend fun onClientDisconnected(clientId: String) {
        val existing = dao.getKaraokeClientById(clientId) ?: return
        dao.upsertKaraokeClient(existing.copy(lastSeenAtMs = clockMs()))
    }

    private suspend fun handleLivePlaybackState(state: PlaybackState, forceTick: Boolean = false) {
        emitSessionStateIfChanged(state)

        val songId = state.songId
        if (songId != null && state.isBusy) {
            val trackKey = "${songId}_${state.activeTrackId ?: 0L}_${state.phaseLabel}"
            if (trackKey != lastBroadcastTrackKey) {
                lastBroadcastTrackKey = trackKey
                lastBroadcastSongId = songId
                val song = dao.getSongById(songId)
                emitTrackData(songId, song, state.title, state.phaseLabel, state.durationMs)
            }
        }

        val now = clockMs()
        val statusChanged = state.status != lastBroadcastStatus
        val jumped = abs(state.positionMs - lastTickPositionMs) > SEEK_JUMP_THRESHOLD_MS &&
            state.status == PlaybackStatus.PLAYING &&
            (now - lastTickSentMs) > MIN_JUMP_EMIT_INTERVAL_MS
        val heartbeatDue = state.isPlayingOrFading && (now - lastTickSentMs) >= HEARTBEAT_INTERVAL_MS

        if (forceTick || statusChanged || jumped || heartbeatDue) {
            lastBroadcastStatus = state.status
            lastTickSentMs = now
            lastTickPositionMs = state.positionMs
            val wireStatus = when (state.status) {
                PlaybackStatus.LOADING -> "LOADING"
                PlaybackStatus.PLAYING -> "PLAYING"
                PlaybackStatus.FADING_OUT -> "FADING_OUT"
                PlaybackStatus.IDLE, PlaybackStatus.ERROR -> "IDLE"
            }
            transport.broadcastSyncTick(
                SyncTickMessage(
                    status = wireStatus,
                    songId = state.songId,
                    positionMs = state.positionMs,
                    durationMs = state.durationMs,
                    serverEpochMs = now,
                    playbackRate = 1.0f
                )
            )
        }
    }

    private suspend fun emitTrackData(
        songId: Long,
        song: SongEntity?,
        fallbackTitle: String,
        phaseLabel: String,
        fallbackDurationMs: Long
    ) {
        val doc = if (song != null) lyricsResolver.resolveForSong(song) else null
        transport.broadcastTrackData(
            TrackDataMessage(
                songId = songId,
                title = song?.title ?: fallbackTitle,
                phaseLabel = phaseLabel,
                lyricsMode = doc?.mode ?: it.parrocchia.coro.domain.karaoke.LyricsMode.NONE,
                lyricsSource = doc?.source ?: it.parrocchia.coro.domain.karaoke.LyricsSource.NONE,
                offsetMs = doc?.offsetMs ?: 0L,
                startOffsetMs = song?.defaultStartOffsetMs ?: 0L,
                durationMs = if (fallbackDurationMs > 0L) fallbackDurationMs else (song?.durationMs ?: 0L),
                lines = doc?.lines.orEmpty()
            )
        )
    }

    private suspend fun emitSessionStateIfChanged(state: PlaybackState, force: Boolean = false) {
        val next = computeNextTrack(currentActivePlan, state.lastLiveTrackId)
        val message = SessionStateMessage(
            mode = if (_uiState.value.isBlackout) KaraokeSessionMode.BLACKOUT else KaraokeSessionMode.ACTIVE,
            phaseLabel = state.phaseLabel.ifBlank { next?.first.orEmpty() },
            nextTrackTitle = next?.second.orEmpty(),
            nextPhaseLabel = next?.first.orEmpty()
        )
        if (force || message != lastSessionStateSent) {
            lastSessionStateSent = message
            transport.broadcastSessionState(message)
        }
    }

    private fun computeNextTrack(plan: MassPlanWithPhases?, lastLiveTrackId: Long?): Pair<String, String>? {
        val entries = plan?.enabledPhases.orEmpty().flatMap { phaseWithTracks ->
            phaseWithTracks.orderedTracks.map { item ->
                Triple(phaseWithTracks.phase.displayName, item.song.title, item.track)
            }
        }
        if (entries.isEmpty()) return null
        val anchorIdx = if (lastLiveTrackId != null) {
            entries.indexOfFirst { it.third.id == lastLiveTrackId }
        } else {
            -1
        }
        val chosen = if (anchorIdx >= 0) {
            entries.drop(anchorIdx + 1).firstOrNull { !it.third.playedInSession }
                ?: entries.firstOrNull { !it.third.playedInSession }
                ?: entries.getOrNull(anchorIdx + 1)
                ?: entries.firstOrNull()
        } else {
            entries.firstOrNull { !it.third.playedInSession }
                ?: entries.firstOrNull()
        }
        return chosen?.let { it.first to it.second }
    }

    private fun generateSessionToken(): String {
        val chars = TOKEN_ALPHABET
        return buildString(TOKEN_LENGTH) {
            repeat(TOKEN_LENGTH) {
                append(chars[secureRandom.nextInt(chars.length)])
            }
        }
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS = 1_200L
        const val SEEK_JUMP_THRESHOLD_MS = 450L
        const val MIN_JUMP_EMIT_INTERVAL_MS = 200L
        private const val TOKEN_LENGTH = 6
        private const val TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        fun buildJoinUrl(host: String, port: Int, token: String): String =
            "http://$host:$port/?join=$token"

        fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
