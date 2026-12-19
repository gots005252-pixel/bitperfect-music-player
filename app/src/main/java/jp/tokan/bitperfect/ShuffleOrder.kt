package jp.tokan.bitperfect

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * ランダム再生の順番（版178）。
 *  - 一巡するまで、一度かけた曲はかけない：曲を始めた時刻を覚えておき、まだかけていない曲を先に、かけた曲は後ろへ回す。
 *  - 一覧（プール）ごとに「巡の始まり」を覚える。全部かけ終わったら新しい巡にする（最後のほうにかけた曲は新しい巡でも後ろへ）。
 *  - 同じ曲の別ファイル（アルバムとベスト盤など）は 1 曲として扱う。片方をかけたらもう片方もかけたことにする。
 *  - 同じアーティストが続かないように並べる。
 * 記録は端末内だけ（曲の鍵と時刻）。おすすめ（Recommend）も「最近かけた曲」の判定に使う。
 */
object ShuffleOrder {
    private const val MAX_POOLS = 40
    private val played = HashMap<String, Long>()       // 曲の鍵 → 最後に始めた時刻
    private val cycles = LinkedHashMap<String, Long>()  // プールの鍵 → 巡の始まり
    private var marks = 0L
    private var loaded = false

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "shuffle_order.json")

    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val o = JSONObject(file(ctx).readText())
            o.optJSONObject("p")?.let { p -> p.keys().forEach { played[it] = p.getLong(it) } }
            o.optJSONObject("c")?.let { c -> c.keys().forEach { cycles[it] = c.getLong(it) } }
            marks = o.optLong("n")
        }
    }

    private fun save(ctx: Context) {
        val o = JSONObject().put("n", marks)
            .put("p", JSONObject().apply { played.forEach { (k, v) -> put(k, v) } })
            .put("c", JSONObject().apply { cycles.forEach { (k, v) -> put(k, v) } })
        runCatching { file(ctx).writeText(o.toString()) }
    }

    // ------------------------------------------------ 曲・アーティストの鍵

    private val versionWords = Regex("(?i)remaster|リマスター|mono|stereo|single ?ver(sion)?|album ?ver(sion)?")
    private val bracket = Regex("[(\\[（【「]([^)\\]）】」]*)[)\\]）】」]")
    private val dashTail = Regex("\\s+[-–—]\\s+(.*)$")
    private val artistSplit = Regex("(?i)\\s+(feat\\.?|ft\\.?|featuring|with|vs\\.?)\\s+|\\s*[×,、/／&＆;]\\s*|\\s+and\\s+")

    /** 主なアーティスト（feat.・& などの後ろは外す）の鍵。 */
    /** 主なアーティスト名（feat.・& などの前）。表示・検索用。 */
    fun mainArtist(name: String): String = (name.split(artistSplit).firstOrNull { it.isNotBlank() } ?: name).trim()

    fun artistKey(name: String): String {
        val first = name.split(artistSplit).firstOrNull { it.isNotBlank() } ?: name
        return ArtistRegion.key(first).ifEmpty { ArtistRegion.key(name) }
    }

    /**
     * 曲の鍵（アーティスト＋曲名）。リマスター・モノラル等の違いは同じ曲とみなす。
     * 曲名・アーティストのタグが無い曲は、取り違えないようにファイルごとに別の曲とする。
     */
    fun songKey(t: Track): String {
        val title = t.title?.takeIf { it.isNotBlank() }
        val artist = (t.artist ?: t.albumArtist)?.takeIf { it.isNotBlank() }
        if (title == null || artist == null) return "u:" + t.uri
        var s = bracket.replace(title) { m -> if (versionWords.containsMatchIn(m.groupValues[1])) "" else m.value }
        dashTail.find(s)?.let { m -> if (versionWords.containsMatchIn(m.groupValues[1])) s = s.substring(0, m.range.first) }
        val n = s.lowercase().filter { it.isLetterOrDigit() }
        if (n.isEmpty()) return "u:" + t.uri
        return artistKey(artist) + "|" + n
    }

    // ------------------------------------------------ 記録

    /** 曲をかけ始めた（ラジオ・ポッドキャストは除く）。 */
    fun mark(ctx: Context, t: Track) {
        if (t.live || t.podcast) return
        synchronized(this) {
            load(ctx)
            played[songKey(t)] = System.currentTimeMillis()
            marks++
            save(ctx)
        }
    }

    /** 最後にかけ始めた時刻（無ければ 0）。 */
    fun lastPlayed(ctx: Context, t: Track): Long = synchronized(this) { load(ctx); played[songKey(t)] ?: 0L }

    /** 記録が増えるたびに変わる数（「全曲ランダム」を作り直す目安）。 */
    fun version(ctx: Context): Long = synchronized(this) { load(ctx); marks }

    // ------------------------------------------------ 並べ方

    /**
     * tracks をランダムに並べる。まだかけていない曲（この一覧の今の巡で）を先に、かけた曲は古い順に後ろへ。
     * 同じ曲の 2 つ目以降のファイルは外す。同じアーティストはなるべく続けない。
     */
    fun order(ctx: Context, tracks: List<Track>, rnd: java.util.Random = java.util.Random()): List<Track> {
        val uniq = tracks.distinctBy { it.uri }
        if (uniq.size < 2) return uniq
        val keys = uniq.associateWith { songKey(it) }
        val firstOf = LinkedHashMap<String, Track>()
        for (t in uniq) firstOf.putIfAbsent(keys.getValue(t), t)
        val songs = firstOf.values.toList()
        val pool = poolKey(firstOf.keys)
        val (fresh, heard) = synchronized(this) {
            load(ctx)
            fun at(t: Track) = played[keys.getValue(t)] ?: 0L
            var start = cycles[pool] ?: 0L
            var f = songs.filter { at(it) == 0L || at(it) < start }
            var h = songs.filter { at(it) != 0L && at(it) >= start }.sortedBy { at(it) }
            if (f.isEmpty()) {
                // 一巡した：新しい巡。最後のほうにかけた曲（全体の 1/3、最大 30 曲）は新しい巡でも後ろへ
                start = System.currentTimeMillis()
                val tail = minOf(30, h.size / 3)
                f = h.dropLast(tail); h = h.takeLast(tail)
            }
            cycles.remove(pool); cycles[pool] = start
            while (cycles.size > MAX_POOLS) cycles.remove(cycles.keys.first())
            save(ctx)
            f to h
        }
        return spread(fresh.shuffled(rnd)) + heard // 同じ曲の 2 つ目以降のファイルは入れない（1 巡に同じ曲が 2 回出ないように）
    }

    private fun poolKey(keys: Collection<String>): String {
        var h = 1125899906842597L
        for (k in keys.sorted()) h = 31 * h + k.hashCode()
        return keys.size.toString() + ":" + java.lang.Long.toHexString(h)
    }

    /** 同じアーティストが近く（3 曲以内）に並ばないように入れ替える。並びの偏りはなるべく変えない。 */
    fun spread(list: List<Track>): List<Track> {
        if (list.size < 3) return list
        val ak = list.associateWith { artistKey(it.displayArtist) }
        val gap = minOf(3, ak.values.toSet().size - 1)
        if (gap <= 0) return list
        val rest = list.toMutableList(); val out = ArrayList<Track>(list.size)
        while (rest.isNotEmpty()) {
            val near = out.takeLast(gap).map { ak[it] }.toSet()
            val i = rest.indexOfFirst { ak[it] !in near }.let { if (it < 0) 0 else it }
            out += rest.removeAt(i)
        }
        return out
    }
}
