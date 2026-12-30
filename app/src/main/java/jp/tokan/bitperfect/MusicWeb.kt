package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ln

/**
 * 曲の知名度と「持っていない曲」の情報（版182〜）。鍵の要らない公開 API だけを使う。
 *  - Deezer API：曲の人気度 rank（0〜100 万ほど）、似ているアーティスト、アーティストの人気曲、30 秒の試聴
 *  - iTunes Search API（日本のストア）：Deezer に試聴が無い曲の 30 秒の試聴
 * 知名度は曲の鍵（ShuffleOrder.songKey）ごとに filesDir/popularity.json に覚える（30 日で取り直す。見つからない曲も 7 日覚える）。
 * Deezer は 5 秒に 50 回までなので、1 回ごとに 110 ms 空ける。
 */
object MusicWeb {
    private const val UA = "Tuneingam/1.1 (Android music player)"
    private const val DAY = 86_400_000L

    // ------------------------------------------------ 通信

    private val gate = Any()
    private var lastCall = 0L

    private fun get(url: String, lang: String = "en"): JSONObject? {
        Lan.require(url)
        if (url.startsWith("https://api.deezer.com")) synchronized(gate) {
            val wait = lastCall + 110 - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastCall = System.currentTimeMillis()
        }
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000; readTimeout = 10000
            setRequestProperty("User-Agent", UA); setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Language", lang) // Deezer は言語で名前を変える（ja：洋楽はカタカナ、en：邦楽はローマ字）。版187
        }
        try {
            // 「無い」（404・Deezer の code 800）だけ null。混雑・回数の上限などは例外にして、「見つからない」と覚えないようにする（版195）
            if (c.responseCode == 404) return null
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val err = o.optJSONObject("error") ?: return o
            if (err.optInt("code") == 800) return null
            throw java.io.IOException("Deezer: ${err.optString("message")}")
        } finally { c.disconnect() }
    }


    /** 比べるための形（小文字・文字と数字だけ）。 */
    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ------------------------------------------------ 知名度

    /** rank と調べた時刻。id・aid・nt は Deezer で見つけた曲の ID・アーティスト ID・曲名（持っている曲の見分けに使う。版186）。 */
    private class Pop(val rank: Int, val at: Long, val id: Long = 0, val aid: Long = 0, val nt: String = "")
    private val pop = HashMap<String, Pop>()
    private var loaded = false
    private var dirty = false

    private fun file(ctx: Context) = java.io.File(ctx.filesDir, "popularity.json")

    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val o = JSONObject(file(ctx).readText())
            o.keys().forEach { k -> o.getJSONArray(k).let { pop[k] = Pop(it.getInt(0), it.getLong(1), it.optLong(2), it.optLong(3), it.optString(4, "")) } }
        }
    }

    private fun save(ctx: Context) = synchronized(pop) {
        if (!dirty) return
        val o = JSONObject(); pop.forEach { (k, v) -> o.put(k, JSONArray().put(v.rank).put(v.at).put(v.id).put(v.aid).put(v.nt)) }
        runCatching { file(ctx).writeText(o.toString()) }; dirty = false
    }

    /**
     * 知名度（0〜1。Deezer の rank を対数でならした値。だいたい 0.9 以上が誰でも知っているヒット曲）。
     * 覚えていなければ null（調べない）。
     */
    fun fame(ctx: Context, t: Track): Double? = synchronized(pop) {
        load(ctx)
        pop[ShuffleOrder.songKey(t)]?.rank?.takeIf { it >= 0 }?.let(::fameOf)
    }

    fun fameOf(rank: Int): Double = (ln(1.0 + rank) / ln(1_000_001.0)).coerceIn(0.0, 1.0)

    /** まだ知らない曲の知名度を調べて覚える（budgetMs で打ち切り。通信できなければ何もしない）。調べた曲の数を返す。 */
    fun lookup(ctx: Context, ts: List<Track>, budgetMs: Long): Int {
        val now = System.currentTimeMillis()
        val todo = synchronized(pop) {
            load(ctx)
            ts.filter { t -> !t.title.isNullOrBlank() && !(t.artist ?: t.albumArtist).isNullOrBlank() }
                .distinctBy(ShuffleOrder::songKey)
                .filter { t -> pop[ShuffleOrder.songKey(t)]?.let { p -> (p.rank >= 0 && p.id == 0L) || now - p.at > (if (p.rank >= 0) 30 else 7) * DAY } ?: true }
        }
        val deadline = now + budgetMs
        var n = 0
        for (t in todo) {
            if (System.currentTimeMillis() > deadline) break
            val r = try { searchRank(t) } catch (_: Exception) { break } // 通信できない：やめる（次の機会に）
            synchronized(pop) { pop[ShuffleOrder.songKey(t)] = r?.let { d -> Pop(d.optInt("rank", -1), System.currentTimeMillis(), d.optLong("id"),
                d.optJSONObject("artist")?.optLong("id") ?: 0L, coreTitle(d)) } ?: Pop(-1, System.currentTimeMillis()); dirty = true }
            n++
        }
        save(ctx)
        return n
    }

    /** 比べるための曲名（括弧の中・「 - 」以降の版の違いを外す）。 */
    internal fun core(title: String): String = norm(title.replace(Regex("\\s*[(\\[（【].*?[)\\]）】]"), "").replace(Regex("\\s+[-‐–]\\s+.*$"), "").trim().ifEmpty { title })
    private fun coreTitle(d: JSONObject) = core(d.optString("title_short").ifEmpty { d.optString("title") })

    /**
     * Deezer で曲を探して見つけた曲を返す（見つからなければ null）。
     * Deezer は洋楽の名前をカタカナで返すことがあるので、項目を指定した検索で出た曲は名前が合わなくても受け入れる（版186）。
     */
    private fun searchRank(t: Track): JSONObject? {
        val artist = ShuffleOrder.mainArtist(t.displayArtist)
        val title = t.displayTitle.replace(Regex("\\s*[(\\[（【].*?[)\\]）】]"), "").trim().ifEmpty { t.displayTitle }
        val na = norm(artist); val nt = norm(title)
        fun best(a: JSONArray?, strict: Boolean): JSONObject? {
            if (a == null || a.length() == 0) return null
            var b: JSONObject? = null; var bs = 0
            for (i in 0 until a.length()) {
                val d = a.getJSONObject(i)
                val da = norm(d.optJSONObject("artist")?.optString("name").orEmpty()); val dt = norm(d.optString("title"))
                val sa = if (da.isNotEmpty() && na.isNotEmpty() && (da.contains(na) || na.contains(da))) 2 else 0
                val st = if (dt == nt) 2 else if (dt.isNotEmpty() && nt.isNotEmpty() && (dt.contains(nt) || nt.contains(dt))) 1 else 0
                if (sa > 0 && st > 0 && sa + st > bs) { bs = sa + st; b = d }
            }
            return b ?: if (strict) a.getJSONObject(0) else null
        }
        val strict = "https://api.deezer.com/search?q=" + enc("artist:\"$artist\" track:\"$title\"") + "&limit=5"
        get(strict, "ja")?.let { o -> best(o.optJSONArray("data"), true)?.let { return it } }
        get(strict, "en")?.let { o -> best(o.optJSONArray("data"), true)?.let { return it } }
        return get("https://api.deezer.com/search?q=" + enc("$artist $title") + "&limit=5", "ja")?.let { o -> best(o.optJSONArray("data"), false) }
    }

    /** 持っている曲の Deezer の ID と（アーティスト ID → 曲名）。調べ終えた曲だけ。 */
    private fun ownedDeezer(ctx: Context, local: List<Track>): Pair<Set<Long>, Map<Long, Set<String>>> = synchronized(pop) {
        load(ctx)
        val ids = HashSet<Long>(); val byA = HashMap<Long, HashSet<String>>()
        for (t in local) pop[ShuffleOrder.songKey(t)]?.let { p -> if (p.id > 0) ids += p.id; if (p.aid > 0 && p.nt.isNotEmpty()) byA.getOrPut(p.aid) { HashSet() } += p.nt }
        ids to byA
    }

    // ------------------------------------------------ 似ているアーティスト（版184）

    private val related = HashMap<String, Pair<List<String>, Long>>()
    private var relLoaded = false
    private fun relFile(ctx: Context) = java.io.File(ctx.filesDir, "related_artists2.json").also { java.io.File(ctx.filesDir, "related_artists.json").delete() } // 版195 で名前の持ち方を変えた

    /** 覚えている「似ているアーティスト」（似ている順の名前）。調べていなければ null。 */
    fun relatedOf(ctx: Context, artist: String): List<String>? = synchronized(related) {
        if (!relLoaded) { relLoaded = true; runCatching { val o = JSONObject(relFile(ctx).readText())
            o.keys().forEach { k -> val a = o.getJSONArray(k); val l = a.getJSONArray(0); related[k] = (0 until l.length()).map { l.getString(it) } to a.getLong(1) } } }
        related[norm(artist)]?.first
    }

    /** よく聴くアーティストの「似ているアーティスト」を調べて覚える（30 日。見つからなくても 7 日）。budgetMs で打ち切り。 */
    fun lookupRelated(ctx: Context, artists: List<String>, budgetMs: Long): Int {
        relatedOf(ctx, "")
        val now = System.currentTimeMillis(); val deadline = now + budgetMs; var n = 0
        for (a in artists.distinctBy(::norm)) {
            if (System.currentTimeMillis() > deadline) break
            val have = synchronized(related) { related[norm(a)] }
            if (have != null && now - have.second < (if (have.first.isEmpty()) 7 else 30) * DAY) continue
            val names = try {
                // 邦楽は ja、洋楽は en でないとライブラリの名前と合わないので、両方の名前を覚える（版195）
                artistId(a)?.let { id -> listOf("ja", "en").map { lang -> get("https://api.deezer.com/artist/$id/related?limit=20", lang)?.optJSONArray("data")
                    ?.let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).optString("name") } } ?: emptyList() }
                    .let { (ja, en) -> (0 until maxOf(ja.size, en.size)).flatMap { i -> listOfNotNull(ja.getOrNull(i), en.getOrNull(i)) } }.filter { it.isNotBlank() }.distinct() } ?: emptyList()
            } catch (_: Exception) { break }
            synchronized(related) { related[norm(a)] = names to System.currentTimeMillis() }; n++
        }
        if (n > 0) synchronized(related) { val o = JSONObject()
            related.forEach { (k, v) -> o.put(k, JSONArray().put(JSONArray(v.first)).put(v.second)) }; runCatching { relFile(ctx).writeText(o.toString()) } }
        return n
    }

    // ------------------------------------------------ 持っていない曲

    /** 試聴の曲かどうか（キューの中で見分ける）。uri は https://api.deezer.com/track/<id>。 */
    fun isPreview(t: Track) = t.uri.host == "api.deezer.com"

    private val fresh = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    /**
     * 試聴の曲を実際に鳴らせる URL に置き換える。Deezer の試聴 URL は時間で切れるので、鳴らす直前に取り直す
     * （無ければ iTunes の日本のストアの試聴）。見つからなければ null。
     */
    fun resolvePreview(t: Track): Uri? {
        val key = t.uri.toString()
        fresh[key]?.let { (u, exp) -> if (System.currentTimeMillis() < exp) return Uri.parse(u) }
        val id = t.uri.lastPathSegment ?: return null
        runCatching { get("https://api.deezer.com/track/$id") }.getOrNull()?.optString("preview")?.takeIf { it.startsWith("https://") }?.let { u ->
            val exp = Regex("exp=(\\d+)").find(u)?.groupValues?.get(1)?.toLongOrNull()?.times(1000)?.minus(60_000) ?: (System.currentTimeMillis() + 10 * 60_000)
            fresh[key] = u to exp; return Uri.parse(u)
        }
        val o = runCatching { get("https://itunes.apple.com/search?country=JP&media=music&entity=song&limit=5&term=" + enc("${t.displayArtist} ${t.displayTitle}")) }.getOrNull() ?: return null
        val a = o.optJSONArray("results") ?: return null
        val nt = norm(t.displayTitle)
        for (i in 0 until a.length()) {
            val d = a.getJSONObject(i); val u = d.optString("previewUrl")
            if (u.startsWith("https://") && norm(d.optString("trackName")).let { it.contains(nt) || nt.contains(it) }) {
                fresh[key] = u to Long.MAX_VALUE; return Uri.parse(u)
            }
        }
        return null
    }

    private fun previewTrack(d: JSONObject, artistName: String? = null, year: Int = 0): Track? {
        val id = d.optLong("id").takeIf { it > 0 } ?: return null
        val title = d.optString("title").ifEmpty { return null }
        val album = d.optJSONObject("album")
        return Track(
            uri = Uri.parse("https://api.deezer.com/track/$id"), fileName = "preview.mp3", title = title,
            artist = d.optJSONObject("artist")?.optString("name")?.ifEmpty { null } ?: artistName,
            album = album?.optString("title")?.ifEmpty { null }, durationMs = 30_000, year = year,
            artUrl = album?.optString("cover_medium")?.ifEmpty { null },
        )
    }

    private val artistIds = HashMap<String, Long?>()

    private fun artistId(name: String): Long? {
        val n = norm(name)
        synchronized(artistIds) { if (artistIds.containsKey(n)) return artistIds[n] }
        var id: Long? = null
        for (lang in listOf("ja", "en")) { // 日本語の名前は ja でないと一致しない（版187）
            val a = get("https://api.deezer.com/search/artist?q=" + enc(name) + "&limit=3", lang)?.optJSONArray("data") ?: continue
            val list = (0 until a.length()).map { a.getJSONObject(it) }
            id = list.firstOrNull { norm(it.optString("name")) == n }?.optLong("id")
                ?: list.firstOrNull()?.takeIf { norm(it.optString("name")).let { x -> x.isNotEmpty() && (x.contains(n) || n.contains(x)) } }?.optLong("id")
            if (id != null) break
        }
        synchronized(artistIds) { artistIds[n] = id }
        return id
    }

    /** 同じ一覧を日本語で取り直した名前（曲 ID → 曲名・アーティスト名）。持っている曲の見分けと表示に使う（版187）。 */
    private fun jaNames(url: String): Map<Long, Pair<String, String>> {
        val arr = runCatching { get(url, "ja") }.getOrNull()?.optJSONArray("data") ?: return emptyMap()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optLong("id") > 0 }
            .associate { it.optLong("id") to (it.optString("title") to it.optJSONObject("artist")?.optString("name").orEmpty()) }
    }

    /**
     * 表示する曲：邦楽は日本語の名前で（ローマ字にならないように）。邦楽かどうかは、よく聴くアーティストの名前が日本語か、
     * 日本語の名前にひらがな・漢字があるかで見る（洋楽のカタカナ表記はカタカナだけなので英語のまま）。
     */
    private fun shownTrack(t: Track, ja: Pair<String, String>?, preferJa: Boolean = false): Track =
        if (ja != null && ja.first.isNotBlank() && (preferJa || (ja.first + ja.second).any { it in '\u3040'..'\u309F' || it in '\u4E00'..'\u9FFF' }))
            t.copy(title = ja.first, artist = ja.second.ifEmpty { t.artist }) else t

    /** アーティストのアルバムの発売年（アルバム ID → 年）と、新しい順のアルバム（ID・年）。 */
    private fun albumsOf(id: Long): Pair<Map<Long, Int>, List<Pair<Long, Int>>> {
        val arr = runCatching { get("https://api.deezer.com/artist/$id/albums?limit=100") }.getOrNull()?.optJSONArray("data") ?: return emptyMap<Long, Int>() to emptyList()
        val years = HashMap<Long, Int>(); val list = ArrayList<Triple<Long, Int, String>>()
        for (i in 0 until arr.length()) { val d = arr.getJSONObject(i); val aid = d.optLong("id"); if (aid <= 0) continue
            val date = d.optString("release_date"); val y = date.take(4).toIntOrNull() ?: continue
            years[aid] = y; if (d.optString("record_type") != "compile") list += Triple(aid, y, date) }
        return years to list.sortedByDescending { it.third }.map { it.first to it.second }
    }

    /**
     * 持っていない曲のおすすめ（版186で見直し）。よく聴くアーティスト（重み付き）から、
     *  ① 似ているアーティストの人気曲 ② よく聴くアーティストの持っていない人気曲 ③ よく聴くアーティストの新しいアルバムの曲 を選ぶ。
     * 点 = アーティストの重み ＋ 年代（ふだん聴く曲の発売年に近いほど高い）＋ そのアーティストの中での知名度
     *    ＋ 知名度の好み（知名度の分かる曲が 30 曲以上のときだけ）。
     * 持っている曲は Deezer の曲 ID、Deezer のアーティスト ID と曲名、ライブラリの曲名で外す（Deezer は洋楽名をカタカナで返すことがある）。
     * 一つのアーティストから広がる曲は 4〜12 曲（よく聴くアーティストほど多く）。日本語・英語の両方の名前で照合する（版187）。
     */
    fun discover(ctx: Context, all: List<Track>): SmartLists.Result {
        val local = all.filter { !it.isRemote && !it.live && !it.podcast }
        val byUri = local.associateBy { it.uri.toString() }
        val now = System.currentTimeMillis()
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val w = HashMap<String, Double>() // 主なアーティスト → 重み
        val shown = HashMap<String, String>()
        val yw = ArrayList<Pair<Int, Double>>() // ふだん聴く曲の発売年と重み
        fun add(u: String, x: Double) { val t = byUri[u] ?: return
            if (t.year in 1900..thisYear + 1) yw += t.year to x
            val a = ShuffleOrder.artistKey(t.displayArtist); if (a.isEmpty()) return
            w[a] = (w[a] ?: 0.0) + x; shown.getOrPut(a) { ShuffleOrder.mainArtist(t.displayArtist) } }
        val counts = PlayHistory.counts(ctx)
        for ((u, at) in PlayHistory.recent(ctx)) add(u, Math.exp(-(now - at) / (21.0 * DAY) * ln(2.0)))
        for ((u, c) in counts) add(u, 0.3 * ln(1.0 + c))
        for ((u, x) in Recommend.starter(ctx, local)) add(u, x)
        val likes = Taste.keys(ctx, "liked")
        if (likes.isNotEmpty()) for (t in local) if (ShuffleOrder.songKey(t) in likes) add(t.uri.toString(), 1.0)
        for ((u, sk) in PlayHistory.skips(ctx)) byUri[u]?.let { t -> ShuffleOrder.artistKey(t.displayArtist).let { a -> w[a]?.let { w[a] = it - 0.2 * sk.first } } }
        val fav = w.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(12)
        if (fav.isEmpty()) return SmartLists.Result(emptyList(), tr("Play some songs first. Recommendations follow the songs you listen to (30 seconds or more)."))
        val wMax = fav.first().value
        val deadline = now + 60_000

        // 持っている曲を Deezer で照合しておく（よく聴くアーティストの曲から。15 秒まで）
        val favKeys = fav.map { it.key }.toSet()
        val mine = local.filter { ShuffleOrder.artistKey(it.displayArtist) in favKeys }.sortedByDescending { w[ShuffleOrder.artistKey(it.displayArtist)] ?: 0.0 }
        val looked = runCatching { lookup(ctx, mine, 6_000) }.getOrDefault(0)
        val (ownIds, ownByA) = ownedDeezer(ctx, local)
        val owned = local.mapTo(HashSet()) { ShuffleOrder.songKey(it) }
        val ownTitles = HashMap<String, HashSet<String>>() // アーティスト → 曲名
        for (t in local) ownTitles.getOrPut(ShuffleOrder.artistKey(t.displayArtist)) { HashSet() } += core(t.displayTitle)
        fun isOwned(d: JSONObject, t: Track, ja: Pair<String, String>?, vararg keys: String): Boolean {
            if (d.optLong("id") in ownIds) return true
            if (ja != null) { val jt = core(ja.first); val jk = ShuffleOrder.artistKey(ja.second)
                if (ownTitles[jk]?.contains(jt) == true || keys.any { ownTitles[it]?.contains(jt) == true } || ownTitles[ShuffleOrder.artistKey(t.displayArtist)]?.contains(jt) == true) return true }
            val ct = coreTitle(d)
            if (ownByA[d.optJSONObject("artist")?.optLong("id") ?: 0L]?.contains(ct) == true) return true
            if (ShuffleOrder.songKey(t) in owned) return true
            if (ownTitles[ShuffleOrder.artistKey(t.displayArtist)]?.contains(ct) == true) return true
            return keys.any { ownTitles[it]?.contains(ct) == true }
        }

        // 年代：ふだん聴く曲の発売年の分布（±4 年でならす）。年の分からない曲は中くらいの点
        val dens = DoubleArray(thisYear + 2 - 1900)
        for ((y, x) in yw) for (k in dens.indices) { val dy = (1900 + k - y) / 4.0; if (dy * dy < 16) dens[k] += x * Math.exp(-0.5 * dy * dy) }
        val dMax = if (yw.size >= 5) dens.maxOrNull() ?: 0.0 else 0.0
        fun era(y: Int): Double = if (dMax <= 0) 0.5 else if (y !in 1900..thisYear + 1) 0.35 else dens[y - 1900] / dMax
        val ywSum = yw.sumOf { it.second }
        val newShare = if (ywSum > 0) yw.filter { it.first >= thisYear - 5 }.sumOf { it.second } / ywSum else 0.0
        val median = yw.sortedBy { it.first }.let { l -> var acc = 0.0; l.firstOrNull { acc += it.second; acc >= ywSum / 2 }?.first ?: 0 }

        // 知名度の好み（知名度の分かる曲が 30 曲以上のときだけ使う）
        val fams = counts.keys.mapNotNull { byUri[it] }.mapNotNull { fame(ctx, it) }
        val useFam = fams.size >= 30
        val famMean = if (useFam) fams.average() else 0.0
        val famSd = if (useFam) Math.sqrt(fams.sumOf { (it - famMean) * (it - famMean) } / fams.size).coerceAtLeast(0.08) else 1.0
        fun famLike(rank: Int) = if (!useFam) 0.5 else { val z = (fameOf(rank) - famMean) / famSd; Math.exp(-0.5 * z * z) }
        // そのアーティストの中での知名度（一番の曲を 1）
        fun famRel(rank: Int, top: Int) = Math.exp((fameOf(rank) - fameOf(top)) / 0.1)
        PlaylistLog.line("favourite artists: " + fav.joinToString { "${shown[it.key]} %.2f".format(it.value) })
        PlaylistLog.line("years you play: median %d, last 5 years %.0f%% (%d plays with a year)".format(median, newShare * 100, yw.size))
        PlaylistLog.line("owned songs matched on Deezer: %d (looked up %d now); fame preference %s".format(ownIds.size, looked,
            if (useFam) "%.2f ±%.2f (%d songs)".format(famMean, famSd, fams.size) else "not used (%d songs known)".format(fams.size)))

        class C(val t: Track, val s: Double, val why: String, val root: String)
        val cands = ArrayList<C>()
        fun score(aw: Double, y: Int, rank: Int, top: Int, i: Int, step: Double) =
            0.40 * aw + 0.35 * era(y) + 0.10 * famRel(rank, top) + 0.10 * famLike(rank) - step * i
        val relScore = HashMap<Long, Double>(); val relName = HashMap<Long, String>(); val relFrom = HashMap<Long, String>()
        var reached = false; val missing = ArrayList<String>()
        for ((a, wa) in fav) {
            if (System.currentTimeMillis() > deadline) break
            val id = runCatching { artistId(shown[a] ?: a) }.getOrNull() ?: run { missing += shown[a] ?: a; null } ?: continue
            reached = true
            val aw = wa / wMax
            val (years, albums) = albumsOf(id)
            // ② よく聴くアーティストの持っていない人気曲
            val topUrl = "https://api.deezer.com/artist/$id/top?limit=20"; val jaTop = jaNames(topUrl)
            runCatching { get(topUrl) }.getOrNull()?.optJSONArray("data")?.let { arr ->
                val top = (0 until arr.length()).maxOfOrNull { arr.getJSONObject(it).optInt("rank") } ?: 0
                for (i in 0 until arr.length()) { val d = arr.getJSONObject(i)
                    val y = years[d.optJSONObject("album")?.optLong("id") ?: 0L] ?: 0
                    val t = previewTrack(d, shown[a], y) ?: continue; val ja = jaTop[d.optLong("id")]; if (isOwned(d, t, ja, a)) continue
                    cands += C(shownTrack(t, ja, SmartLists.hasJa(shown[a] ?: "")), score(aw, y, d.optInt("rank"), top, i, 0.008), I18n.f("{0}: a song you don’t have", shown[a] ?: ""), a) }
            }
            // ③ 新しいアルバム（3 年以内、新しい順に 2 枚）。新しい曲をよく聴く人ほど高い点
            for ((alb, y) in albums.filter { it.second >= thisYear - 3 }.take(2)) {
                if (System.currentTimeMillis() > deadline) break
                val albUrl = "https://api.deezer.com/album/$alb/tracks?limit=25"; val jaAlb = jaNames(albUrl)
                runCatching { get(albUrl) }.getOrNull()?.optJSONArray("data")?.let { arr ->
                    val top = (0 until arr.length()).maxOfOrNull { arr.getJSONObject(it).optInt("rank") } ?: 0
                    val order = (0 until arr.length()).map { arr.getJSONObject(it) }.sortedByDescending { it.optInt("rank") }
                    for ((i, d) in order.withIndex()) {
                        val t = previewTrack(d, shown[a], y) ?: continue; val ja = jaAlb[d.optLong("id")]; if (isOwned(d, t, ja, a)) continue
                        cands += C(shownTrack(t, ja, SmartLists.hasJa(shown[a] ?: "")), score(aw, y, d.optInt("rank"), top, i, 0.015) + 0.05 + 0.15 * (newShare * 3).coerceAtMost(1.0),
                            I18n.f("{0}: new release", shown[a] ?: ""), a) }
                }
            }
            // ① 似ているアーティスト（よく聴くアーティストほど、また似ている順位が上ほど高い点）
            runCatching { get("https://api.deezer.com/artist/$id/related?limit=10") }.getOrNull()?.optJSONArray("data")?.let { arr ->
                for (i in 0 until arr.length()) { val d = arr.getJSONObject(i); val rid = d.optLong("id"); if (rid <= 0) continue
                    val inc = aw / (1.0 + 0.3 * i)
                    if (inc > (relScore[rid] ?: 0.0) * 0.5) relFrom.putIfAbsent(rid, a)
                    relScore[rid] = (relScore[rid] ?: 0.0) + inc; relName[rid] = d.optString("name") }
            }
        }
        if (missing.isNotEmpty()) PlaylistLog.line("not found on Deezer: " + missing.joinToString())
        if (!reached) return SmartLists.Result(emptyList(), tr("Couldn’t reach the music service. Check the connection and try again."))
        val favIds = fav.mapNotNull { synchronized(artistIds) { artistIds[norm(shown[it.key] ?: it.key)] } }.toSet()
        val rel = relScore.entries.filter { it.key !in favIds }.sortedByDescending { it.value }.take(16)
        val rMax = rel.firstOrNull()?.value ?: 1.0
        for ((rid, rs) in rel) {
            if (System.currentTimeMillis() > deadline) break
            val name = relName[rid] ?: continue
            val rk = ShuffleOrder.artistKey(name)
            val rUrl = "https://api.deezer.com/artist/$rid/top?limit=8"; val jaR = jaNames(rUrl)
            val known = rk in ownTitles || ShuffleOrder.artistKey(jaR.values.firstOrNull()?.second ?: "") in ownTitles
            val root = relFrom[rid] ?: ""
            val years = albumsOf(rid).first
            runCatching { get(rUrl) }.getOrNull()?.optJSONArray("data")?.let { arr ->
                val top = (0 until arr.length()).maxOfOrNull { arr.getJSONObject(it).optInt("rank") } ?: 0
                for (i in 0 until arr.length()) { val d = arr.getJSONObject(i)
                    val y = years[d.optJSONObject("album")?.optLong("id") ?: 0L] ?: 0
                    val ja = jaR[d.optLong("id")]
                    val t = previewTrack(d, name, y) ?: continue; if (isOwned(d, t, ja, rk, ShuffleOrder.artistKey(ja?.second ?: ""))) continue
                    val why = if (known) I18n.f("{0}: a song you don’t have", name) else I18n.f("Similar to {0}", shown[root] ?: root)
                    cands += C(shownTrack(t, ja), score(rs / rMax, y, d.optInt("rank"), top, i, 0.012) + (if (known) 0.0 else 0.05), why, root) }
            }
        }
        // 同じ曲の重なりを外し、アーティストごとに 3 曲まで、一つのアーティストから広がる曲は 4〜12 曲まで（よく聴くほど多く）、全部で 60 曲
        val out = ArrayList<Track>(); val reasons = HashMap<String, String>(); val seen = HashSet<String>()
        val perA = HashMap<String, Int>(); val perRoot = HashMap<String, Int>()
        // よく聴くアーティストほど多く（4〜12 曲）。偏り（声・年代）が一つのアーティストから広がらないように
        fun rootCap(r: String) = 4 + Math.round(8 * ((w[r] ?: 0.0) / wMax).coerceIn(0.0, 1.0)).toInt()
        for (c in cands.sortedByDescending { it.s }) {
            if (out.size >= 60) break
            val k = ShuffleOrder.songKey(c.t); val ck = norm(c.t.displayArtist) + "|" + core(c.t.displayTitle)
            if (k in seen || ck in seen) continue
            val a = ShuffleOrder.artistKey(c.t.displayArtist); if ((perA[a] ?: 0) >= 3 || (perRoot[c.root] ?: 0) >= rootCap(c.root)) continue
            seen += k; seen += ck
            perA[a] = (perA[a] ?: 0) + 1; perRoot[c.root] = (perRoot[c.root] ?: 0) + 1; out += c.t; reasons[c.t.uri.toString()] = c.why
            PlaylistLog.line("  %.3f  %s / %s [%s]  %s".format(c.s, c.t.displayTitle, c.t.displayArtist, if (c.t.year > 0) c.t.year.toString() else "?", c.why))
        }
        val sp = ShuffleOrder.spread(out.shuffled(java.util.Random(now / DAY)))
        return SmartLists.Result(sp, tr("Songs that aren’t in your library, picked from the artists you play and artists similar to them. Each plays a 30-second preview.") + "\n" +
            tr("Release years are matched to the songs you usually play, and new albums by your favourite artists are included.") + "\n" +
            tr("Song data and previews: Deezer (and the iTunes Store when Deezer has no preview)."), reasons = reasons)
    }
}
