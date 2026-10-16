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
import androidx.compose.runtime.produceState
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
@Composable
fun SmartListScreen(kind: String, lib: LibState, nav: LibNav) {
    val ctx = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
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
    val res by produceState<SmartLists.Result?>(null, kind, lib.tracks, reload) {
        value = null
        value = withContext(Dispatchers.IO) { runCatching { SmartLists.build(ctx, kind, lib.tracks) }.getOrDefault(SmartLists.Result(emptyList(), "")) }
    }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, listOf("Refresh" to { reload++ }))
        Text(SmartLists.title(kind), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val r = res
        if (r == null) { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        if (r.note.isNotEmpty()) androidx.compose.material3.Text(r.note, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 6, overflow = TextOverflow.Ellipsis)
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
