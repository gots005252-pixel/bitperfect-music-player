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
 * 「あなたへのおすすめ」。聴いた曲の傾向に近い曲を、端末内で決まった手順で選ぶ（生成 AI は使わない）。
 *  版 169：聴いた曲を傾向ごとのグループ（k-means、最大 5 つ）に分け、各グループから聴いた量に応じて選ぶ。
 *  版 170：
 *   - 声（男声・女声・混声・インスト。Wikidata のアーティスト・メンバーの性別、分からなければ AI）を加えた
 *   - ライブラリ全体の割合と比べる（「聴いた曲での割合 ÷ ライブラリでの割合」）。ライブラリに多い傾向に流されない
 *   - 30 秒未満で飛ばした曲（スキップ）を減点。よく飛ばすアーティストも減点
 *   - 聴いた曲 60 曲はすべて調・テンポを解析。グループ分けは各項目を標準化して効き方をそろえる
 *   - 調・テンポを解析しなかった候補は「中くらい」の点にする（解析した曲だけが得をしないように）
 * 調・テンポの解析結果はメモリ上だけ。最近 2 日に聴いた曲・最近 7 日に飛ばした曲は外す。
 */
object Recommend {
    private const val SEEDS = 60             // グループ分けに使う「よく聴いた曲」の数（すべて調・テンポを解析）
    private const val PER_CLUSTER_AUDIO = 16 // グループごとに調・テンポを解析する候補の数
    private const val SIZE = 30
    private const val MAX_K = 5
    private const val DAY = 86_400_000L

    private class Seed(val t: Track, val w: Double, val area: String, val voice: String, val ld: Double, val prof: MusicProfile.Profile?)

    private class Taste(
        val share: Double,
        val durMean: Double, val durSd: Double,          // 長さ（ln 秒）
        val artist: Map<String, Double>,                 // アーティスト → 割合
        val area: Map<String, Double>,                   // JP / ASIA / WEST → 割合
        val voice: Map<String, Double>,                  // M / F / X / I → 割合（分かった曲の中で）
        val yearMean: Double, val yearSd: Double, val yearKnown: Boolean,
        val minor: Double?,                              // 短調の割合
        val bpmMean: Double?, val bpmSd: Double,
    ) {
        fun label(): String = listOfNotNull(
            area.maxByOrNull { it.value }?.key?.let { areaName(it) },
            voice.maxByOrNull { it.value }?.takeIf { it.value >= 0.5 }?.key?.let { voiceName(it) },
            fmtSec(exp(durMean)),
            minor?.let { if (it >= 0.5) tr("minor key") else tr("major key") },
            bpmMean?.let { I18n.f("about {0} BPM", it.toInt()) },
        ).joinToString(" ")
    }

    private class Cand(val t: Track, val s: Double, val why: List<String>)

    private fun areaName(a: String) = when (a) { "JP" -> tr("Japanese"); "ASIA" -> tr("Asian"); else -> tr("Western") }
    private fun voiceName(v: String) = when (v) { "M" -> tr("male vocals"); "F" -> tr("female vocals"); "X" -> tr("mixed vocals"); else -> tr("instrumental") }

    private fun voiceOf(ctx: Context, t: Track): String =
        ArtistRegion.voice(ctx, t.displayArtist)?.takeIf { it.isNotEmpty() } ?: t.albumArtist?.let { ArtistRegion.voice(ctx, it) }?.takeIf { it.isNotEmpty() } ?: ""

    fun build(ctx: Context, all: List<Track>): SmartLists.Result {
        val local = all.filter { !it.isRemote && !it.live && !it.podcast && it.durationMs > 0 }
        val byUri = local.associateBy { it.uri.toString() }
        val counts = PlayHistory.counts(ctx)
        val plays = PlayHistory.recent(ctx) // 新しい順 (uri, 時刻)
        val skips = PlayHistory.skips(ctx)
        val now = System.currentTimeMillis()

        // 1. 聴いた曲の重み：最近の再生（半減期 14 日）＋ 回数（対数で頭打ち）。よく飛ばす曲は軽く
        val w = HashMap<String, Double>()
        for ((u, at) in plays) if (u in byUri) w[u] = (w[u] ?: 0.0) + exp(-(now - at) / (14.0 * DAY) * ln(2.0))
        for ((u, c) in counts) if (u in byUri) w[u] = (w[u] ?: 0.0) + 0.3 * ln(1.0 + c)
        for ((u, sk) in skips) w[u]?.let { w[u] = it / (1 + 0.5 * sk.first) }
        if (w.isEmpty()) return SmartLists.Result(emptyList(), tr("Play some songs first. Recommendations follow the songs you listen to (30 seconds or more)."))
        progress.value = tr("Collecting what you play…")
        PlaylistLog.line("seeds: ${w.size} songs (recent plays ${plays.size}, counted ${counts.size}, skipped ${skips.size})")

        // 2. ライブラリ全体の割合（比べる基準）
        val areaOf = HashMap<String, String>(); val voiceOfT = HashMap<String, String>()
        for (t in local) { areaOf[t.uri.toString()] = SmartLists.area(t); voiceOfT[t.uri.toString()] = voiceOf(ctx, t) }
        val baseArea = local.groupingBy { areaOf[it.uri.toString()]!! }.eachCount().mapValues { it.value.toDouble() / local.size }
        val known = local.filter { voiceOfT[it.uri.toString()]!!.isNotEmpty() }
        val baseVoice = known.groupingBy { voiceOfT[it.uri.toString()]!! }.eachCount().mapValues { it.value.toDouble() / max(1, known.size) }
        PlaylistLog.line("library: area ${baseArea.fmt()}; voice ${baseVoice.fmt()} (known for ${pct(known.size.toDouble() / local.size)})")

        // 3. よく聴いた 60 曲をすべて解析してから、グループ分け
        val top = w.entries.sortedByDescending { it.value }.take(SEEDS)
        val prof = analyse(ctx, top.mapNotNull { byUri[it.key] }, 20_000, "songs you play")
        val seeds = top.map { (u, x) -> val t = byUri[u]!!; Seed(t, x, areaOf[u]!!, voiceOfT[u]!!, ln(t.durationMs / 1000.0), prof[u]) }
        val g = tasteOf(seeds, 1.0, null)
        val totW = seeds.sumOf { it.w }
        val clusters = cluster(seeds).map { tasteOf(it, it.sumOf { s -> s.w } / totW, g) }.sortedByDescending { it.share }
        PlaylistLog.line("listened: area ${g.area.fmt()}; voice ${g.voice.fmt()}; analysed ${prof.size}/${seeds.size}")
        clusters.forEachIndexed { i, c -> PlaylistLog.line("group ${i + 1} (${pct(c.share)}): ${c.label()}; voice ${c.voice.fmt()}; artists ${c.artist.entries.sortedByDescending { it.value }.take(3).joinToString { "${it.key} ${pct(it.value)}" }}") }

        // 4. 候補：最近 2 日に聴いた曲・7 日以内に飛ばした曲は外す
        val recentlyHeard = plays.filter { now - it.second < 2 * DAY }.map { it.first }.toSet()
        val cands = local.filter { val u = it.uri.toString(); u !in recentlyHeard && (skips[u]?.second ?: 0L) < now - 7 * DAY }
        if (cands.isEmpty()) return SmartLists.Result(emptyList(), tr("You have played every song recently. Try again later."))
        // よく飛ばすアーティスト（飛ばした回数 3 回以上で、聴いた回数より多い割合ほど減点）
        val aPlays = HashMap<String, Int>(); val aSkips = HashMap<String, Int>()
        for ((u, c) in counts) byUri[u]?.let { aPlays.merge(ArtistRegion.key(it.displayArtist), c) { a, b -> a + b } }
        for ((u, sk) in skips) byUri[u]?.let { aSkips.merge(ArtistRegion.key(it.displayArtist), sk.first) { a, b -> a + b } }
        fun skipPenalty(t: Track): Double {
            val own = skips[t.uri.toString()]?.first ?: 0
            val a = ArtistRegion.key(t.displayArtist); val sk = aSkips[a] ?: 0
            val ar = if (sk >= 3) sk.toDouble() / (sk + (aPlays[a] ?: 0)) else 0.0
            return 0.08 * minOf(own, 3) + 0.15 * ar
        }

        val metaTop = clusters.map { c -> cands.map { t -> val u = t.uri.toString()
            val (s, why) = metaScore(t, c, baseArea, baseVoice, areaOf[u]!!, voiceOfT[u]!!, counts[u] ?: 0)
            Cand(t, s - skipPenalty(t), why) }.sortedByDescending { it.s } }
        val cprof = analyse(ctx, metaTop.flatMap { l -> l.take(PER_CLUSTER_AUDIO).map { it.t } }, 15_000, "candidates")
        PlaylistLog.line("audio: ${cprof.size} candidates analysed")

        // 5. グループごとに調・テンポを足して並べ直す（解析していない曲は中くらいの点）
        val lists = clusters.mapIndexed { i, c ->
            metaTop[i].map { m ->
                val p = cprof[m.t.uri.toString()] ?: prof[m.t.uri.toString()]
                var s = m.s; val why = m.why.toMutableList()
                if (c.minor != null) {
                    val mo = minorOf(p)
                    val fit = if (mo == null) 0.5 else if (mo) c.minor else 1 - c.minor
                    s += 0.12 * fit; if (mo != null && fit >= 0.65) why += if (mo) tr("minor key") else tr("major key")
                }
                if (c.bpmMean != null) {
                    val fit = if (p == null || p.bpm <= 0) 0.5 else { val z = (p.bpm - c.bpmMean) / c.bpmSd; exp(-0.5 * z * z) }
                    s += 0.12 * fit; if (p != null && fit > 0.6) why += I18n.f("about {0} BPM", p.bpm)
                }
                Cand(m.t, s, why)
            }.sortedByDescending { it.s }.take(60)
        }

        // 6. 聴いた量に応じた数（最低 2 曲）を、グループを順にまわって選ぶ。同じアーティストは全体で 3 曲・グループ内で 2 曲まで
        val quota = quotas(clusters.map { it.share })
        PlaylistLog.line("quota: " + quota.joinToString())
        val out = ArrayList<Track>(); val reasons = HashMap<String, String>(); val chosen = HashSet<String>()
        val perA = HashMap<String, Int>(); val perCA = HashMap<String, Int>()
        fun pick(ci: Int, c: Cand, cap2: Boolean): Boolean {
            val u = c.t.uri.toString(); val a = ArtistRegion.key(c.t.displayArtist)
            if (u in chosen || (perA[a] ?: 0) >= 3 || (cap2 && (perCA["$ci/$a"] ?: 0) >= 2)) return false
            chosen += u; perA[a] = (perA[a] ?: 0) + 1; perCA["$ci/$a"] = (perCA["$ci/$a"] ?: 0) + 1; out += c.t
            reasons[u] = (listOf(I18n.f("Group {0}", ci + 1)) + c.why).take(4).joinToString(" · ")
            PlaylistLog.line("  %.3f  g%d  %s / %s [%s %s]  %s".format(c.s, ci + 1, c.t.displayTitle, c.t.displayArtist, areaOf[u], voiceOfT[u]!!.ifEmpty { "?" }, c.why.joinToString(", ")))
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
        if (out.size < SIZE) lists.withIndex().flatMap { (ci, l) -> l.map { ci to it } }.sortedByDescending { it.second.s }.forEach { (ci, c) -> if (out.size < SIZE) pick(ci, c, false) }

        progress.value = ""
        val vOut = out.mapNotNull { voiceOfT[it.uri.toString()]?.takeIf { v -> v.isNotEmpty() } }.groupingBy { it }.eachCount()
        PlaylistLog.line("picked voice: " + vOut.entries.joinToString { "${it.key} ${it.value}" })
        val note = I18n.f("Your listening falls into {0} groups; songs are picked from each", clusters.size) + "\n" +
            clusters.mapIndexed { i, c -> I18n.f("Group {0}", i + 1) + " " + pct(c.share) + ": " + c.label() }.joinToString("\n") + "\n" +
            tr("Compared with your whole library. Songs you skip (under 30 seconds) count against.") + "\n" +
            tr("Songs played in the last 2 days are left out. Changes daily.")
        return SmartLists.Result(out, note, reasons = reasons)
    }

    /** 聴いた曲の傾向でグループ分け（重み付き k-means）。各項目は標準化し、効き方の重みをそろえる。分からない値は平均（0）。 */
    private fun cluster(seeds: List<Seed>): List<List<Seed>> {
        val n = seeds.size
        val k = Math.round(sqrt(n / 3.0)).toInt().coerceIn(1, MAX_K)
        if (k == 1) return listOf(seeds)
        val nan = Double.NaN
        // 列：長さ・年・短調・テンポ・地域 3・声 4
        val raw = seeds.map { s -> doubleArrayOf(
            s.ld, if (s.t.year > 0) s.t.year.toDouble() else nan,
            minorOf(s.prof)?.let { if (it) 1.0 else 0.0 } ?: nan, s.prof?.bpm?.takeIf { it > 0 }?.toDouble() ?: nan,
            if (s.area == "JP") 1.0 else 0.0, if (s.area == "ASIA") 1.0 else 0.0, if (s.area == "WEST") 1.0 else 0.0,
            if (s.voice.isEmpty()) nan else if (s.voice == "M") 1.0 else 0.0, if (s.voice.isEmpty()) nan else if (s.voice == "F") 1.0 else 0.0,
            if (s.voice.isEmpty()) nan else if (s.voice == "X") 1.0 else 0.0, if (s.voice.isEmpty()) nan else if (s.voice == "I") 1.0 else 0.0,
        ) }
        val colW = doubleArrayOf(1.0, 0.8, 0.8, 0.8, 0.6, 0.6, 0.6, 0.6, 0.6, 0.6, 0.6)
        val dim = colW.size
        val f = Array(n) { DoubleArray(dim) }
        for (d in 0 until dim) {
            val idx = (0 until n).filter { !raw[it][d].isNaN() }; val tw = idx.sumOf { seeds[it].w }
            if (tw <= 0) continue
            val m = idx.sumOf { seeds[it].w * raw[it][d] } / tw
            val sd = sqrt(idx.sumOf { seeds[it].w * (raw[it][d] - m) * (raw[it][d] - m) } / tw)
            if (sd < 1e-6) continue // 全曲同じ値の列は分ける役に立たない
            for (i in 0 until n) f[i][d] = if (raw[i][d].isNaN()) 0.0 else colW[d] * ((raw[i][d] - m) / sd).coerceIn(-3.0, 3.0)
        }
        fun d2(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) }
        val cent = ArrayList<DoubleArray>(); cent += f[seeds.indices.maxByOrNull { seeds[it].w }!!].copyOf()
        while (cent.size < k) cent += f[seeds.indices.maxByOrNull { i -> seeds[i].w * cent.minOf { d2(f[i], it) } }!!].copyOf()
        var asg = IntArray(n)
        repeat(25) {
            asg = IntArray(n) { i -> cent.indices.minByOrNull { d2(f[i], cent[it]) }!! }
            for (c in cent.indices) {
                val m = seeds.indices.filter { asg[it] == c }; val tw = m.sumOf { seeds[it].w }
                if (tw > 0) for (d in 0 until dim) cent[c][d] = m.sumOf { seeds[it].w * f[it][d] } / tw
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
        val art = HashMap<String, Double>(); val area = HashMap<String, Double>(); val voice = HashMap<String, Double>()
        var ym = 0.0; var yw = 0.0
        val vw = seeds.filter { it.voice.isNotEmpty() }.sumOf { it.w }
        for (s in seeds) {
            art.merge(ArtistRegion.key(s.t.displayArtist), s.w / tot) { a, b -> a + b }
            area.merge(s.area, s.w / tot) { a, b -> a + b }
            if (s.voice.isNotEmpty()) voice.merge(s.voice, s.w / vw) { a, b -> a + b }
            if (s.t.year > 0) { ym += s.w * s.t.year; yw += s.w }
        }
        val yMean = if (yw > 0) ym / yw else 0.0
        val ySd = if (yw > 0) sqrt(seeds.filter { it.t.year > 0 }.sumOf { it.w * (it.t.year - yMean) * (it.t.year - yMean) } / yw).coerceAtLeast(4.0) else 10.0
        val an = seeds.filter { it.prof != null }
        val mk = seeds.filter { minorOf(it.prof) != null }; val mw = mk.sumOf { it.w }
        val minor = if (mw > tot * 0.2) mk.sumOf { if (minorOf(it.prof) == true) it.w else 0.0 } / mw else g?.minor
        val bp = an.mapNotNull { s -> s.prof?.takeIf { it.bpm > 0 }?.let { s.w to it.bpm.toDouble() } }; val bw = bp.sumOf { it.first }
        val bMean = if (bw > 0) bp.sumOf { it.first * it.second } / bw else g?.bpmMean
        val bSd = if (bw > 0 && bp.size >= 2) sqrt(bp.sumOf { it.first * (it.second - bMean!!) * (it.second - bMean) } / bw).coerceAtLeast(10.0) else (g?.bpmSd ?: 20.0)
        return Taste(share, dm, dsd, art, area, if (vw > tot * 0.2) voice else g?.voice ?: emptyMap(), yMean, ySd, yw > tot * 0.3, minor, bMean, bSd)
    }

    /**
     * 分類の項目の合い方（0〜1）：「聴いた曲での割合 ÷ ライブラリでの割合」を一番高い分類で 1 にそろえる。
     * ライブラリに多いだけの分類は低くなる。分からなければ null。
     */
    private fun lift(share: Map<String, Double>, base: Map<String, Double>, x: String): Double? {
        if (x.isEmpty() || share.isEmpty()) return null
        fun l(k: String) = ((share[k] ?: 0.0) + 0.02) / ((base[k] ?: 0.0) + 0.02)
        val mx = (share.keys + base.keys).maxOf { l(it) }
        return l(x) / mx
    }

    /** タグ・声・地域の点数と理由。 */
    private fun metaScore(t: Track, c: Taste, baseArea: Map<String, Double>, baseVoice: Map<String, Double>, area: String, voice: String, plays: Int): Pair<Double, List<String>> {
        val why = ArrayList<String>()
        val z = (ln(t.durationMs / 1000.0) - c.durMean) / c.durSd
        val dur = exp(-0.5 * z * z)
        if (dur > 0.7) why += tr("similar length")
        val maxA = c.artist.values.maxOrNull() ?: 1.0
        val a = ((c.artist[ArtistRegion.key(t.displayArtist)] ?: t.albumArtist?.let { c.artist[ArtistRegion.key(it)] } ?: 0.0) / maxA)
        if (a > 0) why.add(0, tr("artist you play"))
        val ar = lift(c.area, baseArea, area) ?: 0.5
        val vo = lift(c.voice, baseVoice, voice) ?: 0.5
        if (voice.isNotEmpty() && vo > 0.7) why += voiceName(voice)
        val yr = if (c.yearKnown && t.year > 0) { val zy = (t.year - c.yearMean) / c.yearSd; exp(-0.5 * zy * zy) } else 0.5
        if (c.yearKnown && t.year > 0 && yr > 0.7) why += I18n.f("{0}s", t.year / 10 * 10)
        val fresh = if (plays == 0) 1.0 else 1.0 / (1 + plays)
        return (0.18 * dur + 0.22 * sqrt(a) + 0.15 * ar + 0.18 * vo + 0.10 * yr + 0.04 * fresh + 0.02 * pseudo(t)) to why
    }

    private fun Map<String, Double>.fmt() = entries.sortedByDescending { it.value }.joinToString(" ") { "${it.key.ifEmpty { "?" }} ${pct(it.value)}" }

    /** 同点を日替わりでばらす小さな値（0〜1）。 */
    private fun pseudo(t: Track): Double {
        val c = java.util.Calendar.getInstance()
        val h = (t.uri.toString().hashCode() * 31 + c.get(java.util.Calendar.DAY_OF_YEAR) * 7919 + c.get(java.util.Calendar.YEAR)) * -0x61c88647
        return (h ushr 8) / (1 shl 24).toDouble()
    }

    /** 作成中の進み具合（画面に出す）。 */
    val progress = kotlinx.coroutines.flow.MutableStateFlow("")

    /**
     * 調・テンポを並行で解析（budgetMs で打ち切り。打ち切った曲は「分からない」扱い）。
     * 解析済み（メモリ上）の曲は待たずに使う。時計は端末が眠っている間も進むので、裏で止められても長く待たない。
     */
    private fun analyse(ctx: Context, ts: List<Track>, budgetMs: Long, label: String): Map<String, MusicProfile.Profile> {
        val out = HashMap<String, MusicProfile.Profile>()
        val todo = ArrayList<Track>()
        for (t in ts.distinctBy { it.uri }) { val c = MusicProfile.cached(t); if (c != null) out[t.uri.toString()] = c else todo += t }
        val total = out.size + todo.size
        progress.value = I18n.f("Analysing key and tempo ({0}) {1}/{2}", tr(label), out.size, total)
        if (todo.isEmpty()) return out
        val pool = Executors.newFixedThreadPool(4)
        val done = java.util.concurrent.atomic.AtomicInteger(out.size)
        val fs = todo.map { t -> t to pool.submit<MusicProfile.Profile?> {
            runCatching { MusicProfile.of(ctx, t) }.getOrNull().also { progress.value = I18n.f("Analysing key and tempo ({0}) {1}/{2}", tr(label), done.incrementAndGet(), total) } } }
        pool.shutdown()
        val deadline = System.currentTimeMillis() + budgetMs
        for ((t, f) in fs) runCatching { f.get(max(1L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) }.getOrNull()?.let { out[t.uri.toString()] = it }
        pool.shutdownNow() // まだ始まっていない曲は取りやめ
        return out
    }

    /** 短調か（長調・短調の区別があいまいな曲・自信の低い曲は null＝分からない）。 */
    private fun minorOf(p: MusicProfile.Profile?): Boolean? = p?.takeIf { it.relative == null && it.keyConfidence >= 0.3 }?.minor

    private fun pct(x: Double) = "${(x * 100).toInt()}%"
    private fun fmtSec(s: Double): String { val n = s.toInt(); return "%d:%02d".format(n / 60, abs(n % 60)) }
}
