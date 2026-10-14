package jp.tokan.bitperfect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ライブラリの「ポッドキャスト」タブ：番組検索と登録番組の一覧。 */
@Composable
fun PodcastTab(nav: LibNav, state: LazyListState) {
    var q by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<Result<List<PodcastShow>>?>(null) }
    var searching by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val doSearch = {
        if (q.isNotBlank() && !searching) {
            searching = true
            scope.launch {
                results = withContext(Dispatchers.IO) { runCatching { Podcasts.search(q) } }
                searching = false
            }
        }
    }
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextField(
                    q, { q = it }, Modifier.weight(1f), placeholder = { Text("番組名・キーワードで検索") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
                )
                if (results != null) TextButton(onClick = { results = null; q = "" }) { Text("閉じる") }
                else TextButton(onClick = { doSearch() }, enabled = q.isNotBlank()) { Text("検索") }
            }
        }
        if (searching) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        val r = results
        if (r != null && !searching) {
            val list = r.getOrNull()
            when {
                list == null -> item { Hint("検索できません: ${r.exceptionOrNull()?.message}（通信状態を確認してください）") }
                list.isEmpty() -> item { Hint("見つかりませんでした") }
                else -> items(list, key = { "s" + it.feedUrl }) { show -> ShowRow(show, nav) }
            }
        } else if (r == null) {
            item { Text("登録した番組", Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall) }
            if (Podcasts.subs.isEmpty()) item {
                Hint("上の検索で番組を探して「登録」すると、ここに並びます。\n再生位置は自動で記録され、次は続きから聴けます。")
            }
            items(Podcasts.subs.toList(), key = { "p" + it.feedUrl }) { show -> ShowRow(show, nav) }
        }
    }
}

@Composable
private fun ShowRow(show: PodcastShow, nav: LibNav) {
    ListRow(
        lead = { AlbumArt(0, Modifier.size(56.dp), 8.dp, artUrl = show.artUrl) },
        title = show.title,
        sub = listOf(show.author, if (Podcasts.isSubscribed(show.feedUrl)) "登録済み" else "").filter { it.isNotEmpty() }.joinToString(" · "),
    ) { nav.go(Route.PodcastR(show.feedUrl, show.title)) }
}

@Composable
private fun Hint(msg: String) =
    Text(msg, Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

/** 番組のエピソード一覧。タップで続きから再生。 */
@Composable
fun PodcastDetail(route: Route.PodcastR, nav: LibNav) {
    var reload by remember { mutableStateOf(0) }
    val feed by produceState<Result<PodcastFeed>?>(null, route, reload) {
        value = withContext(Dispatchers.IO) { runCatching { Podcasts.fetch(route.feedUrl) } }
    }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, listOf("再読み込み" to { reload++ }))
        val r = feed
        when {
            r == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.isFailure -> Column(Modifier.padding(20.dp)) {
                Text(route.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("読み込めません: ${r.exceptionOrNull()?.message}", color = MaterialTheme.colorScheme.error)
                if (Podcasts.isSubscribed(route.feedUrl)) TextButton(onClick = { Podcasts.unsubscribe(route.feedUrl); nav.back() }) { Text("登録を解除") }
            }
            else -> {
                val f = r.getOrThrow()
                val subscribed = Podcasts.isSubscribed(f.show.feedUrl)
                LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                    item {
                        Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            AlbumArt(0, Modifier.size(112.dp), 12.dp, artUrl = f.show.artUrl)
                            Spacer(Modifier.width(16.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(f.show.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                if (f.show.author.isNotEmpty()) Text(f.show.author, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (subscribed) OutlinedButton(onClick = { Podcasts.unsubscribe(f.show.feedUrl) }) { Text("登録済み（解除）") }
                                else Button(onClick = { Podcasts.subscribe(f.show) }) { Text("登録") }
                            }
                        }
                    }
                    item { Text("${f.episodes.size} エピソード", Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (f.episodes.isEmpty()) item { Hint("エピソードがありません") }
                    items(f.episodes.take(300), key = { it.id + it.audioUrl }) { e ->
                        val t = remember(e) { Podcasts.toTrack(f.show, e) }
                        EpisodeRow(e, t, highlighted = t.uri == nav.currentUri) { nav.playEpisode(t) }
                    }
                }
            }
        }
    }
}

private val dateFmt = SimpleDateFormat("yyyy/M/d", Locale.JAPAN)

@Composable
private fun EpisodeRow(e: Episode, t: Track, highlighted: Boolean, onClick: () -> Unit) {
    val key = t.uri.toString()
    val status = when {
        Podcasts.isDone(key) -> "再生済み"
        Podcasts.position(key) > 0 -> "続きから ${fmtTime(Podcasts.position(key))}"
        else -> null
    }
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .background(if (highlighted) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f) else Color.Transparent)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Text(
            e.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = when { highlighted -> MaterialTheme.colorScheme.primary; Podcasts.isDone(key) -> MaterialTheme.colorScheme.onSurfaceVariant; else -> Color.Unspecified },
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal,
        )
        Text(
            listOfNotNull(
                e.pubMs.takeIf { it > 0 }?.let { dateFmt.format(Date(it)) },
                e.durationMs.takeIf { it > 0 }?.let { fmtTime(it) },
                status,
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = if (status != null && !Podcasts.isDone(key)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
