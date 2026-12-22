package it.parrocchia.coro.domain.karaoke

import kotlinx.coroutines.flow.StateFlow

interface KaraokeTransportCallbacks {
    suspend fun onClientAuthenticate(
        hello: ClientHelloMessage,
        currentSessionToken: String
    ): KaraokeClientAuthResult

    suspend fun onClientDisconnected(clientId: String)
}

/**
 * Trasporto astratto per lo stream karaoke/liturgico.
 * v2: implementato dal server Wi-Fi locale integrato ([LocalKaraokeServer]).
 * Fase 2: potrà essere implementato da un client verso un Relay Cloud per 100+ fedeli.
 */
interface KaraokeTransport {
    val isRunning: StateFlow<Boolean>
    val activeClientIds: StateFlow<Set<String>>

    fun setCallbacks(callbacks: KaraokeTransportCallbacks?)

    suspend fun start(port: Int, sessionToken: String): Result<Int>

    suspend fun stop()

    suspend fun updateSessionToken(sessionToken: String)

    suspend fun broadcastSessionState(message: SessionStateMessage)

    suspend fun broadcastTrackData(message: TrackDataMessage)

    suspend fun broadcastSyncTick(message: SyncTickMessage)

    suspend fun disconnectClient(clientId: String, reason: String)
}
