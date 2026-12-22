package it.parrocchia.coro.data.karaoke

import it.parrocchia.coro.domain.karaoke.OnlineLyricsCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Client leggero per ricerca testi sincronizzati su LRCLIB (API aperta, senza API key).
 */
class OnlineLyricsClient(
    private val httpGet: suspend (url: String) -> String = ::defaultHttpGet
) {
    private val json = Json {
        ignoreUnknownKeys = true
    }

    suspend fun search(query: String, targetDurationMs: Long = 0L): Result<List<OnlineLyricsCandidate>> =
        runCatching {
            val cleanedQuery = cleanSearchQuery(query)
            require(cleanedQuery.isNotBlank()) { "Inserisci un titolo valido per la ricerca" }
            val encoded = URLEncoder.encode(cleanedQuery, Charsets.UTF_8.name())
            val url = "$LRCLIB_SEARCH_URL?q=$encoded"
            val body = httpGet(url)
            val parsed = json.decodeFromString<List<OnlineLyricsCandidate>>(body)
            rankCandidates(parsed.filter { it.hasAnyLyrics }, targetDurationMs)
        }

    fun cleanSearchQuery(raw: String): String {
        val noExt = raw.substringBeforeLast('.')
        return noExt
            .replaceFirst(Regex("^\\d+[\\s._-]+"), "")
            .replace(Regex("""[\[(](?:karaoke|base|midi|kar|strumentale|instrumental)[\])]""", RegexOption.IGNORE_CASE), "")
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun rankCandidates(
        candidates: List<OnlineLyricsCandidate>,
        targetDurationMs: Long
    ): List<OnlineLyricsCandidate> {
        val targetSec = targetDurationMs / 1000.0
        return candidates.sortedWith(
            compareByDescending<OnlineLyricsCandidate> { it.hasSyncedLyrics }
                .thenBy { candidate ->
                    val dur = candidate.durationSec
                    if (targetSec > 0 && dur != null && dur > 0) abs(dur - targetSec) else 9999.0
                }
        )
    }

    companion object {
        const val LRCLIB_SEARCH_URL = "https://lrclib.net/api/search"
        private const val USER_AGENT = "CoroParrocchiale/2.0 (Android)"
        private const val TIMEOUT_MS = 10_000

        private suspend fun defaultHttpGet(url: String): String = withContext(Dispatchers.IO) {
            val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = connection.responseCode
                check(code in 200..299) { "Risposta LRCLIB HTTP $code" }
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }
    }
}
