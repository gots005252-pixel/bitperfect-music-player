package jp.tokan.bitperfect

import androidx.compose.foundation.background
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
import androidx.compose.material3.Text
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

/** 画面遷移先。 */
sealed interface Route {
    data object Home : Route
    data object Search : Route
    data object NowPlaying : Route
    data class AlbumR(val id: Long, val title: String) : Route
    data class ArtistR(val name: String) : Route
    data class FolderR(val path: String) : Route
    data class PlaylistR(val id: Long) : Route
    data class DlnaR(val location: String, val id: String, val title: String) : Route
    data class PodcastR(val feedUrl: String, val title: String) : Route
}

/** ライブラリ側の画面が使う操作をまとめたもの。 */
class LibNav(
    val go: (Route) -> Unit,
    val back: () -> Unit,
    val play: (List<Track>, Int, Boolean) -> Unit, // (一覧, 開始位置, シャッフル)
    val playEpisode: (Track) -> Unit,              // ポッドキャスト（続きから）
    val actions: TrackActions,
    val addAllToPlaylist: (List<Track>) -> Unit,
    val openFiles: () -> Unit,
    val requestPermission: () -> Unit,
    val currentUri: android.net.Uri?,
)

private val TABS = listOf("曲", "アルバム", "アーティスト", "フォルダ", "プレイリスト", "ネットワーク")

@Composable
fun LibraryHome(lib: LibState, vm: LibraryViewModel, nav: LibNav) {
    var tab by rememberSaveable { mutableStateOf(1) }
    var section by rememberSaveable { mutableStateOf(0) } // 0 = 音楽、1 = ポッドキャスト
    // 各タブのスクロール位置（詳細画面から戻っても・タブを切り替えても保たれる）
    val songsState = rememberLazyListState()
    val albumsState = rememberLazyGridState()
    val artistsState = rememberLazyListState()
    val foldersState = rememberLazyListState()
    val playlistsState = rememberLazyListState()
    val netState = rememberLazyListState()
    val podState = rememberLazyListState()
    var menu by remember { mutableStateOf(false) }
    var newPlaylist by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            // 見出しがそのまま「音楽 / ポッドキャスト」の切り替え
            Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                listOf("音楽", "ポッドキャスト").forEachIndexed { i, label ->
                    Text(
                        label,
                        Modifier.clip(MaterialTheme.shapes.small).clickable { section = i }.padding(end = 16.dp, top = 4.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                        color = if (section == i) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                    )
                }
            }
            if (section == 0) IconButton(onClick = { nav.go(Route.Search) }) { Icon(Icons.Search, "検索") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.More, "メニュー") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("ファイルを直接開く") }, onClick = { menu = false; nav.openFiles() })
                    DropdownMenuItem(text = { Text("ライブラリを再読み込み") }, onClick = { menu = false; vm.refresh() })
                }
            }
        }
        if (section == 1) {
            PodcastTab(nav, podState)
            return@Column
        }
        ScrollableTabRow(selectedTabIndex = tab, edgePadding = 12.dp, containerColor = Color.Transparent, divider = {}) {
            TABS.forEachIndexed { i, label -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) }) }
        }
        if (tab == 5) {
            NetworkTab(lib, vm, nav, netState)
            return@Column
        }
        if (!lib.hasPermission && tab != 4) {
            PermissionCard(nav)
            return@Column
        }
        if (lib.loading && lib.tracks.isEmpty() && tab != 4) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }
        if (lib.tracks.isEmpty() && tab != 4) {
            Empty("端末内に音楽ファイルが見つかりません。\n「Music」フォルダなどに入れると自動で表示されます。", nav)
            return@Column
        }
        when (tab) {
            0 -> LazyColumn(state = songsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                item { PlayShuffleRow("${lib.tracks.size} 曲", lib.tracks, nav) }
                itemsIndexed(lib.tracks, key = { _, t -> t.uri.toString() }) { i, t ->
                    TrackRow(t, { nav.play(lib.tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri)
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
            2 -> LazyColumn(state = artistsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                items(lib.artists, key = { it.name }) { a ->
                    ListRow(
                        lead = { Initial(a.name) },
                        title = a.name, sub = "${a.albums.size} アルバム · ${a.trackCount} 曲",
                    ) { nav.go(Route.ArtistR(a.name)) }
                }
            }
            3 -> LazyColumn(state = foldersState, contentPadding = PaddingValues(bottom = 16.dp)) {
                items(lib.folders, key = { it.path }) { f ->
                    ListRow(
                        lead = { IconBox(Icons.Folder) },
                        title = f.name, sub = "${f.path} · ${f.tracks.size} 曲",
                    ) { nav.go(Route.FolderR(f.path)) }
                }
            }
            4 -> LazyColumn(state = playlistsState, contentPadding = PaddingValues(bottom = 16.dp)) {
                item {
                    ListRow(lead = { IconBox(Icons.Add, accent = true) }, title = "新しいプレイリスト", sub = "曲の「︙」→「プレイリストに追加」でも作れます") { newPlaylist = true }
                }
                items(lib.playlists, key = { it.id }) { p ->
                    ListRow(lead = { IconBox(Icons.Queue) }, title = p.name, sub = "${p.uris.size} 曲") { nav.go(Route.PlaylistR(p.id)) }
                }
            }
        }
    }
    if (newPlaylist) NameDialog("新しいプレイリスト", "", "作成", { vm.createPlaylist(it); newPlaylist = false }, { newPlaylist = false })
}

@Composable
private fun PermissionCard(nav: LibNav) {
    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("端末内の音楽を表示するには許可が必要です", fontWeight = FontWeight.Bold)
            Text("許可すると、端末内の曲をアルバム・アーティスト・フォルダ別に一覧できます。ファイルの内容が外部に送られることはありません（ネットワーク権限なし）。", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = nav.requestPermission) { Text("音楽へのアクセスを許可") }
            OutlinedButton(onClick = nav.openFiles) { Text("許可せずにファイルを直接開く") }
        }
    }
}

@Composable
private fun Empty(msg: String, nav: LibNav) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(msg, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = nav.openFiles) { Text("ファイルを直接開く") }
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
private fun IconBox(icon: androidx.compose.ui.graphics.vector.ImageVector, accent: Boolean = false) {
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
        FilledTonalButton(onClick = { nav.play(tracks, 0, true) }) { Icon(Icons.Shuffle, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("シャッフル") }
        Button(onClick = { nav.play(tracks, 0, false) }) { Icon(Icons.Play, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("再生") }
    }
}

// ---------------------------------------------------------------- 詳細画面（アルバム・アーティスト・フォルダ・プレイリスト）

@Composable
fun DetailTop(nav: LibNav, menu: List<Pair<String, () -> Unit>> = emptyList()) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = nav.back) { Icon(Icons.Back, "戻る") }
        Spacer(Modifier.weight(1f))
        if (menu.isNotEmpty()) Box {
            IconButton(onClick = { open = true }) { Icon(Icons.More, "メニュー") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                menu.forEach { (l, f) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; f() }) }
            }
        }
    }
}

@Composable
fun AlbumDetail(album: Album?, nav: LibNav) {
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, album?.let { listOf("すべてプレイリストに追加…" to { nav.addAllToPlaylist(it.tracks) }) } ?: emptyList())
        if (album == null) return@Column Text("アルバムが見つかりません", Modifier.padding(24.dp))
        val multiDisc = album.tracks.map { it.discNo }.distinct().size > 1
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArt(album.id, Modifier.size(132.dp), 12.dp)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(album.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(album.artist, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { nav.go(Route.ArtistR(album.artist)) })
                        Text(listOfNotNull(album.year.takeIf { it > 0 }?.toString(), "${album.tracks.size} 曲", totalTime(album.tracks)).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        if (artist == null) return@Column Text("アーティストが見つかりません", Modifier.padding(24.dp))
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Text(artist.name, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            item { PlayShuffleRow("${artist.albums.size} アルバム · ${artist.trackCount} 曲", artist.tracks, nav) }
            items(artist.albums, key = { "${it.id}/${it.title}" }) { a ->
                ListRow(
                    lead = { AlbumArt(a.id, Modifier.size(56.dp), 8.dp) },
                    title = a.title, sub = listOfNotNull(a.year.takeIf { it > 0 }?.toString(), "${a.tracks.size} 曲").joinToString(" · "),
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
            if (tracks.isEmpty()) item { Text("曲がありません。ライブラリの曲の「︙」→「プレイリストに追加」で追加できます。", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            else item { PlayShuffleRow("${tracks.size} 曲 · ${totalTime(tracks)}", tracks, nav) }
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
    val albums = remember(q, lib.albums) { if (q.isBlank()) emptyList() else lib.albums.filter { it.title.contains(q.trim(), true) || it.artist.contains(q.trim(), true) } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = nav.back) { Icon(Icons.Back, "戻る") }
            TextField(
                q, { q = it }, Modifier.weight(1f).focusRequester(focus), placeholder = { Text("曲名・アーティスト・アルバム") }, singleLine = true,
                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
            )
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            if (albums.isNotEmpty()) {
                item { Text("アルバム", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
                items(albums.take(10), key = { "a${it.id}/${it.title}" }) { a ->
                    ListRow(lead = { AlbumArt(a.id, Modifier.size(48.dp), 6.dp) }, title = a.title, sub = a.artist) { nav.go(Route.AlbumR(a.id, a.title)) }
                }
            }
            if (tracks.isNotEmpty()) item { Text("曲（${tracks.size}）", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
            itemsIndexed(tracks, key = { _, t -> "t${t.uri}" }) { i, t -> TrackRow(t, { nav.play(tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri) }
            if (q.isNotBlank() && tracks.isEmpty() && albums.isEmpty()) item { Text("見つかりません", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

// ---------------------------------------------------------------- ネットワーク（DLNA）

@Composable
private fun NetworkTab(lib: LibState, vm: LibraryViewModel, nav: LibNav, state: LazyListState) {
    LaunchedEffect(Unit) { if (!lib.dlnaSearched) vm.discoverDlna() }
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (lib.dlnaSearching) "同じ Wi-Fi の DLNA サーバーを探しています…" else "DLNA サーバー（${lib.dlnaServers.size}）",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (lib.dlnaSearching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else TextButton(onClick = vm::discoverDlna) { Text("再検索") }
            }
        }
        if (lib.dlnaSearched && !lib.dlnaSearching && lib.dlnaServers.isEmpty()) item {
            Text(
                "見つかりませんでした。NAS や PC の「メディアサーバー（DLNA）」機能が有効か、スマホと同じ Wi-Fi に接続しているか確認してください。",
                Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(lib.dlnaServers, key = { it.location }) { sv ->
            ListRow(lead = { IconBox(Icons.Folder, accent = true) }, title = sv.name, sub = java.net.URL(sv.location).host) {
                nav.go(Route.DlnaR(sv.location, "0", sv.name))
            }
        }
    }
}

/** DLNA サーバー内のフォルダ 1 階層。フォルダをたどって曲を選ぶ。 */
@Composable
fun DlnaBrowse(route: Route.DlnaR, vm: LibraryViewModel, nav: LibNav) {
    val server = vm.server(route.location)
    var reload by remember { mutableStateOf(0) }
    val page by androidx.compose.runtime.produceState<Result<DlnaPage>?>(null, route, reload) {
        value = server?.let { vm.browse(it, route.id, force = reload > 0) } ?: Result.failure(IllegalStateException("サーバーが見つかりません（再検索してください）"))
    }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, listOf("再読み込み" to { reload++ }))
        Text(route.title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val r = page
        when {
            r == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.isFailure -> Text("読み込めません: ${r.exceptionOrNull()?.message}", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.error)
            else -> {
                val p = r.getOrThrow()
                LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                    if (p.tracks.isNotEmpty()) item { PlayShuffleRow("${p.tracks.size} 曲 · ${totalTime(p.tracks)}", p.tracks, nav) }
                    items(p.folders, key = { "f" + it.id }) { f ->
                        ListRow(lead = { IconBox(Icons.Folder) }, title = f.title, sub = if (f.childCount >= 0) "${f.childCount} 項目" else "フォルダ") {
                            nav.go(Route.DlnaR(route.location, f.id, f.title))
                        }
                    }
                    itemsIndexed(p.tracks, key = { i, t -> "t$i" + t.uri }) { i, t ->
                        TrackRow(t, { nav.play(p.tracks, i, false) }, nav.actions, highlighted = t.uri == nav.currentUri,
                            secondary = listOfNotNull(t.artist, t.album, t.ext).joinToString(" · "))
                    }
                    if (p.folders.isEmpty() && p.tracks.isEmpty()) item { Text("このフォルダは空です", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}
