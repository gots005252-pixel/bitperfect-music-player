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
import androidx.compose.material3.LinearProgressIndicator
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
    /** 端末内のアルバム（似た名前のアルバムの画像を流用するため）。 */
    @Volatile var library: List<Album> = emptyList()

    /**
     * 端末内の、同じアーティストで名前の近いアルバム（「Disc 1」と「Disc 2」、通常盤と初回盤など）で、
     * すでにジャケット画像があるもの。その画像を流用する。
     */
    fun deviceCandidates(album: String, names: Collection<String>, self: List<Track>): List<Candidate> {
        val ctx = app ?: return emptyList()
        if (names.isEmpty()) return emptyList()
        val mine = self.map { it.uri }.toSet()
        return library.asSequence()
            .filter { a -> a.tracks.none { it.uri in mine } && CoverMatch.artistOk(a.artist, names) }
            .map { a -> a to CoverMatch.sim(a.title, album) }
            // 同じアルバム（ディスク番号・版の違いだけ）に限る。「Best」と「Best II」のような別のアルバムは使わない
            .filter { it.second >= 0.97 }
            .sortedByDescending { it.second }
            .filter { (a, _) -> Library.albumThumb(ctx, a.id, 96) != null }
            .take(4)
            .map { (a, _) -> Candidate("Device", a.title, a.artist, "device:${a.id}:${a.tracks.first().uri}", "device:${a.id}:${a.tracks.first().uri}", a.tracks.size, a.year) }
            .toList()
    }

    private val primaryCountry get() = if (I18n.lang == "ja") "jp" else "us"
    private val otherCountry get() = if (I18n.lang == "ja") "us" else "jp"

    /** 画面で選ぶとき用：各サービスの候補を交互に並べる（どこか 1 つに偏らない）。 */
    suspend fun search(album: String, artist: String, tracks: List<Track> = emptyList()): List<Candidate> = coroutineScope {
        val a = CoverMatch.cleanTitle(album)
        val bare = CoverMatch.bareTitle(album).takeIf { it != a }
        val rules = app?.let { NameRules.load(it) } ?: emptyMap()
        val names = async(Dispatchers.IO) {
            CoverMatch.artistNames(artist, rules, runCatching { aliases(artist) }.getOrDefault(emptyList())) +
                (if (artist.isBlank()) emptyList() else localArtists(tracks, artist).flatMap { CoverMatch.artistNames(it, rules) })
        }
        val jobs = listOf(
            async(Dispatchers.IO) { runCatching { folderImages(tracks) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { apple("$artist $a", primaryCountry) + (bare?.let { apple("$artist $it", primaryCountry) } ?: emptyList()) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { deezer(a, artist) + (bare?.let { deezer(it, artist) } ?: emptyList()) + deezerList("$artist $a") }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { musicBrainzGroups(a, artist) + musicBrainz(a, artist) }.getOrDefault(emptyList()) },
            async(Dispatchers.IO) { runCatching { apple("$artist $a", otherCountry) }.getOrDefault(emptyList()) },
        ).awaitAll()
        val nm = names.await()
        val device = runCatching { deviceCandidates(album, nm, tracks) }.getOrDefault(emptyList())
        val out = ArrayList<Candidate>()
        for (i in 0 until (jobs.maxOfOrNull { it.size } ?: 0)) jobs.forEach { l -> l.getOrNull(i)?.let { out += it } }
        // アーティストが一致する候補だけ（アーティスト欄が空なら全部）。フォルダの画像は自分のファイルなので残す
        // アルバム名とアーティストの組み合わせが似ている順（フォルダの画像は先頭）。まったく別物は除く
        device + out.distinctBy { it.fullUrl }
            .map { c -> c to if (c.source == "Folder") (CoverMatch.Level.STRONG to 9.0) else CoverMatch.level(c.title, c.artist, album, nm, tracks.size, 0, c.tracks, c.year) }
            .filter { (c, r) -> c.source == "Folder" || nm.isEmpty() || r.first != CoverMatch.Level.NONE }
            .sortedByDescending { it.second.second }.map { it.first }
    }

    // 問い合わせの間隔（Apple は 1 分に 20 回ほど、MusicBrainz は 1 秒に 1 回まで）
    private val lastCall = HashMap<String, Long>()
    internal fun throttle(key: String, gapMs: Long) {
        synchronized(lastCall) {
            val wait = (lastCall[key] ?: 0L) + gapMs - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastCall[key] = System.currentTimeMillis()
        }
    }

    data class Match(val candidate: Candidate, val strong: Boolean)

    /** アルバムの曲に書かれているアーティスト名（多い順に最大 5 つ。「不明」は除く）。 */
    private fun localArtists(tracks: List<Track>, main: String): List<String> =
        tracks.flatMap { listOfNotNull(it.albumArtist, it.artist) }.filter { it.isNotBlank() && it != main && it != Track.UNKNOWN_ARTIST }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }.take(5)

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
    /**
     * strictOnly＝true（画像のあるアルバムの再確認）：確かな候補（アルバム名・アーティストとも一致し、曲数・年の食い違いなし）だけを返す。
     * 端末内の別のアルバムの画像・フォルダの名前の分からない画像は使わない（今の画像を、似た別の盤の画像に替えてしまわないように）。
     */
    fun best(album: String, artist: String, tracks: List<Track>, year: Int, rules: Map<String, String>, strictOnly: Boolean = false, stop: () -> Boolean = { false }): Match? {
        if (strictOnly) return bestImpl(album, artist, tracks, year, rules, stop, device = false)?.takeIf { it.strong && it.candidate.source != "Device" && it.candidate.title != "single" }
        return bestImpl(album, artist, tracks, year, rules, stop, device = true)
    }

    private fun bestImpl(album: String, artist: String, tracks: List<Track>, year: Int, rules: Map<String, String>, stop: () -> Boolean, device: Boolean): Match? {
        // 0. フォルダの画像（名前が cover・folder・front などなら確か）。自分のファイルなのでアーティストは問わない
        runCatching { folderImages(tracks) }.getOrNull()?.firstOrNull()?.let { c -> return Match(c, c.title == "named") }
        // アーティスト名が分からないアルバムは、ネットの画像を確かめようがないので付けない
        if (artist.isBlank()) return null
        val n = tracks.size
        // 同じ人とみなす名前：手元の名前・名前の統一ルール・MusicBrainz の別名（ローマ字・漢字など）
        // ＋ アルバム内の各曲のアーティスト・アルバムアーティスト（アルバムの代表名と違う表記で入っていることがある）
        val names = CoverMatch.artistNames(artist, rules, if (stop()) emptyList() else runCatching { aliases(artist) }.getOrDefault(emptyList())) +
            localArtists(tracks, artist).flatMap { CoverMatch.artistNames(it, rules) }
        val queryNames = names.toList().take(3)
        // 端末内の似た名前のアルバムの画像（ネットより先に。名前がほぼ同じなら確か）
        if (device) deviceCandidates(album, names, tracks).firstOrNull()?.let { c -> return Match(c, true) }
        // 検索に使うアルバム名：版の説明などを外した形と、括弧・副題もすべて外した形
        val titles = linkedSetOf(CoverMatch.cleanTitle(album), CoverMatch.bareTitle(album)).filter { it.isNotBlank() }
        var top: Candidate? = null; var topLevel = CoverMatch.Level.NONE; var topScore = 0.0
        // アルバム名とアーティストの組み合わせがいちばん似ている候補（点数の最も高いもの）を残す
        fun take(c: Candidate, lv: CoverMatch.Level, sc: Double) {
            if (lv != CoverMatch.Level.NONE && (top == null || sc > topScore)) { top = c; topLevel = lv; topScore = sc }
        }
        fun consider(list: List<Candidate>): Boolean {
            for (c in list) {
                val (lv, sc) = CoverMatch.level(c.title, c.artist, album, names, n, year, c.tracks, c.year)
                take(c, lv, sc)
            }
            return topLevel == CoverMatch.Level.STRONG
        }
        val caa: (List<Candidate>) -> List<Candidate> = { l -> l.filter { c -> CoverMatch.artistOk(c.artist, names) }.filter { c -> throttle("caa", 300); runCatching { headOk(c.thumbUrl) }.getOrDefault(false) } }
        val steps = ArrayList<() -> List<Candidate>>()
        // 1. Deezer：アルバム名の形 × アーティストの別表記
        for (t in titles) for (nm in queryNames) steps += { throttle("deezer", 250); deezer(t, nm) }
        // 2. Apple：日本のストア（両方の形）→ もう一方
        for (t in titles) steps += { throttle("apple", 3100); apple("$artist $t", primaryCountry) }
        steps += { throttle("apple", 3100); apple("$artist ${titles.first()}", otherCountry) }
        // 3. MusicBrainz のリリースグループ
        for (t in titles) steps += { throttle("mb", 1100); caa(musicBrainzGroups(t, artist)) }
        // 4. そのアーティストの全アルバムから名前の近いもの（Deezer・Apple、別表記でも）
        for (nm in queryNames.take(2)) steps += { throttle("deezer", 250); deezerArtistAlbums(nm, names) }
        for (nm in queryNames.take(2)) steps += { throttle("apple", 3100); appleArtistAlbums(nm, primaryCountry) }
        // 5. ふつうの言葉で
        steps += { throttle("deezer", 250); deezerList("$artist ${titles.last()}") }
        for (step in steps) {
            if (stop()) return null
            if (consider(runCatching(step).getOrDefault(emptyList()))) break
        }
        // 6. 曲名から
        if (topLevel != CoverMatch.Level.STRONG && !stop()) {
            runCatching { byTracks(album, artist, tracks, names) }.getOrNull()?.let { (c, lv) ->
                // 2 曲以上が同じ盤＝その盤である可能性が高いので、点数を上げる
                val sc = CoverMatch.level(c.title, c.artist, album, names, n, year, c.tracks, c.year).second + if (lv == CoverMatch.Level.STRONG) 0.3 else 0.1
                take(c, lv, sc)
            }
        }
        // 7. MusicBrainz の個々の盤
        if (topLevel != CoverMatch.Level.STRONG && !stop()) {
            throttle("mb", 1100)
            consider(runCatching { caa(musicBrainz(titles.first(), artist)) }.getOrDefault(emptyList()))
        }
        return top?.let { if (topLevel == CoverMatch.Level.NONE) null else Match(it, topLevel == CoverMatch.Level.STRONG) }
    }

    /**
     * 曲名から盤を探す：アルバムの曲（最大 3 曲）を「曲名＋アーティスト」で探し、入っている盤を数える。
     * アーティストが一致する曲だけ数え、2 曲以上が同じ盤 → 確か、1 曲だけで名前も近い → 要確認。
     */
    private fun byTracks(album: String, artist: String, tracks: List<Track>, names: Set<String>): Pair<Candidate, CoverMatch.Level>? {
        val picks = tracks.filter { !it.title.isNullOrBlank() }.sortedBy { it.trackNo }.let { l -> listOfNotNull(l.getOrNull(0), l.getOrNull(l.size / 2), l.lastOrNull()).distinct() }
        val hits = HashMap<String, Pair<Candidate, Int>>() // 盤の名前 → (候補, 当たった曲数)
        for (t in picks) {
            val title = t.title ?: continue
            throttle("deezer", 250)
            val found = deezerTrack(title, artist).ifEmpty { throttle("apple", 3100); appleSong("$artist $title", primaryCountry) }
            found.filter { (songTitle, c) -> CoverMatch.sim(songTitle, title) >= 0.9 && CoverMatch.artistOk(c.artist, names) }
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

    /** MusicBrainz に登録されている、そのアーティストの別名（ローマ字・漢字・カナなど）。同じ人に限る。一度調べたら覚えておく。 */
    private val aliasCache = HashMap<String, List<String>>()
    private val mbids = HashMap<String, String>()

    /** MusicBrainz のアーティスト ID（同じ人と確かめられた場合だけ）。 */
    fun mbid(artist: String): String? { aliases(artist); return synchronized(aliasCache) { mbids[artist] } }
    fun aliases(artist: String): List<String> {
        synchronized(aliasCache) { aliasCache[artist]?.let { return it } }
        throttle("mb", 1100)
        val q = enc("artist:\"${artist.replace("\"", "")}\" OR alias:\"${artist.replace("\"", "")}\"")
        val arr = json("https://musicbrainz.org/ws/2/artist?query=$q&limit=5&fmt=json")?.optJSONArray("artists")
        val out = ArrayList<String>()
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.getJSONObject(i)
            if (a.optInt("score") < 90) continue
            val al = a.optJSONArray("aliases")?.let { x -> (0 until x.length()).map { x.getJSONObject(it).optString("name") } } ?: emptyList()
            val sort = a.optString("sort-name").split(",").map { it.trim() }.reversed().joinToString(" ")
            val all = listOf(a.optString("name"), a.optString("sort-name"), sort) + al
            // 検索した名前がこのアーティストの名前か別名にある場合だけ（同名の別人を避けるため、最初の 1 人だけ）
            if (all.any { CoverMatch.artistOk(it, listOf(artist)) && CoverMatch.artistOk(artist, listOf(it)) }) {
                out += all.filter { it.isNotBlank() }
                synchronized(aliasCache) { mbids[artist] = a.optString("id") }
                break
            }
        }
        val r = out.distinct()
        synchronized(aliasCache) { aliasCache[artist] = r }
        return r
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

    /** そのアーティスト（名前が一致する人）の全アルバム。 */
    private fun deezerArtistAlbums(name: String, names: Set<String>): List<Candidate> {
        val ar = json("https://api.deezer.com/search/artist?q=${enc(name)}&limit=5")?.optJSONArray("data") ?: return emptyList()
        val hit = (0 until ar.length()).map { ar.getJSONObject(it) }.firstOrNull { CoverMatch.artistOk(it.optString("name"), names) } ?: return emptyList()
        throttle("deezer", 250)
        val r = json("https://api.deezer.com/artist/${hit.optLong("id")}/albums?limit=300")?.optJSONArray("data") ?: return emptyList()
        return (0 until r.length()).map { r.getJSONObject(it) }.mapNotNull { o -> deezerCand(o, hit.optString("name")) }
    }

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

    /** アルバムのフォルダの画像を読めるか（音楽フォルダを選んである場合）。 */
    fun canReadImages(ctx: android.content.Context) = MusicFolder.isSet(ctx)

    private val coverName = Regex("(?i)^(cover|folder|front|albumart.*|album|jacket|artwork|ジャケット)\\.(jpe?g|png)$")

    /**
     * 曲と同じフォルダにある画像。cover.jpg・folder.jpg などの名前なら title="named"（確か）、
     * 名前は違うがフォルダに画像が 1 枚だけなら title="single"（要確認）。
     */
    fun folderImages(tracks: List<Track>): List<Candidate> {
        val ctx = app ?: return emptyList()
        if (!canReadImages(ctx)) return emptyList()
        val out = ArrayList<Candidate>()
        for (t in tracks.distinctBy { it.folder }.take(3)) {
            val found = MusicFolder.imagesNextTo(ctx, t.uri)
            val named = found.filter { coverName.matches(it.first) }.sortedBy { if (it.first.startsWith("cover", true) || it.first.startsWith("folder", true)) 0 else 1 }
            named.forEach { (_, u) -> out += Candidate("Folder", "named", t.folder, u.toString(), u.toString()) }
            if (named.isEmpty() && found.size == 1) out += Candidate("Folder", "single", t.folder, found[0].second.toString(), found[0].second.toString())
        }
        return out
    }

    // ------------------------------------------------ 画像の取得・整形

    /** 画像のバイト列。見つからなければ null。 */
    fun download(url: String, max: Int = 8 * 1024 * 1024): ByteArray? {
        if (url.startsWith("content://")) return app?.contentResolver?.openInputStream(android.net.Uri.parse(url))?.use { it.readBytes() }
        if (url.startsWith("file:")) return java.io.File(android.net.Uri.parse(url).path!!).takeIf { it.exists() }?.readBytes()
        if (url.startsWith("device:")) {
            // 端末内のアルバムの画像：曲に埋め込まれた画像、無ければ端末のアルバム画像
            val ctx = app ?: return null
            val id = url.removePrefix("device:").substringBefore(':').toLongOrNull() ?: 0L
            val track = android.net.Uri.parse(url.removePrefix("device:").substringAfter(':'))
            val r = android.media.MediaMetadataRetriever()
            val emb = try { r.setDataSource(ctx, track); r.embeddedPicture } catch (_: Exception) { null } finally { r.release() }
            if (emb != null) return emb
            val bm = Library.albumThumb(ctx, id, 1000) ?: return null
            return ByteArrayOutputStream().also { bm.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
        }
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

    /**
     * 画像の「指紋」：16×16 の白黒に縮め、平均より明るいかどうかの 256 個の印。
     * 大きさや圧縮の違いでは変わらず、別の絵なら大きく変わる。
     */
    private fun fingerprint(bm: Bitmap): BooleanArray {
        val s = Bitmap.createScaledBitmap(bm, 16, 16, true)
        val g = IntArray(256) { i -> val p = s.getPixel(i % 16, i / 16); (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10 }
        val avg = g.average()
        return BooleanArray(256) { g[it] > avg }
    }

    /** 候補の画像が、そのアルバムの今の画像と同じ絵か（指紋の違いが 1 割未満なら同じ）。分からなければ null。 */
    fun looksSame(ctx: android.content.Context, albumId: Long, track: android.net.Uri, c: Candidate): Boolean? {
        val now = Library.albumArt(ctx, albumId, track, 128) ?: return null
        val cand = thumb(c.thumbUrl) ?: return null
        val a = fingerprint(now); val b = fingerprint(cand)
        // 2 割未満の違いなら同じ絵（同じジャケットの別の版：ロゴの有無・切り抜きの差などは同じとみなす）
        return (0 until 256).count { a[it] != b[it] } < 52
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

    internal fun json(url: String): JSONObject? {
        val c = open(url)
        return try { if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else null } finally { c.disconnect() }
    }
}

/**
 * ジャケット画像を選ぶ画面。いまの画像を上に出し、候補を大きめに並べる。
 * 候補をタップすると大きく表示し、「この画像にする」で決める。
 *  - ジャケット一括の一覧から開いたとき：選んだ画像をその行に入れて一覧に戻る（「埋め込む」でまとめて反映）
 *  - アルバムのメニューなどから開いたとき：選んだらすぐ埋め込む
 */
@Composable
fun CoverScreen(lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val tracks = remember { TagSession.tracks.filter(TagEditor::editable) }
    val item = remember { TagSession.coverItem }
    fun common(f: (Track) -> String?) = tracks.mapNotNull(f).groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
    var album by rememberSaveable { mutableStateOf(common { it.album }) }
    var artist by rememberSaveable { mutableStateOf(common { it.albumArtist ?: it.artist }) }
    var query by remember { mutableStateOf(album to artist) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    remember { CoverArt.app = ctx.applicationContext; CoverArt.library = lvm.state.value.albums; 0 }
    val results by produceState<List<CoverArt.Candidate>?>(null, query) {
        value = null
        value = if (query.first.isBlank() && query.second.isBlank()) emptyList() else CoverArt.search(query.first, query.second, tracks)
    }
    var preview by remember { mutableStateOf<CoverArt.Candidate?>(null) }
    val broken = remember { mutableStateListOf<String>() } // 画像を読めなかった候補
    val saver = rememberTagSaver(lvm) { r ->
        Library.markChanged(tracks.map { it.albumId }); notify(resultMessageCover(r))
        if (r.failed.isEmpty()) { CoverLog.confirm(ctx, album, artist); tracks.firstOrNull()?.let { CoverLog.confirm(ctx, it.displayAlbum, it.groupArtist) }; nav.back() }
    }

    /** 決めた画像を使う：一覧から来たならその行へ、そうでなければすぐ埋め込む。 */
    fun adopt(c: CoverArt.Candidate) {
        if (item != null) {
            item.candidate = c; item.state = 2; item.weak = false; item.on = true; item.same = null
            notify(tr("Chosen. Tap Embed to apply.")); nav.back(); return
        }
        busy = true
        scope.launch {
            val img = withContext(Dispatchers.IO) { runCatching { (CoverArt.download(c.fullUrl) ?: CoverArt.download(c.thumbUrl))?.let(CoverArt::prepare) }.getOrNull() }
            busy = false
            if (img == null) notify(tr("Couldn’t download the image")) else saver.start(tracks.map { it to TagChange(cover = img) })
        }
    }

    // 端末の画像（Google や Amazon の画像検索でブラウザから保存したものなど）。写真の選択画面なので権限は要らない
    val pickImage = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            // 選んだ画像は一時的にしか読めないので、すぐ手元（アプリ内）に写しておく
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    val b = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let(CoverArt::prepare) ?: return@runCatching null
                    java.io.File(ctx.cacheDir, "cover_${System.currentTimeMillis()}.jpg").also { it.writeBytes(b) }
                }.getOrNull()
            }
            if (f == null) notify(tr("Couldn’t read the image"))
            else preview = CoverArt.Candidate("Phone", tr("Image on phone"), artist, android.net.Uri.fromFile(f).toString(), android.net.Uri.fromFile(f).toString())
        }
    }
    fun openWeb(url: String) = runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        // いまの画像と、操作の説明
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            AlbumArt(tracks.firstOrNull()?.albumId ?: 0, Modifier.size(64.dp), 8.dp)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                androidx.compose.material3.Text(album.ifBlank { tr("Unknown album") }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                androidx.compose.material3.Text(artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Tap an image to use it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
        Row(Modifier.fillMaxWidth().padding(16.dp, 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(album, { album = it }, Modifier.weight(1f), label = { FitText("Album") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { query = album.trim() to artist.trim() }))
            OutlinedTextField(artist, { artist = it }, Modifier.weight(1f), label = { FitText("Artist") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { query = album.trim() to artist.trim() }))
        }
        val r = results
        when {
            tracks.isEmpty() -> Text("No editable songs here (FLAC, MP3, M4A and WAV on this device can be edited).", Modifier.padding(20.dp))
            r == null -> Box(Modifier.fillMaxWidth().weight(1f).padding(32.dp), contentAlignment = Alignment.TopCenter) { CircularProgressIndicator() }
            r.none { it.thumbUrl !in broken } -> Text("No cover art found. Try fewer or different words.", Modifier.weight(1f).padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> LazyVerticalGrid(GridCells.Fixed(2), Modifier.weight(1f), contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(r.filter { it.thumbUrl !in broken }, key = { it.fullUrl }) { c ->
                    val bm by produceState<Bitmap?>(null, c.thumbUrl) {
                        value = withContext(Dispatchers.IO) { CoverArt.thumb(c.thumbUrl) }
                        if (value == null) broken += c.thumbUrl
                    }
                    Column(Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = bm != null && !busy && !saver.busy) { preview = c }) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                            bm?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: CircularProgressIndicator(Modifier.padding(24.dp))
                        }
                        androidx.compose.material3.Text(sourceLabel(c), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                        androidx.compose.material3.Text(c.title, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        SaveProgress(saver)
        // 見つからないとき：ブラウザで Google・Amazon の画像を探して保存し、「端末の画像」で選ぶ
        Surface(tonalElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val q = java.net.URLEncoder.encode("$artist $album".trim(), "UTF-8")
                androidx.compose.material3.TextButton(onClick = { openWeb("https://www.google.com/search?tbm=isch&q=$q") }, Modifier.weight(1f)) { FitText("Google Images") }
                androidx.compose.material3.TextButton(onClick = { openWeb((if (I18n.lang == "ja") "https://www.amazon.co.jp" else "https://www.amazon.com") + "/s?i=popular&k=$q") }, Modifier.weight(1f)) { FitText("Amazon") }
                androidx.compose.material3.TextButton(enabled = tracks.isNotEmpty() && !saver.busy, onClick = {
                    pickImage.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                }, modifier = Modifier.weight(1f)) { FitText("Image on phone") }
            }
        }
    }

    // 大きく表示して決める
    preview?.let { c ->
        val bm by produceState<Bitmap?>(null, c.fullUrl) {
            value = withContext(Dispatchers.IO) { CoverArt.thumb(c.thumbUrl) }
            // 大きい画像も読んで大きさを確かめる
            withContext(Dispatchers.IO) { runCatching { CoverArt.download(c.fullUrl)?.let { b -> BitmapFactory.decodeByteArray(b, 0, b.size) } }.getOrNull() }?.let { value = it }
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { preview = null },
            title = null,
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                        bm?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) } ?: CircularProgressIndicator()
                    }
                    androidx.compose.material3.Text(c.title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    androidx.compose.material3.Text(listOfNotNull(c.artist.ifBlank { null }, sourceLabel(c), bm?.let { "${it.width}×${it.height}" }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                Button(onClick = { preview = null; adopt(c) }, enabled = bm != null) { Text("Use this cover") }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { preview = null }) { Text("Back") } },
        )
    }
}

private fun sourceLabel(c: CoverArt.Candidate): String = when (c.source) {
    "Folder" -> tr("Album folder")
    "Device" -> tr("On this phone")
    "Phone" -> tr("Image on phone")
    else -> c.source
}

private fun resultMessageCover(r: TagEditor.Result): String =
    if (r.failed.isEmpty()) I18n.f("Cover art updated for {0}", countLabel(r.ok, "song"))
    else I18n.f("Updated {0}; {1} failed: {2}", countLabel(r.ok, "song"), r.failed.size, r.failed.first().let { "${it.first.displayTitle} (${it.second})" })

