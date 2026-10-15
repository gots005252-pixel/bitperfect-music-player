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
