package it.parrocchia.coro

import it.parrocchia.coro.data.karaoke.MidiKarLyricsParser
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

class MidiKarLyricsParserTest {

    private fun buildMidi(division: Int, tracks: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 6))
        out.write(byteArrayOf(0, 1)) // format 1
        out.write(byteArrayOf(((tracks.size shr 8) and 0xFF).toByte(), (tracks.size and 0xFF).toByte()))
        out.write(byteArrayOf(((division shr 8) and 0xFF).toByte(), (division and 0xFF).toByte()))
        for (trk in tracks) {
            out.write("MTrk".toByteArray(Charsets.US_ASCII))
            val len = trk.size
            out.write(
                byteArrayOf(
                    ((len shr 24) and 0xFF).toByte(),
                    ((len shr 16) and 0xFF).toByte(),
                    ((len shr 8) and 0xFF).toByte(),
                    (len and 0xFF).toByte()
                )
            )
            out.write(trk)
        }
        return out.toByteArray()
    }

    private fun writeVarLen(out: ByteArrayOutputStream, value: Int) {
        var v = value
        val buf = IntArray(4)
        var n = 0
        buf[n++] = v and 0x7F
        v = v ushr 7
        while (v > 0) {
            buf[n++] = (v and 0x7F) or 0x80
            v = v ushr 7
        }
        for (i in n - 1 downTo 0) out.write(buf[i])
    }

    private fun writeMeta(out: ByteArrayOutputStream, delta: Int, type: Int, data: ByteArray) {
        writeVarLen(out, delta)
        out.write(0xFF)
        out.write(type)
        writeVarLen(out, data.size)
        out.write(data)
    }

    private fun tempoBytes(usPerQuarter: Int): ByteArray = byteArrayOf(
        ((usPerQuarter shr 16) and 0xFF).toByte(),
        ((usPerQuarter shr 8) and 0xFF).toByte(),
        (usPerQuarter and 0xFF).toByte()
    )

    @Test
    fun parse_invalidOrTruncatedInputs_returnEmptyDocumentSafely() {
        assertFalse(MidiKarLyricsParser.parse(byteArrayOf()).hasLyrics)
        assertFalse(MidiKarLyricsParser.parse("RIFF0000WAVEfmt ".toByteArray()).hasLyrics)
        // Header too short / out of bounds
        assertFalse(MidiKarLyricsParser.parse("MThd\u0000\u0000\u0000\u0004\u0000\u0000\u0000\u0001\u0000\u0060".toByteArray()).hasLyrics)
        // SMPTE division
        val smpte = buildMidi(division = 0xE728, tracks = emptyList())
        assertFalse(MidiKarLyricsParser.parse(smpte).hasLyrics)
        // Valid MIDI with no lyrics
        val emptyTrack = ByteArrayOutputStream().apply {
            writeMeta(this, 0, 0x2F, byteArrayOf())
        }.toByteArray()
        assertFalse(MidiKarLyricsParser.parse(buildMidi(480, listOf(emptyTrack))).hasLyrics)
    }

    @Test
    fun parse_karTextEvents_withWindows1252TempoChangesAndSeparators() {
        val cp1252 = Charset.forName("windows-1252")
        val tempoTrack = ByteArrayOutputStream().apply {
            // 120 BPM (500_000 us/q) at tick 0 -> 480 ticks = 500 ms
            writeMeta(this, 0, 0x51, tempoBytes(500_000))
            // Switch to 60 BPM (1_000_000 us/q) at tick 480 -> next 480 ticks = 1000 ms
            writeMeta(this, 480, 0x51, tempoBytes(1_000_000))
            writeMeta(this, 0, 0x2F, byteArrayOf())
        }.toByteArray()

        val lyricsTrack = ByteArrayOutputStream().apply {
            writeMeta(this, 0, 0x01, "@KMIDI KARAOKE FILE".toByteArray(cp1252))
            writeMeta(this, 0, 0x01, "@TAlleluia".toByteArray(cp1252))
            writeMeta(this, 0, 0x01, "@LITA".toByteArray(cp1252))
            // Note-on + running status + SysEx + program change to verify skipping logic
            writeVarLen(this, 0); write(0x90); write(60); write(90)
            writeVarLen(this, 0); write(62); write(90) // running status
            writeVarLen(this, 0); write(0xC0); write(1) // program change (1 data byte)
            writeVarLen(this, 0); write(0xF0); writeVarLen(this, 2); write(byteArrayOf(0x7E, 0xF7.toByte()))
            // Actual karaoke syllables
            writeMeta(this, 0, 0x01, "Can".toByteArray(cp1252))
            writeMeta(this, 480, 0x01, "tò".toByteArray(cp1252)) // Windows-1252 accented 'ò' at 500ms
            writeMeta(this, 480, 0x01, "/E la ".toByteArray(cp1252)) // new line at 1500ms
            writeMeta(this, 240, 0x01, "città".toByteArray(cp1252)) // Windows-1252 'à' at 2000ms
            writeMeta(this, 240, 0x01, "\\Amen".toByteArray(cp1252)) // new paragraph at 2500ms
            writeMeta(this, 0, 0x2F, byteArrayOf())
        }.toByteArray()

        val doc = MidiKarLyricsParser.parse(buildMidi(480, listOf(tempoTrack, lyricsTrack)))
        assertTrue(doc.hasLyrics)
        assertEquals(LyricsMode.SYLLABLE, doc.mode)
        assertEquals(LyricsSource.EMBEDDED_KAR, doc.source)
        assertEquals(3, doc.lines.size)

        assertEquals("Cantò", doc.lines[0].text)
        assertEquals(0L, doc.lines[0].startMs)
        assertEquals(1500L, doc.lines[0].endMs)
        assertEquals(2, doc.lines[0].spans.size)
        assertEquals(500L, doc.lines[0].spans[1].startMs)

        assertEquals("E la città", doc.lines[1].text)
        assertEquals(1500L, doc.lines[1].startMs)
        assertFalse(doc.lines[1].isParagraphStart)

        assertEquals("Amen", doc.lines[2].text)
        assertEquals(2500L, doc.lines[2].startMs)
        assertTrue(doc.lines[2].isParagraphStart)
    }

    @Test
    fun parse_prefersLyricMeta0x05OverTextMeta0x01() {
        val track = ByteArrayOutputStream().apply {
            writeMeta(this, 0, 0x01, "Commento".toByteArray(Charsets.UTF_8))
            writeMeta(this, 0, 0x05, "Glo".toByteArray(Charsets.UTF_8))
            writeMeta(this, 240, 0x05, "ria\r\n".toByteArray(Charsets.UTF_8))
            writeMeta(this, 240, 0x05, "a Dio".toByteArray(Charsets.UTF_8))
            writeMeta(this, 0, 0x2F, byteArrayOf())
        }.toByteArray()

        val doc = MidiKarLyricsParser.parse(buildMidi(480, listOf(track)))
        assertEquals(2, doc.lines.size)
        assertEquals("Gloria", doc.lines[0].text)
        assertEquals("a Dio", doc.lines[1].text)
    }

    @Test
    fun parse_ignoresUnknownChunkBeforeMTrk() {
        val goodTrack = ByteArrayOutputStream().apply {
            writeMeta(this, 0, 0x05, "Santo".toByteArray(Charsets.UTF_8))
            writeMeta(this, 0, 0x2F, byteArrayOf())
        }.toByteArray()
        val midi = buildMidi(480, listOf(goodTrack))
        val out = ByteArrayOutputStream()
        out.write(midi, 0, 14) // MThd
        out.write("JUNK".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 2, 1, 2))
        out.write(midi, 14, midi.size - 14)

        val doc = MidiKarLyricsParser.parse(out.toByteArray())
        assertEquals("Santo", doc.lines.single().text)
    }
}
