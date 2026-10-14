package jp.tokan.bitperfect

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Settings, grouped as: where sound goes · how it is processed · where music comes from · about. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(s: UiState, pvm: PlayerEngine, lib: LibState, lvm: LibraryViewModel, nav: LibNav, state: LazyListState) {
    LaunchedEffect(Unit) { if (!lib.dlnaSearched) lvm.discoverDlna() }
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "" }
    var sheet by remember { mutableStateOf<String?>(null) }

    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 24.dp)) {
        item { ScreenTitle("Settings") }

        item { GroupLabel("Output") }
        item {
            SettingRow(if (s.castName != null) Icons.Speaker else Icons.Phone, "Play on", s.castName ?: "This phone", onClick = { sheet = "output" }) { Chevron() }
        }
        item {
            val bitPerfect = s.dacFormats.isNotEmpty()
            SettingRow(
                Icons.Headphones, s.usbName ?: "No device connected",
                when { s.usbName == null -> "Phone speaker"; bitPerfect -> "Bit-perfect ready"; else -> "Via system mixer" },
                active = bitPerfect,
                info = "Output device" to (s.usbDevice ?: tr("Connect a USB DAC, wired headphones or a Bluetooth device.")) +
                    if (bitPerfect) "\n\n" + tr("Bit-perfect formats:") + "\n" + s.dacFormats.joinToString("\n") { "• $it" }
                    else "\n\n" + tr("This device plays through the system mixer (Bluetooth always does)."),
            )
        }

        item { GroupLabel("Sound") }
        item { SoundSettings(s, pvm) }

        item { GroupLabel("Sources") }
        item {
            SettingRow(
                Icons.Server, "Media servers",
                when { lib.dlnaSearching -> "Searching…"; lib.dlnaServers.isEmpty() -> "None found"; else -> countLabel(lib.dlnaServers.size, "server") },
                active = lib.dlnaServers.isNotEmpty(),
                info = "Media servers" to "Play music stored on a NAS or PC (DLNA / UPnP media server) on the same Wi-Fi.",
                onClick = { sheet = "servers" },
            ) { Chevron() }
        }
        item { SettingRow(Icons.Folder, "Open files", null, onClick = nav.openFiles) }
        item { SettingRow(Icons.Note, "Rescan library", countLabel(lib.tracks.size, "song"), onClick = lvm::refresh) }

        item { GroupLabel("About") }
        item {
            SettingRow(Icons.Globe, "Language", when (I18n.mode) { "en" -> "English"; "ja" -> "日本語"; else -> tr("System default") }, onClick = { sheet = "language" }) { Chevron() }
        }
        item { SettingRow(Icons.Info2, "Tokan Player", "$version · ${s.deviceInfo}", active = false) }
    }

    when (sheet) {
        "output" -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
            Column(Modifier.padding(bottom = 32.dp)) {
                SheetTitle("Play on")
                OutputPicker(s, pvm) { sheet = null }
            }
        }
        "language" -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
            Column(Modifier.padding(bottom = 32.dp)) {
                SheetTitle("Language")
                listOf("system" to tr("System default"), "en" to "English", "ja" to "日本語").forEach { (m, label) ->
                    SettingRow(Icons.Globe, label, null, active = I18n.mode == m, onClick = { I18n.choose(m); sheet = null }) {
                        if (I18n.mode == m) androidx.compose.material3.Text("✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        }
        "servers" -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
            Column(Modifier.padding(bottom = 32.dp)) {
                SheetTitle("Media servers")
                lib.dlnaServers.forEach { sv ->
                    SettingRow(Icons.Server, sv.name, runCatching { java.net.URL(sv.location).host }.getOrDefault(""), onClick = {
                        sheet = null; nav.go(Route.DlnaR(sv.location, "0", sv.name))
                    }) { Chevron() }
                }
                SettingRow(Icons.Wifi, if (lib.dlnaSearching) "Searching…" else "Search again", null, active = false, onClick = lvm::discoverDlna) {
                    if (lib.dlnaSearching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}

@Composable
fun GroupLabel(text: String) = Text(
    tr(text).uppercase(), Modifier.padding(start = 20.dp, top = 20.dp, bottom = 4.dp),
    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
)

@Composable
fun SheetTitle(text: String) = Text(
    text, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
)
