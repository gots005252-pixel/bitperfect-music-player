package jp.tokan.bitperfect

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.rememberLazyListState
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Podcasts home: your shows and top charts as artwork tiles, a region picker (flags), and search behind the 🔍 icon.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodcastHome(nav: LibNav, state: LazyListState) {
    var searching by rememberSaveable { mutableStateOf(false) }
    var q by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }          // query of the full result list ("" = none)
    var suggestions by remember { mutableStateOf<List<PodcastShow>>(emptyList()) }
    var genre by rememberSaveable { mutableStateOf<String?>(null) }
    var regionSheet by remember { mutableStateOf(false) }
    val region = Podcasts.region
    val focus = LocalFocusManager.current
    val focusReq = remember { FocusRequester() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(q, region) {
        if (q.trim().length < 2 || q.trim() == submitted) { suggestions = emptyList(); return@LaunchedEffect }
        delay(350)
        suggestions = withContext(Dispatchers.IO) { runCatching { Podcasts.search(q, 8) }.getOrDefault(emptyList()) }
    }
    val results by produceState<Result<List<PodcastShow>>?>(null, submitted, region) {
        value = null
        if (submitted.isNotBlank()) value = withContext(Dispatchers.IO) { runCatching { Podcasts.search(submitted) } }
    }
    var reload by remember { mutableStateOf(0) }
    // 前回のランキングをすぐ出し、裏で新しいものに差し替える
    val charts by produceState<Result<List<PodcastShow>>?>(Podcasts.cachedCharts(region)?.let { Result.success(it) }, region, reload) {
        value = Podcasts.cachedCharts(region)?.let { Result.success(it) }
        val fresh = withContext(Dispatchers.IO) { runCatching { Podcasts.topCharts(region) } }
        if (fresh.isSuccess || value == null) value = fresh
    }
    val source = Podcasts.chartSource
    val other by produceState<Result<List<PodcastShow>>?>(null, source, reload, I18n.lang) {
        value = null
        if (source != "apple") value = withContext(Dispatchers.IO) { runCatching { Podcasts.otherCharts(source) } }
    }
    // 検索結果の索引（曲・アルバムと同じ：横並びタブ＝文字の種類、縦並びタブ＝文字の区切り）
    var resultScript by rememberSaveable { mutableStateOf("") }
    val resultIdx = remember(results, resultScript, I18n.lang) {
        results?.getOrNull()?.let { IndexedNames.build(it, { s -> s.title }, resultScript) }
    }
    val resultState = rememberLazyListState()
    LaunchedEffect(region) { genre = null }
    LaunchedEffect(searching) { if (searching) runCatching { focusReq.requestFocus() } }
    val submit = { if (q.isNotBlank()) { submitted = q.trim(); suggestions = emptyList(); focus.clearFocus() } }
    val closeSearch = { searching = false; q = ""; submitted = ""; suggestions = emptyList(); focus.clearFocus() }

    val header: @Composable () -> Unit = {
            if (!searching) ScreenTitle("Podcasts", onSearch = { searching = true }) {
                TextButton(onClick = { regionSheet = true }) { Text("${Podcasts.flag(region)}  ${region.uppercase()}") }
            } else Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = closeSearch) { Icon(Icons.Back, "Close search") }
                OutlinedTextField(
                    q, { q = it }, Modifier.weight(1f).focusRequester(focusReq),
                    placeholder = { Text("Search podcasts") }, singleLine = true,
                    trailingIcon = { if (q.isNotEmpty()) IconButton(onClick = { q = ""; submitted = "" }) { Icon(Icons.Close, "Clear") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }),
                    shape = MaterialTheme.shapes.extraLarge,
                )
                TopActions(showSearch = false)
            }
    }
    val idx = resultIdx
    if (searching && suggestions.isEmpty() && submitted.isNotBlank() && idx != null && idx.items.isNotEmpty()) {
        Column(Modifier.fillMaxSize()) {
            header()
            ScriptTabs(idx.scripts, idx.script) { resultScript = it; scope.launch { resultState.scrollToItem(0) } }
            IndexedList(idx, resultState, header = 0) {
                itemsIndexed(idx.items, key = { i, it -> "r$i/" + it.appleId + it.feedUrl }) { _, show -> ShowRow(show, nav) }
            }
        }
        return
    }
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 16.dp)) {
        item { header() }
        if (searching) {
            if (suggestions.isNotEmpty()) {
                itemsIndexed(suggestions, key = { i, it -> "g$i/" + it.appleId + it.feedUrl }) { _, show -> ShowRow(show, nav, compact = true) }
                item { TextButton(onClick = { submit() }, Modifier.padding(start = 8.dp)) { Text("All results") } }
            } else if (submitted.isNotBlank()) {
                val r = results
                when {
                    r == null -> item { Loading() }
                    r.isFailure -> item { Hint("⚠ ${r.exceptionOrNull()?.message}") }
                    r.getOrThrow().isEmpty() -> item { Hint("No results") }
                    else -> item { Loading() }
                }
            }
            return@LazyColumn
        }
        // Your shows
        if (Podcasts.subs.isNotEmpty()) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { GroupLabel("Your shows") }
                    TextButton(onClick = { nav.go(Route.PodcastListR("subs")) }, Modifier.padding(end = 8.dp)) { Text(I18n.f("All ({0})", Podcasts.subs.size)) }
                }
            }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(Podcasts.subs.toList(), key = { i, it -> "p$i/" + it.feedUrl }) { _, show -> ArtTile(show, nav, Modifier.width(112.dp)) }
                }
            }
        }
        // Top charts（出どころを選べる：Apple＝国別、fyyd＝言語別の話題、gpodder＝世界の購読数）
        item { GroupLabel(if (source == "apple") I18n.f("Top in {0}", Podcasts.regionName(region)) else tr("Popular shows")) }
        item {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Podcasts.chartSources.forEach { (id, name) ->
                    FilterChip(selected = source == id, onClick = { Podcasts.chooseChartSource(id) }, label = { androidx.compose.material3.Text(name) })
                }
                FilterChip(selected = false, onClick = { nav.go(Route.PodcastListR("charts")) }, label = { FitText("By name") })
                InfoButton("Sources", tr("Apple: top shows in the selected region.") + "\n" + tr("fyyd: shows people are listening to now, in your language.") + "\n" + tr("gpodder: most-subscribed shows worldwide.") + "\n\n" + tr("Search looks in all three. You can also paste an RSS feed URL into search."))
            }
        }
        if (source != "apple") {
            val o = other
            when {
                o == null -> item { Loading() }
                o.isFailure -> item {
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text("⚠ " + tr("Couldn’t load the charts."), style = MaterialTheme.typography.bodyMedium)
                        Text(o.exceptionOrNull()?.message ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { reload++ }) { Text("Retry") }
                    }
                }
                else -> items(o.getOrThrow().withIndex().toList().chunked(3), key = { row -> "o${row.first().index}/" + row.first().value.feedUrl }) { row ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { (i, show) -> ArtTile(show, nav, Modifier.weight(1f), rank = i + 1) }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            return@LazyColumn
        }
        val c = charts
        when {
            c == null -> item { Loading() }
            c.isFailure -> item {
                Column(Modifier.fillMaxWidth().padding(20.dp)) {
                    Text("⚠ " + tr("Couldn’t load the charts."), style = MaterialTheme.typography.bodyMedium)
                    Text(c.exceptionOrNull()?.message ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { reload++ }) { Text("Retry") }
                }
            }
            else -> {
                val all = c.getOrThrow()
                val genres = all.map { it.genre }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
                item {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = genre == null, onClick = { genre = null }, label = { FitText("All") })
                        genres.forEach { g -> FilterChip(selected = genre == g, onClick = { genre = if (genre == g) null else g }, label = { FitText(g) }) }
                    }
                }
                val shown = (if (genre == null) all else all.filter { it.genre == genre }).withIndex().toList()
                items(shown.chunked(3), key = { row -> "c${row.first().index}/" + row.first().value.appleId }) { row ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { (i, show) -> ArtTile(show, nav, Modifier.weight(1f), rank = i + 1) }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }

    if (regionSheet) RegionSheet { regionSheet = false }
}

/**
 * 国・地域の選択（ポッドキャストとラジオで共通）。全画面を使い、スクロールをなるべく生じさせない。
 * 上：世界の 9 地域（3 列 × 3 段）、下：その地域の国（画面の高さに収まるよう列数を自動で決める格子）。
 */
@Composable
fun RegionSheet(onDismiss: () -> Unit) {
    val region = Podcasts.region
    var area by remember { mutableStateOf(Podcasts.regionGroups.firstOrNull { region in it.second }?.first ?: Podcasts.regionGroups.first().first) }
    val countries = remember(area, I18n.lang) {
        val col = java.text.Collator.getInstance(I18n.locale())
        Podcasts.regionGroups.first { it.first == area }.second.sortedWith { x, y -> col.compare(Podcasts.regionName(x), Podcasts.regionName(y)) }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(bottom = 8.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Close, "Close") }
                    FitText("Region", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
                // 9 つの地域（3 列の格子）
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Podcasts.regionGroups.map { it.first }.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { g ->
                                val on = g == area
                                Box(
                                    Modifier.weight(1f).height(52.dp).clip(MaterialTheme.shapes.small)
                                        .background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                        .clickable { area = g }.padding(horizontal = 6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(g, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                                }
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                // 国の格子：読みやすさを優先して 3 列・通常の文字サイズ（多い地域だけスクロール）
                Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp)) {
                    val cellH = 76.dp
                    androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                        androidx.compose.foundation.lazy.grid.GridCells.Fixed(3), Modifier.fillMaxSize(),
                    ) {
                        items(countries.size, key = { countries[it] }) { i ->
                            val cc = countries[i]
                            val sel = cc == region
                            Column(
                                Modifier.height(cellH).padding(2.dp).clip(MaterialTheme.shapes.small)
                                    .background(if (sel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                    .clickable { Podcasts.chooseRegion(cc); onDismiss() },
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                            ) {
                                androidx.compose.material3.Text(Podcasts.flag(cc), style = MaterialTheme.typography.titleLarge)
                                androidx.compose.material3.Text(Podcasts.regionName(cc), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 縦並びタブの見出し：かなは五十音の行、ラテン文字は A〜Z、ほかは頭文字。 */
fun nameHead(name: String): String {
    val k = TextIndex.key(name)
    return when (k.script) { "かな", "ABC", "한글", "АБВ", "ΑΒΓ" -> k.letter; else -> IndexedNames.initial(name) }
}

/** 番組の一覧を名前で分類（曲・アルバムと同じ索引：横並びタブ＝文字の種類、縦並びタブ＝文字の区切り）。 */
@Composable
fun PodcastList(kind: String, nav: LibNav) {
    var script by rememberSaveable { mutableStateOf("") }
    val source = Podcasts.chartSource
    val loaded by produceState<List<PodcastShow>?>(if (kind == "subs") Podcasts.subs.toList() else null, kind, source, Podcasts.region) {
        if (kind != "subs") value = withContext(Dispatchers.IO) {
            runCatching { if (source == "apple") Podcasts.topCharts(Podcasts.region) else Podcasts.otherCharts(source) }.getOrDefault(emptyList())
        }
    }
    val subs = (if (kind == "subs") Podcasts.subs.toList() else loaded) ?: run {
        Column(Modifier.fillMaxSize()) { DetailTop(nav); Loading() }
        return
    }
    val idx = remember(subs, script, I18n.lang) { IndexedNames.build(subs, { it.title }, script) }
    val listState = rememberLazyListState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text(if (kind == "subs") tr("Your shows") else if (source == "apple") I18n.f("Top in {0}", Podcasts.regionName(Podcasts.region)) else tr("Popular shows"),
            Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(countLabel(subs.size, "item"), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ScriptTabs(idx.scripts, idx.script) { script = it; scope.launch { listState.scrollToItem(0) } }
        IndexedList(idx, listState, header = 0) {
            itemsIndexed(idx.items, key = { i, it -> "s$i/" + it.feedUrl }) { _, show -> ShowRow(show, nav) }
        }
    }
}

/** Square artwork tile with the title below; optional chart rank badge. */
@Composable
private fun ArtTile(show: PodcastShow, nav: LibNav, modifier: Modifier, rank: Int? = null) {
    Column(modifier.clip(MaterialTheme.shapes.medium).clickable { nav.go(Route.PodcastR(show.feedUrl, show.title, show.appleId)) }) {
        Box {
            AlbumArt(0, Modifier.fillMaxWidth().aspectRatio(1f), 10.dp, artUrl = show.artUrl)
            if (rank != null) Text(
                "$rank", Modifier.padding(6.dp).clip(MaterialTheme.shapes.small).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 6.dp, vertical = 1.dp),
                color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
            )
            if (Podcasts.isSubscribed(show) && rank != null) Text(
                "✓", Modifier.align(Alignment.TopEnd).padding(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary).padding(horizontal = 6.dp),
                color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium,
            )
        }
        Text(show.title, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun ScreenTitle(title: String, onSearch: (() -> Unit)? = null, menu: List<Pair<String, () -> Unit>> = emptyList(), showTop: Boolean = true, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        FitText(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        actions()
        // 右上の 3 つ（検索・メニュー・設定）はどの画面でも同じ位置に
        if (showTop) TopActions(menu, onSearch)
    }
}

@Composable
fun SectionLabel(text: String) =
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

@Composable
private fun Loading() = Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

@Composable
private fun ShowRow(show: PodcastShow, nav: LibNav, compact: Boolean = false, rank: Int? = null) {
    Row(
        Modifier.fillMaxWidth().clickable { nav.go(Route.PodcastR(show.feedUrl, show.title, show.appleId)) }.padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (rank != null) Text("$rank", Modifier.width(32.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AlbumArt(0, Modifier.size(if (compact) 44.dp else 56.dp), 8.dp, artUrl = show.artUrl)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(show.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(show.author, show.genre.takeIf { !compact } ?: "", if (Podcasts.isSubscribed(show)) tr("Subscribed") else "")
                    .filter { it.isNotEmpty() }.joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Hint(msg: String) =
    Text(msg, Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

/** Episode list of a show. Tap to play (resumes where you left off). */
@Composable
fun PodcastDetail(route: Route.PodcastR, nav: LibNav) {
    var reload by remember { mutableStateOf(0) }
    val feed by produceState<Result<PodcastFeed>?>(null, route, reload) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                // ランキング由来はフィード URL がまだ無いので、ここで照会する
                val url = route.feedUrl.ifEmpty { Podcasts.resolve(PodcastShow("", route.title, appleId = route.appleId)).feedUrl }
                Podcasts.fetch(url)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, listOf("Reload" to { reload++ }))
        val r = feed
        when {
            r == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.isFailure -> Column(Modifier.padding(20.dp)) {
                Text(route.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("Couldn't load this show: ${r.exceptionOrNull()?.message}", color = MaterialTheme.colorScheme.error)
                if (Podcasts.isSubscribed(route.feedUrl)) TextButton(onClick = { Podcasts.unsubscribe(route.feedUrl); nav.back() }) { Text("Unsubscribe") }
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
                                if (subscribed) OutlinedButton(onClick = { Podcasts.unsubscribe(f.show.feedUrl) }) { Text("Subscribed") }
                                else Button(onClick = { Podcasts.subscribe(f.show.copy(appleId = route.appleId.ifEmpty { f.show.appleId })) }) { Text("Subscribe") }
                            }
                        }
                    }
                    item { Text(countLabel(f.episodes.size, "episode"), Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (f.episodes.isEmpty()) item { Hint("No episodes.") }
                    val eps = f.episodes.take(300)
                    itemsIndexed(eps, key = { i, it -> "$i/" + it.id }) { i, e ->
                        val t = remember(e) { Podcasts.toTrack(f.show, e) }
                        EpisodeRow(e, t, highlighted = t.uri == nav.currentUri) {
                            // この回から続けて再生：連続もの（serial）は新しい回へ、それ以外は一覧の下（古い回）へ。聴き終えた回は飛ばす
                            val following = (if (f.serial) (i - 1 downTo 0) else (i + 1..eps.lastIndex))
                                .map { eps[it] }.map { Podcasts.toTrack(f.show, it) }.filter { !Podcasts.isDone(it.uri.toString()) }.take(50)
                            nav.playEpisode(listOf(t) + following, 0)
                        }
                    }
                }
            }
        }
    }
}

private val dateFmt: DateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM)

@Composable
private fun EpisodeRow(e: Episode, t: Track, highlighted: Boolean, onClick: () -> Unit) {
    val key = t.uri.toString()
    val done = Podcasts.isDone(key)
    val pos = Podcasts.position(key)
    val status = when {
        done -> "Played"
        pos > 0 -> I18n.f("Resume at {0}", fmtTime(pos))
        else -> null
    }
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .background(if (highlighted) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f) else Color.Transparent)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Text(
            e.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = when { highlighted -> MaterialTheme.colorScheme.primary; done -> MaterialTheme.colorScheme.onSurfaceVariant; else -> Color.Unspecified },
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal,
        )
        Text(
            listOfNotNull(
                e.pubMs.takeIf { it > 0 }?.let { dateFmt.format(Date(it)) },
                e.durationMs.takeIf { it > 0 }?.let { fmtTime(it) },
                status,
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = if (status != null && !done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
