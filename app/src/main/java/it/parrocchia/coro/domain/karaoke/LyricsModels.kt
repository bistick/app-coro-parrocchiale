package it.parrocchia.coro.domain.karaoke

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class LyricsMode(val shortLabel: String) {
    SYLLABLE("KAR"),
    LINE("LRC"),
    STATIC("Testo"),
    NONE("Assente");

    companion object {
        fun fromCode(code: String?): LyricsMode =
            entries.firstOrNull { it.name == code } ?: NONE
    }
}

@Serializable
enum class LyricsSource(val displayLabel: String) {
    EMBEDDED_KAR("KAR incorporato"),
    SIDECAR_LRC("File .lrc"),
    SIDECAR_TXT("File .txt"),
    ONLINE_LRCLIB("LRCLIB online"),
    MANUAL("Manuale"),
    NONE("Nessuno");

    companion object {
        fun fromCode(code: String?): LyricsSource =
            entries.firstOrNull { it.name == code } ?: NONE
    }
}

@Serializable
data class LyricsSpan(
    val startMs: Long,
    val endMs: Long? = null,
    val text: String
)

@Serializable
data class LyricsLine(
    val startMs: Long? = null,
    val endMs: Long? = null,
    val text: String,
    val spans: List<LyricsSpan> = emptyList(),
    val isParagraphStart: Boolean = false
)

@Serializable
data class LyricsDocument(
    val mode: LyricsMode = LyricsMode.NONE,
    val source: LyricsSource = LyricsSource.NONE,
    val lines: List<LyricsLine> = emptyList(),
    val offsetMs: Long = 0L
) {
    val hasLyrics: Boolean
        get() = mode != LyricsMode.NONE && lines.isNotEmpty()

    fun previewText(maxLines: Int = 3): String =
        lines.take(maxLines).joinToString("\n") { it.text }.trim()
}

@Serializable
data class OnlineLyricsCandidate(
    val id: Long,
    val trackName: String,
    val artistName: String,
    val albumName: String? = null,
    @SerialName("duration") val durationSec: Double? = null,
    val syncedLyrics: String? = null,
    val plainLyrics: String? = null
) {
    val hasSyncedLyrics: Boolean
        get() = !syncedLyrics.isNullOrBlank()

    val hasAnyLyrics: Boolean
        get() = hasSyncedLyrics || !plainLyrics.isNullOrBlank()
}

object LyricsDocumentCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(document: LyricsDocument): String = json.encodeToString(document)

    fun decode(raw: String?): LyricsDocument? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<LyricsDocument>(raw) }.getOrNull()
    }
}
