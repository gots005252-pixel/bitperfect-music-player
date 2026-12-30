package jp.tokan.bitperfect

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Row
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
        item { ScreenTitle("Settings", showTop = false) }

        // 音色・音量などの音の設定は再生画面の②の面にある（版 146）
        item { GroupLabel("Playback") }
        item { SettingRow(if (s.castName != null) Icons.Speaker else Icons.Phone, "Play on", s.castName ?: tr("This phone"), active = s.castName != null, onClick = { sheet = "output" }) { Chevron() } }
        item {
            var on by remember { mutableStateOf(AppColors.resumeOnLaunch(ctx)) }
            SwitchRow(Icons.Play, "Play when the app opens", tr("Continues from where you left off. When off, it waits for you to press play."), on) { v -> on = v; AppColors.setResumeOnLaunch(ctx, v) }
        }
        item { SettingRow(Icons.Car, "Resume when connected", tr("Pick your car or earphones to start playing automatically"), onClick = { sheet = "resume" }) { Chevron() } }

        item { GroupLabel("Display") }
        item {
            SettingRow(Icons.Tune, "Text and background colors", tr(if (AppColors.bg != 0 || AppColors.fg != 0) "Custom" else when (AppColors.theme) { AppColors.LIGHT -> "Light"; AppColors.DARK -> "Dark"; else -> "Standard (wallpaper colors)" }), onClick = { sheet = "colors" }) { Chevron() }
        }
        item {
            SettingRow(Icons.Globe, "Language", I18n.languages.firstOrNull { it.first == I18n.mode }?.second ?: tr("System default"), onClick = { sheet = "language" }) { Chevron() }
        }
        item {
            var on by remember { mutableStateOf(ArtistPhotos.enabled(ctx)) }
            SwitchRow(Icons.Person, "Artist photos", "From Deezer, by artist name", on) { v -> on = v; ArtistPhotos.setEnabled(ctx, v); if (v) ArtistPhotos.forgetMissing(ctx) }
        }

        item { GroupLabel("Library") }
        item {
            SettingRow(
                Icons.Server, "Media servers",
                when { lib.dlnaSearching -> "Searching…"; lib.dlnaServers.isEmpty() -> "None found"; else -> countLabel(lib.dlnaServers.size, "server") },
                active = lib.dlnaServers.isNotEmpty(),
                info = "Media servers" to "Play music stored on a NAS or PC (DLNA / UPnP media server) on the same Wi-Fi.",
                onClick = { sheet = "servers" },
            ) { Chevron() }
        }
        item {
            // CD の取り込み・主題歌の確認などをスタンバイ中も続けるため
            var free by remember { mutableStateOf(RipService.unrestricted(ctx)) }
            androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { free = RipService.unrestricted(ctx); kotlinx.coroutines.delay(1500) } }
            SettingRow(Icons.Disc, "Keep working in standby", tr(if (free) "On (battery optimization off)" else "Off — tap to allow"),
                onClick = { if (free) runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } else RipService.askUnrestricted(ctx) })
        }
        item { SettingRow(Icons.Lyrics, "AI and translation", tr("Lyric translation, lyric timing and theme playlists"), onClick = { nav.go(Route.AiR) }) { Chevron() } }

        item { GroupLabel("Backup") }
        item { Column { BackupRows(pvm, lib, lvm) } }

        item { GroupLabel("About") }
        item { SettingRow(Icons.Note, "Playback log", tr("For finding the cause of Bluetooth dropouts and stops"), onClick = { sheet = "log" }) { Chevron() } }
        item { SettingRow(Icons.Info2, "Tuneingam", "$version · ${s.deviceInfo}", active = false) }
    }

    when (sheet) {
        "output" -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
            Column(Modifier.padding(bottom = 32.dp)) {
                SheetTitle("Play on")
                OutputPicker(s, pvm) { sheet = null }
            }
        }
        "resume" -> ModalBottomSheet(onDismissRequest = { sheet = null }) { AutoResumeSheet() }
        "colors" -> ModalBottomSheet(onDismissRequest = { sheet = null }) { ColorPicker(ctx) { sheet = null } }
        "log" -> ModalBottomSheet(onDismissRequest = { sheet = null }) { DiagLogSheet() }
        "language" -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
            SheetTitle("Language")
            // 地域別に 8 分類し、各言語はその言語自身の表記で 2 列の格子に並べる
            val names = I18n.languages.toMap()
            androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 32.dp)) {
                item { LangRow(listOf("system" to tr("System default"))) { I18n.choose(it); sheet = null } }
                I18n.languageGroups.forEach { (group, codes) ->
                    item { GroupLabel(group) }
                    codes.map { it to (names[it] ?: it) }.chunked(2).forEach { row ->
                        item { LangRow(row) { I18n.choose(it); sheet = null } }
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

/** AI と翻訳の鍵・使い道。入力欄が多いので、設定とは別の画面にする（版195）。 */
@Composable
fun AiScreen(nav: LibNav) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        LazyColumn(Modifier.weight(1f).imePadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { SheetTitle("AI and translation") }
        item {
            androidx.compose.material3.Text(tr("Keys are kept only on this phone. Services are used from the top (most accurate first); when one runs out of free credit or quota, the next one is used automatically."),
                Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(AiClient.FIELDS.size) { i ->
            val (key, label, hint) = AiClient.FIELDS[i]
            var v by remember { mutableStateOf(LyricsTranslate.get(ctx, key)) }
            var shown by remember { mutableStateOf(false) }
            val secret = key !in setOf("openaiUrl", "openaiModel")
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                androidx.compose.material3.OutlinedTextField(v, { v = it; LyricsTranslate.set(ctx, mapOf(key to it)); AiClient.clearBlock(ctx, AiClient.providerOf(key)) },
                    Modifier.fillMaxWidth(), singleLine = true, label = { Text(label) },
                    placeholder = hint?.let { h -> { androidx.compose.material3.Text(h) } },
                    visualTransformation = if (secret && !shown) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    trailingIcon = if (secret && v.isNotEmpty()) ({ androidx.compose.material3.TextButton(onClick = { shown = !shown }) { Text(if (shown) "Hide" else "Show") } }) else null)
                if (secret && v.isNotEmpty()) AiClient.status(ctx, AiClient.providerOf(key))?.let { st ->
                    androidx.compose.material3.Text(st, Modifier.padding(start = 4.dp, top = 2.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
        item {
            var useTiming by remember { mutableStateOf(AiClient.useFor(ctx, "timing")) }
            var useLists by remember { mutableStateOf(AiClient.useFor(ctx, "playlists")) }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text("Use the AI keys for", style = MaterialTheme.typography.labelMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(useTiming, { useTiming = it; AiClient.setUseFor(ctx, "timing", it) })
                    Text("Lyric timing — sends the song’s vocals (OpenAI / Groq transcription, or Gemini)", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(useLists, { useLists = it; AiClient.setUseFor(ctx, "playlists", it) })
                    Text("Theme playlists and artists’ countries — sends song titles and artist names", style = MaterialTheme.typography.bodySmall)
                }
                Text("Order — translation: DeepL → Claude → OpenAI-compatible → Gemini → MyMemory (free, no key). Playlists: Claude → OpenAI-compatible → Gemini. Lyric timing: Groq (free Whisper) → OpenAI-compatible transcription → Gemini. Usage is charged or counted on your own key; Gemini’s free tier may use what is sent to improve Google’s products.",
                    Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        }
    }
}

@Composable
fun GroupLabel(text: String) = FitText(
    tr(text).uppercase(), Modifier.padding(start = 20.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold, translate = false,
)

@Composable
fun SheetTitle(text: String) = Text(
    text, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
)

/** 言語の選択肢 1 行（2 列）。 */
@Composable
private fun LangRow(row: List<Pair<String, String>>, onPick: (String) -> Unit) {
    androidx.compose.foundation.layout.Row(Modifier.padding(vertical = 3.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
        row.forEach { (m, label) ->
            val sel = I18n.mode == m
            androidx.compose.material3.Surface(
                onClick = { onPick(m) },
                shape = MaterialTheme.shapes.medium,
                color = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.weight(1f),
            ) {
                androidx.compose.material3.Text(
                    label, Modifier.padding(horizontal = 14.dp, vertical = 14.dp), maxLines = 1,
                    color = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
        if (row.size == 1) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
    }
}
