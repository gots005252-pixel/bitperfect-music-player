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
 * 「あなたへのおすすめ」（版 168〜）。よく・最近聴いた曲の傾向に近い曲を、端末内で決まった手順で選ぶ（生成 AI は使わない）。
 * 見る傾向：
 *  - 再生時間（長さ）：聴いた曲の長さの分布（対数）に近いほど高い
 *  - アーティスト：よく聴くアーティストの曲、同じアルバムアーティストの曲
 *  - タイプ：邦楽・洋楽・アジア（ジャンルのタグには頼らず、SmartLists の判定を使う）と年代
 *  - 長調・短調とテンポ：MusicProfile で聴いた曲と候補の上位を解析して比べる（結果はメモリ上だけ。端末に保存しない）
 * 最近 2 日に聴いた曲は外し、まだ聴いていない曲を少し優先する。同じアーティストは最大 3 曲まで。
 */
object Recommend {
    private const val SEEDS_AUDIO = 10   // 調・テンポを解析する「聴いた曲」の数
    private const val CAND_AUDIO = 40    // 調・テンポを解析する候補の数
    private const val SIZE = 30

    private class Taste(
        val n: Int,
        val durMean: Double, val durSd: Double,          // 長さ（ln 秒）
        val artist: Map<String, Double>,                 // アーティスト → 割合
        val area: Map<String, Double>,                   // JP / ASIA / WEST → 割合
        val yearMean: Double, val yearSd: Double, val yearKnown: Boolean,
    )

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

        val taste = tasteOf(w, byUri)
        PlaylistLog.line("taste: length ${fmtSec(exp(taste.durMean))} ±${"%.2f".format(taste.durSd)}, area ${taste.area.entries.joinToString { "${it.key} ${pct(it.value)}" }}" +
            (if (taste.yearKnown) ", year ${taste.yearMean.toInt()} ±${taste.yearSd.toInt()}" else "") +
            ", top artists ${taste.artist.entries.sortedByDescending { it.value }.take(5).joinToString { "${it.key} ${pct(it.value)}" }}")

        // 2. 候補：最近 2 日に聴いた曲は外す
        val recentlyHeard = plays.filter { now - it.second < 2 * 86_400_000L }.map { it.first }.toSet()
        val cands = local.filter { it.uri.toString() !in recentlyHeard }
        if (cands.isEmpty()) return SmartLists.Result(emptyList(), tr("You have played every song recently. Try again later."))

        // 3. タグだけで点数をつける
        val meta = cands.map { t -> t to metaScore(t, taste, counts[t.uri.toString()] ?: 0) }.sortedByDescending { it.second.first }

        // 4. 上位だけ調とテンポを解析して比べる（1 曲 1 秒ほど。4 本並行）
        val seeds = w.entries.sortedByDescending { it.value }.take(SEEDS_AUDIO).mapNotNull { byUri[it.key] }
        val top = meta.take(CAND_AUDIO).map { it.first }
        val prof = analyse(ctx, seeds + top)
        val seedProf = seeds.mapNotNull { prof[it.uri.toString()] }
        val minorShare = if (seedProf.isEmpty()) null else seedProf.count { it.minor }.toDouble() / seedProf.size
        val bpms = seedProf.map { it.bpm.toDouble() }.filter { it > 0 }
        val bpmMean = bpms.takeIf { it.isNotEmpty() }?.average()
        val bpmSd = bpms.takeIf { it.size >= 2 }?.let { b -> sqrt(b.sumOf { (it - bpmMean!!) * (it - bpmMean) } / b.size) }?.coerceAtLeast(10.0) ?: 20.0
        PlaylistLog.line("audio: analysed ${prof.size}/${seeds.size + top.size}" + (minorShare?.let { ", minor ${pct(it)}" } ?: "") + (bpmMean?.let { ", ~${it.toInt()} BPM ±${bpmSd.toInt()}" } ?: ""))

        // 5. 解析できた上位は調・テンポも足して並べ直す。続きはタグの点数のまま
        val scored = meta.mapIndexed { i, (t, ms) ->
            var s = ms.first; val why = ms.second.toMutableList()
            val p = if (i < CAND_AUDIO) prof[t.uri.toString()] else null
            if (p != null && minorShare != null) {
                val modeFit = if (p.minor) minorShare else 1 - minorShare
                s += 0.15 * modeFit
                if (modeFit >= 0.6) why += if (p.minor) tr("minor key") else tr("major key")
            }
            if (p != null && bpmMean != null && p.bpm > 0) {
                val z = (p.bpm - bpmMean) / bpmSd
                val fit = exp(-0.5 * z * z)
                s += 0.15 * fit
                if (fit > 0.6) why += I18n.f("about {0} BPM", p.bpm)
            }
            Triple(t, s, why)
        }.sortedByDescending { it.second }

        // 6. 同じアーティストは 3 曲まで
        val per = HashMap<String, Int>(); val out = ArrayList<Track>(); val reasons = HashMap<String, String>()
        for ((t, s, why) in scored) {
            val a = ArtistRegion.key(t.displayArtist)
            if ((per[a] ?: 0) >= 3) continue
            per[a] = (per[a] ?: 0) + 1
            out += t
            if (why.isNotEmpty()) reasons[t.uri.toString()] = why.take(3).joinToString(" · ")
            PlaylistLog.line("  %.3f  %s / %s  %s".format(s, t.displayTitle, t.displayArtist, why.joinToString(", ")))
            if (out.size >= SIZE) break
        }

        val note = buildList {
            add(I18n.f("Based on {0} songs you played", w.size))
            add(I18n.f("mostly around {0}", fmtSec(exp(taste.durMean))))
            taste.area.maxByOrNull { it.value }?.let { (k, v) -> add(when (k) { "JP" -> tr("Japanese"); "ASIA" -> tr("Asian"); else -> tr("Western") } + " " + pct(v)) }
            minorShare?.let { add(if (it >= 0.5) tr("minor key") + " " + pct(it) else tr("major key") + " " + pct(1 - it)) }
            bpmMean?.let { add(I18n.f("about {0} BPM", it.toInt())) }
        }.joinToString(" · ") + "\n" + tr("Songs played in the last 2 days are left out. Changes daily.")
        return SmartLists.Result(out, note, reasons = reasons)
    }

    private fun tasteOf(w: Map<String, Double>, byUri: Map<String, Track>): Taste {
        val tot = w.values.sum()
        var dm = 0.0; for ((u, x) in w) dm += x * ln(byUri[u]!!.durationMs / 1000.0)
        dm /= tot
        var dv = 0.0; for ((u, x) in w) { val d = ln(byUri[u]!!.durationMs / 1000.0) - dm; dv += x * d * d }
        val dsd = sqrt(dv / tot).coerceAtLeast(0.15)
        val art = HashMap<String, Double>(); val area = HashMap<String, Double>()
        var ym = 0.0; var yw = 0.0
        for ((u, x) in w) {
            val t = byUri[u]!!
            art.merge(ArtistRegion.key(t.displayArtist), x / tot) { a, b -> a + b }
            area.merge(SmartLists.area(t), x / tot) { a, b -> a + b }
            if (t.year > 0) { ym += x * t.year; yw += x }
        }
        val yMean = if (yw > 0) ym / yw else 0.0
        var yv = 0.0; if (yw > 0) for ((u, x) in w) { val y = byUri[u]!!.year; if (y > 0) yv += x * (y - yMean) * (y - yMean) }
        return Taste(w.size, dm, dsd, art, area, yMean, if (yw > 0) sqrt(yv / yw).coerceAtLeast(4.0) else 10.0, yw > tot * 0.3)
    }

    /** タグだけの点数（0〜1 程度）と理由。 */
    private fun metaScore(t: Track, taste: Taste, plays: Int): Pair<Double, List<String>> {
        val why = ArrayList<String>()
        // 長さ
        val z = (ln(t.durationMs / 1000.0) - taste.durMean) / taste.durSd
        val dur = exp(-0.5 * z * z)
        if (dur > 0.7) why += tr("similar length")
        // アーティスト（一番よく聴くアーティストで 1）
        val maxA = taste.artist.values.maxOrNull() ?: 1.0
        val a = ((taste.artist[ArtistRegion.key(t.displayArtist)] ?: t.albumArtist?.let { taste.artist[ArtistRegion.key(it)] } ?: 0.0) / maxA)
        if (a > 0) why.add(0, tr("artist you play"))
        // タイプ（邦楽・洋楽・アジア）
        val area = taste.area[SmartLists.area(t)] ?: 0.0
        // 年代
        val yr = if (taste.yearKnown && t.year > 0) { val zy = (t.year - taste.yearMean) / taste.yearSd; exp(-0.5 * zy * zy) } else 0.5
        if (taste.yearKnown && t.year > 0 && yr > 0.7) why += I18n.f("{0}s", t.year / 10 * 10)
        // まだ聴いていない曲を少し優先、何度も聴いた曲は少し下げる
        val fresh = if (plays == 0) 1.0 else 1.0 / (1 + plays)
        val s = 0.22 * dur + 0.25 * sqrt(a) + 0.18 * area + 0.10 * yr + 0.10 * fresh + 0.02 * pseudo(t)
        return s to why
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
