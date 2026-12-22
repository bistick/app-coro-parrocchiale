package it.parrocchia.coro.data.karaoke

import it.parrocchia.coro.domain.karaoke.LyricsDocument
import it.parrocchia.coro.domain.karaoke.LyricsLine
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import it.parrocchia.coro.domain.karaoke.LyricsSpan
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Parser SMF (.mid / .kar) puro Kotlin per estrarre testi karaoke con timestamp in ms.
 * - Costruisce la tempo map globale da tutti gli eventi Set Tempo (0xFF 0x51).
 * - Preferisce i meta-eventi Lyrics (0x05), altrimenti usa Text (0x01) filtrando i metadati KMIDI (@T, @K, ...).
 * - Supporta UTF-8 con fallback automatico Windows-1252 per gli accenti italiani dei vecchi file vanBasco.
 * - Interpreta '/' e '\r'/'\n' come a capo e '\' come inizio nuova strofa.
 */
object MidiKarLyricsParser {

    private val WINDOWS_1252: Charset = Charset.forName("windows-1252")
    private const val DEFAULT_TEMPO_US_PER_QUARTER = 500_000L // 120 BPM

    private data class RawTempoEvent(val tick: Long, val tempoUsPerQuarter: Long)
    private data class RawTextEvent(val tick: Long, val text: String)
    private data class TempoSegment(val startTick: Long, val startMs: Double, val tempoUsPerQuarter: Long)

    fun parse(bytes: ByteArray): LyricsDocument {
        if (bytes.size < 14) return emptyDoc()
        if (bytes[0] != 'M'.code.toByte() ||
            bytes[1] != 'T'.code.toByte() ||
            bytes[2] != 'h'.code.toByte() ||
            bytes[3] != 'd'.code.toByte()
        ) {
            return emptyDoc()
        }

        val headerLen = readInt32BE(bytes, 4)
        if (headerLen < 6 || 8 + headerLen > bytes.size) return emptyDoc()

        val numTracks = readUInt16BE(bytes, 10)
        val division = readUInt16BE(bytes, 12)
        // Solo PPQN (bit 15 == 0); SMPTE timecode non supportato nei .kar standard
        if (division <= 0 || (division and 0x8000) != 0) return emptyDoc()

        val tempoEvents = mutableListOf<RawTempoEvent>()
        val lyricMetaEvents = mutableListOf<RawTextEvent>()
        val textMetaEvents = mutableListOf<RawTextEvent>()

        var offset = 8 + headerLen
        var trackIdx = 0
        while (trackIdx < numTracks && offset + 8 <= bytes.size) {
            val isMTrk = bytes[offset] == 'M'.code.toByte() &&
                bytes[offset + 1] == 'T'.code.toByte() &&
                bytes[offset + 2] == 'r'.code.toByte() &&
                bytes[offset + 3] == 'k'.code.toByte()
            val trackLen = readInt32BE(bytes, offset + 4)
            if (trackLen < 0 || offset + 8 + trackLen > bytes.size) break
            if (!isMTrk) {
                offset += 8 + trackLen
                continue
            }

            parseTrack(
                bytes = bytes,
                start = offset + 8,
                end = offset + 8 + trackLen,
                tempoEvents = tempoEvents,
                lyricMetaEvents = lyricMetaEvents,
                textMetaEvents = textMetaEvents
            )

            offset += 8 + trackLen
            trackIdx++
        }

        val chosenEvents = if (lyricMetaEvents.isNotEmpty()) lyricMetaEvents else textMetaEvents
        if (chosenEvents.isEmpty()) return emptyDoc()

        val tempoSegments = buildTempoSegments(tempoEvents, division)
        val lines = buildLines(chosenEvents.sortedBy { it.tick }, tempoSegments, division)
        if (lines.isEmpty()) return emptyDoc()

        return LyricsDocument(
            mode = LyricsMode.SYLLABLE,
            source = LyricsSource.EMBEDDED_KAR,
            lines = lines,
            offsetMs = 0L
        )
    }

    private fun parseTrack(
        bytes: ByteArray,
        start: Int,
        end: Int,
        tempoEvents: MutableList<RawTempoEvent>,
        lyricMetaEvents: MutableList<RawTextEvent>,
        textMetaEvents: MutableList<RawTextEvent>
    ) {
        var pos = start
        var tick = 0L
        var runningStatus = 0

        while (pos < end) {
            val deltaRes = readVarLen(bytes, pos, end) ?: return
            tick += deltaRes.first
            pos = deltaRes.second
            if (pos >= end) return

            var status = bytes[pos].toInt() and 0xFF
            if (status < 0x80) {
                if (runningStatus == 0) return
                status = runningStatus
            } else {
                pos++
                if (status < 0xF0) {
                    runningStatus = status
                }
            }

            when {
                status == 0xFF -> {
                    if (pos >= end) return
                    val metaType = bytes[pos++].toInt() and 0xFF
                    val lenRes = readVarLen(bytes, pos, end) ?: return
                    val len = lenRes.first.toInt()
                    pos = lenRes.second
                    if (len < 0 || pos + len > end) return

                    when (metaType) {
                        0x51 -> if (len == 3) {
                            val tempo = ((bytes[pos].toInt() and 0xFF) shl 16) or
                                ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                                (bytes[pos + 2].toInt() and 0xFF)
                            if (tempo > 0) {
                                tempoEvents += RawTempoEvent(tick, tempo.toLong())
                            }
                        }
                        0x05 -> {
                            val decoded = decodeBytes(bytes, pos, len)
                            if (decoded.isNotEmpty() && !isKmidiMetadata(decoded)) {
                                lyricMetaEvents += RawTextEvent(tick, decoded)
                            }
                        }
                        0x01 -> {
                            val decoded = decodeBytes(bytes, pos, len)
                            if (decoded.isNotEmpty() && !isKmidiMetadata(decoded)) {
                                textMetaEvents += RawTextEvent(tick, decoded)
                            }
                        }
                        0x2F -> return // End of Track
                    }
                    pos += len
                }
                status == 0xF0 || status == 0xF7 -> {
                    val lenRes = readVarLen(bytes, pos, end) ?: return
                    val len = lenRes.first.toInt()
                    pos = lenRes.second + len
                }
                (status and 0xF0) in listOf(0xC0, 0xD0) -> {
                    pos += 1
                }
                else -> {
                    pos += 2
                }
            }
        }
    }

    private fun buildTempoSegments(rawEvents: List<RawTempoEvent>, division: Int): List<TempoSegment> {
        val sorted = rawEvents.sortedBy { it.tick }
        val segments = mutableListOf(TempoSegment(0L, 0.0, DEFAULT_TEMPO_US_PER_QUARTER))

        for (ev in sorted) {
            val prev = segments.last()
            if (ev.tick == prev.startTick) {
                segments[segments.lastIndex] = prev.copy(tempoUsPerQuarter = ev.tempoUsPerQuarter)
            } else {
                val elapsedMs = ((ev.tick - prev.startTick).toDouble() * prev.tempoUsPerQuarter) /
                    (division.toDouble() * 1000.0)
                segments += TempoSegment(ev.tick, prev.startMs + elapsedMs, ev.tempoUsPerQuarter)
            }
        }
        return segments
    }

    private fun tickToMs(tick: Long, segments: List<TempoSegment>, division: Int): Long {
        var seg = segments.first()
        for (candidate in segments) {
            if (candidate.startTick <= tick) {
                seg = candidate
            } else {
                break
            }
        }
        val elapsedMs = ((tick - seg.startTick).toDouble() * seg.tempoUsPerQuarter) /
            (division.toDouble() * 1000.0)
        return (seg.startMs + elapsedMs).toLong().coerceAtLeast(0L)
    }

    private fun buildLines(
        events: List<RawTextEvent>,
        segments: List<TempoSegment>,
        division: Int
    ): List<LyricsLine> {
        val lines = mutableListOf<LyricsLine>()
        var currentSpans = mutableListOf<LyricsSpan>()
        var nextLineParagraphStart = false

        fun flushCurrentLine() {
            if (currentSpans.isEmpty()) return
            val fullText = currentSpans.joinToString("") { it.text }.trim()
            if (fullText.isNotEmpty()) {
                val startMs = currentSpans.first().startMs
                lines += LyricsLine(
                    startMs = startMs,
                    endMs = null,
                    text = fullText,
                    spans = currentSpans.toList(),
                    isParagraphStart = nextLineParagraphStart
                )
                nextLineParagraphStart = false
            }
            currentSpans = mutableListOf()
        }

        for (ev in events) {
            val timeMs = tickToMs(ev.tick, segments, division)
            val normalized = ev.text.replace("\r\n", "\n").replace('\r', '\n')

            val buffer = StringBuilder()
            fun emitBuffer() {
                if (buffer.isNotEmpty()) {
                    val piece = buffer.toString()
                    // Evita spazi iniziali solitari a inizio riga
                    if (currentSpans.isNotEmpty() || piece.isNotBlank()) {
                        currentSpans += LyricsSpan(startMs = timeMs, endMs = null, text = piece)
                    }
                    buffer.clear()
                }
            }

            for (ch in normalized) {
                when (ch) {
                    '\\' -> {
                        emitBuffer()
                        flushCurrentLine()
                        nextLineParagraphStart = true
                    }
                    '/', '\n' -> {
                        emitBuffer()
                        flushCurrentLine()
                    }
                    else -> buffer.append(ch)
                }
            }
            emitBuffer()
        }
        flushCurrentLine()

        // Popola endMs per righe e sillabe consecutive
        return lines.mapIndexed { lineIdx, line ->
            val nextLineStart = lines.getOrNull(lineIdx + 1)?.startMs
            val updatedSpans = line.spans.mapIndexed { spanIdx, span ->
                val endMs = line.spans.getOrNull(spanIdx + 1)?.startMs ?: nextLineStart
                span.copy(endMs = endMs)
            }
            line.copy(
                endMs = nextLineStart,
                spans = updatedSpans
            )
        }
    }

    internal fun decodeBytes(bytes: ByteArray, offset: Int, length: Int): String {
        val slice = ByteBuffer.wrap(bytes, offset, length)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(slice)
                .toString()
        } catch (_: CharacterCodingException) {
            String(bytes, offset, length, WINDOWS_1252)
        }
    }

    private fun isKmidiMetadata(text: String): Boolean {
        val trimmed = text.trimStart()
        return trimmed.startsWith("@K") ||
            trimmed.startsWith("@V") ||
            trimmed.startsWith("@T") ||
            trimmed.startsWith("@L") ||
            trimmed.startsWith("@I") ||
            trimmed.startsWith("@W")
    }

    private fun readUInt16BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readInt32BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readVarLen(bytes: ByteArray, start: Int, end: Int): Pair<Long, Int>? {
        var value = 0L
        var pos = start
        var count = 0
        while (pos < end && count < 4) {
            val b = bytes[pos++].toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F).toLong()
            count++
            if ((b and 0x80) == 0) {
                return value to pos
            }
        }
        return null
    }

    private fun emptyDoc() = LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)
}
