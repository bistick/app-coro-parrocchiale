package it.parrocchia.coro

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.mockk
import it.parrocchia.coro.audio.PlaybackState
import it.parrocchia.coro.audio.PlaybackStatus
import it.parrocchia.coro.data.db.CoroDao
import it.parrocchia.coro.data.db.CoroDatabase
import it.parrocchia.coro.data.db.MassPhaseEntity
import it.parrocchia.coro.data.db.MassPlanEntity
import it.parrocchia.coro.data.db.MassPlanWithPhases
import it.parrocchia.coro.data.db.PhaseWithTracks
import it.parrocchia.coro.data.db.PlannedTrackEntity
import it.parrocchia.coro.data.db.PlannedTrackWithSong
import it.parrocchia.coro.data.db.SongEntity
import it.parrocchia.coro.data.karaoke.KaraokeSessionCoordinator
import it.parrocchia.coro.data.karaoke.LyricsResolver
import it.parrocchia.coro.data.karaoke.server.NetworkAddressResolver
import it.parrocchia.coro.data.karaoke.server.NetworkInterfaceCandidate
import it.parrocchia.coro.domain.karaoke.ClientHelloMessage
import it.parrocchia.coro.domain.karaoke.ClientPingMessage
import it.parrocchia.coro.domain.karaoke.KaraokeProtocolCodec
import it.parrocchia.coro.domain.karaoke.KaraokeRole
import it.parrocchia.coro.domain.karaoke.KaraokeSessionMode
import it.parrocchia.coro.domain.karaoke.KaraokeTransport
import it.parrocchia.coro.domain.karaoke.KaraokeTransportCallbacks
import it.parrocchia.coro.domain.karaoke.LyricsDocument
import it.parrocchia.coro.domain.karaoke.LyricsLine
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import it.parrocchia.coro.domain.karaoke.ServerPongMessage
import it.parrocchia.coro.domain.karaoke.ServerWelcomeMessage
import it.parrocchia.coro.domain.karaoke.SessionStateMessage
import it.parrocchia.coro.domain.karaoke.SyncTickMessage
import it.parrocchia.coro.domain.karaoke.TYPE_HELLO
import it.parrocchia.coro.domain.karaoke.TrackDataMessage
import it.parrocchia.coro.domain.model.AudioFormat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeKaraokeTransport : KaraokeTransport {
    override val isRunning = MutableStateFlow(false)
    override val activeClientIds = MutableStateFlow<Set<String>>(emptySet())
    private var registeredCallbacks: KaraokeTransportCallbacks? = null
    val sessionStates = mutableListOf<SessionStateMessage>()
    val trackDataList = mutableListOf<TrackDataMessage>()
    val syncTicks = mutableListOf<SyncTickMessage>()
    val disconnected = mutableListOf<Pair<String, String>>()
    var lastToken = ""
    var shouldFailStart = false

    override fun setCallbacks(callbacks: KaraokeTransportCallbacks?) {
        registeredCallbacks = callbacks
    }

    override suspend fun start(port: Int, sessionToken: String): Result<Int> {
        if (shouldFailStart) return Result.failure(IllegalStateException("Porta occupata"))
        lastToken = sessionToken
        isRunning.value = true
        return Result.success(if (port == 0) 9999 else port)
    }

    override suspend fun stop() {
        isRunning.value = false
        activeClientIds.value = emptySet()
    }

    override suspend fun updateSessionToken(sessionToken: String) {
        lastToken = sessionToken
    }

    override suspend fun broadcastSessionState(message: SessionStateMessage) {
        sessionStates += message
    }

    override suspend fun broadcastTrackData(message: TrackDataMessage) {
        trackDataList += message
    }

    override suspend fun broadcastSyncTick(message: SyncTickMessage) {
        syncTicks += message
    }

    override suspend fun disconnectClient(clientId: String, reason: String) {
        disconnected += clientId to reason
        activeClientIds.value = activeClientIds.value - clientId
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KaraokeProtocolAndCoordinatorTest {

    private lateinit var context: Context
    private lateinit var db: CoroDatabase
    private lateinit var dao: CoroDao
    private lateinit var fakeTransport: FakeKaraokeTransport
    private lateinit var lyricsResolver: LyricsResolver
    private lateinit var playbackFlow: MutableStateFlow<PlaybackState>
    private lateinit var planFlow: MutableStateFlow<MassPlanWithPhases?>
    private var nowMs = 1_000L
    private val serviceEvents = mutableListOf<String>()
    private var activeCoordinator: KaraokeSessionCoordinator? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, CoroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.coroDao()
        fakeTransport = FakeKaraokeTransport()
        lyricsResolver = mockk(relaxed = true)
        playbackFlow = MutableStateFlow(PlaybackState())
        planFlow = MutableStateFlow(null)
        nowMs = 1_000L
        serviceEvents.clear()
    }

    @After
    fun tearDown() {
        activeCoordinator?.let { coord ->
            runBlocking { coord.stopServer() }
            coord.close()
        }
        activeCoordinator = null
        db.close()
    }

    private fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L)
        }
    }

    @Test
    fun protocolCodec_roundTripsAllMessagesSafely() {
        val hello = ClientHelloMessage(clientId = "c1", token = "ABC123", displayName = "Maria", section = "Soprani")
        val helloJson = KaraokeProtocolCodec.encodeHello(hello)
        assertEquals(TYPE_HELLO, KaraokeProtocolCodec.extractMessageType(helloJson))
        assertEquals(hello, KaraokeProtocolCodec.decodeHello(helloJson))

        val ping = ClientPingMessage(clientEpochMs = 42L)
        assertEquals(ping, KaraokeProtocolCodec.decodePing(KaraokeProtocolCodec.encodePing(ping)))

        val welcome = ServerWelcomeMessage(accepted = true, role = KaraokeRole.CHOIR, serverEpochMs = 100L)
        assertEquals(welcome, KaraokeProtocolCodec.decodeWelcome(KaraokeProtocolCodec.encodeWelcome(welcome)))

        val session = SessionStateMessage(mode = KaraokeSessionMode.BLACKOUT, phaseLabel = "Omelia")
        assertEquals(session, KaraokeProtocolCodec.decodeSessionState(KaraokeProtocolCodec.encodeSessionState(session)))

        val track = TrackDataMessage(
            songId = 1L,
            title = "Gloria",
            phaseLabel = "Gloria",
            lyricsMode = LyricsMode.LINE,
            lyricsSource = LyricsSource.ONLINE_LRCLIB,
            lines = listOf(LyricsLine(startMs = 0L, text = "Gloria"))
        )
        assertEquals(track, KaraokeProtocolCodec.decodeTrackData(KaraokeProtocolCodec.encodeTrackData(track)))

        val tick = SyncTickMessage(status = "PLAYING", songId = 1L, positionMs = 1234L, serverEpochMs = 999L)
        assertEquals(tick, KaraokeProtocolCodec.decodeSyncTick(KaraokeProtocolCodec.encodeSyncTick(tick)))

        val pong = ServerPongMessage(clientEpochMs = 42L, serverEpochMs = 55L)
        assertEquals(pong, KaraokeProtocolCodec.decodePong(KaraokeProtocolCodec.encodePong(pong)))

        assertNull(KaraokeProtocolCodec.extractMessageType("not-json"))
        assertNull(KaraokeProtocolCodec.decodeHello("{}"))
    }

    @Test
    fun networkAddressResolver_prefersWlanThenSiteLocalEth() {
        val selected = NetworkAddressResolver.selectBestIpv4Address(
            listOf(
                NetworkInterfaceCandidate("lo", "127.0.0.1", isLoopback = true, isSiteLocal = false),
                NetworkInterfaceCandidate("rmnet0", "100.64.1.2", isLoopback = false, isSiteLocal = false),
                NetworkInterfaceCandidate("eth0", "192.168.1.20", isLoopback = false, isSiteLocal = true),
                NetworkInterfaceCandidate("wlan0", "192.168.1.50", isLoopback = false, isSiteLocal = true)
            )
        )
        assertEquals("192.168.1.50", selected)
        assertEquals("127.0.0.1", NetworkAddressResolver.selectBestIpv4Address(emptyList()))
        assertNotNull(NetworkAddressResolver.resolveLocalIpv4Address())
    }

    @Test
    fun coordinator_lifecyclePairingPreviewFilterAndSyncTicks() = runTest {
        val songId = dao.insertSong(
            SongEntity(uri = "asset:///demo/01.mid", title = "Ingresso", fileName = "01.mid", format = AudioFormat.MIDI.name, durationMs = 60_000L)
        )
        val song = dao.getSongById(songId)!!
        coEvery { lyricsResolver.resolveForSong(any()) } returns LyricsDocument(
            mode = LyricsMode.LINE,
            source = LyricsSource.ONLINE_LRCLIB,
            lines = listOf(LyricsLine(startMs = 0L, text = "Cantate al Signore"))
        )

        val coordinator = KaraokeSessionCoordinator(
            dao = dao,
            lyricsResolver = lyricsResolver,
            transport = fakeTransport,
            playbackStateFlow = playbackFlow,
            activeMassPlanFlow = planFlow,
            ipResolver = { "192.168.1.50" },
            clockMs = { nowMs },
            onStartService = { c, b, _ -> serviceEvents += "start:$c:$b" },
            onUpdateService = { c, b, _ -> serviceEvents += "update:$c:$b" },
            onStopService = { serviceEvents += "stop" },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).also { activeCoordinator = it }

        planFlow.value = MassPlanWithPhases(
            plan = MassPlanEntity(id = 1L, title = "Domenica", dateEpochDay = 1L),
            phases = listOf(
                PhaseWithTracks(
                    phase = MassPhaseEntity(id = 1L, massPlanId = 1L, phaseType = "INGRESSO", sortOrder = 10, isEnabled = true),
                    tracks = listOf(
                        PlannedTrackWithSong(
                            track = PlannedTrackEntity(id = 10L, phaseId = 1L, songId = songId, sortOrder = 0),
                            song = song
                        )
                    )
                )
            )
        )

        // Start failure path
        fakeTransport.shouldFailStart = true
        assertTrue(coordinator.startServer(8765).isFailure)
        assertNotNull(coordinator.uiState.value.errorMessage)
        coordinator.clearError()
        assertNull(coordinator.uiState.value.errorMessage)

        // Start success path
        fakeTransport.shouldFailStart = false
        val portRes = coordinator.startServer(8765)
        assertEquals(8765, portRes.getOrThrow())
        assertTrue(coordinator.uiState.value.isRunning)
        assertTrue(coordinator.uiState.value.joinUrl!!.startsWith("http://192.168.1.50:8765/?join="))

        // Auth: blank name, bad token, valid token, blocked client
        val token = coordinator.uiState.value.sessionToken
        assertFalse(coordinator.onClientAuthenticate(ClientHelloMessage(clientId = "c1", token = token, displayName = " "), token).accepted)
        assertFalse(coordinator.onClientAuthenticate(ClientHelloMessage(clientId = "c1", token = "WRONG", displayName = "Anna"), token).accepted)
        assertTrue(coordinator.onClientAuthenticate(ClientHelloMessage(clientId = "c1", token = token, displayName = "Anna", section = "Soprani"), token).accepted)
        fakeTransport.activeClientIds.value = setOf("c1")
        awaitUntil { coordinator.uiState.value.connectedCount == 1 }
        assertEquals(1, coordinator.uiState.value.connectedCount)

        // Block and verify rejected on reconnect
        coordinator.setClientAllowed("c1", false)
        assertEquals(1, coordinator.disconnected.size.let { fakeTransport.disconnected.size })
        assertFalse(coordinator.onClientAuthenticate(ClientHelloMessage(clientId = "c1", token = token, displayName = "Anna"), token).accepted)
        coordinator.setClientAllowed("c1", true)
        assertTrue(coordinator.onClientAuthenticate(ClientHelloMessage(clientId = "c1", token = token, displayName = "Anna"), token).accepted)
        coordinator.onClientDisconnected("c1")

        // Preview MUST be ignored
        val ticksBeforePreview = fakeTransport.syncTicks.size
        playbackFlow.value = PlaybackState(status = PlaybackStatus.PLAYING, songId = songId, title = "Preview", isPreview = true)
        assertEquals(ticksBeforePreview, fakeTransport.syncTicks.size)

        // Live playback emits TRACK_DATA and SYNC_TICK
        nowMs = 2_000L
        playbackFlow.value = PlaybackState(
            status = PlaybackStatus.PLAYING,
            activeTrackId = 10L,
            songId = songId,
            title = "Ingresso",
            phaseLabel = "Ingresso",
            positionMs = 100L,
            durationMs = 60_000L,
            isPreview = false
        )
        awaitUntil { fakeTransport.trackDataList.isNotEmpty() }
        assertEquals(1, fakeTransport.trackDataList.size)
        assertEquals("Cantate al Signore", fakeTransport.trackDataList.first().lines.first().text)

        // Heartbeat throttle
        nowMs = 2_500L
        val ticksBeforeThrottle = fakeTransport.syncTicks.size
        playbackFlow.value = playbackFlow.value.copy(positionMs = 200L)
        assertEquals(ticksBeforeThrottle, fakeTransport.syncTicks.size)

        // Heartbeat due after 1200ms
        nowMs = 3_500L
        playbackFlow.value = playbackFlow.value.copy(positionMs = 300L)
        assertEquals(ticksBeforeThrottle + 1, fakeTransport.syncTicks.size)

        // Refresh lyrics while active re-emits TRACK_DATA
        coordinator.refreshSongLyricsIfActive(songId)
        awaitUntil { fakeTransport.trackDataList.size == 2 }
        assertEquals(2, fakeTransport.trackDataList.size)

        // Blackout toggle & token regenerate
        coordinator.toggleBlackout(true)
        assertTrue(coordinator.uiState.value.isBlackout)
        assertEquals(KaraokeSessionMode.BLACKOUT, fakeTransport.sessionStates.last().mode)
        val oldToken = coordinator.uiState.value.sessionToken
        coordinator.regenerateSessionToken()
        assertTrue(coordinator.uiState.value.sessionToken != oldToken)

        // Remove client & stop
        coordinator.removeClient("c1")
        assertNull(dao.getKaraokeClientById("c1"))

        coordinator.stopServer()
        assertFalse(coordinator.uiState.value.isRunning)
        assertTrue("stop" in serviceEvents)
    }

    private val KaraokeSessionCoordinator.disconnected: List<Pair<String, String>>
        get() = fakeTransport.disconnected
}
