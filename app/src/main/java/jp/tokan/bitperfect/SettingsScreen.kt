package jp.tokan.bitperfect

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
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

        // 出力先とサウンド（音の処理）は再生画面の②の面へ移した（版 146）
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
        item {
            var on by remember { mutableStateOf(ArtistPhotos.enabled(ctx)) }
            SwitchRow(Icons.Person, "Artist photos", "From Deezer, by artist name", on) { v -> on = v; ArtistPhotos.setEnabled(ctx, v); if (v) ArtistPhotos.forgetMissing(ctx) }
        }
        item {
            // CD の取り込み・主題歌の確認などをスタンバイ中も続けるため
            var free by remember { mutableStateOf(RipService.unrestricted(ctx)) }
            androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { free = RipService.unrestricted(ctx); kotlinx.coroutines.delay(1500) } }
            SettingRow(Icons.Disc, "Keep working in standby", tr(if (free) "On (battery optimization off)" else "Off — tap to allow"),
                onClick = { if (free) runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } else RipService.askUnrestricted(ctx) })
        }

        // 歌詞の訳：使う翻訳サービスの鍵（利用者のもの。アプリには埋め込まない）
        item { GroupLabel("AI and translation") }
        item {
            var prov by remember { mutableStateOf(LyricsTranslate.provider(ctx)) }
            var edit by remember { mutableStateOf<String?>(null) }
            SettingRow(Icons.Globe, "Translation service", prov + if (prov == "MyMemory") " · " + tr("free, up to 5,000 characters a day") else "", onClick = { edit = "deepl" }) { Chevron() }
            edit?.let { _ ->
                val names = listOf("deepl", "claude", "openaiUrl", "openai", "openaiModel", "gemini")
                val v = remember { androidx.compose.runtime.mutableStateMapOf<String, String>().apply { names.forEach { put(it, LyricsTranslate.get(ctx, it)) } } }
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { edit = null },
                    confirmButton = { androidx.compose.material3.TextButton(onClick = { LyricsTranslate.set(ctx, v.toMap()); prov = LyricsTranslate.provider(ctx); edit = null }) { Text("Save") } },
                    dismissButton = { androidx.compose.material3.TextButton(onClick = { edit = null }) { Text("Cancel") } },
                    title = { Text("Translation service") },
                    text = {
                        Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            Text("Lines in another language get a translation in the app’s language. Only the lyric lines are sent. Services with a key are tried from the top; with no key, the free MyMemory service is used.",
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                            @Composable fun Field(key: String, label: String, hint: String? = null) =
                                androidx.compose.material3.OutlinedTextField(v[key].orEmpty(), { v[key] = it }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true,
                                    label = { Text(label) }, placeholder = hint?.let { h -> { androidx.compose.material3.Text(h) } })
                            Field("deepl", "DeepL API key (free: 500,000 characters a month)")
                            Field("claude", "Claude API key (Anthropic)")
                            Text("OpenAI-compatible service (OpenAI, OpenRouter, Groq, DeepSeek, Mistral…)", Modifier.padding(top = 12.dp),
                                style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
                            Field("openaiUrl", "Address", LyricsTranslate.OPENAI_URL)
                            Field("openai", "API key")
                            Field("openaiModel", "Model name", "gpt-…")
                            Field("gemini", "Gemini API key")
                            // AI の使い道（鍵があるときだけ効く）
                            var useTiming by remember { mutableStateOf(AiClient.useFor(ctx, "timing")) }
                            var useLists by remember { mutableStateOf(AiClient.useFor(ctx, "playlists")) }
                            Text("Use the AI keys for", Modifier.padding(top = 12.dp), style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                androidx.compose.material3.Checkbox(useTiming, { useTiming = it; AiClient.setUseFor(ctx, "timing", it) })
                                Text("Lyric timing — sends the song’s vocals (OpenAI / Groq transcription, or Gemini)", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                androidx.compose.material3.Checkbox(useLists, { useLists = it; AiClient.setUseFor(ctx, "playlists", it) })
                                Text("Theme playlists and artists’ countries — sends song titles and artist names", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                            }
                            Text("Generative AI services charge or count usage against your own key. Gemini’s free tier may use what is sent to improve Google’s products.", Modifier.padding(top = 6.dp),
                                style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
                        }
                    },
                )
            }
        }

        item { GroupLabel("About") }
        item {
            SettingRow(Icons.Tune, "Text and background colors", tr(if (AppColors.bg == 0 && AppColors.fg == 0) "Standard (wallpaper colors)" else "Custom"), onClick = { sheet = "colors" }) { Chevron() }
        }
        item {
            SettingRow(Icons.Globe, "Language", I18n.languages.firstOrNull { it.first == I18n.mode }?.second ?: tr("System default"), onClick = { sheet = "language" }) { Chevron() }
        }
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
