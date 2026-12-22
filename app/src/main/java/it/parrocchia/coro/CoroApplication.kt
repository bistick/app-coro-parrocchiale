package it.parrocchia.coro

import android.app.Application
import it.parrocchia.coro.audio.AudioOutputRouter
import it.parrocchia.coro.audio.PlaybackController
import it.parrocchia.coro.data.db.CoroDatabase
import it.parrocchia.coro.data.karaoke.KaraokeSessionCoordinator
import it.parrocchia.coro.data.karaoke.LyricsResolver
import it.parrocchia.coro.data.karaoke.server.KaraokeServerService
import it.parrocchia.coro.data.karaoke.server.LocalKaraokeServer
import it.parrocchia.coro.data.library.LibraryScanner
import it.parrocchia.coro.data.library.SoundFontManager
import it.parrocchia.coro.data.mixer.rode.AndroidUsbRodeHidTransport
import it.parrocchia.coro.data.mixer.rode.RodeMixerController
import it.parrocchia.coro.data.prefs.AppSettingsStore
import it.parrocchia.coro.data.repository.CoroRepository
import it.parrocchia.coro.domain.mixer.MixerController

class CoroApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

class AppContainer(application: Application) {
    val database: CoroDatabase = CoroDatabase.getInstance(application)
    val settingsStore: AppSettingsStore = AppSettingsStore(application)
    val soundFontManager: SoundFontManager = SoundFontManager(application)
    val libraryScanner: LibraryScanner = LibraryScanner(application, database.coroDao())
    val repository: CoroRepository = CoroRepository(
        dao = database.coroDao(),
        scanner = libraryScanner,
        settingsStore = settingsStore,
        soundFontManager = soundFontManager
    )
    val audioOutputRouter: AudioOutputRouter = AudioOutputRouter(application)
    val rodeMixerController: RodeMixerController = RodeMixerController(
        transport = AndroidUsbRodeHidTransport(application),
        autoConnectOnInit = true
    )
    val mixerController: MixerController = rodeMixerController
    val playbackController: PlaybackController = PlaybackController(
        context = application,
        repository = repository,
        mixerController = mixerController,
        audioOutputRouter = audioOutputRouter
    )
    val lyricsResolver: LyricsResolver = LyricsResolver(
        context = application,
        dao = database.coroDao()
    )
    val karaokeTransport: LocalKaraokeServer = LocalKaraokeServer(
        context = application
    )
    val karaokeCoordinator: KaraokeSessionCoordinator = KaraokeSessionCoordinator(
        dao = database.coroDao(),
        lyricsResolver = lyricsResolver,
        transport = karaokeTransport,
        playbackStateFlow = playbackController.state,
        activeMassPlanFlow = repository.activeMassPlan,
        onStartService = { connected, blackout, joinUrl ->
            KaraokeServerService.start(application, connected, blackout, joinUrl)
        },
        onUpdateService = { connected, blackout, joinUrl ->
            KaraokeServerService.update(application, connected, blackout, joinUrl)
        },
        onStopService = {
            KaraokeServerService.stop(application)
        }
    )
}
