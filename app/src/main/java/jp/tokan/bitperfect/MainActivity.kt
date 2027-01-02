package jp.tokan.bitperfect

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    // 再生エンジンはアプリ全体で1つ（画面を閉じても再生が続く）
    private val player by lazy { PlayerEngine.get(application) }
    private val library: LibraryViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val ctx = LocalContext.current
            // Pixel の壁紙に合わせた Material You 配色
            // 壁紙に合わせた配色は Android 12 から。それより前は標準の配色
            DiagLog.init(ctx); AppColors.load(ctx)
            val dark = when (AppColors.theme) { AppColors.LIGHT -> false; AppColors.DARK -> true; else -> isSystemInDarkTheme() }
            val scheme = if (android.os.Build.VERSION.SDK_INT >= 31) { if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx) }
                else if (dark) androidx.compose.material3.darkColorScheme() else androidx.compose.material3.lightColorScheme()
            // 利用者が選んだ文字と背景の色（設定 → 文字と背景の色）
            val colors = AppColors.apply(scheme)
            // 時計・電池などの文字の色を、端末の設定ではなく実際の背景の明るさに合わせる（黒い背景を選ぶと見えなくなっていた。版195）
            val darkBg = colors.background.luminance() < 0.5f
            androidx.compose.runtime.LaunchedEffect(darkBg) {
                val bar = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { darkBg }
                enableEdgeToEdge(bar, bar)
            }
            MaterialTheme(colorScheme = colors) {
                // 右から左に書く言語（アラビア語など）を選んだら画面の並びも反転する
                val dir = if (I18n.rtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides dir) {
                    Surface(Modifier.fillMaxSize()) { App(player, library) }
                }
            }
        }
        // ほかのアプリから「共有」で曲目（文字・ページ）を受け取ったとき
        val shared = savedInstanceState == null && takeShared(intent)
        // 起動したら前回の続きから自動で再生する（共有で開いたときは除く。版182で起動時の広告は廃止）
        // 設定でオフにしたら、鳴らさずに頭出しだけしておく
        if (savedInstanceState == null && !shared) player.resumeLast(play = AppColors.resumeOnLaunch(this))
    }

    /**
     * 音量ボタン：アプリの音量・アンプの音量につないでいる間（再生セッションが「リモート音量」のとき）は、
     * 文字の入力中（検索欄などにキーボードが出ている間）でも確実にそちらを動かす。
     * 入力欄がキーを先に受け取ると、OS が音量ボタンを再生セッションへ回さないことがあるため、画面で受けて直接送る。
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val k = event.keyCode
        if (k == android.view.KeyEvent.KEYCODE_VOLUME_UP || k == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            val c = PlaybackService.token?.let { runCatching { android.media.session.MediaController(this, it) }.getOrNull() }
            if (c != null && c.playbackInfo?.playbackType == android.media.session.MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
                if (event.action == android.view.KeyEvent.ACTION_DOWN)
                    c.adjustVolume(if (k == android.view.KeyEvent.KEYCODE_VOLUME_UP) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER,
                        android.media.AudioManager.FLAG_SHOW_UI)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        takeShared(intent)
    }

    /** 共有された文字を CD 取り込み画面へ渡す。ファイル管理アプリなどから開いた曲は、そのまま再生する（版195）。 */
    private fun takeShared(i: android.content.Intent?): Boolean {
        if (i?.action == android.content.Intent.ACTION_VIEW) {
            val u = i.data?.takeIf { it.scheme == "content" } ?: return false
            player.openDocuments(listOf(u)) { it.forEach(library::remember) }
            return true
        }
        if (i?.action != android.content.Intent.ACTION_SEND) return false
        val t = i.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: i.getCharSequenceExtra(android.content.Intent.EXTRA_TEXT)?.toString() ?: return false
        ScanJob.shared = t
        return true
    }
}

@Composable
fun App(pvm: PlayerEngine, lvm: LibraryViewModel) {
    val s by pvm.state.collectAsState()
    val art by pvm.artwork.collectAsState()
    val lib by lvm.state.collectAsState()

    // 画面の履歴。各画面の状態（タブ・スクロール位置など）は holder が画面ごとに保存し、戻ったときに復元する
    val stack = remember { mutableStateListOf<Route>(Route.Home) }
    val holder = rememberSaveableStateHolder()
    val route = stack.last()
    val go: (Route) -> Unit = { r -> if (r != stack.last()) stack.add(r) }
    val pop: () -> Unit = {
        if (stack.size > 1) {
            val gone = stack.removeAt(stack.lastIndex)
            if (gone !in stack) holder.removeState(gone.toString()) // 閉じた画面の保存状態は捨てる
        }
    }
    val back: () -> Unit = pop
    // 最上位の区分（下部ナビ）：音楽・ポッドキャスト・設定
    var section by rememberSaveable { mutableStateOf(Section.MUSIC) }
    val openSection: (Section) -> Unit = { sec -> while (stack.size > 1) pop(); section = sec }
    // 共有で曲目を受け取ったら CD の画面へ
    LaunchedEffect(ScanJob.shared) { if (ScanJob.shared != null) openSection(Section.CD) }
    val podList = rememberLazyListState(); val setList = rememberLazyListState(); val radioList = rememberLazyListState()
    val activity = LocalContext.current as? android.app.Activity
    // トップで「戻る」：音楽以外なら音楽へ、音楽ならアプリを閉じず裏へ回す（再生は続く）
    BackHandler {
        when {
            Selection.tracks.isNotEmpty() && route != Route.NowPlaying -> Selection.tracks.clear()
            stack.size > 1 -> pop()
            section != Section.MUSIC -> section = Section.MUSIC
            else -> activity?.moveTaskToBack(true)
        }
    }

    // 外部の出力機器がないときの確認（スピーカーから急に音が出ないように）
    if (s.askSpeaker) androidx.compose.material3.AlertDialog(
        onDismissRequest = pvm::declineSpeaker,
        title = { Text("Play on the phone speaker?") },
        text = { Text("No USB DAC, headphones or Bluetooth device is connected. Sound will come from the phone speaker.") },
        confirmButton = { androidx.compose.material3.TextButton(onClick = pvm::allowSpeaker) { Text("Use speaker") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = pvm::declineSpeaker) { Text("Cancel") } },
    )

    // 「プレイリストに追加」の対象（null ならダイアログ非表示）
    var addTarget by remember { mutableStateOf<List<Track>?>(null) }
    var renaming by remember { mutableStateOf<Playlist?>(null) }

    var details by remember { mutableStateOf<Track?>(null) }
    details?.let { SongDetails(it) { details = null } }
    val delete = rememberDeleter { uris -> pvm.dropDeleted(uris); lvm.refresh(); pvm.notify(I18n.f("Deleted {0}", countLabel(uris.size, "song"))) }
    val scope = androidx.compose.runtime.rememberCoroutineScope(); val ctx = LocalContext.current
    // M3U のプレイリストを読み込む（ファイル名で照合し、見つかった曲だけの新しいプレイリストを作る）
    val pickM3u = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching {
                val name = Library.fromDocument(ctx, uri).fileName.substringBeforeLast('.')
                name to M3u.read(Backup.readBytes(ctx, uri), lib.tracks)
            } }
            r.onSuccess { (name, found) -> val (ts, total) = found
                if (ts.isNotEmpty()) lvm.createPlaylist(name, ts)
                pvm.notify(I18n.f("Loaded. {0} of {1} songs were found on this device.", ts.size, total))
            }.onFailure { pvm.notify(tr("Couldn’t load:") + " " + it.message) }
        }
    }
    // 今の再生画面は閉じて、アーティスト・アルバムの画面へ
    val leavePlayer = { if (stack.last() == Route.NowPlaying) pop() }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { lvm.refresh() }
    // Android 17+：同じ Wi-Fi の機器（DLNA・AV アンプ）と通信する許可
    val localNet = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) { pvm.discoverRenderers(); lvm.discoverDlna() }
        else pvm.notify(tr("Allow “Nearby devices” to find players and servers on your Wi-Fi."))
    }
    LaunchedEffect(s.askLocalNetwork) {
        if (s.askLocalNetwork) { pvm.localNetworkAsked(); localNet.launch(LocalNet.PERMISSION) }
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pvm.openDocuments(uris) { it.forEach(lvm::remember) }
        if (uris.isNotEmpty()) go(Route.NowPlaying)
    }

    val lyricSaver = rememberTagSaver(lvm) { r ->
        pvm.notify(if (r.failed.isEmpty()) tr("Lyrics saved to the song’s tags") else I18n.f("Couldn’t save the lyrics: {0}", r.failed.first().second))
    }
    // 再生中は位置の更新で 1 秒に 4 回ここを通る。作り直すと一覧の全部の行が描き直しになるので、中身が変わったときだけ作る（版195）
    val actions = remember(lib) { TrackActions(
        playNext = { pvm.playNext(listOf(it)) },
        enqueue = { pvm.enqueue(listOf(it)) },
        addToPlaylist = { addTarget = listOf(pvm.original(it)) },
        editTags = { TagSession.tracks = listOf(it); go(Route.TagEditR) },
        saveLyrics = { t, text -> lyricSaver.start(listOf(t to TagChange(lyrics = text))) },
        goArtist = { t ->
            // オムニバスなど、曲のアーティスト名の一覧が無いときは、その曲のアルバムがあるアーティストへ
            val a = lib.artists.firstOrNull { it.name == t.groupArtist } ?: lib.artists.firstOrNull { x -> x.albums.any { it.id == t.albumId && it.title == t.displayAlbum } }
            if (a != null) { leavePlayer(); go(Route.ArtistR(a.name)) }
        },
        goAlbum = { t -> leavePlayer(); go(Route.AlbumR(t.albumId, t.displayAlbum)) },
        details = { details = it },
        delete = delete,
    ) }
    val nav = remember(actions, s.repeat, s.current?.uri) { LibNav(
        go = go, back = back,
        play = { list, i, shuffle ->
            // 今流れている曲をタップしたら、最初から再生し直さずに再生画面を開く
            if (!shuffle && list.getOrNull(i)?.uri == pvm.state.value.current?.uri && pvm.state.value.playState != PlayState.IDLE) go(Route.NowPlaying)
            else pvm.playList(list, i, shuffle)
        },
        playEpisode = { list, i ->
            val t = list[i]
            if (t.uri == pvm.state.value.current?.uri && pvm.state.value.playState != PlayState.IDLE) go(Route.NowPlaying)
            else pvm.playEpisodes(list, i)
        },
        actions = actions,
        repeat = s.repeat, cycleRepeat = pvm::cycleRepeat,
        addAllToPlaylist = { addTarget = it }, playNextAll = pvm::playNext, enqueueAll = pvm::enqueue,
        openFiles = { pickFiles.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) },
        requestPermission = { permission.launch(Library.audioPermission) },
        currentUri = s.current?.uri,
    ) }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.toast) { s.toast?.let { snackbar.showSnackbar(it); pvm.consumeToast() } }

    // 右上に出す 3 つ（検索・メニュー・設定）。ライブラリ全体の操作は、音楽の最初の画面の ⋮ にだけ出す
    val musicHome = route == Route.Home && section == Section.MUSIC
    val topBar = remember(musicHome) { TopBar(
        search = { go(Route.Search) },
        settings = { go(Route.SettingsR) },
        menu = if (!musicHome) emptyList() else listOf(
            "Open files…" to nav.openFiles,
            "Import playlist (M3U)…" to { pickM3u.launch(arrayOf("*/*")) },
            "Rescan library" to { lvm.refresh() },
            "Edit tags…" to { go(Route.TagSelectR("all", "", tr("All songs"))) },
            "Unify artist names…" to { go(Route.ArtistUnifyR) },
            "Add cover art to saved songs…" to { go(Route.CoverBatchR) },
        ),
    ) }

    // 複数選択の ⋮
    val pickedMenu = remember { buildList<Pair<String, (List<Track>) -> Unit>> {
        add("Like" to { l: List<Track> -> l.filterNot { Taste.liked(ctx, it) }.forEach { Taste.toggle(ctx, it, "liked") } })
        add("Edit tags…" to { l: List<Track> -> TagSession.tracks = l.filter(TagEditor::editable); if (TagSession.tracks.isNotEmpty()) go(Route.TagEditR) })
        add("Share" to { l: List<Track> -> share(ctx, l) })
        if (android.os.Build.VERSION.SDK_INT >= 30) add("Delete from device…" to { l: List<Track> -> delete(l) })
    } }

    // 下の 4 つ（音楽・CD・ラジオ・ポッドキャスト）は再生画面を含めて常に表示
    androidx.compose.runtime.CompositionLocalProvider(LocalTopBar provides topBar) {
        Scaffold(
            bottomBar = {
                Column {
                    if (route != Route.NowPlaying) SelectionBar(pvm::playNext, pvm::enqueue, { addTarget = it }, more = pickedMenu)
                    if (route != Route.NowPlaying) MiniPlayer(s, art, pvm) { go(Route.NowPlaying) }
                    NavigationBar {
                        Section.entries.forEach { sec ->
                            NavigationBarItem(
                                selected = section == sec, onClick = { openSection(sec) },
                                icon = { Icon(when (sec) { Section.MUSIC -> Icons.Note; Section.PODCASTS -> Icons.Podcast; Section.RADIO -> Icons.Radio; Section.CD -> Icons.Disc }, null) },
                                label = { FitText(sec.label) },
                            )
                        }
                    }
                }
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { pad ->
            Column(Modifier.fillMaxSize().padding(pad)) {
                holder.SaveableStateProvider(if (route == Route.Home) "Home/$section" else route.toString()) { when (val r = route) {
                    Route.Home -> when (section) {
                        Section.MUSIC -> MusicHome(lib, lvm, nav)
                        Section.PODCASTS -> PodcastHome(nav, podList)
                        Section.RADIO -> RadioHome(nav, radioList)
                        Section.CD -> CdScreen(lib, lvm, nav)
                    }
                    Route.NowPlaying -> NowPlayingScreen(
                        s, art, pvm, actions, onClose = back,
                        saveQueue = { addTarget = it },
                    )
                    Route.Search -> SearchScreen(lib, nav)
                    Route.SettingsR -> Column(Modifier.fillMaxSize()) { DetailTop(nav); SettingsScreen(s, pvm, lib, lvm, nav, setList) }
                    is Route.AlbumR -> AlbumDetail(lib.albums.firstOrNull { it.id == r.id && it.title == r.title } ?: lib.albums.firstOrNull { it.id == r.id }, nav)
                    is Route.ArtistR -> ArtistDetail(lib.artists.firstOrNull { it.name == r.name }, nav)
                    is Route.ArtistSongsR -> lib.artists.firstOrNull { it.name == r.name }.let { a ->
                        TrackListDetail(a?.name ?: r.name, tr("All songs"), a?.tracks ?: emptyList(), nav,
                            menu = a?.let { groupMenu(nav, it.tracks) + listOf("Edit tags…" to { go(Route.TagSelectR("artist", it.name, it.name)) }) } ?: emptyList())
                    }
                    is Route.PlaylistR -> {
                        val p = lib.playlists.firstOrNull { it.id == r.id }
                        if (p == null) LaunchedEffect(r) { back() } else PlaylistDetail(p, lib, lvm, nav, pvm::notify, onRename = { renaming = p }, onDeleted = back)
                    }
                    is Route.DlnaR -> DlnaBrowse(r, lvm, nav)
                    is Route.PodcastR -> PodcastDetail(r, nav)
                    Route.RipR -> RipScreen(nav) { lvm.refresh() }
                    is Route.PodcastListR -> PodcastList(r.kind, nav)
                    is Route.BurnR -> BurnScreen(lib, lvm, nav, r.playlistId, showBack = true)
                    is Route.TagSelectR -> {
                        val tracks = remember(r, lib.tracks, lib.playlists) {
                            when (r.scope) {
                                "album" -> lib.albums.firstOrNull { "${it.id}/${it.title}" == r.key }?.tracks ?: emptyList()
                                "artist" -> lib.artists.firstOrNull { it.name == r.key }?.tracks ?: emptyList()
                                "playlist" -> lib.playlists.firstOrNull { it.id.toString() == r.key }?.let(lvm::tracksOf) ?: emptyList()
                                else -> lib.tracks
                            }
                        }
                        TagSelectScreen(r.title, tracks, preselect = r.scope != "all", nav)
                    }
                    Route.TagEditR -> TagEditScreen(lib, lvm, nav, pvm::notify)
                    Route.ArtistUnifyR -> ArtistUnifyScreen(lib, lvm, nav, pvm::notify)
                    Route.OriginalNamesR -> OriginalNamesScreen(lvm, nav, pvm::notify)
                    Route.CoverR -> CoverScreen(lvm, nav, pvm::notify)
                    Route.CoverBatchR -> CoverBatchScreen(lib, lvm, nav, pvm::notify)
                    is Route.GroupListR -> GroupListScreen(r.kind, lib, nav)
                    is Route.GroupR -> {
                        val ts = remember(r, lib.tracks) { Browse.groups(lib.tracks, r.kind).firstOrNull { it.first == r.key }?.second ?: emptyList() }
                        TrackListDetail(Browse.groupName(r.kind, r.key), tr(if (r.kind == "genre") "Genre" else "Folder"), ts, nav, menu = groupMenu(nav, ts))
                    }
                    Route.ProgramR -> jp.tokan.bitperfect.program.ProgramScreen(lib.tracks, nav)
                    Route.AiR -> AiScreen(nav)
                    is Route.SmartR -> SmartListScreen(r.kind, lib, nav)
                } }
            }
        }
    }

    addTarget?.let { targets ->
        AddToPlaylistDialog(
            lib.playlists, targets.size,
            onPick = { id -> val n = lvm.addToPlaylist(id, targets); addTarget = null
                pvm.notify(if (n == 0) tr("Already in this playlist") else I18n.f("Added {0}", countLabel(n, "song"))) },
            onCreate = { name -> lvm.createPlaylist(name, targets); addTarget = null; pvm.notify(I18n.f("Created “{0}”", name)) },
            onDismiss = { addTarget = null },
        )
    }
    renaming?.let { p ->
        NameDialog("Rename playlist", p.name, "Rename", { lvm.renamePlaylist(p.id, it); renaming = null }, { renaming = null })
    }
}


@Composable
private fun PlaylistDetail(p: Playlist, lib: LibState, lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit, onRename: () -> Unit, onDeleted: () -> Unit) {
    val ctx = LocalContext.current; val scope = androidx.compose.runtime.rememberCoroutineScope()
    val entries = remember(p, lib.tracks) { lvm.entriesOf(p) } // 保存データの中の番号 → 曲（端末から消えた曲があると、表示の番号とずれる）
    val tracks = remember(entries) { entries.map { it.second } }
    fun move(from: Int, to: Int) { if (from in entries.indices && to in entries.indices) lvm.moveInPlaylist(p.id, entries[from].first, entries[to].first) }
    var asking by remember { mutableStateOf(false) }
    if (asking) ConfirmDialog("Delete playlist", I18n.f("Delete “{0}”? The songs themselves stay on the device.", p.name), "Delete", { asking = false }) { onDeleted(); lvm.deletePlaylist(p.id) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(M3u.write(tracks).toByteArray()) } } }
            notify(r.fold({ tr("Saved") }, { tr("Couldn’t save:") + " " + it.message }))
        }
    }
    TrackListDetail(
        p.name, "Playlist", tracks, nav,
        menu = groupMenu(nav, tracks) + listOf(
            "Rename" to onRename,
            "Edit tags…" to { nav.go(Route.TagSelectR("playlist", p.id.toString(), p.name)) },
            "Burn to CD" to { nav.go(Route.BurnR(p.id)) },
            "Export (M3U)…" to { export.launch(p.name.replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".m3u8") },
            "Delete playlist" to { asking = true },
        ),
        extraMenu = { i ->
            listOfNotNull(
                "Remove from playlist" to { lvm.removeFromPlaylist(p.id, entries[i].first) },
                ("Move up" to { move(i, i - 1) }).takeIf { i > 0 },
                ("Move down" to { move(i, i + 1) }).takeIf { i < tracks.lastIndex },
            )
        },
        onMove = ::move,
    )
}
