package it.parrocchia.coro.data.karaoke

import it.parrocchia.coro.domain.karaoke.LyricsDocument
import it.parrocchia.coro.domain.karaoke.LyricsLine
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import it.parrocchia.coro.domain.karaoke.LyricsSpan

/**
 * Parser per file/testi LRC standard, Enhanced LRC (<mm:ss.xx>) e testo statico.
 */
object LrcLyricsParser {

    private val LINE_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET_TAG_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val METADATA_TAG_REGEX = Regex("""^\[[a-zA-Z]{2,}:.*]$""")

    fun parseAuto(raw: String, source: LyricsSource): LyricsDocument {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)

        val lrcDoc = parseLrc(cleaned, source)
        return if (lrcDoc.hasLyrics) lrcDoc else parseStaticText(cleaned, source)
    }

    fun parseLrc(raw: String, source: LyricsSource = LyricsSource.SIDECAR_LRC): LyricsDocument {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        var globalOffsetMs = 0L
        val entries = mutableListOf<LyricsLine>()
        var hasWordTimestamps = false

        for (rawLine in normalized.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val offsetMatch = OFFSET_TAG_REGEX.matchEntire(line)
            if (offsetMatch != null) {
                globalOffsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }

            val lineTags = LINE_TAG_REGEX.findAll(line).toList()
            if (lineTags.isEmpty()) {
                if (METADATA_TAG_REGEX.matches(line)) continue
                continue
            }

            val lastTagEnd = lineTags.last().range.last + 1
            val content = line.substring(lastTagEnd).trim()
            if (content.isEmpty()) continue

            val wordMatches = WORD_TAG_REGEX.findAll(content).toList()
            if (wordMatches.isNotEmpty()) {
                hasWordTimestamps = true
                val baseTimeMs = matchToMs(lineTags.first())
                val spans = parseEnhancedSpans(content, wordMatches, baseTimeMs)
                val plainText = spans.joinToString("") { it.text }.trim()
                if (plainText.isNotEmpty()) {
                    entries += LyricsLine(
                        startMs = baseTimeMs,
                        endMs = null,
                        text = plainText,
                        spans = spans
                    )
                }
            } else {
                for (tag in lineTags) {
                    val timeMs = matchToMs(tag)
                    entries += LyricsLine(
                        startMs = timeMs,
                        endMs = null,
                        text = content
                    )
                }
            }
        }

        if (entries.isEmpty()) {
            return LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)
        }

        val sorted = entries.sortedBy { it.startMs ?: 0L }
        val withEndTimes = sorted.mapIndexed { idx, line ->
            val nextLineStart = sorted.getOrNull(idx + 1)?.startMs
            val updatedSpans = if (line.spans.isNotEmpty()) {
                line.spans.mapIndexed { spanIdx, sp ->
                    val spEnd = line.spans.getOrNull(spanIdx + 1)?.startMs ?: nextLineStart
                    sp.copy(endMs = spEnd)
                }
            } else {
                emptyList()
            }
            line.copy(endMs = nextLineStart, spans = updatedSpans)
        }

        return LyricsDocument(
            mode = if (hasWordTimestamps) LyricsMode.SYLLABLE else LyricsMode.LINE,
            source = source,
            lines = withEndTimes,
            offsetMs = globalOffsetMs
        )
    }

    fun parseStaticText(raw: String, source: LyricsSource = LyricsSource.SIDECAR_TXT): LyricsDocument {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) {
            return LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)
        }

        val lines = mutableListOf<LyricsLine>()
        var pendingParagraphBreak = false
        for (rawLine in normalized.split('\n')) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                if (lines.isNotEmpty()) pendingParagraphBreak = true
                continue
            }
            lines += LyricsLine(
                startMs = null,
                endMs = null,
                text = trimmed,
                isParagraphStart = pendingParagraphBreak
            )
            pendingParagraphBreak = false
        }

        return if (lines.isEmpty()) {
            LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)
        } else {
            LyricsDocument(mode = LyricsMode.STATIC, source = source, lines = lines, offsetMs = 0L)
        }
    }

    private fun parseEnhancedSpans(
        content: String,
        wordMatches: List<MatchResult>,
        fallbackStartMs: Long
    ): List<LyricsSpan> {
        val spans = mutableListOf<LyricsSpan>()
        val prefix = content.substring(0, wordMatches.first().range.first)
        if (prefix.isNotEmpty()) {
            spans += LyricsSpan(startMs = fallbackStartMs, text = prefix)
        }
        wordMatches.forEachIndexed { idx, match ->
            val startMs = matchToMs(match)
            val textStart = match.range.last + 1
            val textEnd = wordMatches.getOrNull(idx + 1)?.range?.first ?: content.length
            val piece = content.substring(textStart, textEnd)
            if (piece.isNotEmpty()) {
                spans += LyricsSpan(startMs = startMs, text = piece)
            }
        }
        return spans
    }

    private fun matchToMs(match: MatchResult): Long {
        val min = match.groupValues[1].toLongOrNull() ?: 0L
        val sec = match.groupValues[2].toLongOrNull() ?: 0L
        val fracRaw = match.groupValues[3]
        val fracMs = when (fracRaw.length) {
            0 -> 0L
            1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
            2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
            else -> fracRaw.take(3).toLongOrNull() ?: 0L
        }
        return (min * 60_000L) + (sec * 1_000L) + fracMs
    }
}
