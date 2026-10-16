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

    private fun Track.toJson() = JSONObject().put("u", uri.toString()).put("f", fileName).put("t", title).put("a", artist).put("aa", albumArtist)
        .put("al", album).put("ai", albumId).put("n", trackNo).put("d", durationMs).put("art", artUrl).put("p", podcast).put("l", live)

    private fun track(o: JSONObject) = Track(
        uri = Uri.parse(o.getString("u")), fileName = o.optString("f"), title = o.optString("t").ifEmpty { null }, artist = o.optString("a").ifEmpty { null },
        albumArtist = o.optString("aa").ifEmpty { null }, album = o.optString("al").ifEmpty { null }, albumId = o.optLong("ai"), trackNo = o.optInt("n"),
        durationMs = o.optLong("d"), artUrl = o.optString("art").ifEmpty { null }, podcast = o.optBoolean("p"), live = o.optBoolean("l"),
    )

    /** 今のキュー・曲・位置を覚える（キューは前後 300 曲まで）。 */
    fun saveLast(ctx: Context, queue: List<Track>, index: Int, positionMs: Long) {
        if (index !in queue.indices) return
        val from = maxOf(0, index - 300); val to = minOf(queue.size, index + 300)
        val arr = JSONArray().apply { queue.subList(from, to).forEach { put(it.toJson()) } }
        prefs(ctx).edit().putString("last", JSONObject().put("q", arr).put("i", index - from).put("pos", positionMs).toString()).apply()
    }

    /** 前回のキュー・曲の番号・位置。無ければ null。端末から消えた曲は除く。 */
    fun loadLast(ctx: Context): Triple<List<Track>, Int, Long>? = runCatching {
        val o = JSONObject(prefs(ctx).getString("last", null) ?: return null)
        val arr = o.getJSONArray("q")
        val all = (0 until arr.length()).map { track(arr.getJSONObject(it)) }
        val cur = all.getOrNull(o.getInt("i")) ?: return null
        val cr = ctx.contentResolver
        fun exists(t: Track) = t.isRemote || runCatching { cr.openFileDescriptor(t.uri, "r")?.close(); true }.getOrDefault(false)
        if (!exists(cur)) return null
        val q = all.filter { it === cur || it.isRemote || it.uri.scheme == "content" }
        Triple(q, q.indexOf(cur), if (cur.live) 0L else o.optLong("pos"))
    }.getOrNull()

    // ------------------------------------------------ 再生回数

    fun count(ctx: Context, uri: Uri) {
        val p = prefs(ctx)
        val o = runCatching { JSONObject(p.getString("counts", "{}")!!) }.getOrDefault(JSONObject())
        o.put(uri.toString(), o.optInt(uri.toString()) + 1)
        p.edit().putString("counts", o.toString()).apply()
    }

    fun counts(ctx: Context): Map<String, Int> = runCatching {
        val o = JSONObject(prefs(ctx).getString("counts", "{}")!!)
        o.keys().asSequence().associateWith { o.getInt(it) }
    }.getOrDefault(emptyMap())
}
