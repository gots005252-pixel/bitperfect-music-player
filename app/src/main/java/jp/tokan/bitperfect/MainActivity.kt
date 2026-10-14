package jp.tokan.bitperfect

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext

class MainActivity : ComponentActivity() {
    private val player: PlayerViewModel by viewModels()
    private val library: LibraryViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val ctx = LocalContext.current
            // Pixel の壁紙に合わせた Material You 配色
            val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize()) { App(player, library) }
            }
        }
    }
}

@Composable
fun App(pvm: PlayerViewModel, lvm: LibraryViewModel) {
    val s by pvm.state.collectAsState()
    val art by pvm.artwork.collectAsState()
    val lib by lvm.state.collectAsState()

    val stack = remember { mutableStateListOf<Route>(Route.Home) }
    val route = stack.last()
    val go: (Route) -> Unit = { r -> if (r != stack.last()) stack.add(r) }
    val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    BackHandler(enabled = stack.size > 1, onBack = back)

    // 「プレイリストに追加」の対象（null ならダイアログ非表示）
    var addTarget by remember { mutableStateOf<List<Track>?>(null) }
    var renaming by remember { mutableStateOf<Playlist?>(null) }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { lvm.refresh() }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pvm.openDocuments(uris) { it.forEach(lvm::remember) }
        if (uris.isNotEmpty()) go(Route.NowPlaying)
    }

    val actions = TrackActions(
        playNext = { pvm.playNext(listOf(it)) },
        enqueue = { pvm.enqueue(listOf(it)) },
        addToPlaylist = { addTarget = listOf(it) },
    )
    val nav = LibNav(
        go = go, back = back,
        play = { list, i, shuffle -> pvm.playList(list, i, shuffle) },
        actions = actions,
        addAllToPlaylist = { addTarget = it },
        openFiles = { pickFiles.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) },
        requestPermission = { permission.launch(Manifest.permission.READ_MEDIA_AUDIO) },
        currentUri = s.current?.uri,
    )

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.toast) { s.toast?.let { snackbar.showSnackbar(it); pvm.consumeToast() } }

    if (route == Route.NowPlaying) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            NowPlayingScreen(
                s, art, pvm, actions, onClose = back,
                onArtist = { stack.removeAt(stack.lastIndex); go(Route.ArtistR(it)) },
                onAlbum = { t -> stack.removeAt(stack.lastIndex); go(Route.AlbumR(t.albumId, t.displayAlbum)) },
            )
            SnackbarHost(snackbar, Modifier.padding(16.dp).align(Alignment.BottomCenter))
        }
    } else {
        Scaffold(
            bottomBar = { MiniPlayer(s, art, pvm) { go(Route.NowPlaying) } },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { pad ->
            Column(Modifier.fillMaxSize().padding(pad)) {
                when (val r = route) {
                    Route.Home -> LibraryHome(lib, lvm, nav)
                    Route.Search -> SearchScreen(lvm, lib, nav)
                    is Route.AlbumR -> AlbumDetail(lib.albums.firstOrNull { it.id == r.id && it.title == r.title } ?: lib.albums.firstOrNull { it.id == r.id }, nav)
                    is Route.ArtistR -> ArtistDetail(lib.artists.firstOrNull { it.name == r.name }, nav)
                    is Route.FolderR -> lib.folders.firstOrNull { it.path == r.path }.let { f ->
                        TrackListDetail(f?.name ?: "フォルダ", r.path, f?.tracks ?: emptyList(), nav,
                            menu = f?.let { listOf("すべてプレイリストに追加…" to { addTarget = it.tracks }) } ?: emptyList())
                    }
                    is Route.PlaylistR -> {
                        val p = lib.playlists.firstOrNull { it.id == r.id }
                        if (p == null) LaunchedEffect(r) { back() } else PlaylistDetail(p, lvm, nav, onRename = { renaming = p }, onDeleted = back)
                    }
                    Route.NowPlaying -> Unit
                }
            }
        }
    }

    addTarget?.let { targets ->
        AddToPlaylistDialog(
            lib.playlists, targets.size,
            onPick = { id -> lvm.addToPlaylist(id, targets); addTarget = null; pvm.notify("${targets.size} 曲を追加しました") },
            onCreate = { name -> lvm.createPlaylist(name, targets); addTarget = null; pvm.notify("「$name」を作成しました") },
            onDismiss = { addTarget = null },
        )
    }
    renaming?.let { p ->
        NameDialog("名前を変更", p.name, "変更", { lvm.renamePlaylist(p.id, it); renaming = null }, { renaming = null })
    }
}


@Composable
private fun PlaylistDetail(p: Playlist, lvm: LibraryViewModel, nav: LibNav, onRename: () -> Unit, onDeleted: () -> Unit) {
    val tracks = lvm.tracksOf(p)
    TrackListDetail(
        p.name, "プレイリスト", tracks, nav,
        menu = listOf(
            "名前を変更" to onRename,
            "プレイリストを削除" to { onDeleted(); lvm.deletePlaylist(p.id) },
        ),
        extraMenu = { i ->
            // 表示上の i 番目 → 保存データ上の位置（端末から消えた曲を除外しているため対応付け直す）
            val real = p.uris.indexOf(tracks[i].uri).takeIf { it >= 0 } ?: i
            listOfNotNull(
                ("上へ移動" to { lvm.moveInPlaylist(p.id, real, real - 1) }).takeIf { i > 0 },
                ("下へ移動" to { lvm.moveInPlaylist(p.id, real, real + 1) }).takeIf { i < tracks.lastIndex },
                "プレイリストから削除" to { lvm.removeFromPlaylist(p.id, real) },
            )
        },
    )
}
