package jp.tokan.bitperfect

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 「あなたへのおすすめ」（版 168〜、版 169 でグループ分けに変更）。聴いた曲の傾向に近い曲を、端末内で決まった手順で選ぶ（生成 AI は使わない）。
 * 全体の平均に近い曲だけだと同じ傾向ばかりになるので、まず聴いた曲を傾向ごとのグループに分け（k-means、最大 5 つ）、
 * グループごとに統計を取り、聴いた量に応じた数を各グループから選んで交互に並べる。
 * 見る傾向：再生時間（対数）・タイプ（邦楽／洋楽／アジア）・年代・長調か短調か・テンポ（グループ分けに使う）、アーティスト（選ぶときに使う）。
 * 長調・短調とテンポは MusicProfile で解析する（メモリ上だけ）。最近 2 日に聴いた曲は外し、まだ聴いていない曲を少し優先する。
 */
object Recommend {
    private const val SEEDS_CLUSTER = 60     // グループ分けに使う「よく聴いた曲」の数
    private const val SEEDS_AUDIO = 24       // そのうち調・テンポを解析する数
    private const val PER_CLUSTER_AUDIO = 14 // グループごとに調・テンポを解析する候補の数
    private const val SIZE = 30
    private const val MAX_K = 5

    private class Seed(val t: Track, val w: Double, val area: String, val ld: Double, val prof: MusicProfile.Profile?)

    private class Taste(
        val share: Double,
        val durMean: Double, val durSd: Double,          // 長さ（ln 秒）
        val artist: Map<String, Double>,                 // アーティスト → 割合
        val area: Map<String, Double>,                   // JP / ASIA / WEST → 割合
        val yearMean: Double, val yearSd: Double, val yearKnown: Boolean,
        val minor: Double?,                              // 短調の割合（解析できた曲から）
        val bpmMean: Double?, val bpmSd: Double,
    ) {
        fun label(): String {
            val a = area.maxByOrNull { it.value }?.key
            return listOfNotNull(
                a?.let { when (it) { "JP" -> tr("Japanese"); "ASIA" -> tr("Asian"); else -> tr("Western") } },
                fmtSec(exp(durMean)),
                minor?.let { if (it >= 0.5) tr("minor key") else tr("major key") },
                bpmMean?.let { I18n.f("about {0} BPM", it.toInt()) },
            ).joinToString(" ")
        }
    }

    private class Cand(val t: Track, val s: Double, val why: List<String>)

    fun build(ctx: Context, all: List<Track>): SmartLists.Result {
        val local = all.filter { !it.isRemote && !it.live && !it.podcast && it.durationMs > 0 }
        val byUri = local.associateBy { it.uri.toString() }
        val counts = PlayHistory.counts(ctx)
        val plays = PlayHistory.recent(ctx) // 新しい順 (uri, 時刻)
        val now = System.currentTimeMillis()

        // 1. 聴いた曲の重み：最近の再生（半減期 14 日）＋ 回数（対数で頭打ち）
        val w = HashMap<String, Double>()
        for ((u, at) in plays) if (u in byUri) w[u] = (w[u] ?: 0.0) + exp(-(now - at) / (14 * 86_400_000.0) * ln(2.0))
        for ((u, c) in counts) if (u in byUri) w[u] = (w[u] ?: 0.0) + 0.3 * ln(1.0 + c)
        if (w.isEmpty()) return SmartLists.Result(emptyList(), tr("Play some songs first. Recommendations follow the songs you listen to (30 seconds or more)."))
        PlaylistLog.line("seeds: ${w.size} songs (recent plays ${plays.size}, counted ${counts.size})")

        // 2. 調・テンポを解析（重みの大きい順）してから、グループ分け
        val top = w.entries.sortedByDescending { it.value }.take(SEEDS_CLUSTER)
        val prof = analyse(ctx, top.take(SEEDS_AUDIO).mapNotNull { byUri[it.key] })
        val seeds = top.map { (u, x) -> val t = byUri[u]!!; Seed(t, x, SmartLists.area(t), ln(t.durationMs / 1000.0), prof[u]) }
        val g = tasteOf(seeds, 1.0, null)
        val clusters = cluster(seeds, g).map { tasteOf(it, it.sumOf { s -> s.w } / seeds.sumOf { s -> s.w }, g) }.sortedByDescending { it.share }
        clusters.forEachIndexed { i, c -> PlaylistLog.line("group ${i + 1} (${pct(c.share)}): ${c.label()}; artists ${c.artist.entries.sortedByDescending { it.value }.take(3).joinToString { "${it.key} ${pct(it.value)}" }}") }

        // 3. 候補：最近 2 日に聴いた曲は外す。グループごとにタグの点数で並べ、上位だけ調・テンポも解析する
        val recentlyHeard = plays.filter { now - it.second < 2 * 86_400_000L }.map { it.first }.toSet()
        val cands = local.filter { it.uri.toString() !in recentlyHeard }
        if (cands.isEmpty()) return SmartLists.Result(emptyList(), tr("You have played every song recently. Try again later."))
        val metaTop = clusters.map { c -> cands.map { t -> val (s, why) = metaScore(t, c, counts[t.uri.toString()] ?: 0); Cand(t, s, why) }.sortedByDescending { it.s } }
        val cprof = analyse(ctx, metaTop.flatMap { l -> l.take(PER_CLUSTER_AUDIO).map { it.t } })
        PlaylistLog.line("audio: analysed ${prof.size}/${top.take(SEEDS_AUDIO).size} seeds, ${cprof.size} candidates")

        // 4. グループごとに、調・テンポを足して並べ直す
        val lists = clusters.mapIndexed { i, c ->
            metaTop[i].mapIndexed { j, m ->
                val p = if (j < PER_CLUSTER_AUDIO) cprof[m.t.uri.toString()] else null
                var s = m.s; val why = m.why.toMutableList()
                if (p != null && c.minor != null) {
                    val fit = if (p.minor) c.minor else 1 - c.minor
                    s += 0.15 * fit; if (fit >= 0.6) why += if (p.minor) tr("minor key") else tr("major key")
                }
                if (p != null && c.bpmMean != null && p.bpm > 0) {
                    val z = (p.bpm - c.bpmMean) / c.bpmSd; val fit = exp(-0.5 * z * z)
                    s += 0.15 * fit; if (fit > 0.6) why += I18n.f("about {0} BPM", p.bpm)
                }
                Cand(m.t, s, why)
            }.sortedByDescending { it.s }.take(60)
        }

        // 5. 聴いた量に応じた数（少ないグループにも最低 2 曲）を、グループを順にまわって選ぶ。同じアーティストは全体で 3 曲・グループ内で 2 曲まで
        val quota = quotas(clusters.map { it.share })
        PlaylistLog.line("quota: " + quota.joinToString())
        val out = ArrayList<Track>(); val reasons = HashMap<String, String>(); val chosen = HashSet<String>()
        val perA = HashMap<String, Int>(); val perCA = HashMap<String, Int>()
        fun pick(ci: Int, c: Cand, cap2: Boolean): Boolean {
            val u = c.t.uri.toString(); val a = ArtistRegion.key(c.t.displayArtist)
            if (u in chosen || (perA[a] ?: 0) >= 3 || (cap2 && (perCA["$ci/$a"] ?: 0) >= 2)) return false
            chosen += u; perA[a] = (perA[a] ?: 0) + 1; perCA["$ci/$a"] = (perCA["$ci/$a"] ?: 0) + 1; out += c.t
            reasons[u] = (listOf(I18n.f("Group {0}", ci + 1)) + c.why).take(4).joinToString(" · ")
            PlaylistLog.line("  %.3f  g%d  %s / %s  %s".format(c.s, ci + 1, c.t.displayTitle, c.t.displayArtist, c.why.joinToString(", ")))
            return true
        }
        val left = quota.toIntArray(); val pos = IntArray(clusters.size)
        var progress = true
        while (progress && out.size < SIZE) {
            progress = false
            for (ci in clusters.indices) {
                if (left[ci] <= 0 || out.size >= SIZE) continue
                while (pos[ci] < lists[ci].size) { if (pick(ci, lists[ci][pos[ci]++], true)) { left[ci]--; progress = true; break } }
                if (pos[ci] >= lists[ci].size) left[ci] = 0
            }
        }
        // 足りない分は、全グループの残りから点数順に
        if (out.size < SIZE) lists.withIndex().flatMap { (ci, l) -> l.map { ci to it } }.sortedByDescending { it.second.s }.forEach { (ci, c) -> if (out.size < SIZE) pick(ci, c, false) }

        val note = I18n.f("Your listening falls into {0} groups; songs are picked from each", clusters.size) + "\n" +
            clusters.mapIndexed { i, c -> I18n.f("Group {0}", i + 1) + " " + pct(c.share) + ": " + c.label() }.joinToString("\n") + "\n" +
            tr("Songs played in the last 2 days are left out. Changes daily.")
        return SmartLists.Result(out, note, reasons = reasons)
    }

    /** 聴いた曲の傾向でグループ分け（重み付き k-means。決まった手順なので同じ入力なら同じ結果）。 */
    private fun cluster(seeds: List<Seed>, g: Taste): List<List<Seed>> {
        val n = seeds.size
        val k = Math.round(sqrt(n / 3.0)).toInt().coerceIn(1, MAX_K)
        if (k == 1) return listOf(seeds)
        val f = seeds.map { s ->
            val minor = s.prof?.let { if (it.minor) 1.0 else 0.0 } ?: (g.minor ?: 0.5)
            val bz = s.prof?.takeIf { it.bpm > 0 && g.bpmMean != null }?.let { ((it.bpm - g.bpmMean!!) / g.bpmSd).coerceIn(-3.0, 3.0) } ?: 0.0
            doubleArrayOf(
                ((s.ld - g.durMean) / g.durSd).coerceIn(-3.0, 3.0),
                if (s.area == "JP") 1.2 else 0.0, if (s.area == "ASIA") 1.2 else 0.0, if (s.area == "WEST") 1.2 else 0.0,
                if (g.yearKnown && s.t.year > 0) ((s.t.year - g.yearMean) / g.yearSd).coerceIn(-3.0, 3.0) else 0.0,
                0.8 * (minor - 0.5) * 2, 0.8 * bz,
            )
        }
        fun d2(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) }
        // 初期の中心：一番重い曲、次からは「今の中心から遠い × 重い」曲
        val cent = ArrayList<DoubleArray>(); cent += f[seeds.indices.maxByOrNull { seeds[it].w }!!].copyOf()
        while (cent.size < k) cent += f[seeds.indices.maxByOrNull { i -> seeds[i].w * cent.minOf { d2(f[i], it) } }!!].copyOf()
        var asg = IntArray(n)
        repeat(20) {
            asg = IntArray(n) { i -> cent.indices.minByOrNull { d2(f[i], cent[it]) }!! }
            for (c in cent.indices) {
                val m = seeds.indices.filter { asg[it] == c }; val tw = m.sumOf { seeds[it].w }
                if (tw > 0) for (d in cent[c].indices) cent[c][d] = m.sumOf { seeds[it].w * f[it][d] } / tw
            }
        }
        val tot = seeds.sumOf { it.w }
        val groups = cent.indices.map { c -> seeds.filterIndexed { i, _ -> asg[i] == c } }.filter { it.sumOf { s -> s.w } >= 0.06 * tot }
        return groups.ifEmpty { listOf(seeds) }
    }

    /** グループの割合（少ないグループが消えないよう 0.7 乗でならす）から、各グループの曲数を決める。最低 2 曲。 */
    private fun quotas(shares: List<Double>): List<Int> {
        val q = shares.map { Math.pow(it, 0.7) }.let { l -> val s = l.sum(); l.map { it / s * SIZE } }
        val base = q.map { max(2, it.toInt()) }.toIntArray()
        while (base.sum() > SIZE) { val i = base.indices.filter { base[it] > 2 }.maxByOrNull { base[it] - q[it] } ?: break; base[i]-- }
        while (base.sum() < SIZE) { val i = base.indices.maxByOrNull { q[it] - base[it] }!!; base[i]++ }
        return base.toList()
    }

    private fun tasteOf(seeds: List<Seed>, share: Double, g: Taste?): Taste {
        val tot = seeds.sumOf { it.w }
        val dm = seeds.sumOf { it.w * it.ld } / tot
        val dsd = sqrt(seeds.sumOf { it.w * (it.ld - dm) * (it.ld - dm) } / tot).coerceAtLeast(0.15)
        val art = HashMap<String, Double>(); val area = HashMap<String, Double>()
        var ym = 0.0; var yw = 0.0
        for (s in seeds) {
            art.merge(ArtistRegion.key(s.t.displayArtist), s.w / tot) { a, b -> a + b }
            area.merge(s.area, s.w / tot) { a, b -> a + b }
            if (s.t.year > 0) { ym += s.w * s.t.year; yw += s.w }
        }
        val yMean = if (yw > 0) ym / yw else 0.0
        val ySd = if (yw > 0) sqrt(seeds.filter { it.t.year > 0 }.sumOf { it.w * (it.t.year - yMean) * (it.t.year - yMean) } / yw).coerceAtLeast(4.0) else 10.0
        val an = seeds.filter { it.prof != null }; val aw = an.sumOf { it.w }
        val minor = if (aw > 0) an.sumOf { if (it.prof!!.minor) it.w else 0.0 } / aw else g?.minor
        val bp = an.mapNotNull { s -> s.prof?.takeIf { it.bpm > 0 }?.let { s.w to it.bpm.toDouble() } }; val bw = bp.sumOf { it.first }
        val bMean = if (bw > 0) bp.sumOf { it.first * it.second } / bw else g?.bpmMean
        val bSd = if (bw > 0 && bp.size >= 2) sqrt(bp.sumOf { it.first * (it.second - bMean!!) * (it.second - bMean) } / bw).coerceAtLeast(10.0) else (g?.bpmSd ?: 20.0)
        return Taste(share, dm, dsd, art, area, yMean, ySd, yw > tot * 0.3, minor, bMean, bSd)
    }

    /** タグだけの点数（0〜1 程度）と理由。 */
    private fun metaScore(t: Track, taste: Taste, plays: Int): Pair<Double, List<String>> {
        val why = ArrayList<String>()
        val z = (ln(t.durationMs / 1000.0) - taste.durMean) / taste.durSd
        val dur = exp(-0.5 * z * z)
        if (dur > 0.7) why += tr("similar length")
        val maxA = taste.artist.values.maxOrNull() ?: 1.0
        val a = ((taste.artist[ArtistRegion.key(t.displayArtist)] ?: t.albumArtist?.let { taste.artist[ArtistRegion.key(it)] } ?: 0.0) / maxA)
        if (a > 0) why.add(0, tr("artist you play"))
        val area = taste.area[SmartLists.area(t)] ?: 0.0
        val yr = if (taste.yearKnown && t.year > 0) { val zy = (t.year - taste.yearMean) / taste.yearSd; exp(-0.5 * zy * zy) } else 0.5
        if (taste.yearKnown && t.year > 0 && yr > 0.7) why += I18n.f("{0}s", t.year / 10 * 10)
        val fresh = if (plays == 0) 1.0 else 1.0 / (1 + plays)
        return (0.22 * dur + 0.25 * sqrt(a) + 0.18 * area + 0.10 * yr + 0.10 * fresh + 0.02 * pseudo(t)) to why
    }

    /** 同点を日替わりでばらす小さな値（0〜1）。 */
    private fun pseudo(t: Track): Double {
        val c = java.util.Calendar.getInstance()
        val h = (t.uri.toString().hashCode() * 31 + c.get(java.util.Calendar.DAY_OF_YEAR) * 7919 + c.get(java.util.Calendar.YEAR)) * -0x61c88647
        return (h ushr 8) / (1 shl 24).toDouble()
    }

    /** 調・テンポを並行で解析（全体で 60 秒まで）。 */
    private fun analyse(ctx: Context, ts: List<Track>): Map<String, MusicProfile.Profile> {
        val pool = Executors.newFixedThreadPool(4)
        val fs = ts.distinctBy { it.uri }.map { t -> t to pool.submit<MusicProfile.Profile?> { runCatching { MusicProfile.of(ctx, t) }.getOrNull() } }
        pool.shutdown()
        val deadline = System.currentTimeMillis() + 60_000
        val out = HashMap<String, MusicProfile.Profile>()
        for ((t, f) in fs) runCatching { f.get(max(1L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) }.getOrNull()?.let { out[t.uri.toString()] = it }
        pool.shutdownNow()
        return out
    }

    private fun pct(x: Double) = "${(x * 100).toInt()}%"
    private fun fmtSec(s: Double): String { val n = s.toInt(); return "%d:%02d".format(n / 60, abs(n % 60)) }
}
