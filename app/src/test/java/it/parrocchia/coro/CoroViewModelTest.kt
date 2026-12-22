package it.parrocchia.coro

import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import it.parrocchia.coro.audio.PlaybackController
import it.parrocchia.coro.audio.PlaybackState
import it.parrocchia.coro.data.db.MassPlanWithPhases
import it.parrocchia.coro.data.db.PlannedTrackEntity
import it.parrocchia.coro.data.db.PlannedTrackWithSong
import it.parrocchia.coro.data.db.SongEntity
import it.parrocchia.coro.data.library.ScanSummary
import it.parrocchia.coro.data.prefs.AppSettings
import it.parrocchia.coro.data.repository.CoroRepository
import it.parrocchia.coro.domain.model.AudioFormat
import it.parrocchia.coro.domain.model.MassPresetCatalog
import it.parrocchia.coro.domain.model.TrackSettings
import it.parrocchia.coro.ui.CoroViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoroViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var repository: CoroRepository
    private lateinit var playbackController: PlaybackController
    private lateinit var vm: CoroViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        repository = mockk(relaxed = true)
        playbackController = mockk(relaxed = true)

        every { repository.activeMassPlan } returns MutableStateFlow<MassPlanWithPhases?>(null)
        every { repository.savedTemplates } returns MutableStateFlow<List<MassPlanWithPhases>>(emptyList())
        every { repository.allSongs } returns MutableStateFlow<List<SongEntity>>(emptyList())
        every { repository.appSettings } returns MutableStateFlow(AppSettings())
        every { playbackController.state } returns MutableStateFlow(PlaybackState())
        every { playbackController.audioOutputRouter } returns null

        vm = CoroViewModel(repository, playbackController)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun init_callsEnsureInitializedAndExposesStateFlows() = runTest {
        coVerify { repository.ensureInitialized() }
        assertNull(vm.activeMassPlan.value)
        assertTrue(vm.savedTemplates.value.isEmpty())
        assertTrue(vm.songs.value.isEmpty())
        assertEquals(AppSettings(), vm.settings.value)
        assertEquals(PlaybackState(), vm.playbackState.value)
        assertFalse(vm.isScanning.value)
    }

    @Test
    fun massPlanningAndPresetActions_delegateAndEmitToasts() = runTest {
        val song = SongEntity(id = 7L, uri = "u", title = "Alleluia", fileName = "a.mid", format = AudioFormat.MIDI.name)

        vm.updateMassTitle(1L, "Messa Domenica")
        coVerify { repository.updateMassTitle(1L, "Messa Domenica") }

        vm.resetMass(keepEnabledPhases = false)
        verify { playbackController.stopPreviewIfActive() }
        coVerify { repository.resetMassForNewDay(false) }
        assertTrue(vm.toastMessage.value!!.contains("Scaletta azzerata"))
        vm.consumeToast()
        assertNull(vm.toastMessage.value)

        vm.applyLiturgicalPreset(MassPresetCatalog.NATALE, clearTracks = true)
        coVerify { repository.applyLiturgicalPreset(MassPresetCatalog.NATALE, true) }
        assertTrue(vm.toastMessage.value!!.contains("Messa di Natale"))

        // Save template: blank ignored, success & failure paths
        vm.consumeToast()
        vm.saveCurrentMassAsTemplate("   ")
        assertNull(vm.toastMessage.value)

        coEvery { repository.saveActivePlanAsTemplate("Festa") } returns 5L
        vm.saveCurrentMassAsTemplate(" Festa ")
        assertEquals("Preset salvato: Festa", vm.toastMessage.value)

        coEvery { repository.saveActivePlanAsTemplate("Err") } throws IllegalStateException("Boom")
        vm.saveCurrentMassAsTemplate("Err")
        assertEquals("Boom", vm.toastMessage.value)

        coEvery { repository.saveActivePlanAsTemplate("ErrNull") } throws IllegalStateException()
        vm.saveCurrentMassAsTemplate("ErrNull")
        assertEquals("Impossibile salvare il preset", vm.toastMessage.value)

        vm.applySavedTemplate(5L, "Festa")
        coVerify { repository.applySavedTemplate(5L) }
        assertEquals("Preset caricato: Festa", vm.toastMessage.value)

        vm.deleteSavedTemplate(5L)
        coVerify { repository.deleteSavedTemplate(5L) }
        assertEquals("Preset eliminato", vm.toastMessage.value)

        // Phases & tracks
        vm.togglePhase(2L, true)
        coVerify { repository.togglePhaseEnabled(2L, true) }

        vm.consumeToast()
        vm.addCustomPhase(1L, "  ")
        assertNull(vm.toastMessage.value)
        vm.addCustomPhase(1L, "Processione")
        coVerify { repository.addCustomPhase(1L, "Processione") }
        assertTrue(vm.toastMessage.value!!.contains("Processione"))

        vm.deleteCustomPhase(2L)
        coVerify { repository.deleteCustomPhase(2L) }

        vm.addSongToPhase(3L, song)
        coVerify { repository.addSongToPhase(3L, song) }
        assertEquals("Aggiunto: Alleluia", vm.toastMessage.value)

        vm.removeTrack(9L)
        coVerify { repository.removePlannedTrack(9L) }

        vm.moveTrack(3L, 9L, moveUp = true)
        coVerify { repository.moveTrackInPhase(3L, 9L, true) }

        // Track settings (with & without saveAsDefault)
        val settings = TrackSettings(fadeOutMs = 4000)
        vm.savePlannedTrackSettings(9L, 7L, settings, 60_000L, saveAsDefault = true)
        assertTrue(vm.toastMessage.value!!.contains("default"))
        vm.savePlannedTrackSettings(9L, 7L, settings, 60_000L, saveAsDefault = false)
        assertTrue(vm.toastMessage.value!!.contains("questa messa"))

        vm.saveSongDefaultsOnly(7L, settings, 60_000L)
        coVerify { repository.updateSongDefaultsDirect(7L, settings, 60_000L) }
    }

    @Test
    fun librarySoundFontSettingsAndLiveControls_handleSuccessAndErrorPaths() = runTest {
        val uri = Uri.parse("content://tree/canti")

        // Library folder scan success & error
        coEvery { repository.scanUserLibraryFolder(uri, "Canti") } returns ScanSummary(12, 12, 0, 0)
        vm.selectLibraryFolder(uri, "Canti")
        assertFalse(vm.isScanning.value)
        assertTrue(vm.toastMessage.value!!.contains("12 brani"))

        coEvery { repository.scanUserLibraryFolder(uri, "Bad") } throws RuntimeException("Permesso negato")
        vm.selectLibraryFolder(uri, "Bad")
        assertTrue(vm.toastMessage.value!!.contains("Permesso negato"))

        coEvery { repository.scanUserLibraryFolder(uri, "BadNull") } throws RuntimeException()
        vm.selectLibraryFolder(uri, "BadNull")
        assertTrue(vm.toastMessage.value!!.contains("riprova"))

        // Rescan success & failure
        coEvery { repository.rescanCurrentLibraryFolder() } returns Result.success(ScanSummary(15, 3, 0, 0))
        vm.rescanLibraryFolder()
        assertTrue(vm.toastMessage.value!!.contains("+3 nuovi"))

        coEvery { repository.rescanCurrentLibraryFolder() } returns Result.failure(IllegalStateException("Nessuna cartella"))
        vm.rescanLibraryFolder()
        assertEquals("Nessuna cartella", vm.toastMessage.value)

        coEvery { repository.rescanCurrentLibraryFolder() } returns Result.failure(IllegalStateException())
        vm.rescanLibraryFolder()
        assertTrue(vm.toastMessage.value!!.contains("Seleziona prima"))

        vm.ensureDemoTracks()
        coVerify { repository.reloadDemoSongs() }

        // SoundFont import success, failure with message & without message, reset
        val sfUri = Uri.parse("content://sf/FluidR3.sf2")
        coEvery { repository.importCustomSoundFont(sfUri) } returns Result.success("FluidR3.sf2")
        vm.importCustomSoundFont(sfUri)
        assertEquals("SoundFont attivo: FluidR3.sf2", vm.toastMessage.value)

        coEvery { repository.importCustomSoundFont(sfUri) } returns Result.failure(IllegalArgumentException("Non valido"))
        vm.importCustomSoundFont(sfUri)
        assertEquals("Non valido", vm.toastMessage.value)

        coEvery { repository.importCustomSoundFont(sfUri) } returns Result.failure(IllegalArgumentException())
        vm.importCustomSoundFont(sfUri)
        assertEquals("File SoundFont non valido", vm.toastMessage.value)

        vm.resetSoundFont()
        coVerify { repository.resetToBundledSoundFont() }

        // Settings setters
        vm.setHoldDurationMs(500)
        vm.setDefaultFadeOutMs(3500)
        vm.setKeepScreenOnInLive(false)
        coVerify { repository.setHoldDurationMs(500) }
        coVerify { repository.setDefaultFadeOutMs(3500) }
        coVerify { repository.setKeepScreenOnInLive(false) }

        // Live controls
        val item = PlannedTrackWithSong(
            PlannedTrackEntity(id = 1L, phaseId = 1L, songId = 1L, sortOrder = 0),
            SongEntity(id = 1L, uri = "u", title = "T", fileName = "t.mid", format = "MIDI")
        )
        vm.playLiveTrack("Ingresso", item)
        vm.fadeOutLive()
        vm.stopImmediateLive()
        vm.resetSessionPlayed(10L)
        vm.dismissPlaybackError()

        verify { playbackController.playLiveTrack("Ingresso", item) }
        verify { playbackController.fadeOutCurrent() }
        verify { playbackController.stopImmediateCurrent() }
        coVerify { repository.resetSessionProgress(10L) }
        verify { playbackController.clearError() }
    }

    @Test
    fun factory_createsCoroViewModelFromContainer() {
        val container = mockk<AppContainer>()
        val mixerController = mockk<it.parrocchia.coro.data.mixer.rode.RodeMixerController>(relaxed = true)
        val audioRouter = mockk<it.parrocchia.coro.audio.AudioOutputRouter>(relaxed = true)
        val karaokeCoordinator = mockk<it.parrocchia.coro.data.karaoke.KaraokeSessionCoordinator>(relaxed = true)
        val lyricsResolver = mockk<it.parrocchia.coro.data.karaoke.LyricsResolver>(relaxed = true)
        every { container.repository } returns repository
        every { container.playbackController } returns playbackController
        every { container.rodeMixerController } returns mixerController
        every { container.audioOutputRouter } returns audioRouter
        every { container.karaokeCoordinator } returns karaokeCoordinator
        every { container.lyricsResolver } returns lyricsResolver
        every { mixerController.state } returns MutableStateFlow(it.parrocchia.coro.domain.mixer.RodeMixerState())
        every { audioRouter.status } returns MutableStateFlow(it.parrocchia.coro.domain.model.AudioOutputStatus())
        every { karaokeCoordinator.uiState } returns MutableStateFlow(it.parrocchia.coro.domain.karaoke.KaraokeServerUiState())
        every { lyricsResolver.allSongLyrics } returns MutableStateFlow(emptyList())

        val created = CoroViewModel.Factory(container).create(CoroViewModel::class.java)
        assertNotNull(created)

        created.connectRodeMixer()
        created.refreshRodeMixer()
        created.disconnectRodeMixer()
        created.setRodeChannelMute(0, true)
        created.setRodeMonitorMute(false)
        created.setRodeMonitorAutoMute(false)
        val autoCfg = it.parrocchia.coro.domain.mixer.RodeAutomationConfig(
            enabled = true,
            musicFaderIndices = setOf(6),
            alwaysMuteOnStopFaderIndices = setOf(0)
        )
        created.setRodeAutomationConfig(autoCfg)
        coEvery { mixerController.muteAllAssignedFaders() } returns Result.success(4)
        created.muteAllRodeFaders()
        created.dismissRodeMixerError()
        created.setAudioOutputRoute(it.parrocchia.coro.domain.model.AudioOutputRoute.BLUETOOTH)
        created.refreshAudioOutputDevices()

        coVerify { mixerController.connect() }
        coVerify { mixerController.refresh() }
        verify { mixerController.disconnect() }
        coVerify { mixerController.setChannelMute(0, true) }
        coVerify { mixerController.setMonitorMute(false) }
        coVerify { mixerController.setMonitorAutoMute(false) }
        verify { mixerController.setAutomationConfig(autoCfg) }
        coVerify { repository.setRodeAutomationConfig(autoCfg, true) }
        coVerify { mixerController.muteAllAssignedFaders() }
        verify { mixerController.clearError() }
        verify { audioRouter.setPreferredRoute(it.parrocchia.coro.domain.model.AudioOutputRoute.BLUETOOTH) }
        verify { audioRouter.refreshDevices() }
        coVerify { repository.setAudioOutputRoute(it.parrocchia.coro.domain.model.AudioOutputRoute.BLUETOOTH) }
    }

    @Test
    fun init_autoSelectsUsb1MainMusicChannelOnFirstMixerConnection() = runTest {
        val settingsFlow = MutableStateFlow(AppSettings(hasConfiguredRodeMusicChannel = false))
        val mixerStateFlow = MutableStateFlow(it.parrocchia.coro.domain.mixer.RodeMixerState())
        val mixerController = mockk<it.parrocchia.coro.data.mixer.rode.RodeMixerController>(relaxed = true)
        every { repository.appSettings } returns settingsFlow
        every { mixerController.state } returns mixerStateFlow

        val autoVm = CoroViewModel(
            repository = repository,
            playbackController = playbackController,
            rodeMixerController = mixerController
        )

        // Quando il mixer si connette per la prima volta con USB 1 (Main) su Fader 7 (idx 6), viene pre-selezionato
        mixerStateFlow.value = it.parrocchia.coro.domain.mixer.RodeMixerState(
            status = it.parrocchia.coro.domain.mixer.RodeConnectionStatus.CONNECTED,
            faders = listOf(
                it.parrocchia.coro.domain.mixer.RodeVirtualFader(0, 0, "Mic 1", 100),
                it.parrocchia.coro.domain.mixer.RodeVirtualFader(6, 7, "USB 1 (Main)", 100)
            )
        )

        val expectedCfg = it.parrocchia.coro.domain.mixer.RodeAutomationConfig(
            enabled = true,
            musicFaderIndices = setOf(6)
        )
        verify { mixerController.setAutomationConfig(expectedCfg) }
        coVerify { repository.setRodeAutomationConfig(expectedCfg, true) }
        assertTrue(autoVm.toastMessage.value?.contains("USB 1 (Main)") == true)
    }

    @Test
    fun mixerActions_noOpSafelyWhenControllerNotProvided() {
        assertEquals(it.parrocchia.coro.domain.mixer.RodeConnectionStatus.DISCONNECTED, vm.rodeMixerState.value.status)
        assertEquals(it.parrocchia.coro.domain.model.AudioOutputRoute.AUTO, vm.audioOutputStatus.value.selectedRoute)
        vm.connectRodeMixer()
        vm.refreshRodeMixer()
        vm.disconnectRodeMixer()
        vm.setRodeChannelMute(0, true)
        vm.setRodeMonitorMute(false)
        vm.setRodeMonitorAutoMute(false)
        val emptyDisconnectedCfg = it.parrocchia.coro.domain.mixer.RodeAutomationConfig(enabled = false)
        vm.setRodeAutomationConfig(emptyDisconnectedCfg)
        coVerify { repository.setRodeAutomationConfig(emptyDisconnectedCfg, false) }
        val autoCfg = it.parrocchia.coro.domain.mixer.RodeAutomationConfig(enabled = true, musicFaderIndices = setOf(6))
        vm.setRodeAutomationConfig(autoCfg)
        assertEquals(autoCfg, vm.rodeMixerState.value.automationConfig)
        vm.muteAllRodeFaders()
        vm.dismissRodeMixerError()
        vm.setThemeMode(it.parrocchia.coro.domain.model.AppThemeMode.LIGHT)
        coVerify { repository.setThemeMode(it.parrocchia.coro.domain.model.AppThemeMode.LIGHT) }
        vm.setAudioOutputRoute(it.parrocchia.coro.domain.model.AudioOutputRoute.USB)
        vm.refreshAudioOutputDevices()
        // Karaoke no-op safety when coordinator/resolver omitted
        vm.setKaraokeServerEnabled(true)
        vm.setKaraokeBlackout(true)
        vm.regenerateKaraokeToken()
        vm.setKaraokeClientAllowed("c1", false)
        vm.removeKaraokeClient("c1")
        vm.applyOnlineLyrics(1L, it.parrocchia.coro.domain.karaoke.OnlineLyricsCandidate(1L, "T", "A"))
        vm.saveManualLyrics(1L, "Testo", 0L)
        vm.updateLyricsOffset(1L, 100L)
        vm.clearSongLyrics(1L)
    }

    @Test
    fun karaokeAndLyricsActions_delegateToCoordinatorAndResolver() = runTest {
        val karaokeCoordinator = mockk<it.parrocchia.coro.data.karaoke.KaraokeSessionCoordinator>(relaxed = true)
        val lyricsResolver = mockk<it.parrocchia.coro.data.karaoke.LyricsResolver>(relaxed = true)
        every { karaokeCoordinator.uiState } returns MutableStateFlow(it.parrocchia.coro.domain.karaoke.KaraokeServerUiState())
        every { lyricsResolver.allSongLyrics } returns MutableStateFlow(emptyList())
        coEvery { karaokeCoordinator.startServer(any()) } returns Result.success(8765)
        coEvery { lyricsResolver.saveManualLyrics(any(), any(), any()) } returns it.parrocchia.coro.domain.karaoke.LyricsDocument(
            mode = it.parrocchia.coro.domain.karaoke.LyricsMode.STATIC,
            source = it.parrocchia.coro.domain.karaoke.LyricsSource.MANUAL,
            lines = listOf(it.parrocchia.coro.domain.karaoke.LyricsLine(text = "Riga"))
        )
        val candidate = it.parrocchia.coro.domain.karaoke.OnlineLyricsCandidate(
            id = 1L,
            trackName = "Alleluia",
            artistName = "Coro",
            syncedLyrics = "[00:01.00]Alleluia"
        )
        val song = SongEntity(id = 1L, uri = "u", title = "Alleluia", fileName = "a.mid", format = "MIDI")
        coEvery { lyricsResolver.searchOnline(song, "Alleluia") } returns Result.success(listOf(candidate))

        val kVm = CoroViewModel(
            repository = repository,
            playbackController = playbackController,
            karaokeCoordinator = karaokeCoordinator,
            lyricsResolver = lyricsResolver
        )

        kVm.setKaraokeServerEnabled(true)
        coVerify { karaokeCoordinator.startServer(any()) }
        kVm.setKaraokeServerEnabled(false)
        coVerify { karaokeCoordinator.stopServer() }
        kVm.setKaraokeBlackout(true)
        coVerify { karaokeCoordinator.toggleBlackout(true) }
        kVm.regenerateKaraokeToken()
        coVerify { karaokeCoordinator.regenerateSessionToken() }
        kVm.setKaraokeClientAllowed("c1", false)
        coVerify { karaokeCoordinator.setClientAllowed("c1", false) }
        kVm.removeKaraokeClient("c1")
        coVerify { karaokeCoordinator.removeClient("c1") }

        assertTrue(kVm.searchOnlineLyrics(song, "Alleluia").isSuccess)
        kVm.applyOnlineLyrics(1L, candidate)
        coVerify { lyricsResolver.applyOnlineCandidate(1L, candidate) }
        kVm.saveManualLyrics(1L, "Riga", 100L)
        coVerify { lyricsResolver.saveManualLyrics(1L, "Riga", 100L) }
        kVm.updateLyricsOffset(1L, -200L)
        coVerify { lyricsResolver.updateOffset(1L, -200L) }
        kVm.clearSongLyrics(1L)
        coVerify { lyricsResolver.clearLyrics(1L) }

        assertTrue(vm.searchOnlineLyrics(song, null).isFailure)
    }
}
