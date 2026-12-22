package it.parrocchia.coro

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import it.parrocchia.coro.data.db.CoroDao
import it.parrocchia.coro.data.db.CoroDatabase
import it.parrocchia.coro.data.db.KaraokeClientEntity
import it.parrocchia.coro.data.db.SongEntity
import it.parrocchia.coro.data.db.SongLyricsEntity
import it.parrocchia.coro.data.karaoke.server.KaraokeServerService
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import it.parrocchia.coro.domain.model.AudioFormat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KaraokeDatabaseMigrationTest {

    private lateinit var context: Context
    private lateinit var db: CoroDatabase
    private lateinit var dao: CoroDao

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, CoroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.coroDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun migration2To3_createsLyricsAndKaraokeClientsTables() {
        val dbFile = context.getDatabasePath("test_migration_2_3.db")
        dbFile.delete()
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        val supportDb = mockk<SupportSQLiteDatabase>()
        every { supportDb.execSQL(any()) } answers {
            sqlite.execSQL(firstArg<String>())
        }

        CoroDatabase.MIGRATION_2_3.migrate(supportDb)

        sqlite.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { cursor ->
            val tables = mutableSetOf<String>()
            while (cursor.moveToNext()) {
                tables += cursor.getString(0)
            }
            assertTrue("song_lyrics" in tables)
            assertTrue("karaoke_clients" in tables)
        }
        sqlite.close()
        dbFile.delete()
    }

    @Test
    fun lyricsAndKaraokeClientDao_crudWorksEndToEnd() = runTest {
        val songId = dao.insertSong(
            SongEntity(uri = "u1", title = "Gloria", fileName = "g.mid", format = AudioFormat.MIDI.name)
        )
        dao.upsertSongLyrics(
            SongLyricsEntity(
                songId = songId,
                mode = LyricsMode.LINE.name,
                source = LyricsSource.ONLINE_LRCLIB.name,
                rawContent = "[00:01.00]Gloria",
                normalizedJson = """{"mode":"LINE","source":"ONLINE_LRCLIB","lines":[]}""",
                offsetMs = 0L
            )
        )
        assertNotNull(dao.getSongLyrics(songId))
        assertNotNull(dao.observeSongLyrics(songId).first())
        assertEquals(1, dao.observeAllSongLyrics().first().size)

        dao.updateSongLyricsOffset(songId, -350L)
        assertEquals(-350L, dao.getSongLyrics(songId)?.offsetMs)

        dao.deleteSongLyrics(songId)
        assertNull(dao.getSongLyrics(songId))

        // Karaoke clients CRUD
        dao.upsertKaraokeClient(
            KaraokeClientEntity(
                clientId = "cid-1",
                displayName = "Marco",
                section = "Tenori",
                tokenHash = "hash1",
                isAllowed = true,
                lastSeenAtMs = 100L
            )
        )
        assertEquals(1, dao.observeKaraokeClients().first().size)
        assertEquals("Marco", dao.getKaraokeClientsOnce().single().displayName)
        assertEquals("Tenori", dao.getKaraokeClientById("cid-1")?.section)

        dao.setKaraokeClientAllowed("cid-1", false)
        assertFalse(dao.getKaraokeClientById("cid-1")!!.isAllowed)

        dao.deleteKaraokeClient("cid-1")
        assertNull(dao.getKaraokeClientById("cid-1"))
    }

    @Test
    fun karaokeServerService_handlesStartUpdateNotificationStopAndHelpers() {
        var stopCalled = false
        KaraokeServerService.registerStopCallback { stopCalled = true }

        val controller = Robolectric.buildService(KaraokeServerService::class.java).create()
        val service = controller.get()
        assertNull(service.onBind(null))

        service.onStartCommand(
            Intent(context, KaraokeServerService::class.java).apply {
                action = KaraokeServerService.ACTION_START
                putExtra(KaraokeServerService.EXTRA_CONNECTED_COUNT, 3)
                putExtra(KaraokeServerService.EXTRA_IS_BLACKOUT, false)
                putExtra(KaraokeServerService.EXTRA_JOIN_URL, "http://192.168.1.50:8765")
            },
            0,
            1
        )
        service.onStartCommand(
            Intent(context, KaraokeServerService::class.java).apply {
                action = KaraokeServerService.ACTION_UPDATE
                putExtra(KaraokeServerService.EXTRA_CONNECTED_COUNT, 5)
                putExtra(KaraokeServerService.EXTRA_IS_BLACKOUT, true)
                putExtra(KaraokeServerService.EXTRA_JOIN_URL, "http://192.168.1.50:8765")
            },
            0,
            2
        )
        service.onStartCommand(
            Intent(context, KaraokeServerService::class.java).apply {
                action = KaraokeServerService.ACTION_STOP_FROM_NOTIFICATION
            },
            0,
            3
        )
        assertTrue(stopCalled)
        service.onStartCommand(
            Intent(context, KaraokeServerService::class.java).apply {
                action = KaraokeServerService.ACTION_STOP
            },
            0,
            4
        )

        KaraokeServerService.start(context, 1, false, "http://localhost:8765")
        KaraokeServerService.update(context, 2, true, "http://localhost:8765")
        KaraokeServerService.stop(context)
        KaraokeServerService.registerStopCallback(null)
    }
}
