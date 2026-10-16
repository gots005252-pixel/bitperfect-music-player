package jp.tokan.bitperfect

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 自動で付けたジャケット画像のうち「間違っているかもしれない」ものの控え（あとで見直すため）。
 * どのアルバムに・どこの画像を付けたかだけを端末内に残す。見直して OK にするか、選び直すと消える。
 */
object CoverLog {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("covers", Context.MODE_PRIVATE)
    fun key(album: String, artist: String) = "$album\u0001$artist"

    fun review(ctx: Context): Map<String, JSONObject> = runCatching {
        val o = JSONObject(prefs(ctx).getString("review", "{}")!!)
        o.keys().asSequence().associateWith { o.getJSONObject(it) }
    }.getOrDefault(emptyMap())

    private fun save(ctx: Context, m: Map<String, JSONObject>) =
        prefs(ctx).edit().putString("review", JSONObject().apply { m.forEach { (k, v) -> put(k, v) } }.toString()).apply()

    fun markReview(ctx: Context, album: String, artist: String, c: CoverArt.Candidate) =
        save(ctx, review(ctx) + (key(album, artist) to JSONObject().put("src", c.source).put("title", c.title).put("artist", c.artist)))

    fun confirm(ctx: Context, album: String, artist: String) {
        val m = review(ctx)
        if (key(album, artist) in m) save(ctx, m - key(album, artist))
    }
}

/**
 * ジャケット画像をまとめて探して付ける処理。画面を離れても・アプリを裏に回しても続ける
 * （常駐サービスで通知に進み具合を出す）。画面はこの状態を表示するだけ。
 */
object CoverJob {
    enum class Phase { IDLE, SCANNING, SEARCHING, EMBEDDING }

    class Item(val album: String, val artist: String, val albumId: Long, val year: Int, val tracks: List<Track>, val hasArt: Boolean = false, flagged: Boolean = false, val note: String = "") {
        var candidate by mutableStateOf<CoverArt.Candidate?>(null)
        var state by mutableIntStateOf(0) // 0 未検索・1 検索中・2 見つかった・3 見つからない
        var on by mutableStateOf(true)
        var weak by mutableStateOf(false)
        var flagged by mutableStateOf(flagged) // 「要確認」（自動で付けた確かでない画像）
        var same by mutableStateOf<Boolean?>(null) // 再確認：見つかった画像が今の画像と同じか
    }

    var mode by mutableStateOf("missing") // missing＝画像なし / check＝画像あり（再確認。要確認を先頭に）
    var items by mutableStateOf<List<Item>?>(null)
    var phase by mutableStateOf(Phase.IDLE)
    var done by mutableIntStateOf(0)
    var total by mutableIntStateOf(0)
    var fails by mutableStateOf<List<Pair<Track, String>>?>(null)
    var scanned by mutableStateOf(0 to 0)

    val busy: Boolean get() = phase == Phase.SEARCHING || phase == Phase.EMBEDDING
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** 対象のアルバムを並べる。画像の有無は端末のアルバム画像と曲の埋め込み画像で判断。 */
    fun load(ctx: Context, lib: LibState, m: String) {
        if (busy) return
        job?.cancel()
        mode = if (m == "check") "check" else "missing"; items = null; phase = Phase.SCANNING
        val app = ctx.applicationContext
        CoverArt.app = app; CoverArt.library = lib.albums
        job = scope.launch {
            val albums = lib.albums.filter { it.title != Track.UNKNOWN_ALBUM }.map { a -> a to a.tracks.filter(TagEditor::editable) }.filter { it.second.isNotEmpty() }
            val log = CoverLog.review(app)
            val out = withContext(Dispatchers.IO) {
                albums.mapIndexedNotNull { i, (a, ts) ->
                    scanned = i + 1 to albums.size
                    val has = Library.albumArt(app, a.id, ts.first().uri, 96) != null
                    val artist = a.artist.takeIf { it != Track.UNKNOWN_ARTIST }.orEmpty()
                    val j = log[CoverLog.key(a.title, a.artist)] ?: log[CoverLog.key(a.title, artist)]
                    when {
                        mode == "missing" && !has -> Item(a.title, artist, a.id, a.year, ts)
                        mode == "check" && has -> Item(a.title, artist, a.id, a.year, ts, true, j != null,
                            j?.let { "${it.optString("src")}: ${it.optString("title")}" } ?: "")
                        else -> null
                    }
                }.sortedByDescending { it.flagged } // 要確認を先頭に
            }
            items = out; phase = Phase.IDLE
        }
    }

    /** 検索（画像なし）／再確認（画像あり）。画面を離れても続く。 */
    fun search(ctx: Context) {
        val list = items ?: return
        if (busy) return
        val app = ctx.applicationContext
        CoverArt.app = app
        val rules = NameRules.load(app)
        phase = Phase.SEARCHING
        val todo = list.filter { it.state != 2 }
        done = 0; total = todo.size
        RipService.start(app) // 画面を離れても続ける
        job = scope.launch {
            for (it0 in todo) {
                if (phase != Phase.SEARCHING) break
                it0.state = 1
                val m = withContext(Dispatchers.IO) {
                    runCatching { CoverArt.best(it0.album, it0.artist, it0.tracks, it0.year, rules, strictOnly = it0.hasArt) { phase != Phase.SEARCHING } }.getOrNull()
                }
                if (phase != Phase.SEARCHING) { it0.state = 0; break }
                it0.candidate = m?.candidate; it0.weak = m?.strong == false
                it0.state = if (m != null) 2 else 3
                if (!it0.hasArt) it0.on = m != null
                else if (m != null) {
                    // 再確認：見つかった画像と今の画像を見比べる
                    val same = withContext(Dispatchers.IO) { runCatching { CoverArt.looksSame(app, it0.albumId, it0.tracks.first().uri, m.candidate) }.getOrNull() }
                    it0.same = same
                    if (same == true) {
                        it0.on = false
                        // 確かな画像と同じ → 今の画像で正しい。「要確認」から外す
                        if (m.strong && it0.flagged) { CoverLog.confirm(app, it0.album, it0.artist); it0.flagged = false }
                    } else it0.on = m.strong && it0.flagged // 要確認の画像に、確かな別の画像が見つかったときだけ最初から置き換える
                } else it0.on = false
                done++
            }
            if (phase == Phase.SEARCHING) phase = Phase.IDLE
        }
    }

    fun stop() { if (phase == Phase.SEARCHING) phase = Phase.IDLE }

    /** 今の画像で OK（要確認から外す）。 */
    fun confirm(ctx: Context, it0: Item) {
        CoverLog.confirm(ctx, it0.album, it0.artist); it0.flagged = false; it0.on = false
    }

    /** チェックしたアルバムに埋め込む（書き込みの許可は先に得ておく）。 */
    fun embed(ctx: Context, onDone: (TagEditor.Result) -> Unit) {
        val chosen = items.orEmpty().filter { it.on && it.candidate != null }
        if (busy || chosen.isEmpty()) return
        val app = ctx.applicationContext
        CoverArt.app = app
        phase = Phase.EMBEDDING
        val tracks = chosen.flatMap { it.tracks }
        val owner = HashMap<Track, Item>().apply { chosen.forEach { b -> b.tracks.forEach { put(it, b) } } }
        done = 0; total = tracks.size
        RipService.start(app)
        job = scope.launch {
            // 画像はアルバムごとに 1 回だけ取りに行く（曲はアルバム順に並んでいる）
            var cacheFor: Item? = null; var cache: ByteArray? = null
            val r = TagEditor.apply(app, tracks, { t ->
                val b = owner.getValue(t)
                if (cacheFor !== b) {
                    cacheFor = b
                    cache = runCatching { b.candidate!!.let { c -> (CoverArt.download(c.fullUrl) ?: CoverArt.download(c.thumbUrl))?.let(CoverArt::prepare) } }.getOrNull()
                }
                TagChange(cover = cache ?: throw java.io.IOException(tr("Couldn’t download the image")))
            }) { n -> done = n }
            // 書けたアルバムを記録：確かでないものは「要確認」へ、確かなものは控えから外す
            val failedTracks = r.failed.map { it.first }.toSet()
            val ok = chosen.filter { b -> b.tracks.none { it in failedTracks } }
            ok.forEach { b -> if (b.weak) CoverLog.markReview(app, b.album, b.artist, b.candidate!!) else CoverLog.confirm(app, b.album, b.artist) }
            Library.markChanged(ok.map { it.albumId })
            items = items?.filter { it !in ok }
            if (r.failed.isNotEmpty()) fails = r.failed
            phase = Phase.IDLE
            onDone(r)
        }
    }
}

/** 書き込みの許可を得てから onGranted を呼ぶ（要らなければすぐ呼ぶ）。 */
@Composable
fun rememberWriteGrant(): (List<android.net.Uri>, () -> Unit) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Pair<List<android.net.Uri>, () -> Unit>?>(null) }
    lateinit var check: () -> Unit
    val intentL = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> if (r.resultCode == Activity.RESULT_OK) check() else pending = null }
    val permL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) check() else pending = null }
    check = {
        pending?.let { (uris, go) ->
            scope.launch {
                when (val g = TagEditor.needsGrant(ctx, uris)) {
                    is TagEditor.Grant.Intent -> intentL.launch(IntentSenderRequest.Builder(g.sender).build())
                    is TagEditor.Grant.Permission -> permL.launch(g.name)
                    null -> { pending = null; go() }
                }
            }
        }
    }
    return { uris, go -> pending = uris to go; check() }
}

/**
 * 保存済みの曲のジャケット画像をまとめて付ける・見直す画面。
 * 「画像なし」：自動で探して一覧で確かめ、まとめて埋め込む。
 * 「確認」：画像のあるアルバム（自動で付けた「要確認」を先頭に）。再確認すると探し直して今の画像と見比べ、
 *   同じなら OK、違えば「今 → 候補」を並べて出す（チェックしたものを置き換える）。✓で今の画像を OK にする。
 * 行をタップすると自分で画像を選べる。検索・埋め込みは画面を離れても続く。
 */
@Composable
fun CoverBatchScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val job = CoverJob
    val grant = rememberWriteGrant()
    var folder by remember { mutableStateOf(MusicFolder.name(ctx)) }
    val pickFolder = rememberMusicFolderPicker { folder = MusicFolder.name(ctx) }
    val flaggedCount = remember(job.items, job.phase) { CoverLog.review(ctx).size }
    LaunchedEffect(Unit) {
        CoverArt.app = ctx.applicationContext
        if (job.items == null && !job.busy) job.load(ctx, lib, if (flaggedCount > 0 && job.mode == "check") "check" else job.mode)
    }
    val check = job.mode == "check"

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text("Cover art", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Segmented(
            listOf("missing" to "No art", "check" to (if (flaggedCount > 0) I18n.f("Check ({0})", flaggedCount) else tr("Check"))), job.mode,
            Modifier.fillMaxWidth().padding(16.dp, 8.dp), enabled = !job.busy,
        ) { job.load(ctx, lib, it) }
        // 音楽フォルダ：選ぶと、その中の曲は確認なしで書き換えられ、フォルダの cover.jpg なども使える
        TextButton(onClick = pickFolder, Modifier.padding(horizontal = 8.dp)) {
            FitText(folder?.let { I18n.f("Music folder: {0}", it) } ?: tr("Choose music folder"))
        }
        val list = job.items
        if (list == null) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                if (job.scanned.second > 0) Text(I18n.f("Checking albums… {0} / {1}", job.scanned.first, job.scanned.second), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        if (list.isEmpty()) {
            Text(if (check) "No albums with cover art." else "Every album already has cover art.", Modifier.padding(20.dp))
            return@Column
        }
        Text(listOfNotNull(
            countLabel(list.size, "album"),
            list.count { it.flagged }.takeIf { it > 0 }?.let { I18n.f("{0} to check", it) },
            list.count { it.same == true }.takeIf { it > 0 }?.let { I18n.f("{0} OK", it) },
            list.count { it.state == 2 && it.same != true }.takeIf { it > 0 }?.let { I18n.f(if (check) "{0} different" else "{0} found", it) },
            list.count { it.state == 3 && !it.hasArt }.takeIf { it > 0 }?.let { I18n.f("{0} not found", it) },
            list.count { it.state == 3 && it.hasArt }.takeIf { it > 0 }?.let { I18n.f("{0} kept", it) },
        ).joinToString(" · "), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(list, key = { "${it.albumId}/${it.album}" }) { it0 ->
                Row(Modifier.fillMaxWidth().clickable { TagSession.tracks = it0.tracks; TagSession.coverItem = it0; nav.go(Route.CoverR) }.padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val c = it0.candidate
                    val offer = c != null && it0.same != true // 置き換え（または付ける）候補がある
                    Checkbox(it0.on && offer, { v -> it0.on = v }, enabled = offer && !job.busy)
                    // 今の画像（確認のとき）→ 候補
                    if (it0.hasArt) AlbumArt(it0.albumId, Modifier.size(48.dp), 6.dp, track = it0.tracks.firstOrNull()?.uri)
                    if (it0.hasArt && offer) Icon(Icons.Chevron, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (offer || !it0.hasArt) Box(Modifier.size(48.dp)) {
                        if (c != null) {
                            val bm by produceState<Bitmap?>(null, c.thumbUrl) { value = withContext(Dispatchers.IO) { CoverArt.thumb(c.thumbUrl) } }
                            bm?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop) }
                        } else AlbumArt(0, Modifier.fillMaxSize(), 6.dp)
                    }
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        androidx.compose.material3.Text(it0.album, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text(it0.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val (line, color) = when {
                            it0.state == 1 -> tr("Searching…") to MaterialTheme.colorScheme.primary
                            it0.same == true -> tr("Same as now — OK") to MaterialTheme.colorScheme.primary
                            it0.state == 2 && c != null -> ((if (it0.weak) tr("Check:") + " " else "") + (if (it0.hasArt) tr("Different image:") + " " else "") + srcLine(c)) to
                                (if (it0.weak) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                            it0.state == 3 && it0.hasArt -> tr("No reliable alternative — keeping the current image") to MaterialTheme.colorScheme.onSurfaceVariant
                            it0.state == 3 -> tr("Not found — tap to search") to MaterialTheme.colorScheme.error
                            it0.flagged -> (tr("Check:") + " " + it0.note) to MaterialTheme.colorScheme.tertiary
                            else -> "" to MaterialTheme.colorScheme.primary
                        }
                        if (line.isNotEmpty()) androidx.compose.material3.Text(line, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = color)
                    }
                    // 要確認：✓ で「今の画像で OK」
                    if (it0.flagged) IconButton(onClick = { job.confirm(ctx, it0) }) { Icon(Icons.Check, "OK") }
                }
            }
        }
        if (job.busy) Column(Modifier.fillMaxWidth().padding(16.dp, 6.dp)) {
            Text(I18n.f(if (job.phase == CoverJob.Phase.SEARCHING) "Searching… {0} / {1}" else "Embedding… {0} / {1}", job.done, job.total), style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(progress = { if (job.total > 0) job.done.toFloat() / job.total else 0f }, Modifier.fillMaxWidth().padding(top = 4.dp))
            Text("Continues in the background", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(tonalElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = job.phase != CoverJob.Phase.EMBEDDING, modifier = Modifier.weight(1f),
                    onClick = { if (job.phase == CoverJob.Phase.SEARCHING) job.stop() else job.search(ctx) },
                ) { FitText(if (job.phase == CoverJob.Phase.SEARCHING) "Stop" else if (check) "Re-check" else "Search") }
                val chosen = list.count { it.on && it.candidate != null && it.same != true }
                Button(
                    enabled = !job.busy && chosen > 0, modifier = Modifier.weight(1f),
                    onClick = {
                        val uris = list.filter { it.on && it.candidate != null && it.same != true }.flatMap { it.tracks }.map { it.uri }
                        grant(uris) {
                            job.embed(ctx) { r ->
                                lvm.refresh()
                                notify(I18n.f("Cover art updated for {0}", countLabel(r.ok, "song")))
                            }
                        }
                    },
                ) { FitText(I18n.f(if (check) "Replace ({0})" else "Embed ({0})", chosen)) }
            }
        }
    }

    job.fails?.let { f -> WriteFailures(f) { job.fails = null } }
}

private fun srcLine(c: CoverArt.Candidate) = when (c.source) {
    "Folder" -> tr("Album folder")
    "Device" -> tr("On this phone") + ": " + c.title
    "Phone" -> tr("Image on phone")
    else -> "${c.source}: ${c.title}"
}
