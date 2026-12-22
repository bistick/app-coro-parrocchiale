package it.parrocchia.coro

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import it.parrocchia.coro.data.db.CoroDao
import it.parrocchia.coro.data.db.CoroDatabase
import it.parrocchia.coro.data.db.SongEntity
import it.parrocchia.coro.data.db.SongLyricsEntity
import it.parrocchia.coro.data.karaoke.LyricsResolver
import it.parrocchia.coro.data.karaoke.OnlineLyricsClient
import it.parrocchia.coro.domain.karaoke.LyricsDocument
import it.parrocchia.coro.domain.karaoke.LyricsDocumentCodec
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import it.parrocchia.coro.domain.karaoke.OnlineLyricsCandidate
import it.parrocchia.coro.domain.model.AudioFormat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnlineLyricsClientAndResolverTest {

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

    private fun simpleKarMidi(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        val data = text.toByteArray(Charsets.UTF_8)
        val trk = ByteArrayOutputStream().apply {
            write(0); write(0xFF); write(0x05); write(data.size); write(data)
            write(0); write(0xFF); write(0x2F); write(0)
        }.toByteArray()
        out.write("MThd".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 6, 0, 0, 0, 1, 0x01, 0xE0.toByte()))
        out.write("MTrk".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, trk.size.toByte()))
        out.write(trk)
        return out.toByteArray()
    }

    @Test
    fun onlineClient_cleansQueriesRanksSyncedAndFiltersEmpty() = runTest {
        val jsonResponse = """
            [
              {"id":1,"trackName":"A","artistName":"X","duration":180.0,"syncedLyrics":null,"plainLyrics":"plain"},
              {"id":2,"trackName":"B","artistName":"Y","duration":240.0,"syncedLyrics":"[00:01.00]B","plainLyrics":null},
              {"id":3,"trackName":"C","artistName":"Z","duration":182.0,"syncedLyrics":"[00:01.00]C","plainLyrics":null},
              {"id":4,"trackName":"Empty","artistName":"W","duration":180.0,"syncedLyrics":null,"plainLyrics":null}
            ]
        """.trimIndent()
        var capturedUrl = ""
        val client = OnlineLyricsClient { url ->
            capturedUrl = url
            jsonResponse
        }

        assertEquals("Santo Solenne", client.cleanSearchQuery("06_Santo_Solenne (karaoke).mid"))
        val res = client.search("06_Santo_Solenne [base].mp3", targetDurationMs = 180_000L)
        assertTrue(res.isSuccess)
        assertTrue(capturedUrl.contains("Santo+Solenne"))
        val list = res.getOrThrow()
        assertEquals(listOf(3L, 2L, 1L), list.map { it.id })

        val bad = client.search("   ")
        assertTrue(bad.isFailure)
    }

    @Test
    fun resolver_handlesEmbeddedKarSidecarManualOnlineOffsetAndClear() = runTest {
        val karId = dao.insertSong(
            SongEntity(uri = "content://songs/kar1.kar", title = "Kar 1", fileName = "kar1.kar", format = AudioFormat.MIDI.name)
        )
        val mp3Id = dao.insertSong(
            SongEntity(uri = "content://songs/audio1.mp3", title = "Audio 1", fileName = "audio1.mp3", format = AudioFormat.AUDIO.name)
        )
        val karSong = dao.getSongById(karId)!!
        val mp3Song = dao.getSongById(mp3Id)!!

        val sidecarUri = "content://songs/audio1.lrc"
        val resolver = LyricsResolver(
            context = context,
            dao = dao,
            byteLoader = { uri ->
                when (uri) {
                    karSong.uri -> simpleKarMidi("Gloria/a Dio")
                    sidecarUri -> "[00:02.00]Ecco il canto".toByteArray(Charsets.UTF_8)
                    else -> null
                }
            }
        )

        // 1. Embedded KAR parsed & cached
        val karDoc = resolver.resolveForSong(karSong)
        assertEquals(LyricsMode.SYLLABLE, karDoc.mode)
        assertEquals(LyricsSource.EMBEDDED_KAR, karDoc.source)
        assertEquals(2, karDoc.lines.size)
        assertEquals(1, resolver.allSongLyrics.first().size)

        // Second call hits DB cache
        val karCached = resolver.resolveForSong(karSong)
        assertEquals(karDoc, karCached)

        // 2. Fallback NONE for mp3 without lyrics
        assertFalse(resolver.resolveForSong(mp3Song).hasLyrics)

        // 3. Sidecar lazy resolution when normalizedJson is empty
        dao.upsertSongLyrics(
            SongLyricsEntity(
                songId = mp3Id,
                mode = LyricsMode.NONE.name,
                source = LyricsSource.SIDECAR_LRC.name,
                rawContent = "",
                normalizedJson = "",
                offsetMs = 300L,
                sourceFileUri = sidecarUri
            )
        )
        val sidecarDoc = resolver.resolveForSong(mp3Song)
        assertEquals(LyricsMode.LINE, sidecarDoc.mode)
        assertEquals(300L, sidecarDoc.offsetMs)

        // 4. Online candidate apply
        val online = OnlineLyricsCandidate(
            id = 42L,
            trackName = "Alleluia",
            artistName = "Coro",
            syncedLyrics = "[00:01.00]Alleluia\n[00:04.00]Amen"
        )
        val applied = resolver.applyOnlineCandidate(mp3Id, online)
        assertEquals(LyricsSource.ONLINE_LRCLIB, applied.source)
        assertEquals(LyricsMode.LINE, applied.mode)

        // 5. Offset update clamps to [-5000, +5000]
        resolver.updateOffset(mp3Id, 9_999L)
        assertEquals(LyricsResolver.MAX_OFFSET_MS, dao.getSongLyrics(mp3Id)?.offsetMs)
        assertEquals(
            LyricsResolver.MAX_OFFSET_MS,
            LyricsDocumentCodec.decode(dao.getSongLyrics(mp3Id)?.normalizedJson)?.offsetMs
        )

        // 6. Manual save & blank clears
        val manual = resolver.saveManualLyrics(mp3Id, "Prima riga\nSeconda riga", -400L)
        assertEquals(LyricsMode.STATIC, manual.mode)
        assertEquals(LyricsSource.MANUAL, manual.source)
        assertEquals(-400L, manual.offsetMs)

        val cleared = resolver.saveManualLyrics(mp3Id, "   ", 0L)
        assertFalse(cleared.hasLyrics)
        assertNull(dao.getSongLyrics(mp3Id))

        resolver.clearLyrics(karId)
        assertNull(dao.getSongLyrics(karId))

        // Enum & codec safety helpers
        assertEquals(LyricsMode.NONE, LyricsMode.fromCode("UNKNOWN"))
        assertEquals(LyricsSource.NONE, LyricsSource.fromCode("UNKNOWN"))
        assertNull(LyricsDocumentCodec.decode(null))
        assertNull(LyricsDocumentCodec.decode("{invalid"))
        assertFalse(LyricsDocument().hasLyrics)
    }
}
