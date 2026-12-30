package jp.tokan.bitperfect

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LibState(
    val hasPermission: Boolean = false,
    val loading: Boolean = false,
    val tracks: List<Track> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val dlnaServers: List<DlnaServer> = emptyList(),
    val dlnaSearching: Boolean = false,
    val dlnaSearched: Boolean = false,
)

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val _state = MutableStateFlow(LibState())
    val state: StateFlow<LibState> = _state
    private var byUri: Map<Uri, Track> = emptyMap()
    /** ファイル選択で開いたなど、ライブラリ外の曲（プレイリストに入れた時に表示できるよう保持）。 */
    private val extra = mutableMapOf<Uri, Track>()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val saveDispatcher = Dispatchers.IO.limitedParallelism(1) // 保存は順番どおりに

    // 端末の曲が増えた・消えたら（取り込み・ほかのアプリでの削除など）、少し待ってから読み直す
    private var changeJob: kotlinx.coroutines.Job? = null
    private val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            changeJob?.cancel()
            changeJob = viewModelScope.launch {
                kotlinx.coroutines.delay(4000)
                // CD の取り込み・書き込み中は読み直さない（曲が 1 曲保存されるたびに読み直すと、ドライブとの通信が乱れやすくなるため）。終わってから 1 回だけ
                while (RipService.driveBusy) kotlinx.coroutines.delay(5000)
                refresh(quiet = true)
            }
        }
    }

    init {
        _state.update { it.copy(playlists = Library.loadPlaylists(ctx)) }
        extra += Library.loadExtras(ctx)
        refresh()
        runCatching { ctx.contentResolver.registerContentObserver(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer) }
        // Wikipedia の結果が増えたら、主題歌の一覧を裏で作り直しておく（続けて増えたときは最後の 1 回だけ）
        viewModelScope.launch {
            ThemeSongs.version.collectLatest { v ->
                if (v == 0) return@collectLatest
                kotlinx.coroutines.delay(5000)
                while (RipService.driveBusy) kotlinx.coroutines.delay(5000)
                val t = _state.value.tracks
                withContext(Dispatchers.IO) { runCatching { SmartLists.refreshStale(ctx, t, setOf("anime", "drama", "film", "cm")) } }
            }
        }
        // アーティストの国（Wikidata）が分かってきたら、洋楽・邦楽を指定したテーマの一覧を作り直しておく
        viewModelScope.launch {
            ArtistRegion.version.collectLatest { v ->
                if (v == 0 || (v % 5 != 0 && ArtistRegion.running)) return@collectLatest
                kotlinx.coroutines.delay(3000) // 続けて増えたときは最後の 1 回だけ
                while (RipService.driveBusy) kotlinx.coroutines.delay(5000)
                val t = _state.value.tracks
                withContext(Dispatchers.IO) { runCatching { SmartLists.refreshStale(ctx, t, ThemeLists.list(ctx).filter(ThemeLists::usesRegion).map { "theme:$it" }.toSet()) } }
            }
        }
    }

    override fun onCleared() {
        runCatching { ctx.contentResolver.unregisterContentObserver(observer) }
        super.onCleared()
    }

    private var refreshJob: kotlinx.coroutines.Job? = null
    /** 前回、裏の処理（写真・主題歌・国・自動一覧）を走らせたときのライブラリの形。同じなら走らせない。 */
    private var lastBackgroundSig: Long? = null

    /**
     * ライブラリを読み直す。続けて呼ばれたら（タグ編集の直後と変更通知など）、前の読み直しは取り消して最後の 1 回だけにする。
     * 裏の処理は、曲の形（SmartLists.signature）が前回と変わったときだけ走らせる。
     */
    fun refresh(quiet: Boolean = false) {
        val granted = ctx.checkSelfPermission(Library.audioPermission) == PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasPermission = granted) }
        if (!granted) return
        if (!quiet) _state.update { it.copy(loading = true) }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val (tracks, albums, artists) = withContext(Dispatchers.IO) {
                runCatching {
                    val t = with(Library) { Library.queryMediaStore(ctx).sortedByName { it.displayTitle } }
                    val al = Library.albumsOf(t)
                    Triple(t, al, Library.artistsOf(al))
                }
            }.getOrElse { e ->
                // 読み込みに失敗しても落とさない（記録に残し、前の一覧のまま）
                DiagLog.add("error", "library load failed: ${e.javaClass.simpleName}: ${e.message}")
                _state.update { it.copy(loading = false) }
                return@launch
            }
            byUri = tracks.associateBy { it.uri }
            _state.update { it.copy(loading = false, tracks = tracks, albums = albums, artists = artists) }
            // 以下の裏の処理（通信・計算が多い）は、CD ドライブを使っている間は終わるまで待つ
            while (RipService.driveBusy) kotlinx.coroutines.delay(5000)
            val sig = withContext(Dispatchers.Default) { SmartLists.signature(tracks) }
            if (sig == lastBackgroundSig) return@launch
            lastBackgroundSig = sig
            // アーティストの写真を裏で先に取っておく（一覧を開いたときにすぐ出るように）
            ArtistPhotos.prefetch(ctx, artists.map { it.name })
            // 主題歌の作品データ（Wikipedia・Wikidata）も裏で用意しておく
            ThemeSongs.prefetch(ctx, tracks)
            ArtistRegion.prefetch(ctx, tracks)
            // 自動のプレイリスト：曲の追加・削除があれば裏で作り直して保存しておく
            // 次の読み直しで取り消されないよう、この処理とは別に走らせる
            viewModelScope.launch(Dispatchers.IO) { runCatching { SmartLists.refreshStale(ctx, tracks) } }
        }
    }

    fun remember(t: Track) { if (t.uri !in byUri) extra[t.uri] = t }

    /** プレイリストの URI を曲に解決（端末から消えた曲は除外）。 */
    fun tracksOf(p: Playlist): List<Track> = entriesOf(p).map { it.second }

    /** プレイリストの曲と、保存データの中での番号（端末から消えた曲が間にあるとずれるため）。 */
    fun entriesOf(p: Playlist): List<Pair<Int, Track>> = p.uris.mapIndexedNotNull { i, u -> (byUri[u] ?: extra[u])?.let { i to it } }

    // ---------- DLNA（ネットワーク上のメディアサーバー）----------

    private val pageCache = HashMap<String, DlnaPage>()

    fun discoverDlna() {
        if (_state.value.dlnaSearching) return
        if (!PlayerEngine.get(getApplication()).ensureLocalNetwork()) return // Android 17+：許可が先
        _state.update { it.copy(dlnaSearching = true) }
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { Dlna.discover() }.getOrDefault(emptyList()) }
            _state.update { it.copy(dlnaServers = found, dlnaSearching = false, dlnaSearched = true) }
        }
    }

    fun server(location: String) = _state.value.dlnaServers.firstOrNull { it.location == location }

    /** フォルダの中身。一度開いたフォルダは戻ったときすぐ出せるよう覚えておく。 */
    suspend fun browse(server: DlnaServer, id: String, force: Boolean = false): Result<DlnaPage> {
        val key = "${server.controlUrl}#$id"
        if (!force) pageCache[key]?.let { return Result.success(it) }
        return withContext(Dispatchers.IO) { runCatching { Dlna.browse(server, id) } }
            .onSuccess { page -> pageCache[key] = page; page.tracks.forEach(::remember) }
    }

    // ---------- プレイリスト ----------

    fun createPlaylist(name: String, initial: List<Track> = emptyList()): Long {
        val id = System.currentTimeMillis()
        initial.forEach(::remember)
        edit { it + Playlist(id, name.ifBlank { "New playlist" }, initial.map(Track::uri)) }
        return id
    }

    /** すでに入っている曲は足さない。足した曲数を返す。 */
    fun addToPlaylist(id: Long, tracks: List<Track>): Int {
        val have = _state.value.playlists.firstOrNull { it.id == id }?.uris?.toSet() ?: return 0
        val new = tracks.filter { it.uri !in have }.distinctBy { it.uri }
        new.forEach(::remember)
        if (new.isNotEmpty()) edit { ls -> ls.map { if (it.id == id) it.copy(uris = it.uris + new.map(Track::uri)) else it } }
        return new.size
    }

    fun removeFromPlaylist(id: Long, index: Int) =
        edit { ls -> ls.map { if (it.id == id) it.copy(uris = it.uris.toMutableList().apply { removeAt(index) }) else it } }

    fun moveInPlaylist(id: Long, from: Int, to: Int) = edit { ls ->
        ls.map {
            if (it.id != id || to !in it.uris.indices || from !in it.uris.indices) it
            else it.copy(uris = it.uris.toMutableList().apply { add(to, removeAt(from)) })
        }
    }

    fun renamePlaylist(id: Long, name: String) = edit { ls -> ls.map { if (it.id == id) it.copy(name = name) else it } }
    fun deletePlaylist(id: Long) = edit { ls -> ls.filterNot { it.id == id } }

    /** 書き出したファイルのプレイリストを足す。同じ名前のものには、入っていない曲だけを足す。 */
    fun mergePlaylists(lists: List<Pair<String, List<Track>>>) = edit { now ->
        var id = System.currentTimeMillis(); val out = now.toMutableList()
        for ((name, ts) in lists) { val uris = ts.map(Track::uri); val i = out.indexOfFirst { it.name == name }
            if (i < 0) out += Playlist(id++, name, uris) else out[i] = out[i].copy(uris = out[i].uris + uris.filter { it !in out[i].uris }) }
        out
    }

    private fun edit(f: (List<Playlist>) -> List<Playlist>) {
        _state.update { it.copy(playlists = f(it.playlists)) }
        val snapshot = _state.value.playlists
        val used = snapshot.flatMapTo(HashSet()) { it.uris }
        val extras = extra.filterKeys { it in used }.values.toList()
        viewModelScope.launch(saveDispatcher) { Library.savePlaylists(ctx, snapshot, extras) }
    }
}
