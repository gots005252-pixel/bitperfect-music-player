package jp.tokan.bitperfect

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 自動のプレイリスト（編集・CD 書き込みのメニューは出さない）。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SmartListScreen(kind: String, lib: LibState, nav: LibNav) {
    val ctx = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    // テーマの言葉を直す（直したテーマで作り直して開き直す）
    var editTheme by remember { mutableStateOf(false) }
    if (editTheme) NameDialog("Edit theme", kind.removePrefix("theme:"), "Make", { n ->
        editTheme = false
        val t = n.trim()
        if (t.isNotEmpty() && t != kind.removePrefix("theme:")) { ThemeLists.rename(ctx, kind.removePrefix("theme:"), t); nav.back(); nav.go(Route.SmartR("theme:$t")) }
    }, { editTheme = false })
    // 季節・天気：初めて開いたときだけ、天気のためにおおよその位置の許可を尋ねる（断っても季節だけで選ぶ）
    val loc = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { reload++ }
    LaunchedEffect(kind) {
        val p = ctx.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE)
        if (kind == "season" && !p.getBoolean("askedLocation", false) &&
            ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            p.edit().putBoolean("askedLocation", true).apply()
            loc.launch(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
    // 前回作った一覧をすぐ出す。曲の追加・削除・日付の変わり目・Wikipedia の結果が増えたときは、裏で作り直して入れ替える
    val themeVer by ThemeSongs.version.collectAsState()
    val regionVer by ArtistRegion.version.collectAsState()
    val ver = if (kind in setOf("anime", "drama", "film", "cm") || (kind.startsWith("theme:") && ThemeLists.isCm(kind.removePrefix("theme:")))) themeVer
        else if (kind.startsWith("theme:") && ThemeLists.usesRegion(kind.removePrefix("theme:"))) regionVer / 5 + (if (ArtistRegion.running) 0 else 100000) else 0
    var res by remember(kind) { mutableStateOf<SmartLists.Result?>(null) }
    var updating by remember(kind) { mutableStateOf(false) }
    var showLog by remember(kind) { mutableStateOf(false) }
    if (showLog) androidx.compose.material3.ModalBottomSheet(onDismissRequest = { showLog = false }) { PlaylistLogSheet(kind) }
    var handled by remember(kind) { mutableIntStateOf(0) }
    LaunchedEffect(kind, lib.tracks, reload, ver) {
        val all = lib.tracks
        if (all.isEmpty()) { if (!lib.loading) res = SmartLists.build(ctx, kind, all); return@LaunchedEffect }
        val force = reload != handled; handled = reload
        if (force) res = null
        // 保存した一覧をまず出す。古ければ作り直しは SmartLists.ensure に任せる（裏の作り直しと重なっても 1 回だけ作る）
        val s = if (force) null else withContext(Dispatchers.IO) { SmartLists.saved(ctx, kind, all) }
        if (s != null) { res = s.first; if (!s.second) return@LaunchedEffect }
        updating = true
        val r = withContext(Dispatchers.IO) { runCatching { SmartLists.ensure(ctx, kind, all, force) }.getOrDefault(SmartLists.Result(emptyList(), "")) }
        res = r; updating = false
    }
    Column(Modifier.fillMaxSize()) {
        val menu = ArrayList<Pair<String, () -> Unit>>()
        menu += "Refresh" to { reload++ }
        menu += "How this list was made" to { showLog = true }
        if (kind.startsWith("theme:")) {
            menu += "Edit theme" to { editTheme = true }
            menu += "Delete this theme" to { ThemeLists.remove(ctx, kind.removePrefix("theme:")); nav.back() }
        }
        DetailTop(nav, menu)
        Text(SmartLists.title(kind), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (updating && res != null) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp))
        // おすすめは作るのに時間がかかるので、何をしているかを出す（前の一覧を出したまま作り直している）
        if (kind == "recommend" && (updating || res == null)) {
            val prog by Recommend.progress.collectAsState()
            androidx.compose.material3.Text(listOfNotNull(tr("Updating. The list below is the previous one.").takeIf { res != null }, prog.takeIf { it.isNotEmpty() }).joinToString("\n"), Modifier.padding(horizontal = 20.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        val r = res
        if (r == null) { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        if (r.note.isNotEmpty()) androidx.compose.material3.Text(r.note, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 12, overflow = TextOverflow.Ellipsis)
        // 検索の記録（なぜこの曲が選ばれた／選ばれなかったか）をすぐ開けるように
        androidx.compose.material3.TextButton(onClick = { showLog = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(if (r.tracks.isEmpty()) "Why nothing was found (search log)" else "Search log")
        }
        val tracks = r.tracks
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            if (tracks.isNotEmpty()) item { PlayShuffleRow("${countLabel(tracks.size, "song")} · ${totalTime(tracks)}", tracks, nav) }
            itemsIndexed(tracks, key = { i, t -> "$i/${t.uri}" }) { i, t ->
                if (kind == "ranking") TrackRow(t, { nav.play(tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri,
                    leading = { Text("${i + 1}", Modifier.width(40.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold) },
                    secondary = I18n.f("{0} plays", r.counts[t.uri.toString()] ?: 0) + " · " + t.displayArtist)
                else TrackRow(t, { nav.play(tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri,
                    secondary = r.reasons[t.uri.toString()]?.let { "${t.displayArtist} · $it" } ?: t.subtitle)
            }
        }
    }
}
