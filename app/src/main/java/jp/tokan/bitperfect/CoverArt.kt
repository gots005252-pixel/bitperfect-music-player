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
    /** 候補。曲数・発売年は分かれば（照合の確かめに使う）。 */
    data class Candidate(
        val source: String, val title: String, val artist: String, val thumbUrl: String, val fullUrl: String,
        val tracks: Int = 0, val year: Int = 0,
    )

    private const val UA = "TokanPlayer/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )"
    /** content:// の画像（フォルダ内のジャケット）を読むため。 */
    @Volatile var app: android.content.Context? = null

    private val primaryCountry get() = if (I18n.lang == "ja") "jp" else "us"
    private val otherCountry get() = if (I18n.lang == "ja") "us" else "jp"

    /** 画面で選ぶとき用：各サービスの候補を交互に並べる（どこか 1 つに偏らない）。 */
    suspend fun search(album: String, artist: String, tracks: List<Track> = emptyList()): List<Candidate> = coroutineScope {
        val a = CoverMatch.cleanTitle(album)
        val jobs = listOf(
            async(Dispatchers.IO) { runCatching { folderImages(tracks) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { apple("$artist $a", primaryCountry) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { deezer(a, artist) + deezerList("$artist $a") }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { musicBrainzGroups(a, artist) + musicBrainz(a, artist) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { apple("$artist $a", otherCountry) }.getOrDefault(emptyList()) },
        ).awaitAll()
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

    data class Match(val candidate: Candidate, val strong: Boolean)

    /**
     * まとめて付けるとき用：一番合う候補（無ければ null）。strong=false は「要確認」。
     * 確かな候補が見つかった時点で止める。探す順：
     *  0. アルバムのフォルダにある画像（cover.jpg・folder.jpg など。許可がある場合）
     *  1. Deezer（アルバム名＋アーティスト名。名前の統一ルールにある別表記でも）
     *  2. Apple（日本のストア → もう一方）
     *  3. MusicBrainz の「リリースグループ」（同じアルバムの全版をまとめたもの）の画像
     *  4. Deezer（ふつうの言葉で）
     *  5. Apple（そのアーティストの全アルバムから）
     *  6. 曲名から：曲名＋アーティストで曲を探し、その曲が入っている盤（2 曲以上が同じ盤なら確か）
     *  7. MusicBrainz の個々の盤
     */
    fun best(album: String, artist: String, tracks: List<Track>, year: Int, rules: Map<String, String>, stop: () -> Boolean = { false }): Match? {
        val a = CoverMatch.cleanTitle(album)
        val n = tracks.size
        val names = (listOf(artist) + rules.filterValues { it == artist }.keys.take(2)).filter { it.isNotBlank() }.ifEmpty { listOf("") }
        var top: Candidate? = null; var topLevel = CoverMatch.Level.NONE; var topScore = 0.0
        fun take(c: Candidate, lv: CoverMatch.Level, sc: Double) {
            if (lv > topLevel || (lv == topLevel && lv != CoverMatch.Level.NONE && sc > topScore)) { top = c; topLevel = lv; topScore = sc }
        }
        fun consider(list: List<Candidate>): Boolean {
            for (c in list) {
                val (lv, sc) = CoverMatch.level(c.title, c.artist, album, artist, rules, n, year, c.tracks, c.year)
                take(c, lv, sc)
            }
            return topLevel == CoverMatch.Level.STRONG
        }
        // 0. フォルダの画像（名前が cover・folder・front などなら確か）
        runCatching { folderImages(tracks) }.getOrNull()?.firstOrNull()?.let { c ->
            return Match(c, c.title == "named")
        }
        val steps = ArrayList<() -> List<Candidate>>()
        names.forEach { nm -> steps += { throttle("deezer", 250); deezer(a, nm) } }
        steps += { throttle("apple", 3100); apple("${names.first()} $a".trim(), primaryCountry) }
        steps += { throttle("apple", 3100); apple("${names.first()} $a".trim(), otherCountry) }
        steps += { throttle("mb", 1100); musicBrainzGroups(a, artist).filter { c -> throttle("caa", 300); runCatching { headOk(c.thumbUrl) }.getOrDefault(false) } }
        steps += { throttle("deezer", 250); deezerList(a) }
        if (artist.isNotBlank()) steps += { throttle("apple", 3100); appleArtistAlbums(artist, primaryCountry) }
        for (step in steps) {
            if (stop()) return null
            if (consider(runCatching(step).getOrDefault(emptyList()))) break
        }
        // 6. 曲名から
        if (topLevel != CoverMatch.Level.STRONG && artist.isNotBlank() && !stop()) {
            runCatching { byTracks(album, artist, tracks, rules) }.getOrNull()?.let { (c, lv) -> take(c, lv, 2.5) }
        }
        // 7. MusicBrainz の個々の盤
        if (topLevel == CoverMatch.Level.NONE && !stop()) {
            throttle("mb", 1100)
            consider(runCatching { musicBrainz(a, artist).filter { c -> throttle("caa", 300); runCatching { headOk(c.thumbUrl) }.getOrDefault(false) } }.getOrDefault(emptyList()))
        }
        return top?.let { if (topLevel == CoverMatch.Level.NONE) null else Match(it, topLevel == CoverMatch.Level.STRONG) }
    }

    /**
     * 曲名から盤を探す：アルバムの曲（最大 3 曲）を「曲名＋アーティスト」で探し、入っている盤を数える。
     * 2 曲以上が同じ盤 → 確か（STRONG）、1 曲だけ → 要確認（WEAK）。アルバム名の表記が大きく違う盤も見つかる。
     */
    private fun byTracks(album: String, artist: String, tracks: List<Track>, rules: Map<String, String>): Pair<Candidate, CoverMatch.Level>? {
        val picks = tracks.filter { !it.title.isNullOrBlank() }.sortedBy { it.trackNo }.let { l -> listOfNotNull(l.getOrNull(0), l.getOrNull(l.size / 2), l.lastOrNull()).distinct() }
        val hits = HashMap<String, Pair<Candidate, Int>>() // 盤の名前 → (候補, 当たった曲数)
        for (t in picks) {
            val title = t.title ?: continue
            throttle("deezer", 250)
            val found = deezerTrack(title, artist).ifEmpty { throttle("apple", 3100); appleSong("$artist $title", primaryCountry) }
            found.filter { (songTitle, c) -> CoverMatch.sim(songTitle, title) >= 0.9 && CoverMatch.artistSim(c.artist, artist, rules) >= 0.8 }
                .map { it.second }.distinctBy { CoverMatch.norm(it.title) }
                .forEach { c -> val k = CoverMatch.norm(c.title); hits[k] = c to ((hits[k]?.second ?: 0) + 1) }
        }
        val best = hits.values.maxByOrNull { (c, k) -> k * 10 + CoverMatch.sim(c.title, album) } ?: return null
        val (c, k) = best
        val albumSim = CoverMatch.sim(c.title, album)
        val lv = when {
            k >= 2 && albumSim >= 0.6 -> CoverMatch.Level.STRONG
            k >= 2 || albumSim >= 0.75 -> CoverMatch.Level.WEAK
            else -> CoverMatch.Level.NONE
        }
        return if (lv == CoverMatch.Level.NONE) null else c to lv
    }

    // ------------------------------------------------ 各サービス

    private fun year(s: String?) = s?.take(4)?.toIntOrNull() ?: 0

    private fun appleCand(o: JSONObject, title: String = o.optString("collectionName")): Candidate? {
        val art = o.optString("artworkUrl100").ifEmpty { return null }
        return Candidate("Apple", title, o.optString("artistName"), art.replace("100x100bb", "300x300bb"), art.replace("100x100bb", "1000x1000bb"),
            o.optInt("trackCount"), year(o.optString("releaseDate")))
    }

    private fun appleList(url: String): List<Candidate> {
        val r = json(url)?.optJSONArray("results") ?: return emptyList()
        return (0 until r.length()).mapNotNull { appleCand(r.getJSONObject(it)) }
    }

    private fun apple(term: String, country: String) =
        appleList("https://itunes.apple.com/search?term=${enc(term)}&entity=album&limit=10&country=$country")

    /** そのアーティストのアルバム（最大 200）。 */
    private fun appleArtistAlbums(artist: String, country: String) =
        appleList("https://itunes.apple.com/search?term=${enc(artist)}&entity=album&attribute=artistTerm&limit=200&country=$country")

    /** 曲の検索：(曲名, その曲が入っている盤)。 */
    private fun appleSong(term: String, country: String): List<Pair<String, Candidate>> {
        val r = json("https://itunes.apple.com/search?term=${enc(term)}&entity=song&limit=10&country=$country")?.optJSONArray("results") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.mapNotNull { o -> appleCand(o)?.let { o.optString("trackName") to it } }
    }

    private fun deezerCand(o: JSONObject, artist: String): Candidate? {
        val xl = o.optString("cover_xl").ifEmpty { return null }
        return Candidate("Deezer", o.optString("title"), artist, o.optString("cover_medium").ifEmpty { xl }, xl, o.optInt("nb_tracks"), year(o.optString("release_date")))
    }

    private fun deezerList(q: String): List<Candidate> {
        val r = json("https://api.deezer.com/search/album?q=${enc(q)}&limit=10")?.optJSONArray("data") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.mapNotNull { o -> deezerCand(o, o.optJSONObject("artist")?.optString("name").orEmpty()) }
    }

    private fun deezer(album: String, artist: String): List<Candidate> =
        if (artist.isBlank()) deezerList(album) else deezerList("artist:\"${artist.replace("\"", "")}\" album:\"${album.replace("\"", "")}\"")

    /** 曲の検索：(曲名, その曲が入っている盤)。 */
    private fun deezerTrack(title: String, artist: String): List<Pair<String, Candidate>> {
        val q = "artist:\"${artist.replace("\"", "")}\" track:\"${title.replace("\"", "")}\""
        val r = json("https://api.deezer.com/search/track?q=${enc(q)}&limit=10")?.optJSONArray("data") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.mapNotNull { o ->
            val al = o.optJSONObject("album") ?: return@mapNotNull null
            deezerCand(al, o.optJSONObject("artist")?.optString("name").orEmpty())?.let { o.optString("title") to it }
        }
    }

    private fun mbCredit(o: JSONObject): String {
        val ac = o.optJSONArray("artist-credit") ?: return ""
        return (0 until ac.length()).joinToString("") { ac.getJSONObject(it).let { c -> c.optString("name") + c.optString("joinphrase") } }
    }

    private fun mbQuery(field: String, album: String, artist: String): String {
        fun esc(s: String) = s.replace("\"", "")
        return enc("$field:\"${esc(album)}\"" + if (artist.isNotBlank()) " AND artist:\"${esc(artist)}\"" else "")
    }

    private fun musicBrainz(album: String, artist: String): List<Candidate> {
        val r = json("https://musicbrainz.org/ws/2/release?query=${mbQuery("release", album, artist)}&limit=8&fmt=json")?.optJSONArray("releases") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.filter { it.optInt("score") >= 80 }.map { o ->
            val id = o.optString("id")
            Candidate("MusicBrainz", o.optString("title"), mbCredit(o),
                "https://coverartarchive.org/release/$id/front-250", "https://coverartarchive.org/release/$id/front-1200",
                o.optInt("track-count"), year(o.optString("date")))
        }
    }

    /** リリースグループ（同じアルバムの全版）の代表画像。個々の盤より画像が見つかりやすい。 */
    private fun musicBrainzGroups(album: String, artist: String): List<Candidate> {
        val r = json("https://musicbrainz.org/ws/2/release-group?query=${mbQuery("releasegroup", album, artist)}&limit=5&fmt=json")?.optJSONArray("release-groups") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.filter { it.optInt("score") >= 80 }.map { o ->
            val id = o.optString("id")
            Candidate("MusicBrainz", o.optString("title"), mbCredit(o),
                "https://coverartarchive.org/release-group/$id/front-250", "https://coverartarchive.org/release-group/$id/front-1200",
                0, year(o.optString("first-release-date")))
        }
    }

    // ------------------------------------------------ アルバムのフォルダにある画像

    /** フォルダ内の画像を読む許可（Android 13 からは画像専用の許可）。 */
    val imagePermission: String get() =
        if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE

    fun canReadImages(ctx: android.content.Context) = ctx.checkSelfPermission(imagePermission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private val coverName = Regex("(?i)^(cover|folder|front|albumart.*|album|jacket|artwork|ジャケット)\\.(jpe?g|png)$")

    /**
     * 曲と同じフォルダにある画像。cover.jpg・folder.jpg などの名前なら title="named"（確か）、
     * 名前は違うがフォルダに画像が 1 枚だけなら title="single"（要確認）。
     */
    fun folderImages(tracks: List<Track>): List<Candidate> {
        val ctx = app ?: return emptyList()
        if (!canReadImages(ctx)) return emptyList()
        val folders = tracks.map { it.folder }.filter { it.isNotEmpty() }.distinct()
        if (folders.isEmpty()) return emptyList()
        val base = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val out = ArrayList<Candidate>()
        for (f in folders.take(3)) {
            val found = ArrayList<Pair<String, android.net.Uri>>()
            ctx.contentResolver.query(base, arrayOf(android.provider.MediaStore.Images.Media._ID, android.provider.MediaStore.Images.Media.DISPLAY_NAME),
                "${android.provider.MediaStore.Images.Media.RELATIVE_PATH} = ?", arrayOf(f), null)?.use { c ->
                while (c.moveToNext()) found += (c.getString(1) ?: "") to android.content.ContentUris.withAppendedId(base, c.getLong(0))
            }
            val named = found.filter { coverName.matches(it.first) }.sortedBy { if (it.first.startsWith("cover", true) || it.first.startsWith("folder", true)) 0 else 1 }
            named.forEach { (_, u) -> out += Candidate("Folder", "named", f, u.toString(), u.toString()) }
            if (named.isEmpty() && found.size == 1) out += Candidate("Folder", "single", f, found[0].second.toString(), found[0].second.toString())
        }
        return out
    }

    // ------------------------------------------------ 画像の取得・整形

    /** 画像のバイト列。見つからなければ null。 */
    fun download(url: String, max: Int = 8 * 1024 * 1024): ByteArray? {
        if (url.startsWith("content://")) return app?.contentResolver?.openInputStream(android.net.Uri.parse(url))?.use { it.readBytes() }
        val c = open(url)
        return try {
            if (c.responseCode != 200) null else c.inputStream.use { inp ->
                val o = ByteArrayOutputStream(); val b = ByteArray(1 shl 16)
                while (true) { val n = inp.read(b); if (n <= 0) break; o.write(b, 0, n); if (o.size() > max) return null }
                o.toByteArray()
            }
        } finally { c.disconnect() }
    }

    fun thumb(url: String): Bitmap? = runCatching {
        download(url, 16 * 1024 * 1024)?.let { b ->
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(b, 0, b.size, o)
            var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 300) s *= 2
            BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
        }
    }.getOrNull()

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
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 1000) s *= 2
        val bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        val scale = minOf(1f, 1000f / maxOf(bm.width, bm.height))
        val sc = if (scale < 1f) Bitmap.createScaledBitmap(bm, (bm.width * scale).toInt(), (bm.height * scale).toInt(), true) else bm
        return ByteArrayOutputStream().also { sc.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    /** 画像があるか（中身は読まない）。 */
    private fun headOk(url: String): Boolean {
        val c = open(url)
        return try { c.requestMethod = "HEAD"; c.responseCode == 200 } finally { c.disconnect() }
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
        value = if (query.first.isBlank() && query.second.isBlank()) emptyList() else CoverArt.search(query.first, query.second, tracks)
    }
    var picked by remember { mutableStateOf<CoverArt.Candidate?>(null) }
    val broken = remember { mutableStateListOf<String>() } // 画像を読めなかった候補
    val ctx = androidx.compose.ui.platform.LocalContext.current
    remember { CoverArt.app = ctx.applicationContext; 0 }
    val saver = rememberTagSaver(lvm) { r ->
        Library.forgetArt(); notify(resultMessageCover(r))
        if (r.failed.isEmpty()) { CoverLog.confirm(ctx, album, artist); tracks.firstOrNull()?.let { CoverLog.confirm(ctx, it.displayAlbum, it.groupArtist) }; nav.back() }
    }
    // 端末の画像（Google や Amazon の画像検索でブラウザから保存したものなど）を使う。写真の選択画面なので権限は要らない
    val pickImage = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val img = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let(CoverArt::prepare) }.getOrNull() }
            if (img == null) notify(tr("Couldn’t read the image")) else saver.start(tracks.map { it to TagChange(cover = img) })
        }
    }
    fun openWeb(url: String) = runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text("Get cover art", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(I18n.f("The chosen image is embedded in {0}.", countLabel(tracks.size, "song")), Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // 見つからないとき：ブラウザで Google・Amazon の画像を探して保存し、「端末の画像」で選ぶ
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val q = java.net.URLEncoder.encode("$artist $album".trim(), "UTF-8")
            androidx.compose.material3.TextButton(onClick = { openWeb("https://www.google.com/search?tbm=isch&q=$q") }, Modifier.weight(1f)) { FitText("Google Images") }
            androidx.compose.material3.TextButton(onClick = { openWeb((if (I18n.lang == "ja") "https://www.amazon.co.jp" else "https://www.amazon.com") + "/s?i=popular&k=$q") }, Modifier.weight(1f)) { FitText("Amazon") }
            androidx.compose.material3.TextButton(enabled = tracks.isNotEmpty() && !saver.busy, onClick = {
                pickImage.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
            }, modifier = Modifier.weight(1f)) { FitText("Image on phone") }
        }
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
                        androidx.compose.material3.Text(if (c.source == "Folder") tr("Folder image") else c.title, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text(if (c.source == "Folder") tr("In the album folder") else "${c.artist} · ${c.source}", style = MaterialTheme.typography.labelSmall,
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

