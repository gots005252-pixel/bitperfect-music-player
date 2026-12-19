package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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

    private fun get(url: String): JSONObject? {
        Lan.require(url)
        if (url.startsWith("https://api.deezer.com")) synchronized(gate) {
            val wait = lastCall + 110 - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            lastCall = System.currentTimeMillis()
        }
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000; readTimeout = 10000
            setRequestProperty("User-Agent", UA); setRequestProperty("Accept", "application/json")
        }
        try {
            if (c.responseCode != 200) return null
            return JSONObject(c.inputStream.bufferedReader().readText()).takeIf { it.optJSONObject("error") == null }
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** 比べるための形（小文字・文字と数字だけ）。 */
    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ------------------------------------------------ 知名度

    private class Pop(val rank: Int, val at: Long)
    private val pop = HashMap<String, Pop>()
    private var loaded = false
    private var dirty = false

    private fun file(ctx: Context) = java.io.File(ctx.filesDir, "popularity.json")

    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val o = JSONObject(file(ctx).readText())
            o.keys().forEach { k -> o.getJSONArray(k).let { pop[k] = Pop(it.getInt(0), it.getLong(1)) } }
        }
    }

    private fun save(ctx: Context) = synchronized(pop) {
        if (!dirty) return
        val o = JSONObject(); pop.forEach { (k, v) -> o.put(k, JSONArray().put(v.rank).put(v.at)) }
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
                .filter { t -> pop[ShuffleOrder.songKey(t)]?.let { p -> now - p.at > (if (p.rank >= 0) 30 else 7) * DAY } ?: true }
        }
        val deadline = now + budgetMs
        var n = 0
        for (t in todo) {
            if (System.currentTimeMillis() > deadline) break
            val r = try { searchRank(t) } catch (_: Exception) { break } // 通信できない：やめる（次の機会に）
            synchronized(pop) { pop[ShuffleOrder.songKey(t)] = Pop(r, System.currentTimeMillis()); dirty = true }
            n++
        }
        save(ctx)
        return n
    }

    /** Deezer で曲を探して rank を返す（見つからなければ −1）。 */
    private fun searchRank(t: Track): Int {
        val artist = ShuffleOrder.mainArtist(t.displayArtist)
        val title = t.displayTitle.replace(Regex("\\s*[(\\[（【].*?[)\\]）】]"), "").trim().ifEmpty { t.displayTitle }
        val o = get("https://api.deezer.com/search?q=" + enc("artist:\"$artist\" track:\"$title\"") + "&limit=5")
            ?: get("https://api.deezer.com/search?q=" + enc("$artist $title") + "&limit=5") ?: return -1
        val a = o.optJSONArray("data") ?: return -1
        val na = norm(artist); val nt = norm(title)
        var best = -1; var bestScore = 0
        for (i in 0 until a.length()) {
            val d = a.getJSONObject(i)
            val da = norm(d.optJSONObject("artist")?.optString("name").orEmpty()); val dt = norm(d.optString("title"))
            val sa = if (da.isNotEmpty() && na.isNotEmpty() && (da.contains(na) || na.contains(da))) 2 else 0
            val st = if (dt == nt) 2 else if (dt.isNotEmpty() && nt.isNotEmpty() && (dt.contains(nt) || nt.contains(dt))) 1 else 0
            val s = sa + st
            if (sa > 0 && st > 0 && s > bestScore) { bestScore = s; best = d.optInt("rank", -1) }
        }
        return best
    }

    // ------------------------------------------------ 似ているアーティスト（版184）

    private val related = HashMap<String, Pair<List<String>, Long>>()
    private var relLoaded = false
    private fun relFile(ctx: Context) = java.io.File(ctx.filesDir, "related_artists.json")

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
                artistId(a)?.let { id -> get("https://api.deezer.com/artist/$id/related?limit=20")?.optJSONArray("data")
                    ?.let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).optString("name") }.filter { it.isNotBlank() } } } ?: emptyList()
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

    private fun previewTrack(d: JSONObject, artistName: String? = null): Track? {
        val id = d.optLong("id").takeIf { it > 0 } ?: return null
        val title = d.optString("title").ifEmpty { return null }
        val album = d.optJSONObject("album")
        return Track(
            uri = Uri.parse("https://api.deezer.com/track/$id"), fileName = "preview.mp3", title = title,
            artist = d.optJSONObject("artist")?.optString("name")?.ifEmpty { null } ?: artistName,
            album = album?.optString("title")?.ifEmpty { null }, durationMs = 30_000,
            artUrl = album?.optString("cover_medium")?.ifEmpty { null },
        )
    }

    private val artistIds = HashMap<String, Long?>()

    private fun artistId(name: String): Long? {
        val n = norm(name)
        synchronized(artistIds) { if (artistIds.containsKey(n)) return artistIds[n] }
        val a = get("https://api.deezer.com/search/artist?q=" + enc(name) + "&limit=3")?.optJSONArray("data")
        var id: Long? = null
        if (a != null) {
            val list = (0 until a.length()).map { a.getJSONObject(it) }
            id = list.firstOrNull { norm(it.optString("name")) == n }?.optLong("id")
                ?: list.firstOrNull()?.takeIf { norm(it.optString("name")).let { x -> x.isNotEmpty() && (x.contains(n) || n.contains(x)) } }?.optLong("id")
        }
        synchronized(artistIds) { artistIds[n] = id }
        return id
    }

    /**
     * 持っていない曲のおすすめ。よく聴くアーティスト（重み付き）から、
     *  ① 似ているアーティストの人気曲（主役）と ② よく聴くアーティストの持っていない人気曲 を選ぶ。
     * 知名度はふだん聴く曲の知名度に近いほど高い点（ヒット曲ばかり聴く人にはヒット曲、そうでない人には隠れた名曲）。
     */
    fun discover(ctx: Context, all: List<Track>): SmartLists.Result {
        val local = all.filter { !it.isRemote && !it.live && !it.podcast }
        val byUri = local.associateBy { it.uri.toString() }
        val now = System.currentTimeMillis()
        val w = HashMap<String, Double>() // 主なアーティスト → 重み
        val shown = HashMap<String, String>()
        fun add(u: String, x: Double) { val t = byUri[u] ?: return; val a = ShuffleOrder.artistKey(t.displayArtist); if (a.isEmpty()) return
            w[a] = (w[a] ?: 0.0) + x; shown.getOrPut(a) { ShuffleOrder.mainArtist(t.displayArtist) } }
        for ((u, at) in PlayHistory.recent(ctx)) add(u, Math.exp(-(now - at) / (21.0 * DAY) * ln(2.0)))
        for ((u, c) in PlayHistory.counts(ctx)) add(u, 0.3 * ln(1.0 + c))
        for ((u, sk) in PlayHistory.skips(ctx)) byUri[u]?.let { t -> ShuffleOrder.artistKey(t.displayArtist).let { a -> w[a]?.let { w[a] = it - 0.2 * sk.first } } }
        val fav = w.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(12)
        if (fav.isEmpty()) return SmartLists.Result(emptyList(), tr("Play some songs first. Recommendations follow the songs you listen to (30 seconds or more)."))
        val owned = local.mapTo(HashSet()) { ShuffleOrder.songKey(it) }
        val ownedArtists = local.mapTo(HashSet()) { ShuffleOrder.artistKey(it.displayArtist) }
        val wMax = fav.first().value

        // ふだん聴く曲の知名度（覚えている曲だけ）
        val heard = PlayHistory.counts(ctx).keys.mapNotNull { byUri[it] }
        val fams = heard.mapNotNull { fame(ctx, it) }
        val famMean = if (fams.size >= 5) fams.average() else 0.75
        val famSd = if (fams.size >= 5) Math.sqrt(fams.sumOf { (it - famMean) * (it - famMean) } / fams.size).coerceAtLeast(0.06) else 0.15
        PlaylistLog.line("favourite artists: " + fav.joinToString { "${shown[it.key]} %.2f".format(it.value) })
        PlaylistLog.line("fame of songs you play: %.2f ±%.2f (known for %d)".format(famMean, famSd, fams.size))

        class C(val t: Track, val s: Double, val why: String)
        val cands = ArrayList<C>()
        val relScore = HashMap<Long, Double>(); val relName = HashMap<Long, String>(); val relFrom = HashMap<Long, String>()
        val deadline = now + 40_000
        var reached = false
        for ((a, wa) in fav) {
            if (System.currentTimeMillis() > deadline) break
            val id = runCatching { artistId(shown[a] ?: a) }.getOrNull() ?: continue
            reached = true
            // ② よく聴くアーティストの持っていない人気曲
            runCatching { get("https://api.deezer.com/artist/$id/top?limit=15") }.getOrNull()?.optJSONArray("data")?.let { arr ->
                for (i in 0 until arr.length()) { val d = arr.getJSONObject(i); val t = previewTrack(d, shown[a]) ?: continue
                    val f = fameOf(d.optInt("rank")); val z = (f - famMean) / famSd
                    cands += C(t, 0.55 * (wa / wMax) + 0.30 * Math.exp(-0.5 * z * z) - 0.01 * i, I18n.f("{0}: a song you don’t have", shown[a] ?: "")) }
            }
            // ① 似ているアーティスト（よく聴くアーティストほど、また似ている順位が上ほど高い点）
            runCatching { get("https://api.deezer.com/artist/$id/related?limit=10") }.getOrNull()?.optJSONArray("data")?.let { arr ->
                for (i in 0 until arr.length()) { val d = arr.getJSONObject(i); val rid = d.optLong("id"); if (rid <= 0) continue
                    val add = (wa / wMax) / (1.0 + 0.3 * i)
                    if (add > (relScore[rid] ?: 0.0) * 0.5) relFrom.putIfAbsent(rid, shown[a] ?: "")
                    relScore[rid] = (relScore[rid] ?: 0.0) + add; relName[rid] = d.optString("name") }
            }
        }
        if (!reached) return SmartLists.Result(emptyList(), tr("Couldn’t reach the music service. Check the connection and try again."))
        val favIds = fav.mapNotNull { synchronized(artistIds) { artistIds[norm(shown[it.key] ?: it.key)] } }.toSet()
        val rel = relScore.entries.filter { it.key !in favIds }.sortedByDescending { it.value }.take(20)
        val rMax = rel.firstOrNull()?.value ?: 1.0
        for ((rid, rs) in rel) {
            if (System.currentTimeMillis() > deadline) break
            val name = relName[rid] ?: continue
            val known = ShuffleOrder.artistKey(name) in ownedArtists
            runCatching { get("https://api.deezer.com/artist/$rid/top?limit=6") }.getOrNull()?.optJSONArray("data")?.let { arr ->
                for (i in 0 until arr.length()) { val d = arr.getJSONObject(i); val t = previewTrack(d, name) ?: continue
                    val f = fameOf(d.optInt("rank")); val z = (f - famMean) / famSd
                    val why = if (known) I18n.f("{0}: a song you don’t have", name) else I18n.f("Similar to {0}", relFrom[rid] ?: "")
                    cands += C(t, 0.60 * (rs / rMax) + 0.30 * Math.exp(-0.5 * z * z) + (if (known) 0.0 else 0.05) - 0.015 * i, why) }
            }
        }
        // 持っている曲・同じ曲の重なりを外し、アーティストごとに 3 曲まで、全部で 60 曲
        val out = ArrayList<Track>(); val reasons = HashMap<String, String>(); val seen = HashSet<String>(); val perA = HashMap<String, Int>()
        for (c in cands.sortedByDescending { it.s }) {
            if (out.size >= 60) break
            val k = ShuffleOrder.songKey(c.t); if (k in owned || !seen.add(k)) continue
            val a = ShuffleOrder.artistKey(c.t.displayArtist); if ((perA[a] ?: 0) >= 3) continue
            perA[a] = (perA[a] ?: 0) + 1; out += c.t; reasons[c.t.uri.toString()] = c.why
            PlaylistLog.line("  %.3f  %s / %s  %s".format(c.s, c.t.displayTitle, c.t.displayArtist, c.why))
        }
        val sp = ShuffleOrder.spread(out.shuffled(java.util.Random(now / DAY)))
        return SmartLists.Result(sp, tr("Songs that aren’t in your library, picked from the artists you play and artists similar to them. Each plays a 30-second preview.") + "\n" +
            tr("Popularity is matched to the songs you usually play.") + "\n" + tr("Song data and previews: Deezer (and the iTunes Store when Deezer has no preview)."), reasons = reasons)
    }
}
