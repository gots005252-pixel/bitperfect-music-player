package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * 再生の記録（端末内だけ）。
 *  - 前回の再生：最後に聴いていたキューと曲・位置（起動時に続きから再生するため）
 *  - 再生回数：曲ごとの回数（「再生回数ランキング」用。30 秒以上聴いたら 1 回）
 */
object PlayHistory {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("history", Context.MODE_PRIVATE)

    // ------------------------------------------------ 前回の再生

    internal fun Track.toJson() = JSONObject().put("u", uri.toString()).put("f", fileName).put("t", title).put("a", artist).put("aa", albumArtist)
        .put("al", album).put("ai", albumId).put("n", trackNo).put("d", durationMs).put("art", artUrl).put("p", podcast).put("l", live)

    internal fun track(o: JSONObject) = Track(
        uri = Uri.parse(o.getString("u")), fileName = o.optString("f"), title = o.optString("t").ifEmpty { null }, artist = o.optString("a").ifEmpty { null },
        albumArtist = o.optString("aa").ifEmpty { null }, album = o.optString("al").ifEmpty { null }, albumId = o.optLong("ai"), trackNo = o.optInt("n"),
        durationMs = o.optLong("d"), artUrl = o.optString("art").ifEmpty { null }, podcast = o.optBoolean("p"), live = o.optBoolean("l"),
    ).also { t ->
        // 前回のラジオ・ポッドキャスト：お気に入りでない局や http の配信元も、アプリの再起動後に続けて流せるように（版195）
        val u = t.uri.toString()
        if (t.live) Radio.register(u) else if (t.podcast && u.startsWith("http://")) Lan.allowPublicHttp(u)
    }

    // 位置は 5 秒ごとに書くので、小さい別ファイルに分ける。大きいキュー（最大 600 曲）は変わったときだけ書く（版193）
    private fun now(ctx: Context) = ctx.applicationContext.getSharedPreferences("history_now", Context.MODE_PRIVATE)
    private var savedQueue: List<Track>? = null
    private var savedFrom = -1
    private var savedTo = -1

    /** 今のキュー・曲・位置を覚える（キューは前後 300 曲まで）。 */
    fun saveLast(ctx: Context, queue: List<Track>, index: Int, positionMs: Long, shuffle: Boolean = false) {
        if (index !in queue.indices) return
        val from = maxOf(0, index - 300); val to = minOf(queue.size, index + 300)
        if (queue !== savedQueue || index !in savedFrom until savedTo || savedTo < queue.size && savedTo - index < 100 || savedFrom > 0 && index - savedFrom < 100) {
            val arr = JSONArray().apply { queue.subList(from, to).forEach { put(it.toJson()) } }
            prefs(ctx).edit().putString("last", JSONObject().put("q", arr).put("i", index - from).put("pos", positionMs).put("sh", shuffle).toString()).apply()
            savedQueue = queue; savedFrom = from; savedTo = to
        }
        now(ctx).edit().putInt("i", index - savedFrom).putString("u", queue[index].uri.toString()).putLong("pos", positionMs).putBoolean("sh", shuffle).apply()
    }

    /** 前回はランダム再生だったか。 */
    fun lastShuffle(ctx: Context): Boolean = now(ctx).let { n -> if (n.contains("sh")) n.getBoolean("sh", false) else
        runCatching { JSONObject(prefs(ctx).getString("last", null) ?: return false).optBoolean("sh") }.getOrDefault(false) }

    /** 前回のキュー・曲の番号・位置。無ければ null。端末から消えた曲は除く。 */
    fun loadLast(ctx: Context): Triple<List<Track>, Int, Long>? = runCatching {
        val o = JSONObject(prefs(ctx).getString("last", null) ?: return null)
        val arr = o.getJSONArray("q")
        val all = (0 until arr.length()).map { track(arr.getJSONObject(it)) }
        // 曲の番号と位置は小さいファイルの方が新しい（曲が一致するときだけ使う）
        val n = now(ctx); val ni = n.getInt("i", -1)
        val fresh = all.getOrNull(ni)?.uri?.toString().let { it != null && it == n.getString("u", null) }
        val cur = all.getOrNull(if (fresh) ni else o.getInt("i")) ?: return null
        val cr = ctx.contentResolver
        fun exists(t: Track) = t.isRemote || runCatching { cr.openFileDescriptor(t.uri, "r")?.close(); true }.getOrDefault(false)
        if (!exists(cur)) return null
        val q = all.filter { it === cur || it.isRemote || it.uri.scheme == "content" || it.uri.scheme == "file" /* 番組の語り（版196） */ }
        Triple(q, q.indexOfFirst { it === cur }, if (cur.live) 0L else if (fresh) n.getLong("pos", 0) else o.optLong("pos"))
    }.getOrNull()

    // ------------------------------------------------ 再生回数

    fun count(ctx: Context, uri: Uri) {
        val p = prefs(ctx)
        val o = runCatching { JSONObject(p.getString("counts", "{}")!!) }.getOrDefault(JSONObject())
        o.put(uri.toString(), o.optInt(uri.toString()) + 1)
        // 最近の再生（新しい順に 500 件まで。おすすめの「最近の傾向」用）
        val r = runCatching { JSONArray(p.getString("recent", "[]")!!) }.getOrDefault(JSONArray())
        val nr = JSONArray().put(JSONArray().put(uri.toString()).put(System.currentTimeMillis()))
        for (i in 0 until minOf(r.length(), 499)) nr.put(r.get(i))
        p.edit().putString("counts", o.toString()).putString("recent", nr.toString()).putLong("total", p.getLong("total", 0) + 1).apply()
    }

    /** 最近の再生（新しい順、uri と時刻）。 */
    fun recent(ctx: Context): List<Pair<String, Long>> = runCatching {
        val r = JSONArray(prefs(ctx).getString("recent", "[]")!!)
        (0 until r.length()).map { r.getJSONArray(it).let { a -> a.getString(0) to a.getLong(1) } }
    }.getOrDefault(emptyList())

    /**
     * 30 秒未満で次の曲へ移った（スキップ）。uri → [回数, 最後の時刻]。
     * quick = 5 秒未満（曲を探して次々に送ったとき。版182〜は別に数え、おすすめでは軽く扱う）。
     */
    fun skip(ctx: Context, uri: Uri, quick: Boolean = false) {
        val p = prefs(ctx); val key = if (quick) "qskips" else "skips"
        val o = runCatching { JSONObject(p.getString(key, "{}")!!) }.getOrDefault(JSONObject())
        val n = o.optJSONArray(uri.toString())?.optInt(0) ?: 0
        o.put(uri.toString(), JSONArray().put(n + 1).put(System.currentTimeMillis()))
        p.edit().putString(key, o.toString()).apply()
    }

    fun skips(ctx: Context): Map<String, Pair<Int, Long>> = read(ctx, "skips")
    fun quickSkips(ctx: Context): Map<String, Pair<Int, Long>> = read(ctx, "qskips")

    private fun read(ctx: Context, key: String): Map<String, Pair<Int, Long>> = runCatching {
        val o = JSONObject(prefs(ctx).getString(key, "{}")!!)
        o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { it.getInt(0) to it.getLong(1) } }
    }.getOrDefault(emptyMap())

    /** 書き出したファイルの記録を足し合わせる（回数は多い方、最近の再生は両方を新しい順に。版191）。 */
    fun merge(ctx: Context, counts: List<Pair<String, Int>>, recent: List<Pair<String, Long>>, skips: List<Pair<String, Pair<Int, Long>>>, qskips: List<Pair<String, Pair<Int, Long>>>, total: Long) {
        val c = HashMap(counts(ctx)); counts.forEach { (u, n) -> c[u] = maxOf(c[u] ?: 0, n) }
        fun sk(now: Map<String, Pair<Int, Long>>, add: List<Pair<String, Pair<Int, Long>>>) = JSONObject().apply {
            val m = HashMap(now); add.forEach { (u, v) -> val o = m[u]; m[u] = maxOf(o?.first ?: 0, v.first) to maxOf(o?.second ?: 0L, v.second) }
            m.forEach { (u, v) -> put(u, JSONArray().put(v.first).put(v.second)) } }
        val r = (recent(ctx) + recent).distinct().sortedByDescending { it.second }.take(500)
        prefs(ctx).edit().putString("counts", JSONObject().apply { c.forEach { (u, n) -> put(u, n) } }.toString())
            .putString("recent", JSONArray().apply { r.forEach { (u, at) -> put(JSONArray().put(u).put(at)) } }.toString())
            .putString("skips", sk(skips(ctx), skips).toString()).putString("qskips", sk(quickSkips(ctx), qskips).toString())
            .putLong("total", maxOf(total(ctx), total)).apply()
    }

    /** これまでの再生回数の合計（おすすめを作り直す目安）。 */
    fun total(ctx: Context): Long = prefs(ctx).getLong("total", 0)

    fun counts(ctx: Context): Map<String, Int> = runCatching {
        val o = JSONObject(prefs(ctx).getString("counts", "{}")!!)
        o.keys().asSequence().associateWith { o.getInt(it) }
    }.getOrDefault(emptyMap())
}
