package it.parrocchia.coro.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import it.parrocchia.coro.domain.karaoke.KaraokeClientInfo
import it.parrocchia.coro.domain.karaoke.KaraokeServerUiState
import it.parrocchia.coro.ui.theme.CoroColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KaraokeControlSheet(
    state: KaraokeServerUiState,
    onToggleServer: (Boolean) -> Unit,
    onToggleBlackout: (Boolean) -> Unit,
    onRegenerateToken: () -> Unit,
    onSetClientAllowed: (clientId: String, allowed: Boolean) -> Unit,
    onRemoveClient: (clientId: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = CoroColors.Surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Wifi,
                    contentDescription = null,
                    tint = if (state.isRunning) CoroColors.PlayedAccent else CoroColors.TextSecondary,
                    modifier = Modifier.size(28.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Karaoke Live (Coristi)",
                        style = MaterialTheme.typography.headlineSmall,
                        color = CoroColors.Gold
                    )
                    Text(
                        text = if (state.isRunning) {
                            "${state.connectedCount} connessi sulla rete Wi-Fi locale"
                        } else {
                            "Server spento · attiva per far collegare il coro"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = CoroColors.TextSecondary
                    )
                }
                Switch(
                    checked = state.isRunning,
                    onCheckedChange = onToggleServer
                )
            }

            if (!state.errorMessage.isNullOrBlank()) {
                Text(
                    text = state.errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = CoroColors.StopRedFill,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CoroColors.StopRed.copy(alpha = 0.16f))
                        .padding(12.dp)
                )
            }

            if (state.isRunning && !state.joinUrl.isNullOrBlank()) {
                // Card QR Code
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(CoroColors.SurfaceElevated)
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Inquadra il QR per accedere ai testi",
                        style = MaterialTheme.typography.titleMedium,
                        color = CoroColors.TextPrimary
                    )
                    Box(
                        modifier = Modifier
                            .size(212.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                            .padding(14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        QrCodeCanvas(
                            content = state.joinUrl,
                            modifier = Modifier.size(184.dp)
                        )
                    }
                    Text(
                        text = "Codice sessione: ${state.sessionToken}",
                        style = MaterialTheme.typography.titleMedium,
                        color = CoroColors.Gold,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = state.joinUrl,
                        style = MaterialTheme.typography.bodyMedium,
                        color = CoroColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    OutlinedButton(
                        onClick = onRegenerateToken,
                        modifier = Modifier.heightIn(min = 42.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Rigenera codice QR")
                    }
                }

                // Comando Oscura Schermi
                Button(
                    onClick = { onToggleBlackout(!state.isBlackout) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.isBlackout) CoroColors.Gold else CoroColors.SurfaceElevated,
                        contentColor = if (state.isBlackout) Color(0xFF1A1204) else CoroColors.TextPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.DarkMode, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (state.isBlackout) {
                            "Riattiva schermi coristi"
                        } else {
                            "Oscura schermi (Omelia / Letture)"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            HorizontalDivider(color = CoroColors.Border)

            Text(
                text = "Dispositivi registrati (${state.clients.size})",
                style = MaterialTheme.typography.titleMedium,
                color = CoroColors.TextPrimary
            )

            if (state.clients.isEmpty()) {
                Text(
                    text = "Nessun corista collegato ancora. Attiva il server e mostra il QR code prima della Messa.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = CoroColors.TextSecondary
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.clients.forEach { client ->
                        KaraokeClientRow(
                            client = client,
                            onToggleAllowed = { onSetClientAllowed(client.clientId, !client.isAllowed) },
                            onRemove = { onRemoveClient(client.clientId) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Text("Chiudi")
            }
        }
    }
}

@Composable
private fun KaraokeClientRow(
    client: KaraokeClientInfo,
    onToggleAllowed: () -> Unit,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CoroColors.SurfaceElevated)
            .border(
                width = 1.dp,
                color = if (client.isConnected) CoroColors.PlayedAccent.copy(alpha = 0.5f) else CoroColors.Border,
                shape = RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !client.isAllowed -> CoroColors.StopRedFill
                        client.isConnected -> CoroColors.PlayedAccent
                        else -> CoroColors.TextSecondary.copy(alpha = 0.5f)
                    }
                )
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = client.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = CoroColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val meta = buildList {
                if (!client.section.isNullOrBlank()) add(client.section)
                add(
                    when {
                        !client.isAllowed -> "Bloccato"
                        client.isConnected -> "Connesso"
                        else -> "Offline"
                    }
                )
            }.joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.bodyMedium,
                color = CoroColors.TextSecondary
            )
        }
        IconButton(onClick = onToggleAllowed) {
            Icon(
                imageVector = if (client.isAllowed) Icons.Default.Block else Icons.Default.CheckCircle,
                contentDescription = if (client.isAllowed) "Blocca dispositivo" else "Sblocca dispositivo",
                tint = if (client.isAllowed) CoroColors.FadeAmberFill else CoroColors.PlayedAccent
            )
        }
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = Icons.Default.DeleteOutline,
                contentDescription = "Rimuovi dispositivo",
                tint = CoroColors.TextSecondary
            )
        }
    }
}

@Composable
private fun QrCodeCanvas(
    content: String,
    modifier: Modifier = Modifier
) {
    val matrix = remember(content) {
        runCatching {
            val hints = mapOf(EncodeHintType.MARGIN to 0)
            QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 64, 64, hints)
        }.getOrNull()
    }

    Canvas(modifier = modifier) {
        val m = matrix ?: return@Canvas
        val cols = m.width
        val rows = m.height
        val cellW = size.width / cols.toFloat()
        val cellH = size.height / rows.toFloat()
        for (y in 0 until rows) {
            for (x in 0 until cols) {
                if (m.get(x, y)) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(x * cellW, y * cellH),
                        size = Size(cellW + 0.5f, cellH + 0.5f)
                    )
                }
            }
        }
    }
}
