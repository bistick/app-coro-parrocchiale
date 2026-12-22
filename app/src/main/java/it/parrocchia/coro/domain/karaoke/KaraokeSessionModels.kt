package it.parrocchia.coro.domain.karaoke

data class KaraokeClientInfo(
    val clientId: String,
    val displayName: String,
    val section: String? = null,
    val isConnected: Boolean = false,
    val isAllowed: Boolean = true,
    val lastSeenAtMs: Long = 0L
)

data class KaraokeClientAuthResult(
    val accepted: Boolean,
    val reason: String? = null,
    val normalizedName: String = ""
)

data class KaraokeServerUiState(
    val isRunning: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val hostAddress: String? = null,
    val joinUrl: String? = null,
    val sessionToken: String = "",
    val isBlackout: Boolean = false,
    val connectedCount: Int = 0,
    val clients: List<KaraokeClientInfo> = emptyList(),
    val errorMessage: String? = null
) {
    companion object {
        const val DEFAULT_PORT = 8845
    }
}
