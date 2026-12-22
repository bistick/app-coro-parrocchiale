package it.parrocchia.coro.data.karaoke

import android.content.Context
import android.net.Uri
import it.parrocchia.coro.data.db.CoroDao
import it.parrocchia.coro.data.db.SongEntity
import it.parrocchia.coro.data.db.SongLyricsEntity
import it.parrocchia.coro.data.library.LibraryScanner
import it.parrocchia.coro.domain.karaoke.LyricsDocument
import it.parrocchia.coro.domain.karaoke.LyricsDocumentCodec
import it.parrocchia.coro.domain.karaoke.LyricsMode
import it.parrocchia.coro.domain.karaoke.LyricsSource
import it.parrocchia.coro.domain.karaoke.OnlineLyricsCandidate
import it.parrocchia.coro.domain.model.AudioFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Risolve il testo/karaoke di un brano con cascata a 4 livelli + cache locale Room:
 * 1) Override manuale / cache online / sidecar / KAR già salvati nel DB
 * 2) Estrazione diretta da file MIDI/KAR incorporato
 * 3) Lettura file sidecar .lrc/.txt se referenziato
 * 4) Fallback LyricsMode.NONE
 */
class LyricsResolver(
    private val context: Context,
    private val dao: CoroDao,
    private val onlineClient: OnlineLyricsClient = OnlineLyricsClient(),
    private val byteLoader: suspend (uriString: String) -> ByteArray? = { uriStr ->
        defaultByteLoader(context, uriStr)
    }
) {
    val allSongLyrics: Flow<List<SongLyricsEntity>> = dao.observeAllSongLyrics()

    suspend fun resolveForSong(song: SongEntity): LyricsDocument = withContext(Dispatchers.IO) {
        val cached = dao.getSongLyrics(song.id)
        if (cached != null) {
            val decoded = LyricsDocumentCodec.decode(cached.normalizedJson)
            if (decoded != null && decoded.hasLyrics) {
                return@withContext decoded.copy(offsetMs = cached.offsetMs)
            }
        }

        if (song.audioFormat == AudioFormat.MIDI) {
            val bytes = runCatching { byteLoader(song.uri) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val parsed = MidiKarLyricsParser.parse(bytes)
                if (parsed.hasLyrics) {
                    dao.upsertSongLyrics(
                        SongLyricsEntity(
                            songId = song.id,
                            mode = parsed.mode.name,
                            source = parsed.source.name,
                            rawContent = "",
                            normalizedJson = LyricsDocumentCodec.encode(parsed),
                            offsetMs = cached?.offsetMs ?: 0L,
                            sourceFileUri = song.uri
                        )
                    )
                    return@withContext parsed.copy(offsetMs = cached?.offsetMs ?: 0L)
                }
            }
        }

        val sidecarUri = cached?.sourceFileUri
        if (!sidecarUri.isNullOrBlank() && sidecarUri != song.uri) {
            val rawBytes = runCatching { byteLoader(sidecarUri) }.getOrNull()
            if (rawBytes != null && rawBytes.isNotEmpty()) {
                val rawText = MidiKarLyricsParser.decodeBytes(rawBytes, 0, rawBytes.size)
                val source = if (sidecarUri.lowercase().endsWith(".lrc")) {
                    LyricsSource.SIDECAR_LRC
                } else {
                    LyricsSource.SIDECAR_TXT
                }
                val parsed = LrcLyricsParser.parseAuto(rawText, source)
                if (parsed.hasLyrics) {
                    val effectiveOffset = cached.offsetMs.takeIf { it != 0L } ?: parsed.offsetMs
                    val docWithOffset = parsed.copy(offsetMs = effectiveOffset)
                    dao.upsertSongLyrics(
                        SongLyricsEntity(
                            songId = song.id,
                            mode = docWithOffset.mode.name,
                            source = docWithOffset.source.name,
                            rawContent = rawText,
                            normalizedJson = LyricsDocumentCodec.encode(docWithOffset),
                            offsetMs = effectiveOffset,
                            sourceFileUri = sidecarUri
                        )
                    )
                    return@withContext docWithOffset
                }
            }
        }

        LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)
    }

    suspend fun searchOnline(song: SongEntity, customQuery: String? = null): Result<List<OnlineLyricsCandidate>> {
        val query = customQuery?.takeIf { it.isNotBlank() } ?: song.title
        return onlineClient.search(query, song.durationMs)
    }

    suspend fun applyOnlineCandidate(songId: Long, candidate: OnlineLyricsCandidate): LyricsDocument =
        withContext(Dispatchers.IO) {
            val raw = candidate.syncedLyrics?.takeIf { it.isNotBlank() }
                ?: candidate.plainLyrics.orEmpty()
            val parsed = LrcLyricsParser.parseAuto(raw, LyricsSource.ONLINE_LRCLIB)
            dao.upsertSongLyrics(
                SongLyricsEntity(
                    songId = songId,
                    mode = parsed.mode.name,
                    source = LyricsSource.ONLINE_LRCLIB.name,
                    rawContent = raw,
                    normalizedJson = LyricsDocumentCodec.encode(parsed),
                    offsetMs = parsed.offsetMs,
                    sourceFileUri = null
                )
            )
            parsed
        }

    suspend fun saveManualLyrics(songId: Long, rawText: String, offsetMs: Long): LyricsDocument =
        withContext(Dispatchers.IO) {
            val parsed = LrcLyricsParser.parseAuto(rawText, LyricsSource.MANUAL)
                .copy(offsetMs = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS))
            if (!parsed.hasLyrics) {
                dao.deleteSongLyrics(songId)
                return@withContext LyricsDocument(mode = LyricsMode.NONE, source = LyricsSource.NONE)
            }
            dao.upsertSongLyrics(
                SongLyricsEntity(
                    songId = songId,
                    mode = parsed.mode.name,
                    source = LyricsSource.MANUAL.name,
                    rawContent = rawText,
                    normalizedJson = LyricsDocumentCodec.encode(parsed),
                    offsetMs = parsed.offsetMs,
                    sourceFileUri = null
                )
            )
            parsed
        }

    suspend fun updateOffset(songId: Long, offsetMs: Long) = withContext(Dispatchers.IO) {
        val clamped = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        val existing = dao.getSongLyrics(songId) ?: return@withContext
        val decoded = LyricsDocumentCodec.decode(existing.normalizedJson)?.copy(offsetMs = clamped)
        if (decoded != null) {
            dao.upsertSongLyrics(
                existing.copy(
                    offsetMs = clamped,
                    normalizedJson = LyricsDocumentCodec.encode(decoded),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        } else {
            dao.updateSongLyricsOffset(songId, clamped)
        }
    }

    suspend fun clearLyrics(songId: Long) = withContext(Dispatchers.IO) {
        dao.deleteSongLyrics(songId)
    }

    companion object {
        const val MIN_OFFSET_MS = -5_000L
        const val MAX_OFFSET_MS = 5_000L

        private suspend fun defaultByteLoader(context: Context, uriString: String): ByteArray? =
            withContext(Dispatchers.IO) {
                if (uriString.startsWith(LibraryScanner.ASSET_URI_PREFIX)) {
                    val assetPath = uriString.removePrefix(LibraryScanner.ASSET_URI_PREFIX)
                    context.assets.open(assetPath).use { it.readBytes() }
                } else {
                    context.contentResolver.openInputStream(Uri.parse(uriString))?.use { it.readBytes() }
                }
            }
    }
}
