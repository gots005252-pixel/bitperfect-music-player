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

    class Item(val album: String, val artist: String, val albumId: Long, val year: Int, val tracks: List<Track>, val note: String = "") {
        var candidate by mutableStateOf<CoverArt.Candidate?>(null)
        var state by mutableIntStateOf(0) // 0 未検索・1 検索中・2 見つかった・3 見つからない
        var on by mutableStateOf(true)
        var weak by mutableStateOf(false)
    }

    var mode by mutableStateOf("missing") // missing＝画像なし / all＝すべて / review＝要確認
    var items by mutableStateOf<List<Item>?>(null)
    var phase by mutableStateOf(Phase.IDLE)
    var done by mutableIntStateOf(0)
    var total by mutableIntStateOf(0)
    var fails by mutableStateOf<List<Pair<Track, String>>?>(null)
    var scanned by mutableStateOf(0 to 0)

    val busy: Boolean get() = phase == Phase.SEARCHING || phase == Phase.EMBEDDING
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** 対象のアルバムを並べる（画像の有無は端末のサムネイルで判断）。 */
    fun load(ctx: Context, lib: LibState, m: String) {
        if (busy) return
        job?.cancel()
        mode = m; items = null; phase = Phase.SCANNING
        val app = ctx.applicationContext
        job = scope.launch {
            val albums = lib.albums.filter { it.title != Track.UNKNOWN_ALBUM }.map { a -> a to a.tracks.filter(TagEditor::editable) }.filter { it.second.isNotEmpty() }
            val out = withContext(Dispatchers.IO) {
                if (m == "review") {
                    val log = CoverLog.review(app)
                    albums.mapNotNull { (a, ts) ->
                        (log[CoverLog.key(a.title, a.artist)] ?: log[CoverLog.key(a.title, "")])?.let { j -> Item(a.title, a.artist.takeIf { it != Track.UNKNOWN_ARTIST }.orEmpty(), a.id, a.year, ts, "${j.optString("src")}: ${j.optString("title")} / ${j.optString("artist")}") }
                    }
                } else albums.mapIndexedNotNull { i, (a, ts) ->
                    scanned = i + 1 to albums.size
                    if (m == "all" || Library.albumThumb(app, a.id, 96) == null)
                        Item(a.title, a.artist.takeIf { it != Track.UNKNOWN_ARTIST }.orEmpty(), a.id, a.year, ts) else null
                }
            }
            items = out; phase = Phase.IDLE
        }
    }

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
                    runCatching { CoverArt.best(it0.album, it0.artist, it0.tracks, it0.year, rules) { phase != Phase.SEARCHING } }.getOrNull()
                }
                if (phase != Phase.SEARCHING) { it0.state = 0; break }
                it0.candidate = m?.candidate; it0.weak = m?.strong == false; it0.on = m != null
                it0.state = if (m != null) 2 else 3
                done++
            }
            if (phase == Phase.SEARCHING) phase = Phase.IDLE
        }
    }

    fun stop() { if (phase == Phase.SEARCHING) phase = Phase.IDLE }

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
 * 保存済みの曲にジャケット画像をまとめて付ける画面。
 * 「画像なし」「すべて」：自動で探して一覧で確かめ、まとめて埋め込む（検索・埋め込みは裏でも続く）。
 * 「要確認」：確かでない画像を付けたアルバム。タップで選び直す、✓で OK にする。
 */
@Composable
fun CoverBatchScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val job = CoverJob
    val grant = rememberWriteGrant()
    var canFolder by remember { mutableStateOf(CoverArt.canReadImages(ctx)) }
    val imgPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> canFolder = ok }
    val reviewCount = remember(job.items, job.phase) { CoverLog.review(ctx).size }
    LaunchedEffect(Unit) { CoverArt.app = ctx.applicationContext; if (job.items == null && !job.busy) job.load(ctx, lib, job.mode) }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text("Cover art", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Segmented(
            listOf("missing" to "No art", "all" to "All", "review" to I18n.f("Check ({0})", reviewCount)), job.mode,
            Modifier.fillMaxWidth().padding(16.dp, 8.dp), enabled = !job.busy,
        ) { job.load(ctx, lib, it) }
        if (!canFolder && job.mode != "review") TextButton(onClick = { imgPerm.launch(CoverArt.imagePermission) }, Modifier.padding(horizontal = 8.dp)) {
            FitText("Also use images in album folders")
        }
        val list = job.items
        if (list == null) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                if (job.scanned.second > 0) Text(I18n.f("Checking albums… {0} / {1}", job.scanned.first, job.scanned.second), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        val review = job.mode == "review"
        if (list.isEmpty()) {
            Text(if (review) "Nothing to check." else if (job.mode == "missing") "Every album already has cover art." else "No albums.", Modifier.padding(20.dp))
            return@Column
        }
        Text(listOfNotNull(
            countLabel(list.size, "album"),
            list.count { it.state == 2 }.takeIf { it > 0 }?.let { I18n.f("{0} found", it) },
            list.count { it.state == 2 && it.weak }.takeIf { it > 0 }?.let { I18n.f("{0} to check", it) },
            list.count { it.state == 3 }.takeIf { it > 0 }?.let { I18n.f("{0} not found", it) },
        ).joinToString(" · "), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(list, key = { "${it.albumId}/${it.album}" }) { it0 ->
                Row(Modifier.fillMaxWidth().clickable { TagSession.tracks = it0.tracks; nav.go(Route.CoverR) }.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (!review) Checkbox(it0.on && it0.candidate != null, { v -> it0.on = v }, enabled = it0.candidate != null && !job.busy)
                    Box(Modifier.padding(end = 10.dp).size(52.dp)) {
                        val c = it0.candidate
                        if (c != null) {
                            val bm by produceState<Bitmap?>(null, c.thumbUrl) { value = withContext(Dispatchers.IO) { CoverArt.thumb(c.thumbUrl) } }
                            bm?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop) }
                        } else AlbumArt(if (review) it0.albumId else 0, Modifier.fillMaxSize(), 6.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        androidx.compose.material3.Text(it0.album, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text(it0.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val line = when {
                            review -> it0.note
                            it0.state == 1 -> tr("Searching…")
                            it0.state == 2 -> it0.candidate!!.let { c -> (if (it0.weak) tr("Check:") + " " else "") + if (c.source == "Folder") tr("Album folder") else "${c.source}: ${c.title}" }
                            it0.state == 3 -> tr("Not found — tap to search")
                            else -> ""
                        }
                        if (line.isNotEmpty()) androidx.compose.material3.Text(line, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                            color = when { it0.state == 3 -> MaterialTheme.colorScheme.error; it0.weak || review -> MaterialTheme.colorScheme.tertiary; else -> MaterialTheme.colorScheme.primary })
                    }
                    // 要確認：✓ で「この画像で OK」
                    if (review) IconButton(onClick = { CoverLog.confirm(ctx, it0.album, it0.artist); job.items = list - it0 }) { Icon(Icons.Check, "OK") }
                }
            }
        }
        if (job.busy) Column(Modifier.fillMaxWidth().padding(16.dp, 6.dp)) {
            Text(I18n.f(if (job.phase == CoverJob.Phase.SEARCHING) "Searching… {0} / {1}" else "Embedding… {0} / {1}", job.done, job.total), style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(progress = { if (job.total > 0) job.done.toFloat() / job.total else 0f }, Modifier.fillMaxWidth().padding(top = 4.dp))
            Text("Continues in the background", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!review) Surface(tonalElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = job.phase != CoverJob.Phase.EMBEDDING, modifier = Modifier.weight(1f),
                    onClick = { if (job.phase == CoverJob.Phase.SEARCHING) job.stop() else job.search(ctx) },
                ) { FitText(if (job.phase == CoverJob.Phase.SEARCHING) "Stop" else "Search") }
                val chosen = list.count { it.on && it.candidate != null }
                Button(
                    enabled = !job.busy && chosen > 0, modifier = Modifier.weight(1f),
                    onClick = {
                        val uris = list.filter { it.on && it.candidate != null }.flatMap { it.tracks }.map { it.uri }
                        grant(uris) {
                            job.embed(ctx) { r ->
                                lvm.refresh(); Library.forgetArt()
                                notify(I18n.f("Cover art updated for {0}", countLabel(r.ok, "song")))
                            }
                        }
                    },
                ) { FitText(I18n.f("Embed ({0})", chosen)) }
            }
        }
    }

    job.fails?.let { f ->
        AlertDialog(
            onDismissRequest = { job.fails = null },
            title = { Text(I18n.f("{0} could not be changed", countLabel(f.size, "song"))) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    f.take(50).forEach { (t, why) ->
                        androidx.compose.material3.Text(t.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text(why, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { job.fails = null }) { Text("OK") } },
        )
    }
}
