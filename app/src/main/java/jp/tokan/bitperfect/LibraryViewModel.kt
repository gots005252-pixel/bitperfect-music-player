package jp.tokan.bitperfect

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class LibState(
    val hasPermission: Boolean = false,
    val loading: Boolean = false,
    val progress: String? = null,
    val tracks: List<Track> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val folders: List<Uri> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
) {
    private val byUri: Map<Uri, Track> by lazy { tracks.associateBy { it.uri } }
    fun resolve(p: Playlist): List<Track> = p.uris.mapNotNull { byUri[it] }
}

/**
 * 曲ライブラリ（タグで分類）とプレイリストを管理する。
 * 保存先はアプリ専用領域の JSON（追加フォルダ・そのタグのキャッシュ・プレイリスト）。
 */
class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val file = File(app.filesDir, "library.json")
    private val saveLock = Mutex()
    private val _state = MutableStateFlow(LibState())
    val state: StateFlow<LibState> = _state

    /** 追加フォルダから読んだタグのキャッシュ（再スキャン時にファイルを開き直さない）。 */
    private var folderCache: Map<Uri, Track> = emptyMap()
    private var refreshAgain = false

    init {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { load() }
            refresh()
        }
    }

    fun onPermissionResult() = refresh()

    private fun permitted() =
        ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** ライブラリを読み直す（端末の音楽インデックス＋追加フォルダ）。 */
    fun refresh() {
        if (_state.value.loading) { refreshAgain = true; return }
        val perm = permitted()
        _state.update { it.copy(hasPermission = perm, loading = true, progress = null) }
        viewModelScope.launch {
            val tracks = withContext(Dispatchers.IO) {
                val media = if (perm) runCatching { Library.queryMediaStore(ctx) }.getOrDefault(emptyList()) else emptyList()
                val fromFolders = scanFolders(_state.value.folders)
                // 同じファイルが両方に出る場合は端末インデックス側を優先
                val seen = media.mapTo(HashSet()) { dupKey(it) }
                media + fromFolders.filter { seen.add(dupKey(it)) }
            }
            val albums = withContext(Dispatchers.Default) { Library.buildAlbums(tracks) }
            val artists = withContext(Dispatchers.Default) { Library.buildArtists(albums) }
            _state.update { it.copy(loading = false, progress = null, tracks = tracks, albums = albums, artists = artists) }
            save()
            if (refreshAgain) { refreshAgain = false; refresh() }
        }
    }

    private fun dupKey(t: Track) = "${t.fileName}|${t.durationMs / 1000}"

    private fun scanFolders(folders: List<Uri>): List<Track> {
        val out = mutableListOf<Track>()
        val cache = HashMap<Uri, Track>()
        for (tree in folders) {
            val files = runCatching { Library.listTree(ctx, tree) }.getOrDefault(emptyList())
            files.forEachIndexed { i, (uri, name) ->
                val t = folderCache[uri] ?: Library.readTags(ctx, uri, name).also {
                    if (i % 20 == 0) _state.update { s -> s.copy(progress = "タグを読み込み中 ${i + 1}/${files.size}") }
                }
                cache[uri] = t
                out += t
            }
        }
        folderCache = cache
        return out
    }

    fun addFolder(tree: Uri) {
        try { ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        if (tree in _state.value.folders) return refresh()
        _state.update { it.copy(folders = it.folders + tree) }
        refresh()
    }

    fun removeFolder(tree: Uri) {
        try { ctx.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        _state.update { it.copy(folders = it.folders - tree) }
        refresh()
    }

    // ---------------------------------------------------------------- プレイリスト

    fun createPlaylist(name: String, tracks: List<Track> = emptyList()): Long {
        val id = System.currentTimeMillis()
        updatePlaylists { it + Playlist(id, name.trim().ifEmpty { "新しいプレイリスト" }, tracks.map { t -> t.uri }) }
        return id
    }

    fun renamePlaylist(id: Long, name: String) =
        updatePlaylists { ps -> ps.map { if (it.id == id) it.copy(name = name.trim().ifEmpty { it.name }) else it } }

    fun deletePlaylist(id: Long) = updatePlaylists { ps -> ps.filterNot { it.id == id } }

    fun addToPlaylist(id: Long, tracks: List<Track>) =
        updatePlaylists { ps -> ps.map { if (it.id == id) it.copy(uris = it.uris + tracks.map { t -> t.uri }) else it } }

    fun removeFromPlaylist(id: Long, index: Int) =
        updatePlaylists { ps -> ps.map { if (it.id == id) it.copy(uris = it.uris.filterIndexed { i, _ -> i != index }) else it } }

    fun moveInPlaylist(id: Long, from: Int, to: Int) = updatePlaylists { ps ->
        ps.map { p ->
            if (p.id != id || to !in p.uris.indices) p
            else p.copy(uris = p.uris.toMutableList().apply { add(to, removeAt(from)) })
        }
    }

    private fun updatePlaylists(f: (List<Playlist>) -> List<Playlist>) {
        _state.update { it.copy(playlists = f(it.playlists)) }
        save()
    }

    // ---------------------------------------------------------------- 保存

    private fun load() {
        if (!file.exists()) return
        try {
            val o = JSONObject(file.readText())
            val folders = o.optJSONArray("folders").strings().map(Uri::parse)
            folderCache = o.optJSONArray("cache").objects().map(Track::fromJson).associateBy { it.uri }
            val playlists = o.optJSONArray("playlists").objects().map { p ->
                Playlist(p.getLong("id"), p.getString("name"), p.optJSONArray("uris").strings().map(Uri::parse))
            }
            _state.update { it.copy(folders = folders, playlists = playlists) }
        } catch (_: Exception) {
            // 壊れた保存ファイルは無視して空から始める
        }
    }

    private fun save() {
        val s = _state.value
        val json = JSONObject()
            .put("folders", JSONArray(s.folders.map { it.toString() }))
            .put("cache", JSONArray(folderCache.values.map { it.toJson() }))
            .put("playlists", JSONArray(s.playlists.map { p ->
                JSONObject().put("id", p.id).put("name", p.name).put("uris", JSONArray(p.uris.map { it.toString() }))
            }))
            .toString()
        viewModelScope.launch(Dispatchers.IO) {
            saveLock.withLock {
                val tmp = File(file.path + ".tmp")
                tmp.writeText(json)
                tmp.renameTo(file) // 書き込み途中で落ちても元ファイルを壊さない
            }
        }
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else List(length()) { getString(it) }
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else List(length()) { getJSONObject(it) }
}
