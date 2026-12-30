package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * 再生の記録・プレイリスト・テーマ・「好き／出さない」の書き出しと読み込み（版191）。
 * 曲の番号（uri）は端末ごとに違うので、曲名・アーティスト・ファイル名・長さで書き、読み込む端末の曲と照合する。API キーは入れない。
 * 読み込みは足し合わせ（回数は多い方）なので、同じファイルを二度読み込んでも増えない。
 */
object Backup {
    private const val MAX_BYTES = 30 * 1024 * 1024

    fun export(ctx: Context, tracks: List<Track>, playlists: List<Playlist>): String {
        val byUri = tracks.associateBy { it.uri.toString() }
        val index = LinkedHashMap<String, Int>(); val songs = JSONArray()
        fun id(uri: String): Int? { val t = byUri[uri] ?: return null
            return index.getOrPut(uri) { songs.put(JSONArray().put(t.title ?: "").put(t.artist ?: "").put(t.albumArtist ?: "").put(t.album ?: "").put(t.fileName).put(t.durationMs)); songs.length() - 1 } }
        fun pairs(m: Map<String, Pair<Int, Long>>) = JSONObject().apply { m.forEach { (u, v) -> id(u)?.let { put(it.toString(), JSONArray().put(v.first).put(v.second)) } } }
        fun strings(s: Collection<String>) = JSONArray(s.filter { !it.startsWith("u:") })
        val o = JSONObject().put("app", "Tuneingam").put("v", 1)
            .put("counts", JSONObject().apply { PlayHistory.counts(ctx).forEach { (u, n) -> id(u)?.let { put(it.toString(), n) } } })
            .put("recent", JSONArray().apply { PlayHistory.recent(ctx).forEach { (u, at) -> id(u)?.let { put(JSONArray().put(it).put(at)) } } })
            .put("skips", pairs(PlayHistory.skips(ctx))).put("qskips", pairs(PlayHistory.quickSkips(ctx))).put("total", PlayHistory.total(ctx))
            .put("liked", strings(Taste.keys(ctx, "liked"))).put("blocked", strings(Taste.keys(ctx, "blocked")))
            .put("themes", JSONArray(ThemeLists.list(ctx)))
            .put("playlists", JSONArray().apply { playlists.forEach { p -> put(JSONObject().put("name", p.name).put("s", JSONArray(p.uris.mapNotNull { id(it.toString()) }))) } })
        return o.put("songs", songs).toString()
    }

    /** 読み込んだ中身のうち、この端末の曲と照合できたもの。 */
    class Loaded(val found: Int, val total: Int, val playlists: List<Pair<String, List<Track>>>, val commit: () -> Unit)

    fun load(ctx: Context, text: String, tracks: List<Track>): Loaded {
        val o = JSONObject(text)
        require(o.optString("app") == "Tuneingam") { tr("This is not a Tuneingam backup file.") }
        val byKey = tracks.groupBy(ShuffleOrder::songKey); val byFile = tracks.groupBy { it.fileName }
        val songs = o.getJSONArray("songs")
        val mine: List<Track?> = (0 until songs.length()).map { i ->
            val a = songs.getJSONArray(i); val dur = a.optLong(5)
            fun s(n: Int) = a.optString(n).ifEmpty { null }
            val x = Track(uri = Uri.EMPTY, fileName = a.optString(4), title = s(0), artist = s(1), albumArtist = s(2), album = s(3), durationMs = dur)
            val same = byKey[ShuffleOrder.songKey(x)]
            same?.filter { it.album == x.album }?.ifEmpty { same }?.minByOrNull { abs(it.durationMs - dur) }
                ?: byFile[x.fileName]?.firstOrNull { x.fileName.isNotEmpty() && abs(it.durationMs - dur) < 2000 }
        }
        fun uriOf(i: Int) = mine.getOrNull(i)?.uri?.toString()
        fun <T> table(name: String, get: (JSONObject, String) -> T): List<Pair<String, T>> = o.optJSONObject(name)?.let { m ->
            m.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let(::uriOf)?.let { it to get(m, k) } }.toList() } ?: emptyList()
        fun strings(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
        val counts = table("counts") { m, k -> m.getInt(k) }
        val pair = { m: JSONObject, k: String -> m.getJSONArray(k).let { it.getInt(0) to it.getLong(1) } }
        val skips = table("skips", pair); val qskips = table("qskips", pair)
        val recent = o.optJSONArray("recent")?.let { r -> (0 until r.length()).mapNotNull { i -> r.getJSONArray(i).let { a -> uriOf(a.getInt(0))?.let { it to a.getLong(1) } } } } ?: emptyList()
        val lists = o.optJSONArray("playlists")?.let { p -> (0 until p.length()).map { i -> val l = p.getJSONObject(i); val s = l.getJSONArray("s")
            l.getString("name") to (0 until s.length()).mapNotNull { mine.getOrNull(s.getInt(it)) } } } ?: emptyList()
        val liked = strings("liked").toSet(); val blocked = strings("blocked").toSet(); val themes = strings("themes"); val total = o.optLong("total")
        return Loaded(mine.count { it != null }, mine.size, lists) {
            PlayHistory.merge(ctx, counts, recent, skips, qskips, total)
            Taste.merge(ctx, liked, blocked)
            val have = ThemeLists.list(ctx); themes.filter { it !in have }.asReversed().forEach { ThemeLists.add(ctx, it) }
        }
    }

    fun read(ctx: Context, uri: Uri): String = readBytes(ctx, uri).toString(Charsets.UTF_8)

    fun readBytes(ctx: Context, uri: Uri): ByteArray = ctx.contentResolver.openInputStream(uri)!!.use { inp ->
        val out = java.io.ByteArrayOutputStream(); val b = ByteArray(65536)
        while (true) { val n = inp.read(b); if (n < 0) break; out.write(b, 0, n); require(out.size() <= MAX_BYTES) { tr("The file is too large.") } }
        out.toByteArray()
    }
}

/** 設定画面の「書き出す」「読み込む」の 2 行。 */
@Composable
fun BackupRows(pvm: PlayerEngine, lib: LibState, lvm: LibraryViewModel) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(Backup.export(ctx, lib.tracks, lib.playlists).toByteArray()) } } }
            pvm.notify(r.fold({ tr("Saved") }, { tr("Couldn’t save:") + " " + it.message }))
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Backup.load(ctx, Backup.read(ctx, uri), lib.tracks) } }
            r.onSuccess { l -> l.commit(); lvm.mergePlaylists(l.playlists); pvm.notify(I18n.f("Loaded. {0} of {1} songs were found on this device.", l.found, l.total)) }
                .onFailure { pvm.notify(tr("Couldn’t load:") + " " + it.message) }
        }
    }
    // 曲の一覧を読み終える前は照合できない（空の書き出し・取りこぼしを防ぐ）
    val ready = lib.tracks.isNotEmpty() && !lib.loading
    val wait = { pvm.notify(tr("The library is still loading. Try again in a moment.")) }
    SettingRow(Icons.Save, "Export play history and playlists", tr("To a file: play counts, likes, playlists and themes (no API keys)"),
        onClick = { if (ready) save.launch("Tuneingam-backup.json") else wait() }) { Chevron() }
    SettingRow(Icons.Folder, "Import play history and playlists", tr("Adds to what is on this device; nothing is deleted"),
        onClick = { if (ready) open.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) else wait() }) { Chevron() }
}
