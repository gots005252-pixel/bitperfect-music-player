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
import kotlinx.coroutines.launch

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
    data object RipR : Route
    data object SettingsR : Route
    data class BurnR(val playlistId: Long) : Route // プレイリストから音楽 CD を作る
    data class PodcastListR(val kind: String) : Route // "subs"＝登録番組、"charts"＝ランキングを名前順で
    data class TagSelectR(val scope: String, val key: String, val title: String) : Route // タグを編集する曲を選ぶ（all / album / artist / playlist）
    data object TagEditR : Route      // 選んだ曲のタグ編集（対象は TagSession）
    data object ArtistUnifyR : Route  // アーティスト名の統一
    data object OriginalNamesR : Route // 英語名・原題に直す（対象は TagSession）
    data object CoverR : Route        // ジャケット画像をネットから（対象は TagSession）
    data object CoverBatchR : Route   // 保存済みの曲にジャケット画像をまとめて付ける
    data class SmartR(val kind: String) : Route // 自動のプレイリスト（編集・CD 書き込み不可）
}

/** Top-level sections (bottom navigation). */
enum class Section(val label: String) { MUSIC("Music"), CD("CD"), RADIO("Radio"), PODCASTS("Podcasts") }

/** どの画面でも右上に出す 3 つのボタン（検索・メニュー・設定）の動作。 */
class TopBar(val search: () -> Unit, val settings: () -> Unit, val menu: List<Pair<String, () -> Unit>>)
val LocalTopBar = androidx.compose.runtime.staticCompositionLocalOf<TopBar?> { null }

/**
 * 右上の 3 つのボタン：検索・⋮（その画面の項目＋共通の項目）・設定（歯車）。
 * onSearch を渡すとその画面の検索（ラジオ局・番組の検索など）、無ければ音楽の検索。showSearch=false で検索を出さない（検索中など）。
 */
@Composable
fun TopActions(extra: List<Pair<String, () -> Unit>> = emptyList(), onSearch: (() -> Unit)? = null, showSearch: Boolean = true) {
    val bar = LocalTopBar.current ?: return
    var open by remember { mutableStateOf(false) }
    if (showSearch) IconButton(onClick = onSearch ?: bar.search) { Icon(Icons.Search, "Search") }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.More, "Menu") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            extra.forEach { (l, f) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; f() }) }
            // 画面ごとの項目と同じ名前の共通項目（「タグ編集」など）は出さない（同じ名前のボタンが 2 つ並ばないように）
            val common = bar.menu.filter { (l, _) -> extra.none { it.first == l } }
            if (extra.isNotEmpty() && common.isNotEmpty()) androidx.compose.material3.HorizontalDivider()
            common.forEach { (l, f) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; f() }) }
        }
    }
    IconButton(onClick = bar.settings) { Icon(Icons.Settings, "Settings") }
}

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
    val repeat: Repeat = Repeat.OFF,
    val cycleRepeat: () -> Unit = {},
)

private val TABS = listOf("Songs", "Albums", "Artists", "Playlists")

/** タブの名前。言語ごとに 4 つの文字幅がそろうよう選んだ語（i18n の "tab:…"）。無ければ英語。 */
private fun tabLabel(i: Int): String {
    val en = TABS[i]
    val k = "tab:$en"
    return I18n.tr(k).takeIf { it != k } ?: en
}

/** Music home: songs / albums / artists / playlists on this device. */
@Composable
fun MusicHome(lib: LibState, vm: LibraryViewModel, nav: LibNav) {
    var tab by rememberSaveable { mutableStateOf(2) } // 最初はアーティストの一覧
    // Scroll position per tab (kept when returning from details or switching tabs)
    val songsState = rememberLazyListState()
    val albumsState = rememberLazyListState()
    val artistsState = rememberLazyListState()
    val playlistsState = rememberLazyListState()
    var newPlaylist by remember { mutableStateOf(false) }
    var themeDialog by remember { mutableStateOf(false) }
    val themeCtx = androidx.compose.ui.platform.LocalContext.current
    val themes = remember(ThemeLists.version) { ThemeLists.list(themeCtx) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // 曲名・アーティスト名の索引：横並びタブ＝文字の種類、縦並びタブ＝文字の順に 5〜9 区切り
    var songScript by rememberSaveable { mutableStateOf("") }   // "" = 先頭の文字の種類
    var artistScript by rememberSaveable { mutableStateOf("") }
    val songIdx = remember(lib.tracks, songScript, I18n.lang) { IndexedNames.build(lib.tracks, { it.displayTitle }, songScript) }
    val artistIdx = remember(lib.artists, artistScript, I18n.lang) { IndexedNames.build(lib.artists, { it.name }, artistScript) }
    var albumScript by rememberSaveable { mutableStateOf("") }
    val albumIdx = remember(lib.albums, albumScript, I18n.lang) { IndexedNames.build(lib.albums, { it.title }, albumScript) }
    val songs = songIdx.items
    val artists = artistIdx.items
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Music")
        // 並び：アーティスト・アルバム・曲・プレイリスト（等幅のタブ）。中身の番号（0 曲・1 アルバム・2 アーティスト・3 プレイリスト）は従来どおり
        val order = listOf(2, 1, 0, 3)
        androidx.compose.material3.TabRow(selectedTabIndex = order.indexOf(tab), containerColor = Color.Transparent, divider = {}) {
            order.forEach { i ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { FitText(tabLabel(i), translate = false) },
                    icon = { Icon(when (i) { 0 -> Icons.Note; 1 -> Icons.Album; 2 -> Icons.Person; else -> Icons.Playlist }, null) })
            }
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
                ScriptTabs(songIdx.scripts, songIdx.script) { songScript = it; scope.launch { songsState.scrollToItem(0) } }
                IndexedList(songIdx, songsState, header = 1) {
                    item { PlayShuffleRow(countLabel(songs.size, "song"), songs, nav) }
                    itemsIndexed(songs, key = { _, t -> t.uri.toString() }) { i, t ->
                        TrackRow(t, { nav.play(songs, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri)
                    }
                }
            }
            1 -> Column {
                ScriptTabs(albumIdx.scripts, albumIdx.script) { albumScript = it; scope.launch { albumsState.scrollToItem(0) } }
                IndexedList(albumIdx, albumsState, header = 0) {
                    items(albumIdx.items, key = { "${it.id}/${it.title}" }) { a ->
                        ListRow(
                            lead = { AlbumArt(a.id, Modifier.size(48.dp), 6.dp, track = a.tracks.firstOrNull()?.uri) }, title = a.title,
                            sub = listOfNotNull(a.artist.ifBlank { null }, a.year.takeIf { it > 0 }?.toString(), countLabel(a.tracks.size, "song")).joinToString(" · "),
                        ) { nav.go(Route.AlbumR(a.id, a.title)) }
                    }
                }
            }
            2 -> Column {
                ScriptTabs(artistIdx.scripts, artistIdx.script) { artistScript = it; scope.launch { artistsState.scrollToItem(0) } }
                IndexedList(artistIdx, artistsState, header = 0) {
                    items(artists, key = { it.name }) { a ->
                        ListRow(
                            lead = { ArtistAvatar(a.name, Modifier.size(48.dp), albums = a.albums) },
                            title = a.name, sub = "${countLabel(a.albums.size, "album")} · ${countLabel(a.trackCount, "song")}",
                        ) { nav.go(Route.ArtistR(a.name)) }
                    }
                }
            }
            3 -> LazyColumn(state = playlistsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                item {
                    ListRow(lead = { IconBox(Icons.Add, accent = true) }, title = "New playlist", sub = "You can also use a song’s ⋮ → Add to playlist") { newPlaylist = true }
                }
                // 自動のプレイリスト（編集・CD 書き込みはできない）
                item { Text("Automatic", Modifier.padding(start = 20.dp, top = 12.dp, bottom = 2.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
                // 好きなテーマで作る（作ったテーマは下に並び、次からすぐ開ける）
                item {
                    ListRow(lead = { IconBox(Icons.Search, accent = true) }, title = "Make one from a theme…", sub = "e.g. rain, drive, love, 80s Western, jazz, an artist") { themeDialog = true }
                }
                items(themes, key = { "theme:$it" }) { th ->
                    ListRow(lead = { IconBox(Icons.Playlist, accent = true) }, title = th, sub = tr("Theme playlist")) { nav.go(Route.SmartR("theme:$th")) }
                }
                items(SmartLists.kinds, key = { "smart:$it" }) { k ->
                    ListRow(lead = { IconBox(when (k) { "recommend" -> Icons.Note; "discover" -> Icons.Globe; "ranking" -> Icons.Queue; "shuffle" -> Icons.Shuffle; "recent" -> Icons.Album; "season" -> Icons.Globe; "news" -> Icons.Radio; "anime" -> Icons.Person; "drama" -> Icons.Disc; else -> Icons.Play }, accent = true) },
                        title = tr(SmartLists.title(k)), sub = tr(when (k) { "recommend" -> "Picked per listening style: voice, energy, key, tempo, popularity, time of day"; "discover" -> "Not in your library: 30-second previews from artists you play and similar artists"; "ranking" -> "By how often you play"; "shuffle" -> "Every song in random order"; "recent" -> "Newest release years first"; "season" -> "Matches today’s season and weather"; "news" -> "Matches today’s news"; "anime" -> "Opening/ending and theme songs of anime"; "drama" -> "Theme songs of TV dramas"; "cm" -> "Songs used in TV commercials"; else -> "Theme songs of films" })) {
                        nav.go(Route.SmartR(k))
                    }
                }
                if (lib.playlists.isNotEmpty()) item { Text("Your playlists", Modifier.padding(start = 20.dp, top = 12.dp, bottom = 2.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
                items(lib.playlists, key = { it.id }) { p ->
                    ListRow(lead = { IconBox(Icons.Queue) }, title = p.name, sub = countLabel(p.uris.size, "song")) { nav.go(Route.PlaylistR(p.id)) }
                }
            }
        }
    }
    if (newPlaylist) NameDialog("New playlist", "", "Create", { vm.createPlaylist(it); newPlaylist = false }, { newPlaylist = false })
    if (themeDialog) NameDialog("Theme for a playlist", "", "Make", { th ->
        themeDialog = false
        if (th.isNotBlank()) { ThemeLists.add(themeCtx, th.trim()); nav.go(Route.SmartR("theme:" + th.trim())) }
    }, { themeDialog = false })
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
internal fun PlayShuffleRow(label: String, tracks: List<Track>, nav: LibNav) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FitText(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, translate = false)
        // 絵記号だけのボタン：ループ（押すたびに 切→全曲→1曲）・シャッフル・再生
        val rep = nav.repeat
        androidx.compose.material3.FilledTonalIconButton(
            onClick = nav.cycleRepeat,
            colors = if (rep == Repeat.OFF) androidx.compose.material3.IconButtonDefaults.filledTonalIconButtonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            else androidx.compose.material3.IconButtonDefaults.filledTonalIconButtonColors(),
        ) { Icon(if (rep == Repeat.ONE) Icons.RepeatOne else Icons.Repeat, when (rep) { Repeat.OFF -> "Repeat off"; Repeat.ALL -> "Repeat all"; Repeat.ONE -> "Repeat one" },
            tint = if (rep == Repeat.OFF) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSecondaryContainer) }
        androidx.compose.material3.FilledTonalIconButton(onClick = { nav.play(tracks, 0, true) }) { Icon(Icons.Shuffle, "Shuffle") }
        androidx.compose.material3.FilledIconButton(onClick = { nav.play(tracks, 0, false) }) { Icon(Icons.Play, "Play") }
    }
}

// ---------------------------------------------------------------- 詳細画面（アルバム・アーティスト・フォルダ・プレイリスト）

@Composable
fun DetailTop(nav: LibNav, menu: List<Pair<String, () -> Unit>> = emptyList()) {
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = nav.back) { Icon(Icons.Back, "Back") }
        Spacer(Modifier.weight(1f))
        TopActions(menu)
    }
}

@Composable
fun AlbumDetail(album: Album?, nav: LibNav) {
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, album?.let { listOf(
            "Add all to playlist…" to { nav.addAllToPlaylist(it.tracks) },
            "Edit tags…" to { nav.go(Route.TagSelectR("album", "${it.id}/${it.title}", it.title)) },
            "Get cover art…" to { TagSession.tracks = it.tracks; TagSession.coverItem = null; nav.go(Route.CoverR) },
        ) } ?: emptyList())
        if (album == null) return@Column Text("Album not found", Modifier.padding(24.dp))
        val multiDisc = album.tracks.map { it.discNo }.distinct().size > 1
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArt(album.id, Modifier.size(132.dp), 12.dp, track = album.tracks.firstOrNull()?.uri)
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
        DetailTop(nav, artist?.let { listOf(
            "Edit tags…" to { nav.go(Route.TagSelectR("artist", it.name, it.name)) },
            "Unify artist names…" to { nav.go(Route.ArtistUnifyR) },
        ) } ?: emptyList())
        if (artist == null) return@Column Text("Artist not found", Modifier.padding(24.dp))
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                // アーティストの写真（Deezer。設定でオフにできる）と名前
                Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ArtistAvatar(artist.name, Modifier.size(112.dp), px = 400, letterSize = MaterialTheme.typography.displaySmall.fontSize, albums = artist.albums)
                    Spacer(Modifier.width(16.dp))
                    androidx.compose.material3.Text(artist.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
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
                    lead = { AlbumArt(a.id, Modifier.size(56.dp), 8.dp, track = a.tracks.firstOrNull()?.uri) },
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
            TopActions(showSearch = false)
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            if (artists.isNotEmpty()) {
                item { Text("Artists", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
                items(artists.take(10), key = { "r${it.name}" }) { a ->
                    ListRow(lead = { ArtistAvatar(a.name, Modifier.size(48.dp), albums = a.albums) }, title = a.name, sub = "${countLabel(a.albums.size, "album")} · ${countLabel(a.trackCount, "song")}") { nav.go(Route.ArtistR(a.name)) }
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
                            secondary = listOfNotNull(t.artist, t.album).joinToString(" · "))
                    }
                    if (p.folders.isEmpty() && p.tracks.isEmpty()) item { Text("This folder is empty", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}


