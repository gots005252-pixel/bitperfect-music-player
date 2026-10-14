package jp.tokan.bitperfect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Settings: where the sound goes (output device), how it is processed (sound),
 * and where music comes from besides this phone (home media servers).
 */
@Composable
fun SettingsScreen(s: UiState, pvm: PlayerEngine, lib: LibState, lvm: LibraryViewModel, nav: LibNav, state: LazyListState) {
    LaunchedEffect(Unit) { if (!lib.dlnaSearched) lvm.discoverDlna() }
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "" }
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 24.dp)) {
        item { ScreenTitle("Settings") }

        // ---- Output ----
        item { SectionLabel("Output") }
        item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val dot = when { s.usbName == null -> MaterialTheme.colorScheme.outline; s.dacFormats.isNotEmpty() -> Color(0xFF34C759); else -> Color(0xFFFFB020) }
                        Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
                        Spacer(Modifier.width(10.dp))
                        Text(s.usbName ?: "No output device", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        when {
                            s.usbName == null -> "Connect a USB DAC, headphones or a Bluetooth device. Without one, the app asks before using the phone speaker."
                            s.dacFormats.isNotEmpty() -> "Bit-perfect capable: audio can bypass the system mixer."
                            else -> "Plays through the system mixer (Bluetooth and some DACs always do)."
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (s.dacFormats.isNotEmpty()) {
                        Text("Bit-perfect formats", style = MaterialTheme.typography.labelLarge)
                        s.dacFormats.take(8).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                        if (s.dacFormats.size > 8) Text("…and ${s.dacFormats.size - 8} more", style = MaterialTheme.typography.bodySmall)
                    }
                    if (s.current != null && s.route.isNotEmpty()) Text("Now: ${s.route}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        item { SectionLabel("Play on") }
        item { OutputPicker(s, pvm) }

        // ---- Sound ----
        item { SectionLabel("Sound") }
        item { SoundSettings(s, pvm) }

        // ---- Home media servers ----
        item {
            Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionLabel("Home media servers (DLNA)") }
                if (lib.dlnaSearching) CircularProgressIndicator(Modifier.size(20.dp).padding(end = 8.dp), strokeWidth = 2.dp)
                else TextButton(onClick = lvm::discoverDlna) { Text("Scan") }
            }
        }
        item {
            Text(
                "Play music stored on a NAS or PC on the same Wi-Fi.",
                Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (lib.dlnaSearched && !lib.dlnaSearching && lib.dlnaServers.isEmpty()) item {
            Text(
                "No servers found. Make sure the media server (DLNA) feature is on and the phone is on the same Wi-Fi.",
                Modifier.padding(20.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(lib.dlnaServers, key = { it.location }) { sv ->
            ListRow(lead = { IconBox(Icons.Folder, accent = true) }, title = sv.name, sub = runCatching { java.net.URL(sv.location).host }.getOrDefault("")) {
                nav.go(Route.DlnaR(sv.location, "0", sv.name))
            }
        }

        // ---- Library ----
        item { SectionLabel("Library") }
        item { ListRow(lead = { IconBox(Icons.Add) }, title = "Open files…", sub = "Play files that aren’t in the music library") { nav.openFiles() } }
        item { ListRow(lead = { IconBox(Icons.Queue) }, title = "Rescan library", sub = "Look for new music on this device") { lvm.refresh() } }

        // ---- About ----
        item { SectionLabel("About") }
        item {
            Text(
                "Tokan Player $version\n${s.deviceInfo}",
                Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
