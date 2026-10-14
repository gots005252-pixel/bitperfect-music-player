package jp.tokan.bitperfect

import androidx.compose.foundation.background
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Navigation destinations. */
sealed interface Route {
    data object Home : Route
    data object Search : Route
    data object NowPlaying : Route
    data class AlbumR(val id: Long, val title: String) : Route
    data class ArtistR(val name: String) : Route
    data class ArtistSongsR(val name: String) : Route
    data class PlaylistR(val id: Long) : Route
    data class DlnaR(val location: String, val id: String, val title: String) : Route
    data class PodcastR(val feedUrl: String, val title: String, val appleId: String = "") : Route
}

/** Top-level sections (bottom navigation). */
enum class Section(val label: String) { MUSIC("Music"), PODCASTS("Podcasts"), SETTINGS("Settings") }

/** Operations used by the library screens. */
class LibNav(
    val go: (Route) -> Unit,
    val back: () -> Unit,
    val play: (List<Track>, Int, Boolean) -> Unit, // (list, start index, shuffle)
    val playEpisode: (List<Track>, Int) -> Unit,   // podcast：その回から続けて再生（各回とも続きから）
    val actions: TrackActions,
    val addAllToPlaylist: (List<Track>) -> Unit,
    val openFiles: () -> Unit,
    val requestPermission: () -> Unit,
    val currentUri: android.net.Uri?,
)

private val TABS = listOf("Songs", "Albums", "Artists", "Playlists")

/** Music home: songs / albums / artists / playlists on this device. */
@Composable
fun MusicHome(lib: LibState, vm: LibraryViewModel, nav: LibNav) {
    var tab by rememberSaveable { mutableStateOf(1) }
    // Scroll position per tab (kept when returning from details or switching tabs)
    val songsState = rememberLazyListState()
    val albumsState = rememberLazyGridState()
    val artistsState = rememberLazyListState()
    val playlistsState = rememberLazyListState()
    var menu by remember { mutableStateOf(false) }
    var newPlaylist by remember { mutableStateOf(false) }
    // 曲名・アーティスト名の見出し（文字の種類 → 文字）で絞り込む
    val songKeys = remember(lib.tracks) { lib.tracks.map { TextIndex.key(it.displayTitle) } }
    val artistKeys = remember(lib.artists) { lib.artists.map { TextIndex.key(it.name) } }
    var songSel by rememberSaveable { mutableStateOf(listOf<String>()) }     // [文字の種類, 文字]（空 = すべて）
    var artistSel by rememberSaveable { mutableStateOf(listOf<String>()) }
    val songs = remember(lib.tracks, songSel) { lib.tracks.filterIndexed { i, _ -> songKeys[i].matches(songSel) } }
    val artists = remember(lib.artists, artistSel) { lib.artists.filterIndexed { i, _ -> artistKeys[i].matches(artistSel) } }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Music") {
            IconButton(onClick = { nav.go(Route.Search) }) { Icon(Icons.Search, "Search") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.More, "Menu") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Open files…") }, onClick = { menu = false; nav.openFiles() })
                    DropdownMenuItem(text = { Text("Rescan library") }, onClick = { menu = false; vm.refresh() })
                }
            }
        }
        ScrollableTabRow(selectedTabIndex = tab, edgePadding = 12.dp, containerColor = Color.Transparent, divider = {}) {
            TABS.forEachIndexed { i, label -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) }) }
        }
        if (!lib.hasPermission && tab != 3) {
            PermissionCard(nav)
            return@Column
        }
        if (lib.loading && lib.tracks.isEmpty() && tab != 3) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }
        if (lib.tracks.isEmpty() && tab != 3) {
            Empty("No music found on this device.\nFiles in folders such as “Music” appear automatically.", nav)
            return@Column
        }
        when (tab) {
            0 -> Column {
                IndexBar(songKeys, songSel) { songSel = it }
                LazyColumn(state = songsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                    item { PlayShuffleRow(countLabel(songs.size, "song"), songs, nav) }
                    itemsIndexed(songs, key = { _, t -> t.uri.toString() }) { i, t ->
                        TrackRow(t, { nav.play(songs, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri)
                    }
                }
            }
            1 -> LazyVerticalGrid(
                GridCells.Adaptive(150.dp), state = albumsState, contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(lib.albums, key = { "${it.id}/${it.title}" }) { a ->
                    Column(Modifier.clip(MaterialTheme.shapes.medium).clickable { nav.go(Route.AlbumR(a.id, a.title)) }) {
                        AlbumArt(a.id, Modifier.fillMaxWidth().aspectRatio(1f), 10.dp)
                        Text(a.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                        Text(a.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            2 -> Column {
                IndexBar(artistKeys, artistSel) { artistSel = it }
                LazyColumn(state = artistsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                items(artists, key = { it.name }) { a ->
                    ListRow(
                        lead = { Initial(a.name) },
                        title = a.name, sub = "${countLabel(a.albums.size, "album")} · ${countLabel(a.trackCount, "song")}",
                    ) { nav.go(Route.ArtistR(a.name)) }
                }
            }
            }
            3 -> LazyColumn(state = playlistsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                item {
                    ListRow(lead = { IconBox(Icons.Add, accent = true) }, title = "New playlist", sub = "You can also use a song’s ⋮ → Add to playlist") { newPlaylist = true }
                }
                items(lib.playlists, key = { it.id }) { p ->
                    ListRow(lead = { IconBox(Icons.Queue) }, title = p.name, sub = countLabel(p.uris.size, "song")) { nav.go(Route.PlaylistR(p.id)) }
                }
            }
        }
    }
    if (newPlaylist) NameDialog("New playlist", "", "Create", { vm.createPlaylist(it); newPlaylist = false }, { newPlaylist = false })
}


@Composable
private fun PermissionCard(nav: LibNav) {
    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Allow access to show your music", fontWeight = FontWeight.Bold)
            Text("Lets the app list the songs on this device by album and artist. Your files never leave the device.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = nav.requestPermission) { Text("Allow access to music") }
            OutlinedButton(onClick = nav.openFiles) { Text("Open files without access") }
        }
    }
}

@Composable
private fun Empty(msg: String, nav: LibNav) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(msg, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = nav.openFiles) { Text("Open files…") }
    }
}

@Composable
fun ListRow(lead: @Composable () -> Unit, title: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        lead()
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Initial(name: String) {
    Box(Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        Text(name.take(1), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
fun IconBox(icon: androidx.compose.ui.graphics.vector.ImageVector, accent: Boolean = false) {
    Box(
        Modifier.size(48.dp).clip(MaterialTheme.shapes.small)
            .background(if (accent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (accent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun PlayShuffleRow(label: String, tracks: List<Track>, nav: LibNav) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        FilledTonalButton(onClick = { nav.play(tracks, 0, true) }) { Icon(Icons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Shuffle") }
        Button(onClick = { nav.play(tracks, 0, false) }) { Icon(Icons.Play, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Play") }
    }
}

// ---------------------------------------------------------------- 詳細画面（アルバム・アーティスト・フォルダ・プレイリスト）

@Composable
fun DetailTop(nav: LibNav, menu: List<Pair<String, () -> Unit>> = emptyList()) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = nav.back) { Icon(Icons.Back, "Back") }
        Spacer(Modifier.weight(1f))
        if (menu.isNotEmpty()) Box {
            IconButton(onClick = { open = true }) { Icon(Icons.More, "Menu") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                menu.forEach { (l, f) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; f() }) }
            }
        }
    }
}

@Composable
fun AlbumDetail(album: Album?, nav: LibNav) {
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, album?.let { listOf("Add all to playlist…" to { nav.addAllToPlaylist(it.tracks) }) } ?: emptyList())
        if (album == null) return@Column Text("Album not found", Modifier.padding(24.dp))
        val multiDisc = album.tracks.map { it.discNo }.distinct().size > 1
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArt(album.id, Modifier.size(132.dp), 12.dp)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(album.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(album.artist, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { nav.go(Route.ArtistR(album.artist)) })
                        Text(listOfNotNull(album.year.takeIf { it > 0 }?.toString(), countLabel(album.tracks.size, "song"), totalTime(album.tracks)).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item { PlayShuffleRow("", album.tracks, nav) }
            itemsIndexed(album.tracks, key = { _, t -> t.uri.toString() }) { i, t ->
                TrackRow(
                    t, { nav.play(album.tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri,
                    leading = {
                        Text(
                            if (t.trackNo > 0) (if (multiDisc) "${t.discNo}-${t.trackNo}" else "${t.trackNo}") else "–",
                            Modifier.width(40.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    secondary = t.displayArtist,
                )
            }
        }
    }
}

@Composable
fun ArtistDetail(artist: Artist?, nav: LibNav) {
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        if (artist == null) return@Column Text("Artist not found", Modifier.padding(24.dp))
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Text(artist.name, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            item { PlayShuffleRow("${countLabel(artist.albums.size, "album")} · ${countLabel(artist.trackCount, "song")}", artist.tracks, nav) }
            // アーティストの全曲（アルバムをまたいで一覧から選ぶ）
            item {
                ListRow(lead = { IconBox(Icons.Note, accent = true) }, title = tr("All songs"), sub = countLabel(artist.trackCount, "song")) {
                    nav.go(Route.ArtistSongsR(artist.name))
                }
            }
            items(artist.albums, key = { "${it.id}/${it.title}" }) { a ->
                ListRow(
                    lead = { AlbumArt(a.id, Modifier.size(56.dp), 8.dp) },
                    title = a.title, sub = listOfNotNull(a.year.takeIf { it > 0 }?.toString(), countLabel(a.tracks.size, "song")).joinToString(" · "),
                ) { nav.go(Route.AlbumR(a.id, a.title)) }
            }
        }
    }
}

@Composable
fun TrackListDetail(title: String, sub: String, tracks: List<Track>, nav: LibNav, menu: List<Pair<String, () -> Unit>> = emptyList(), extraMenu: (Int) -> List<Pair<String, () -> Unit>> = { emptyList() }) {
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, menu)
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (tracks.isEmpty()) item { Text("No songs yet. Use a song’s ⋮ → Add to playlist.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            else item { PlayShuffleRow("${countLabel(tracks.size, "song")} · ${totalTime(tracks)}", tracks, nav) }
            itemsIndexed(tracks, key = { i, t -> "$i/${t.uri}" }) { i, t ->
                TrackRow(t, { nav.play(tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri, extraMenu = extraMenu(i))
            }
        }
    }
}

@Composable
fun SearchScreen(vm: LibraryViewModel, lib: LibState, nav: LibNav) {
    var q by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val tracks = remember(q, lib.tracks) { vm.search(q) }
    // アーティスト名での一致（アーティストの画面へ移動できる）
    val artists = remember(q, lib.artists) { if (q.isBlank()) emptyList() else lib.artists.filter { it.name.contains(q.trim(), true) } }
    val albums = remember(q, lib.albums) { if (q.isBlank()) emptyList() else lib.albums.filter { it.title.contains(q.trim(), true) || it.artist.contains(q.trim(), true) } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = nav.back) { Icon(Icons.Back, "Back") }
            TextField(
                q, { q = it }, Modifier.weight(1f).focusRequester(focus), placeholder = { Text("Songs, artists, albums") }, singleLine = true,
                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
            )
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            if (artists.isNotEmpty()) {
                item { Text("Artists", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
                items(artists.take(10), key = { "r${it.name}" }) { a ->
                    ListRow(lead = { Initial(a.name) }, title = a.name, sub = "${countLabel(a.albums.size, "album")} · ${countLabel(a.trackCount, "song")}") { nav.go(Route.ArtistR(a.name)) }
                }
            }
            if (albums.isNotEmpty()) {
                item { Text("Albums", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
                items(albums.take(10), key = { "a${it.id}/${it.title}" }) { a ->
                    ListRow(lead = { AlbumArt(a.id, Modifier.size(48.dp), 6.dp) }, title = a.title, sub = a.artist) { nav.go(Route.AlbumR(a.id, a.title)) }
                }
            }
            if (tracks.isNotEmpty()) item { Text("Songs (${tracks.size})", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
            // 曲名の下にアーティスト名（とアルバム名）を必ず出す
            itemsIndexed(tracks, key = { _, t -> "t${t.uri}" }) { i, t ->
                TrackRow(t, { nav.play(tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri, secondary = "${t.displayArtist} · ${t.displayAlbum}")
            }
            if (q.isNotBlank() && tracks.isEmpty() && albums.isEmpty() && artists.isEmpty()) item { Text("No results", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

// ---------------------------------------------------------------- DLNA media server browsing

/** DLNA サーバー内のフォルダ 1 階層。フォルダをたどって曲を選ぶ。 */
@Composable
fun DlnaBrowse(route: Route.DlnaR, vm: LibraryViewModel, nav: LibNav) {
    val server = vm.server(route.location)
    var reload by remember { mutableStateOf(0) }
    val page by androidx.compose.runtime.produceState<Result<DlnaPage>?>(null, route, reload) {
        value = server?.let { vm.browse(it, route.id, force = reload > 0) } ?: Result.failure(IllegalStateException("Server not found (scan again in Settings)"))
    }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, listOf("Reload" to { reload++ }))
        Text(route.title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val r = page
        when {
            r == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.isFailure -> Text("Couldn’t load: ${r.exceptionOrNull()?.message}", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.error)
            else -> {
                val p = r.getOrThrow()
                LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                    if (p.tracks.isNotEmpty()) item { PlayShuffleRow("${countLabel(p.tracks.size, "song")} · ${totalTime(p.tracks)}", p.tracks, nav) }
                    items(p.folders, key = { "f" + it.id }) { f ->
                        ListRow(lead = { IconBox(Icons.Folder) }, title = f.title, sub = if (f.childCount >= 0) countLabel(f.childCount, "item") else "Folder") {
                            nav.go(Route.DlnaR(route.location, f.id, f.title))
                        }
                    }
                    itemsIndexed(p.tracks, key = { i, t -> "t$i" + t.uri }) { i, t ->
                        TrackRow(t, { nav.play(p.tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri,
                            secondary = listOfNotNull(t.artist, t.album, t.ext).joinToString(" · "))
                    }
                    if (p.folders.isEmpty() && p.tracks.isEmpty()) item { Text("This folder is empty", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

private fun TextIndex.Key.matches(sel: List<String>): Boolean =
    sel.isEmpty() || (script == sel[0] && (sel.size < 2 || letter == sel[1]))

/**
 * 見出しタブ：上段＝文字の種類（ABC・かな・漢字・한글…）、下段＝その中の文字（A〜Z・あかさ…）。
 * ライブラリにある種類・文字だけを出す。sel は [種類, 文字]（空 = すべて）。
 */
@Composable
private fun IndexBar(keys: List<TextIndex.Key>, sel: List<String>, onSelect: (List<String>) -> Unit) {
    val scripts = remember(keys) { keys.map { it.script }.toSet().let { present -> TextIndex.scriptOrder.filter { it in present } } }
    if (keys.size < 20 || (scripts.size < 2 && keys.map { it.letter }.toSet().size < 2)) return // 少ない一覧には出さない
    val script = sel.getOrNull(0)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = script == null, onClick = { onSelect(emptyList()) }, label = { Text("All") })
        scripts.forEach { sc ->
            FilterChip(selected = script == sc, onClick = { onSelect(if (script == sc) emptyList() else listOf(sc)) }, label = { androidx.compose.material3.Text(sc) })
        }
    }
    if (script != null) {
        val letters = remember(keys, script) { TextIndex.letterOrder(script, keys.filter { it.script == script }.map { it.letter }.filter { it.isNotEmpty() }.toSet()) }
        if (letters.size > 1) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            letters.forEach { l ->
                val on = sel.getOrNull(1) == l
                Box(
                    Modifier.size(36.dp).clip(CircleShape)
                        .background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent)
                        .clickable { onSelect(if (on) listOf(script) else listOf(script, l)) },
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.Text(l, style = MaterialTheme.typography.titleSmall,
                        color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}
