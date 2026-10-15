package jp.tokan.bitperfect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ネットラジオ：国の人気局・お気に入り・名前順（索引つき）、局名やジャンルで世界中を検索。
 * 再生はこのアプリのデコーダーで行うため、USB DAC へは他の音源と同じ経路（ミキサーを通らない設定）で出る。
 */
@Composable
fun RadioHome(nav: LibNav, state: LazyListState) {
    var searching by rememberSaveable { mutableStateOf(false) }
    var q by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    var view by rememberSaveable { mutableStateOf("popular") } // popular / favorites / az
    var script by rememberSaveable { mutableStateOf("") }
    var byRegion by rememberSaveable { mutableStateOf(false) } // 分類：false＝名前、true＝地域
    var regionSheet by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    val region = Podcasts.region
    val focus = LocalFocusManager.current
    val focusReq = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val azState = rememberLazyListState()

    val popular by produceState<Result<List<Station>>?>(null, region, reload) {
        value = null
        value = withContext(Dispatchers.IO) { runCatching { Radio.popular(region) } }
    }
    val results by produceState<Result<List<Station>>?>(null, submitted) {
        value = null
        if (submitted.isNotBlank()) value = withContext(Dispatchers.IO) { runCatching { Radio.search(submitted) } }
    }
    LaunchedEffect(searching) { if (searching) runCatching { focusReq.requestFocus() } }

    val play: (List<Station>, Int) -> Unit = { list, i ->
        list.forEach(Radio::register)
        nav.play(list.map { it.toTrack() }, i, false)
        scope.launch(Dispatchers.IO) { Radio.click(list[i]) }
    }

    Column(Modifier.fillMaxSize()) {
        if (!searching) ScreenTitle("Radio") {
            TextButton(onClick = { regionSheet = true }) { androidx.compose.material3.Text("${Podcasts.flag(region)}  ${region.uppercase()}") }
            IconButton(onClick = { searching = true }) { Icon(Icons.Search, "Search") }
        } else Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { searching = false; q = ""; submitted = ""; focus.clearFocus() }) { Icon(Icons.Back, "Close search") }
            OutlinedTextField(
                q, { q = it }, Modifier.weight(1f).focusRequester(focusReq),
                placeholder = { Text("Station, genre or city") }, singleLine = true,
                trailingIcon = { if (q.isNotEmpty()) IconButton(onClick = { q = ""; submitted = "" }) { Icon(Icons.Close, "Clear") } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (q.isNotBlank()) { submitted = q.trim(); focus.clearFocus() } }),
                shape = MaterialTheme.shapes.extraLarge,
            )
        }

        if (searching) {
            val r = results
            when {
                submitted.isBlank() -> Hint("Search stations around the world by name, genre (jazz, news…) or city.")
                r == null -> Loading()
                r.isFailure -> Hint("⚠ " + (r.exceptionOrNull()?.message ?: ""))
                r.getOrThrow().isEmpty() -> Hint("No results")
                else -> Indexed(r.getOrThrow(), byRegion, { byRegion = it }, script, { script = it }, rememberLazyListState(), play)
            }
        } else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = view == "popular", onClick = { view = "popular" }, label = { FitText("Popular") })
                FilterChip(selected = view == "favorites", onClick = { view = "favorites" }, label = { FitText(I18n.f("Favorites ({0})", Radio.favorites.size)) })
                FilterChip(selected = view == "az", onClick = { view = "az" }, label = { FitText("By name") })
                InfoButton("Radio", tr("Live internet radio from the open Radio Browser directory (radio-browser.info). Stations that stream MP3 or AAC are shown.") +
                    "\n\n" + tr("Playback uses this app's own decoder, so it goes to your USB DAC the same way as your music."))
            }
            when (view) {
                "favorites" ->
                    if (Radio.favorites.isEmpty()) Hint("Tap ☆ on a station to add it here.")
                    else Indexed(Radio.favorites.toList(), byRegion, { byRegion = it }, script, { script = it }, azState, play)
                else -> {
                    val p = popular
                    when {
                        p == null -> Loading()
                        p.isFailure -> Column(Modifier.padding(20.dp)) {
                            Text("⚠ " + (p.exceptionOrNull()?.message ?: ""))
                            TextButton(onClick = { reload++ }) { Text("Retry") }
                        }
                        p.getOrThrow().isEmpty() -> Hint("No stations listed for this region.")
                        view == "az" -> Indexed(p.getOrThrow(), byRegion, { byRegion = it }, script, { script = it }, azState, play)
                        else -> LazyColumn(state = state, contentPadding = PaddingValues(bottom = 16.dp)) {
                            stationItems(p.getOrThrow(), ranked = true, play = play)
                        }
                    }
                }
            }
        }
    }
    if (regionSheet) RegionSheet { regionSheet = false }
}

/**
 * 索引つき一覧。分類を「名前」（曲・アルバムと同じ：文字の種類＋文字の区切り）と
 * 「地域」（横並びタブ＝世界の 9 地域、縦並びタブ＝国旗）で切り替えられる。
 */
@Composable
private fun Indexed(
    list: List<Station>, byRegion: Boolean, onByRegion: (Boolean) -> Unit, script: String, onScript: (String) -> Unit,
    st: LazyListState, play: (List<Station>, Int) -> Unit,
) {
    var area by rememberSaveable { mutableStateOf("") }
    val idx = remember(list, script, area, byRegion, I18n.lang) {
        if (!byRegion) IndexedNames.build(list, { it.name }, script)
        else {
            val col = java.text.Collator.getInstance(I18n.locale())
            val cmp = Comparator<Station> { x, y ->
                col.compare(Podcasts.regionName(x.country.lowercase()), Podcasts.regionName(y.country.lowercase())).takeIf { it != 0 } ?: col.compare(x.name, y.name)
            }
            val known = Podcasts.regions.toSet()
            val groups = Podcasts.regionGroups.map { (g, cs) -> g to list.filter { it.country.lowercase() in cs }.sortedWith(cmp) } +
                ("Other" to list.filter { it.country.lowercase() !in known }.sortedWith(cmp))
            IndexedNames.byGroups(groups, area) { if (it.country.isEmpty()) "?" else Podcasts.flag(it.country) }
        }
    }
    val scope = rememberCoroutineScope()
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Sort by", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilterChip(selected = !byRegion, onClick = { onByRegion(false); scope.launch { st.scrollToItem(0) } }, label = { FitText("Name") })
            FilterChip(selected = byRegion, onClick = { onByRegion(true); scope.launch { st.scrollToItem(0) } }, label = { FitText("Region") })
        }
        ScriptTabs(idx.scripts, idx.script) {
            if (byRegion) area = it else onScript(it)
            scope.launch { st.scrollToItem(0) }
        }
        IndexedList(idx, st, header = 0) { stationItems(idx.items, ranked = false, play = play) }
    }
}

private fun LazyListScope.stationItems(list: List<Station>, ranked: Boolean, play: (List<Station>, Int) -> Unit) {
    itemsIndexed(list, key = { i, s -> "$i/${s.id}" }) { i, s -> StationRow(s, if (ranked) i + 1 else null) { play(list, i) } }
}

@Composable
private fun StationRow(s: Station, rank: Int?, onClick: () -> Unit) {
    var fav by remember(s.id) { mutableStateOf(Radio.isFavorite(s)) }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (rank != null) Text("$rank", Modifier.width(30.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AlbumArt(0, Modifier.size(48.dp), 8.dp, artUrl = s.favicon)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            androidx.compose.material3.Text(s.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            androidx.compose.material3.Text(
                listOf(s.tags.split(',').take(2).joinToString(", ") { it.trim() }, listOf(s.codec, if (s.bitrate > 0) "${s.bitrate}k" else "").filter { it.isNotEmpty() }.joinToString(" "))
                    .filter { it.isNotBlank() }.joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { Radio.toggleFavorite(s); fav = Radio.isFavorite(s) }) {
            androidx.compose.material3.Text(if (fav) "★" else "☆", style = MaterialTheme.typography.titleLarge,
                color = if (fav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Loading() = Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

@Composable
private fun Hint(msg: String) =
    Text(msg, Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
