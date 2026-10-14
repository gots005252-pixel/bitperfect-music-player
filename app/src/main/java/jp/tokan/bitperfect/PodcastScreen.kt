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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Podcasts home: search (with suggestions while typing), subscribed shows, and top charts by genre.
 */
@Composable
fun PodcastHome(nav: LibNav, state: LazyListState) {
    var q by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }          // query of the full result list ("" = none)
    var suggestions by remember { mutableStateOf<List<PodcastShow>>(emptyList()) }
    var genre by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current

    // Suggestions while typing (debounced)
    LaunchedEffect(q) {
        if (q.trim().length < 2 || q.trim() == submitted) { suggestions = emptyList(); return@LaunchedEffect }
        delay(350)
        suggestions = withContext(Dispatchers.IO) { runCatching { Podcasts.search(q, 8) }.getOrDefault(emptyList()) }
    }
    val results by produceState<Result<List<PodcastShow>>?>(null, submitted) {
        value = if (submitted.isBlank()) null else withContext(Dispatchers.IO) { runCatching { Podcasts.search(submitted) } }
    }
    val charts by produceState<Result<List<PodcastShow>>?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { Podcasts.topCharts() } }
    }
    val submit = { if (q.isNotBlank()) { submitted = q.trim(); suggestions = emptyList(); focus.clearFocus() } }

    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 16.dp)) {
        item { ScreenTitle("Podcasts") }
        item {
            OutlinedTextField(
                q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                placeholder = { Text("Search shows") }, singleLine = true,
                leadingIcon = { Icon(Icons.Search, null) },
                trailingIcon = {
                    if (q.isNotEmpty()) IconButton(onClick = { q = ""; submitted = ""; suggestions = emptyList() }) { Icon(Icons.Close, "Clear") }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                shape = MaterialTheme.shapes.extraLarge,
            )
        }
        // Suggestions dropdown
        if (suggestions.isNotEmpty()) {
            items(suggestions, key = { "g" + it.feedUrl }) { show -> ShowRow(show, nav, compact = true) }
            item {
                TextButton(onClick = { submit() }, Modifier.padding(start = 8.dp)) { Text("See all results for “${q.trim()}”") }
            }
            return@LazyColumn
        }
        // Full search results
        if (submitted.isNotBlank()) {
            item { SectionLabel("Results for “$submitted”") }
            val r = results
            when {
                r == null -> item { Loading() }
                r.isFailure -> item { Hint("Search failed: ${r.exceptionOrNull()?.message}. Check your connection.") }
                r.getOrThrow().isEmpty() -> item { Hint("No shows found.") }
                else -> items(r.getOrThrow(), key = { "r" + it.feedUrl }) { show -> ShowRow(show, nav) }
            }
            return@LazyColumn
        }
        // Your shows
        if (Podcasts.subs.isNotEmpty()) {
            item { SectionLabel("Your shows") }
            items(Podcasts.subs.toList(), key = { "p" + it.feedUrl }) { show -> ShowRow(show, nav) }
        }
        // Top charts
        item { SectionLabel("Top charts") }
        val c = charts
        when {
            c == null -> item { Loading() }
            c.isFailure -> item { Hint("Couldn't load charts: ${c.exceptionOrNull()?.message}") }
            else -> {
                val all = c.getOrThrow()
                val genres = all.map { it.genre }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
                item {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = genre == null, onClick = { genre = null }, label = { Text("All") })
                        genres.forEach { g -> FilterChip(selected = genre == g, onClick = { genre = if (genre == g) null else g }, label = { Text(g) }) }
                    }
                }
                val shown = if (genre == null) all else all.filter { it.genre == genre }
                itemsIndexed(shown, key = { _, s -> "c" + s.feedUrl }) { i, show -> ShowRow(show, nav, rank = i + 1) }
            }
        }
    }
}

@Composable
fun ScreenTitle(title: String, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        actions()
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
        Modifier.fillMaxWidth().clickable { nav.go(Route.PodcastR(show.feedUrl, show.title)) }.padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (rank != null) Text("$rank", Modifier.width(32.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        AlbumArt(0, Modifier.size(if (compact) 44.dp else 56.dp), 8.dp, artUrl = show.artUrl)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(show.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(show.author, show.genre.takeIf { !compact } ?: "", if (Podcasts.isSubscribed(show.feedUrl)) "Subscribed" else "")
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
        value = withContext(Dispatchers.IO) { runCatching { Podcasts.fetch(route.feedUrl) } }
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
                                else Button(onClick = { Podcasts.subscribe(f.show) }) { Text("Subscribe") }
                            }
                        }
                    }
                    item { Text("${f.episodes.size} episodes", Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (f.episodes.isEmpty()) item { Hint("No episodes.") }
                    items(f.episodes.take(300), key = { it.id + it.audioUrl }) { e ->
                        val t = remember(e) { Podcasts.toTrack(f.show, e) }
                        EpisodeRow(e, t, highlighted = t.uri == nav.currentUri) { nav.playEpisode(t) }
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
        pos > 0 -> "Resume at ${fmtTime(pos)}"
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
