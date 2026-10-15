package jp.tokan.bitperfect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * ジャケット画像をネットで探す。どれも登録不要・無料の公開 API（https）。
 * 送るのは検索する文字（アルバム名・アーティスト名）だけ。
 *  - Apple（iTunes Search）：日本盤に強い。最大 1000px
 *  - Deezer：世界の盤。最大 1000px
 *  - MusicBrainz ＋ Cover Art Archive：有志のデータベース。最大 1200px
 */
object CoverArt {
    data class Candidate(val source: String, val title: String, val artist: String, val thumbUrl: String, val fullUrl: String)

    private const val UA = "TokanPlayer/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )"

    suspend fun search(album: String, artist: String): List<Candidate> = coroutineScope {
        val jobs = listOf(
            async(Dispatchers.IO) { runCatching { apple(album, artist) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { deezer(album, artist) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { musicBrainz(album, artist) }.getOrDefault(emptyList()) },
        ).awaitAll()
        // 各サービスの上位を交互に並べる（どこか 1 つに偏らない）
        val out = ArrayList<Candidate>()
        for (i in 0 until (jobs.maxOfOrNull { it.size } ?: 0)) jobs.forEach { l -> l.getOrNull(i)?.let { out += it } }
        out.distinctBy { it.fullUrl }
    }

    // 問い合わせの間隔（Apple は 1 分に 20 回ほど、MusicBrainz は 1 秒に 1 回まで）
    private val lastCall = HashMap<String, Long>()
    private fun throttle(key: String, gapMs: Long) {
        synchronized(lastCall) {
            val wait = (lastCall[key] ?: 0L) + gapMs - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastCall[key] = System.currentTimeMillis()
        }
    }

    /** 比べるための形：全角半角・大文字小文字・記号・空白の違いをなくす。 */
    private fun norm(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase()
        .replace(Regex("[\\s\\p{P}\\p{S}]"), "")
        .replace(Regex("(remaster(ed)?|deluxe|edition|盤|限定|初回)"), "")

    /** 候補がアルバム名・アーティスト名にどれだけ合うか（0＝合わない）。 */
    fun score(c: Candidate, album: String, artist: String): Int {
        val ct = norm(c.title); val at = norm(album)
        if (ct.isEmpty() || at.isEmpty()) return 0
        var s = when { ct == at -> 4; ct.startsWith(at) || at.startsWith(ct) -> 2; ct.contains(at) || at.contains(ct) -> 1; else -> return 0 }
        val ca = norm(c.artist); val aa = norm(artist)
        if (aa.isNotEmpty()) s += when { ca == aa -> 3; ca.contains(aa) || aa.contains(ca) -> 2; else -> 0 }
        return s
    }

    /**
     * まとめて付けるとき用：一番合う候補を 1 つ（無ければ null）。
     * 混み合わないよう 1 サービスずつ順に問い合わせ、十分に合う候補が見つかったらそこで止める。
     */
    fun best(album: String, artist: String): Candidate? {
        var top: Candidate? = null; var topScore = 0
        val sources = listOf<Pair<String, () -> List<Candidate>>>(
            "deezer" to { throttle("deezer", 250); deezer(album, artist) },
            "apple" to { throttle("apple", 3100); apple(album, artist) },
            "mb" to { throttle("mb", 1100); musicBrainz(album, artist) },
        )
        for ((_, f) in sources) {
            val list = runCatching(f).getOrDefault(emptyList())
            for (c in list) { val sc = score(c, album, artist); if (sc > topScore) { top = c; topScore = sc } }
            if (topScore >= 6) break // アルバム名・アーティスト名とも一致
        }
        // アーティスト名が分かっているときは、アーティストも合うものだけ（「Best」など同名の別の盤を避ける）
        return top?.takeIf { if (artist.isNotBlank()) topScore >= 5 else topScore >= 2 }
    }

    private fun apple(album: String, artist: String): List<Candidate> {
        val country = if (I18n.lang == "ja") "jp" else "us"
        val q = enc("$artist $album".trim())
        val j = json("https://itunes.apple.com/search?term=$q&entity=album&limit=8&country=$country") ?: return emptyList()
        val r = j.optJSONArray("results") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.mapNotNull { o ->
            val a = o.optString("artworkUrl100").ifEmpty { return@mapNotNull null }
            Candidate("Apple", o.optString("collectionName"), o.optString("artistName"),
                a.replace("100x100bb", "300x300bb"), a.replace("100x100bb", "1000x1000bb"))
        }
    }

    private fun deezer(album: String, artist: String): List<Candidate> {
        val q = enc(if (artist.isNotBlank()) "artist:\"$artist\" album:\"$album\"" else album)
        val j = json("https://api.deezer.com/search/album?q=$q&limit=8") ?: return emptyList()
        val r = j.optJSONArray("data") ?: return emptyList()
        val list = (0 until r.length()).map { r.getJSONObject(it) }
        // 条件が厳しすぎて見つからなければ、ふつうの言葉で探し直す
        val l2 = if (list.isEmpty() && artist.isNotBlank()) json("https://api.deezer.com/search/album?q=${enc("$artist $album")}&limit=8")
            ?.optJSONArray("data")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList() else list
        return l2.mapNotNull { o ->
            val xl = o.optString("cover_xl").ifEmpty { return@mapNotNull null }
            Candidate("Deezer", o.optString("title"), o.optJSONObject("artist")?.optString("name").orEmpty(), o.optString("cover_medium").ifEmpty { xl }, xl)
        }
    }

    private fun musicBrainz(album: String, artist: String): List<Candidate> {
        fun esc(s: String) = s.replace("\"", "")
        val q = enc("release:\"${esc(album)}\"" + if (artist.isNotBlank()) " AND artist:\"${esc(artist)}\"" else "")
        val j = json("https://musicbrainz.org/ws/2/release?query=$q&limit=8&fmt=json") ?: return emptyList()
        val r = j.optJSONArray("releases") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.filter { it.optInt("score") >= 80 }.map { o ->
            val id = o.optString("id")
            val ac = o.optJSONArray("artist-credit")
            val who = if (ac == null) "" else (0 until ac.length()).joinToString("") { ac.getJSONObject(it).let { c -> c.optString("name") + c.optString("joinphrase") } }
            // 画像が無い盤もある（その候補は読み込めず一覧から消える）
            Candidate("MusicBrainz", o.optString("title"), who,
                "https://coverartarchive.org/release/$id/front-250", "https://coverartarchive.org/release/$id/front-1200")
        }
    }

    /** 画像のバイト列。見つからなければ null。 */
    fun download(url: String, max: Int = 8 * 1024 * 1024): ByteArray? {
        val c = open(url)
        return try {
            if (c.responseCode != 200) null else c.inputStream.use { inp ->
                val o = ByteArrayOutputStream(); val b = ByteArray(1 shl 16)
                while (true) { val n = inp.read(b); if (n <= 0) break; o.write(b, 0, n); if (o.size() > max) return null }
                o.toByteArray()
            }
        } finally { c.disconnect() }
    }

    fun thumb(url: String): Bitmap? = runCatching { download(url, 2 * 1024 * 1024)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull()

    /**
     * ファイルに埋め込む形に整える：JPEG で 1000px 以内（大きすぎる画像は再生機器が読めないことがある）。
     * もともと JPEG で 1000px 以内ならそのまま。
     */
    fun prepare(bytes: ByteArray): ByteArray? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0) return null
        val jpeg = bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        if (jpeg && maxOf(o.outWidth, o.outHeight) <= 1000) return bytes
        val bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val scale = minOf(1f, 1000f / maxOf(bm.width, bm.height))
        val s = if (scale < 1f) Bitmap.createScaledBitmap(bm, (bm.width * scale).toInt(), (bm.height * scale).toInt(), true) else bm
        return ByteArrayOutputStream().also { s.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun open(url: String): HttpURLConnection {
        Lan.require(url)
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 15000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA); setRequestProperty("Accept", "application/json, image/*")
        }
    }

    private fun json(url: String): JSONObject? {
        val c = open(url)
        return try { if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else null } finally { c.disconnect() }
    }
}

/**
 * ジャケット画像をネットから選び直す画面。対象は TagSession の曲（アルバムの全曲など）。
 * 選んだ画像を各曲のファイルに埋め込む（古い画像と置き換え）。
 */
@Composable
fun CoverScreen(lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val tracks = remember { TagSession.tracks.filter(TagEditor::editable) }
    fun common(f: (Track) -> String?) = tracks.mapNotNull(f).groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
    var album by rememberSaveable { mutableStateOf(common { it.album }) }
    var artist by rememberSaveable { mutableStateOf(common { it.albumArtist ?: it.artist }) }
    var query by remember { mutableStateOf(album to artist) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val results by produceState<List<CoverArt.Candidate>?>(null, query) {
        value = null
        value = if (query.first.isBlank() && query.second.isBlank()) emptyList() else CoverArt.search(query.first, query.second)
    }
    var picked by remember { mutableStateOf<CoverArt.Candidate?>(null) }
    val broken = remember { mutableStateListOf<String>() } // 画像を読めなかった候補
    val saver = rememberTagSaver(lvm) { r -> Library.forgetArt(); notify(resultMessageCover(r)); if (r.failed.isEmpty()) nav.back() }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text("Get cover art", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(I18n.f("The chosen image is embedded in {0}.", countLabel(tracks.size, "song")), Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(album, { album = it }, Modifier.weight(1f), label = { FitText("Album") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { query = album.trim() to artist.trim() }))
            OutlinedTextField(artist, { artist = it }, Modifier.weight(1f), label = { FitText("Artist") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { query = album.trim() to artist.trim() }))
        }
        val r = results
        when {
            tracks.isEmpty() -> Text("No editable songs here (FLAC, MP3, M4A and WAV on this device can be edited).", Modifier.padding(20.dp))
            r == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.none { it.thumbUrl !in broken } -> Text("No cover art found. Try fewer or different words.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> LazyVerticalGrid(GridCells.Fixed(3), Modifier.weight(1f), contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(r.filter { it.thumbUrl !in broken }, key = { it.fullUrl }) { c ->
                    val bm by produceState<Bitmap?>(null, c.thumbUrl) {
                        value = withContext(Dispatchers.IO) { CoverArt.thumb(c.thumbUrl) }
                        if (value == null) broken += c.thumbUrl
                    }
                    val sel = picked == c
                    Column(Modifier.clickable { picked = c }) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp))
                            .border(if (sel) 3.dp else 0.dp, if (sel) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center) {
                            bm?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: CircularProgressIndicator(Modifier.padding(24.dp))
                        }
                        androidx.compose.material3.Text(c.title, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text("${c.artist} · ${c.source}", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        SaveProgress(saver)
        Surface(tonalElevation = 3.dp) {
            Button(
                enabled = picked != null && !busy && !saver.busy && tracks.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp),
                onClick = {
                    val c = picked ?: return@Button
                    busy = true
                    scope.launch {
                        val img = withContext(Dispatchers.IO) { runCatching { (CoverArt.download(c.fullUrl) ?: CoverArt.download(c.thumbUrl))?.let(CoverArt::prepare) }.getOrNull() }
                        busy = false
                        if (img == null) { notify(tr("Couldn’t download the image")); return@launch }
                        saver.start(tracks.map { it to TagChange(cover = img) })
                    }
                },
            ) { Text(if (busy) "Downloading…" else "Use this cover") }
        }
    }
}

private fun resultMessageCover(r: TagEditor.Result): String =
    if (r.failed.isEmpty()) I18n.f("Cover art updated for {0}", countLabel(r.ok, "song"))
    else I18n.f("Updated {0}; {1} failed: {2}", countLabel(r.ok, "song"), r.failed.size, r.failed.first().let { "${it.first.displayTitle} (${it.second})" })

// ---------------------------------------------------------------- まとめて付ける

private class BatchItem(val key: String, val album: String, val artist: String, val tracks: List<Track>) {
    var candidate by mutableStateOf<CoverArt.Candidate?>(null)
    var state by mutableStateOf(0) // 0 未検索・1 検索中・2 見つかった・3 見つからない
    var on by mutableStateOf(true)
}

/**
 * 保存済みの曲にジャケット画像をまとめて付ける。
 * 画像の無いアルバム（または全アルバム）について、アルバム名・アーティスト名が一致する画像を自動で探し、
 * 一覧で確かめてから（外したり、タップして選び直したり）まとめて埋め込む。
 */
@Composable
fun CoverBatchScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var all by rememberSaveable { mutableStateOf(false) } // false＝画像の無いアルバムだけ
    var items by remember { mutableStateOf<List<BatchItem>?>(null) }
    var checked by remember { mutableStateOf(0 to 0) } // 画像の有無を調べた数
    var noName by remember { mutableStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    val saver = rememberTagSaver(lvm) { r -> Library.forgetArt(); notify(I18n.f("Cover art updated for {0}", countLabel(r.ok, "song")) + if (r.failed.isEmpty()) "" else " / " + I18n.f("{0} failed", r.failed.size)) }

    // 対象のアルバムを決める（画像の有無は端末のサムネイルで判断）
    LaunchedEffect(lib.albums, all) {
        items = null
        val albums = lib.albums.map { a -> a to a.tracks.filter(TagEditor::editable) }.filter { it.second.isNotEmpty() }
        noName = albums.count { it.first.title == Track.UNKNOWN_ALBUM }
        val named = albums.filter { it.first.title != Track.UNKNOWN_ALBUM }
        val out = ArrayList<BatchItem>()
        withContext(Dispatchers.IO) {
            named.forEachIndexed { i, (a, ts) ->
                checked = i + 1 to named.size
                if (all || Library.albumThumb(ctx, a.id, 96) == null) out += BatchItem("${a.id}/${a.title}", a.title, a.artist.takeIf { it != Track.UNKNOWN_ARTIST }.orEmpty(), ts)
            }
        }
        items = out
    }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text("Add cover art to saved songs", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("Finds the cover whose album and artist names match, so you can check them before embedding. Tap an album to choose a different image.",
            Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Segmented(listOf("missing" to "Albums without cover art", "all" to "All albums"), if (all) "all" else "missing",
            Modifier.fillMaxWidth().padding(16.dp, 8.dp), enabled = !searching && !saver.busy) { all = it == "all" }
        val list = items
        if (list == null) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Text(I18n.f("Checking albums… {0} / {1}", checked.first, checked.second), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        val found = list.count { it.state == 2 }
        val chosen = list.filter { it.on && it.candidate != null }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(listOfNotNull(
                countLabel(list.size, "album"),
                if (list.any { it.state >= 2 }) I18n.f("{0} found", found) else null,
                if (noName > 0) I18n.f("{0} without an album name (skipped)", noName) else null,
            ).joinToString(" · "), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (list.isEmpty()) { Text("Every album already has cover art.", Modifier.padding(20.dp)); return@Column }
        androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(list.size, key = { list[it].key }) { i ->
                val it0 = list[i]
                Row(Modifier.fillMaxWidth().clickable { TagSession.tracks = it0.tracks; nav.go(Route.CoverR) }.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(it0.on && it0.candidate != null, { v -> it0.on = v }, enabled = it0.candidate != null)
                    Box(Modifier.padding(end = 10.dp).size(52.dp)) {
                        val c = it0.candidate
                        if (c != null) {
                            val bm by produceState<Bitmap?>(null, c.thumbUrl) { value = withContext(Dispatchers.IO) { CoverArt.thumb(c.thumbUrl) } }
                            bm?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop) }
                        } else AlbumArt(0, Modifier.fillMaxSize(), 6.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        androidx.compose.material3.Text(it0.album, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text(it0.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        androidx.compose.material3.Text(when (it0.state) {
                            1 -> tr("Searching…")
                            2 -> it0.candidate!!.let { c -> "${c.source}: ${c.title} / ${c.artist}" }
                            3 -> tr("Not found — tap to search yourself")
                            else -> ""
                        }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                            color = if (it0.state == 3) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        SaveProgress(saver)
        Surface(tonalElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.OutlinedButton(
                    enabled = !saver.busy, modifier = Modifier.weight(1f),
                    onClick = {
                        if (searching) { searching = false; return@OutlinedButton }
                        searching = true
                        scope.launch {
                            for (it0 in list) {
                                if (!searching) break
                                if (it0.state == 2) continue
                                it0.state = 1
                                val c = withContext(Dispatchers.IO) { runCatching { CoverArt.best(it0.album, it0.artist) }.getOrNull() }
                                it0.candidate = c; it0.state = if (c != null) 2 else 3
                            }
                            searching = false
                        }
                    },
                ) { FitText(if (searching) "Stop" else "Search all") }
                Button(
                    enabled = !searching && !saver.busy && chosen.isNotEmpty(), modifier = Modifier.weight(1f),
                    onClick = {
                        val byTrack = HashMap<Track, BatchItem>()
                        chosen.forEach { b -> b.tracks.forEach { t -> byTrack[t] = b } }
                        // 画像はアルバムごとに 1 回だけ取りに行く（曲はアルバム順に並べて書く）
                        var cacheKey: String? = null; var cache: ByteArray? = null
                        saver.startLazy(chosen.flatMap { it.tracks }) { t ->
                            val b = byTrack.getValue(t)
                            if (cacheKey != b.key) {
                                cacheKey = b.key
                                val c = b.candidate!!
                                cache = runCatching { (CoverArt.download(c.fullUrl) ?: CoverArt.download(c.thumbUrl))?.let(CoverArt::prepare) }.getOrNull()
                            }
                            TagChange(cover = cache ?: throw java.io.IOException(tr("Couldn’t download the image")))
                        }
                    },
                ) { FitText(I18n.f("Embed in {0}", countLabel(chosen.size, "album"))) }
            }
        }
    }
}

