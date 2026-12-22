package it.parrocchia.coro

import it.parrocchia.coro.data.karaoke.LrcLyricsParser
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcLyricsParserTest {

    @Test
    fun parseLrc_standardWithOffsetAndRepeatedTimestamps() {
        val raw = """
            [ti:Alleluia]
            [ar:Coro]
            [offset:-250]
            [00:10.50][01:02.1]Alleluia, alleluia
            [00:15.200]Rendete grazie al Signore
            riga senza tag ignorata
        """.trimIndent()

        val doc = LrcLyricsParser.parseLrc(raw, LyricsSource.SIDECAR_LRC)
        assertTrue(doc.hasLyrics)
        assertEquals(LyricsMode.LINE, doc.mode)
        assertEquals(LyricsSource.SIDECAR_LRC, doc.source)
        assertEquals(-250L, doc.offsetMs)
        assertEquals(3, doc.lines.size)
        assertEquals(10_500L, doc.lines[0].startMs)
        assertEquals(15_200L, doc.lines[0].endMs)
        assertEquals("Alleluia, alleluia", doc.lines[0].text)
        assertEquals(62_100L, doc.lines[2].startMs)
        assertNull(doc.lines[2].endMs)
    }

    @Test
    fun parseLrc_enhancedWordTimestamps_producesSyllableMode() {
        val raw = """
            [00:05.00]Ecco <00:05.20>il <00:05.60>giorno
            [00:08.00]<00:08.10>che <00:08.50>ha fatto il Signore
        """.trimIndent()

        val doc = LrcLyricsParser.parseLrc(raw, LyricsSource.ONLINE_LRCLIB)
        assertEquals(LyricsMode.SYLLABLE, doc.mode)
        assertEquals(2, doc.lines.size)
        assertEquals("Ecco il giorno", doc.lines[0].text)
        assertEquals(3, doc.lines[0].spans.size)
        assertEquals(5_000L, doc.lines[0].spans[0].startMs)
        assertEquals(5_200L, doc.lines[0].spans[0].endMs)
        assertEquals(8_000L, doc.lines[0].spans[2].endMs)
    }

    @Test
    fun parseStaticText_preservesStanzaBreaks() {
        val raw = """
            Riga uno
            Riga due

            Nuova strofa
            Seconda riga strofa
        """.trimIndent()

        val doc = LrcLyricsParser.parseStaticText(raw, LyricsSource.SIDECAR_TXT)
        assertEquals(LyricsMode.STATIC, doc.mode)
        assertEquals(4, doc.lines.size)
        assertFalse(doc.lines[0].isParagraphStart)
        assertFalse(doc.lines[1].isParagraphStart)
        assertTrue(doc.lines[2].isParagraphStart)
        assertEquals("Riga uno\nRiga due", doc.previewText(2))
    }

    @Test
    fun parseAuto_detectsBlankLrcAndPlainText() {
        assertFalse(LrcLyricsParser.parseAuto("   \n  ", LyricsSource.MANUAL).hasLyrics)
        assertFalse(LrcLyricsParser.parseLrc("[ti:Solo titolo]", LyricsSource.SIDECAR_LRC).hasLyrics)
        assertFalse(LrcLyricsParser.parseStaticText("   ", LyricsSource.SIDECAR_TXT).hasLyrics)

        val lrc = LrcLyricsParser.parseAuto("[00:01.00]Gloria", LyricsSource.MANUAL)
        assertEquals(LyricsMode.LINE, lrc.mode)

        val plain = LrcLyricsParser.parseAuto("Gloria a Dio\nnel cielo", LyricsSource.MANUAL)
        assertEquals(LyricsMode.STATIC, plain.mode)
        assertEquals(LyricsSource.MANUAL, plain.source)
    }
}
