package jp.tokan.bitperfect

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import java.text.Normalizer

// 版195：並び順・ジャンル／フォルダ別・検索・曲のメニュー・M3U・並べ替えのできる一覧

/** 一覧の並び順。 */
enum class SortBy(val label: String) { NAME("Name"), ADDED("Date added"), YEAR("Year"), LENGTH("Length"), ARTIST("Artist") }

object Browse {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun sortOf(ctx: Context, what: String): SortBy = SortBy.entries.firstOrNull { it.name == prefs(ctx).getString("sort_$what", null) } ?: SortBy.NAME
    fun setSort(ctx: Context, what: String, by: SortBy) = prefs(ctx).edit().putString("sort_$what", by.name).apply()

    fun songs(all: List<Track>, by: SortBy): List<Track> = when (by) {
        SortBy.ADDED -> all.sortedByDescending { it.added }
        SortBy.YEAR -> all.sortedByDescending { it.year }
        SortBy.LENGTH -> all.sortedByDescending { it.durationMs }
        else -> all
    }

    fun albums(all: List<Album>, by: SortBy): List<Album> = when (by) {
        SortBy.ADDED -> all.sortedByDescending { a -> a.tracks.maxOf { it.added } }
        SortBy.YEAR -> all.sortedByDescending { it.year }
        SortBy.ARTIST -> with(Library) { all.sortedByName { it.artist } }
        else -> all
    }

    /** ジャンル（"genre"）・フォルダ（"folder"）ごとの曲。名前は表示用に [groupName] を通す。 */
    fun groups(all: List<Track>, kind: String): List<Pair<String, List<Track>>> = with(Library) {
        if (kind == "folder") return all.groupBy { it.folder }.map { (p, ts) -> p to ts.sortedByName { it.fileName } }.sortedByName { it.first }
        val by = LinkedHashMap<String, Pair<String, ArrayList<Track>>>() // 大文字小文字の違いは同じジャンルとみなす
        for (t in all) for (g in t.genre.orEmpty().split(';', '\u0000').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("") }.distinctBy { it.lowercase() })
            by.getOrPut(g.lowercase()) { g to ArrayList() }.second.add(t)
        val (none, named) = by.values.map { (n, ts) -> n to ts.toList() }.partition { it.first.isEmpty() }
        named.sortedByName { it.first } + none
    }

    fun groupName(kind: String, key: String): String =
        if (kind == "genre") key.ifEmpty { tr("No genre") } else key.trimEnd('/').substringAfterLast('/').ifEmpty { tr("Storage root") }
}

/** 検索：全角半角・大文字小文字・ひらがなカタカナを区別せず、空白で区切った言葉が全部入っているもの。 */
object Search {
    fun fold(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
        return buildString(n.length) { for (c in n) append(if (c in 'ァ'..'ヶ') c - 0x60 else c) }
    }

    fun words(q: String): List<String> = fold(q).split(Regex("\\s+")).filter { it.isNotEmpty() }
    fun hit(words: List<String>, vararg texts: String): Boolean = fold(texts.joinToString(" ")).let { h -> words.isNotEmpty() && words.all { it in h } }

    @Volatile private var hay: Pair<List<Track>, List<String>>? = null // 曲ごとの検索用の文（1 文字打つたびに作り直さない）

    /** 曲名・アーティスト・アルバム・ファイル名で探す。曲名がぴったり合うもの → 曲名の先頭が合うもの → アーティスト名が合うもの → その他 の順。 */
    fun tracks(all: List<Track>, q: String): List<Track> {
        val ws = words(q).ifEmpty { return emptyList() }
        val h = hay?.takeIf { it.first === all } ?: (all to all.map { fold(listOfNotNull(it.title, it.artist, it.albumArtist, it.album, it.fileName).joinToString(" ")) }).also { hay = it }
        val whole = ws.joinToString(" ")
        return all.filterIndexed { i, _ -> ws.all { it in h.second[i] } }.sortedByDescending { t ->
            val ti = fold(t.displayTitle)
            if (ti == whole) 3 else if (ti.startsWith(whole)) 2 else if (fold(t.displayArtist) == whole) 1 else 0
        }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun recent(ctx: Context): List<String> = prefs(ctx).getString("searches", "").orEmpty().split('\n').filter { it.isNotEmpty() }
    fun remember(ctx: Context, q: String) {
        val s = q.trim().replace('\n', ' ').ifEmpty { return }
        prefs(ctx).edit().putString("searches", (listOf(s) + recent(ctx).filter { !it.equals(s, true) }).take(10).joinToString("\n")).apply()
    }
    fun clearRecent(ctx: Context) = prefs(ctx).edit().remove("searches").apply()
}

/** M3U のプレイリスト（ほかの再生アプリ・PC とのやり取り用）。曲はファイル名で照合する。 */
object M3u {
    fun write(tracks: List<Track>): String = "#EXTM3U\n" + tracks.filter { !it.isRemote }.joinToString("") {
        "#EXTINF:${it.durationMs / 1000},${it.displayArtist} - ${it.displayTitle}\n${it.folder}${it.fileName}\n".replace("\r", "")
    }

    /** 見つかった曲と、書かれていた曲の数。 */
    fun read(bytes: ByteArray, all: List<Track>): Pair<List<Track>, Int> {
        val text = try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
            catch (_: java.nio.charset.CharacterCodingException) { String(bytes, java.nio.charset.Charset.forName("windows-31j")) } // 古い .m3u は Shift_JIS
        val byFile = all.groupBy { Search.fold(it.fileName) }
        val byName = all.associateBy { Search.fold("${it.displayArtist} - ${it.displayTitle}") }
        val out = ArrayList<Track>(); var total = 0; var info = ""
        for (raw in text.removePrefix("\uFEFF").lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF")) info = l.substringAfter(',', "")
            if (l.isEmpty() || l.startsWith("#")) continue
            total++
            val path = Search.fold((if (l.startsWith("file:")) Uri.decode(l) else l).replace('\\', '/'))
            // 同じファイル名が複数あれば、フォルダまで含めて後ろから長く一致するもの
            val t = byFile[path.substringAfterLast('/')]?.maxByOrNull { Search.fold(it.folder + it.fileName).commonSuffixWith(path).length } ?: byName[Search.fold(info)]
            if (t != null) out += t
            info = ""
        }
        return out to total
    }
}

/** この端末の音楽一覧（MediaStore）にある曲か。 */
fun onDevice(t: Track) = t.uri.authority == MediaStore.AUTHORITY

/** 曲名・アーティスト名など。画面の言葉（「Music」「Close」など）と同じ名前の曲が訳されてしまわないよう、訳すのは「不明な〜」だけ。 */
fun shown(name: String) = if (name == Track.UNKNOWN_ARTIST || name == Track.UNKNOWN_ALBUM) tr(name) else name

/** 名前の表示（[shown] を通すだけで、ほかは訳さない）。 */
@Composable
fun NameText(
    text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, fontWeight: FontWeight? = null,
    overflow: androidx.compose.ui.text.style.TextOverflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, maxLines: Int = 1,
    style: androidx.compose.ui.text.TextStyle = androidx.compose.material3.LocalTextStyle.current,
) = androidx.compose.material3.Text(shown(text), modifier, color = color, fontWeight = fontWeight, overflow = overflow, maxLines = maxLines, style = style)

/** 曲のメニュー（一覧の ⋮ と再生画面の ⋮ で共通）。inPlayer なら、再生画面にボタンがあるもの・今の曲には意味のないものを除く。 */
fun trackMenu(ctx: Context, t: Track, a: TrackActions, inPlayer: Boolean = false): List<Pair<String, () -> Unit>> = buildList {
    val song = !t.live && !t.podcast
    if (!inPlayer) { add("Play next" to { a.playNext(t) }); add("Add to queue" to { a.enqueue(t) }) }
    if (song) add("Add to playlist…" to { a.addToPlaylist(t) })
    if (song && !inPlayer) {
        add((if (Taste.liked(ctx, t)) "Remove like" else "Like") to { Taste.toggle(ctx, t, "liked"); Unit })
        add((if (Taste.blocked(ctx, t)) "Allow in recommendations" else "Don’t recommend again") to { Taste.toggle(ctx, t, "blocked"); Unit })
    }
    if (onDevice(t)) { add("Go to artist" to { a.goArtist(t) }); add("Go to album" to { a.goAlbum(t) }) }
    if (TagEditor.editable(t)) add("Edit tags…" to { a.editTags(t) })
    if (song) add("Song details" to { a.details(t) })
    if (onDevice(t)) {
        add("Share" to { share(ctx, listOf(t)) })
        if (Build.VERSION.SDK_INT >= 30) add("Delete from device…" to { a.delete(listOf(t)) })
    }
}

fun share(ctx: Context, tracks: List<Track>) {
    val uris = ArrayList(tracks.filter(::onDevice).map { it.uri })
    if (uris.isEmpty()) return
    val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    i.setType("audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    i.clipData = android.content.ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
    runCatching { ctx.startActivity(Intent.createChooser(i, null)) }
}

/** 端末から曲を消す（Android 11 以降。OS の確認画面が出て、許可したときだけ消える）。 */
@Composable
fun rememberDeleter(onDeleted: (Set<Uri>) -> Unit): (List<Track>) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf(emptySet<Uri>()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && pending.isNotEmpty()) onDeleted(pending)
        pending = emptySet()
    }
    return { ts ->
        val uris = ts.filter(::onDevice).map { it.uri }
        if (Build.VERSION.SDK_INT >= 30 && uris.isNotEmpty()) {
            pending = uris.toSet()
            ask.launch(IntentSenderRequest.Builder(MediaStore.createDeleteRequest(ctx.contentResolver, uris).intentSender).build())
        }
    }
}

/** 曲の詳細（タグ・音質・ファイルの場所・再生回数）。 */
@Composable
fun SongDetails(t: Track, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val rows = remember(t) {
        listOf(
            "Title" to t.displayTitle, "Artist" to shown(t.displayArtist), "Album artist" to t.albumArtist.orEmpty(), "Album" to shown(t.displayAlbum),
            "Track number" to (if (t.trackNo > 0) (if (t.discNo > 0) "${t.discNo}-" else "") + t.trackNo else ""),
            "Year" to (if (t.year > 0) "${t.year}" else ""), "Genre" to t.genre.orEmpty(), "Length" to (if (t.durationMs > 0) fmtTime(t.durationMs) else ""),
            "Format" to listOf(t.formatLabel, if (t.sampleRate > 0) "${t.sampleRate / 1000.0} kHz" else "", t.bitrateLabel).filter { it.isNotEmpty() }.joinToString(" · "),
            "Play count" to "${PlayHistory.counts(ctx)[t.uri.toString()] ?: 0}",
            "Date added" to (if (t.added > 0) java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, I18n.locale()).format(java.util.Date(t.added * 1000)) else ""),
            "File" to (if (t.isRemote) t.uri.host.orEmpty() else t.folder + t.fileName),
        ).filter { it.second.isNotEmpty() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Song details") },
        text = {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { rows.forEach { (k, v) -> Item(k, v) } }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) }, text = { Text(text) },
    confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

/** 並び順を選ぶボタン（今の並び順を表示）。more はその下に並べる項目。 */
@Composable
fun SortChip(options: List<SortBy>, current: SortBy, more: List<Pair<String, () -> Unit>> = emptyList(), onPick: (SortBy) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { open = true }, label = { FitText(current.label) }, leadingIcon = { Icon(Icons.Sort, "Sort", Modifier.size(18.dp)) })
        DropdownMenu(open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(o.label, fontWeight = if (o == current) FontWeight.Bold else null) },
                trailingIcon = if (o == current) ({ Icon(Icons.Check, null, Modifier.size(18.dp)) }) else null, onClick = { open = false; onPick(o) }) }
            if (more.isNotEmpty()) HorizontalDivider()
            more.forEach { (l, f) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; f() }) }
        }
    }
}

/** ジャンル・フォルダの一覧。 */
@Composable
fun GroupListScreen(kind: String, lib: LibState, nav: LibNav) {
    val groups = remember(lib.tracks, kind) { Browse.groups(lib.tracks, kind) }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text(if (kind == "genre") "Genres" else "Folders", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
            items(groups, key = { it.first }) { (k, ts) ->
                ListRow(lead = { IconBox(if (kind == "genre") Icons.Note else Icons.Folder) }, title = Browse.groupName(kind, k),
                    sub = countLabel(ts.size, "song") + (if (kind == "folder" && k.isNotEmpty()) " · $k" else "")) { nav.go(Route.GroupR(kind, k)) }
            }
        }
    }
}

/**
 * 右端のつまみを上下に動かして並べ替える曲の一覧（キューとプレイリストで共通）。動かしている間は画面の中だけで並べ替え、離したときに onMove(元の番号, 先の番号) で確定する。
 * top は一覧の先頭に置く見出しなど（topCount 個）。row の id は並べ替える前の番号。
 */
@Composable
fun ReorderableTracks(items: List<Track>, state: LazyListState, onMove: (Int, Int) -> Unit, topCount: Int = 0, top: LazyListScope.() -> Unit = {}, row: @Composable (i: Int, id: Int, t: Track) -> Unit) {
    val rows = remember(items) { mutableStateListOf<Pair<Int, Track>>().apply { addAll(items.mapIndexed { i, t -> i to t }) } }
    var dragId by remember(items) { mutableIntStateOf(-1) }
    var dragY by remember(items) { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    fun onDrag(dy: Float) {
        dragY += dy
        val cur = rows.indexOfFirst { it.first == dragId } + topCount; val info = state.layoutInfo
        val me = info.visibleItemsInfo.firstOrNull { it.index == cur } ?: return
        val y = me.offset + dragY; val mid = y + me.size / 2
        val to = info.visibleItemsInfo.firstOrNull { it.index != cur && it.index >= topCount && it.index < topCount + rows.size && mid >= it.offset && mid < it.offset + it.size }
        if (to != null) {
            // 一番上の行が入れ替わると一覧がその行を追いかけて動くので、今の位置に留める
            if (cur == state.firstVisibleItemIndex || to.index == state.firstVisibleItemIndex)
                state.requestScrollToItem(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
            rows.add(to.index - topCount, rows.removeAt(cur - topCount))
            dragY += me.offset - to.offset
        }
        // 上下の端まで動かしたら一覧を送る
        val by = if (y < info.viewportStartOffset) -24f else if (y + me.size > info.viewportEndOffset) 24f else 0f
        if (by != 0f) scope.launch { dragY += state.scrollBy(by) }
    }
    LazyColumn(state = state, contentPadding = PaddingValues(bottom = 32.dp)) {
        top()
        itemsIndexed(rows, key = { _, r -> "${r.first}/${r.second.uri}" }) { i, (id, t) ->
            val dragging = dragId == id
            Row(
                Modifier.zIndex(if (dragging) 1f else 0f).graphicsLayer { translationY = if (dragging) dragY else 0f }
                    .background(if (dragging) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) { row(i, id, t) }
                Icon(Icons.Drag, "Drag to reorder", Modifier.size(48.dp).pointerInput(id, items) {
                    val drop = { val to = rows.indexOfFirst { it.first == id }; dragId = -1; dragY = 0f; onMove(id, to) }
                    detectDragGestures(onDragStart = { dragId = id; dragY = 0f }, onDrag = { ch, d -> ch.consume(); onDrag(d.y) }, onDragEnd = drop, onDragCancel = drop)
                }.padding(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
