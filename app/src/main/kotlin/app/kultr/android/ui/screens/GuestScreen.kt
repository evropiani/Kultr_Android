package app.kultr.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.AppGraph
import app.kultr.android.ui.components.ArtworkFill
import app.kultr.android.ui.components.Pill
import app.kultr.android.ui.player.ArtworkBackdrop
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.util.t

/** What there is to see on a phone that has no music of its own and is connected with a code. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GuestScreen(graph: AppGraph, onSignIn: () -> Unit) {
    val colors = Kultr.colors
    val devices by graph.devices.state.collectAsStateWithLifecycle()
    val state by graph.player.state.collectAsStateWithLifecycle()
    val connected = t("Connected with %@", devices.visits.joinToString(", ") { it.peer.name })
    val song = state.current
    Box(Modifier.fillMaxSize()) {
        ArtworkBackdrop(song?.artworkId)
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (song != null) {
                ArtworkFill(song.artworkId, Modifier.widthIn(max = 360.dp).fillMaxWidth().aspectRatio(1f), shape = RoundedCornerShape(Kultr.radii.xl), pixels = 800)
                Spacer(Modifier.height(24.dp))
                Text(song.title, style = MaterialTheme.typography.headlineSmall, color = colors.ink, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Text(
                    listOfNotNull(song.artist, song.album).filter { it.isNotEmpty() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.ink2,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(connected, style = MaterialTheme.typography.bodySmall, color = colors.ink3, textAlign = TextAlign.Center)
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    IconButton(onClick = { graph.player.previous() }, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.Rounded.SkipPrevious, contentDescription = t("Previous"), tint = colors.ink, modifier = Modifier.size(36.dp))
                    }
                    IconButton(onClick = { graph.player.toggle() }, modifier = Modifier.size(72.dp)) {
                        Icon(
                            if (state.isActive) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (state.isActive) t("Pause") else t("Play"),
                            tint = colors.ink,
                            modifier = Modifier.size(52.dp),
                        )
                    }
                    IconButton(onClick = { graph.player.next() }, modifier = Modifier.size(56.dp)) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = t("Next"), tint = colors.ink, modifier = Modifier.size(36.dp))
                    }
                }
            } else {
                Icon(Icons.Rounded.Devices, contentDescription = null, tint = colors.accent, modifier = Modifier.size(64.dp))
                Spacer(Modifier.height(20.dp))
                Text(connected, style = MaterialTheme.typography.headlineSmall, color = colors.ink, textAlign = TextAlign.Center)
                Spacer(Modifier.height(10.dp))
                Text(
                    t("Pick this device under Konnekt over there, and the music plays here. Keep Kultr open."),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.ink2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 420.dp),
                )
            }
            Spacer(Modifier.height(28.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Pill(t("Konnekt"), icon = Icons.Rounded.Devices, accent = true, onClick = { graph.devices.sheetOpen.value = true })
                Pill(t("Sign in to a server"), icon = Icons.Rounded.Dns, onClick = onSignIn)
            }
        }
    }
}
