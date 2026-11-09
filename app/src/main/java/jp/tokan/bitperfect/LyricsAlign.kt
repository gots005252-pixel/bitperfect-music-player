package jp.tokan.bitperfect

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 歌詞の時刻を、曲の中の歌声に合わせる（言葉を聞き取るのではなく、「歌い出し」を音から見つけて合わせる）。
 *
 * 1) 歌声らしさ：短時間フーリエ変換（約 46 ms）で、左右の中央にある成分（歌声はふつう中央）の 250 Hz〜3.5 kHz の量を出し、
 *    80 ms のメディアンで太鼓のような短い音を消す（歌声は伸びる音なので残る）。
 * 2) 歌い出しの強さ：直後 0.3 秒の平均が直前 0.3 秒の平均よりどれだけ上がったか（上がった分だけ）。
 * 3) 全体のずれ：歌詞の各行の時刻（×速さ 0.94〜1.06 ＋ずれ −20〜+20 秒）での歌い出しの強さの合計が最大になる組を探す。
 *    元の時刻より 4 割以上はっきり合い、ほかのずれより飛び抜けているとき（z > 4）だけ使う。迷うときは元の時刻のまま
 *    （元の歌詞が合っている曲を、似た節の繰り返しに引きずられてずらしてしまわないように）。
 * 4) 区間ごとのずれ：曲の途中からずれ方が変わる歌詞（別の版・登録した人の打ち込みのずれ）用。行ごとのずれ（±6 秒）を、
 *    ゆっくりしか変わらない道としてビタビで選ぶ（元より 15% 以上よく合うときだけ）。
 * 5) 行ごとの微調整：各行を ±0.4 秒の範囲で、寄せた先がはっきり（1.6 倍以上）歌い出しのときだけ寄せる。
 * 単語ごとの時刻は、その行と同じだけずらす。
 */
object LyricsAlign {
    class Result(val lines: List<LyricLine>, val offsetMs: Long, val scale: Double, val moved: Int, val confident: Boolean, val score: Double = 0.0)

    /** 曲を流し込んで歌声の特徴を作る。fs はサンプルレート。 */
    class Analyzer(private val fs: Int, private val ch: Int) {
        private val n = Integer.highestOneBit((fs * 0.03).toInt().coerceAtLeast(256)) * 2
        private val hop = n / 4
        val hopMs: Double get() = hop * 1000.0 / fs
        private val win = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }
        private val bufL = DoubleArray(n); private val bufR = DoubleArray(n)
        private var fill = 0
        private val reL = DoubleArray(n); private val imL = DoubleArray(n); private val reR = DoubleArray(n); private val imR = DoubleArray(n)
        private val lo = (250.0 * n / fs).toInt().coerceAtLeast(1); private val hi = (3500.0 * n / fs).toInt().coerceAtMost(n / 2 - 1)
        private val cosT = DoubleArray(n / 2) { cos(-2 * PI * it / n) }; private val sinT = DoubleArray(n / 2) { sin(-2 * PI * it / n) }
        private val rev = IntArray(n).also { r -> val bits = Integer.numberOfTrailingZeros(n); for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits) }
        val energy = ArrayList<Float>()

        fun feed(x: FloatArray, frames: Int) {
            var p = 0
            for (i in 0 until frames) {
                val l = x[p].toDouble(); val r = if (ch >= 2) x[p + 1].toDouble() else l
                bufL[fill] = l; bufR[fill] = r; fill++
                if (fill == n) { frame(); System.arraycopy(bufL, hop, bufL, 0, n - hop); System.arraycopy(bufR, hop, bufR, 0, n - hop); fill = n - hop }
                p += ch
            }
        }

        private fun fft(r: DoubleArray, i: DoubleArray) {
            for (k in 0 until n) { val j = rev[k]; if (j > k) { var t = r[k]; r[k] = r[j]; r[j] = t; t = i[k]; i[k] = i[j]; i[j] = t } }
            var len = 2
            while (len <= n) {
                val step = n / len; val h = len / 2; var s = 0
                while (s < n) {
                    for (k in 0 until h) {
                        val wr = cosT[k * step]; val wi = sinT[k * step]; val a = s + k; val b = a + h
                        val tr = r[b] * wr - i[b] * wi; val ti = r[b] * wi + i[b] * wr
                        r[b] = r[a] - tr; i[b] = i[a] - ti; r[a] += tr; i[a] += ti
                    }
                    s += len
                }
                len *= 2
            }
        }

        private fun frame() {
            for (k in 0 until n) { reL[k] = bufL[k] * win[k]; imL[k] = 0.0; reR[k] = bufR[k] * win[k]; imR[k] = 0.0 }
            fft(reL, imL); fft(reR, imR)
            var e = 0.0
            for (k in lo..hi) {
                val pl = reL[k] * reL[k] + imL[k] * imL[k]; val pr = reR[k] * reR[k] + imR[k] * imR[k]
                val x = reL[k] * reR[k] + imL[k] * imR[k]
                val psi = 2 * x / (pl + pr + 1e-20)
                val m = ((psi - 0.6) / 0.35).coerceIn(0.0, 1.0)
                val sr = reL[k] + reR[k]; val si = imL[k] + imR[k]
                e += m * (sr * sr + si * si) * 0.25
            }
            energy += log10(e + 1e-9).toFloat()
        }
    }

    /** 歌い出しの強さ（0〜1 に正規化）。 */
    fun onsets(energy: List<Float>, hopMs: Double): DoubleArray {
        val n = energy.size
        if (n < 10) return DoubleArray(n)
        // 80 ms のメディアン
        val med = DoubleArray(n)
        val half = maxOf(1, (40 / hopMs).toInt())
        val tmp = DoubleArray(2 * half + 1)
        for (i in 0 until n) {
            var c = 0
            for (j in i - half..i + half) tmp[c++] = energy[j.coerceIn(0, n - 1)].toDouble()
            tmp.sort(); med[i] = tmp[half]
        }
        val pre = DoubleArray(n + 1); for (i in 0 until n) pre[i + 1] = pre[i] + med[i]
        val w = maxOf(2, (300 / hopMs).toInt())
        val o = DoubleArray(n) { i ->
            val a0 = maxOf(0, i - w); val b1 = minOf(n, i + w)
            if (i - a0 < 1 || b1 - i < 1) 0.0 else ((pre[b1] - pre[i]) / (b1 - i) - (pre[i] - pre[a0]) / (i - a0)).coerceAtLeast(0.0)
        }
        // 正規化：上位 1% の値を 1 に
        val sorted = o.sortedArray(); val top = sorted[(n * 0.99).toInt().coerceAtMost(n - 1)].takeIf { it > 1e-9 } ?: return o
        for (i in 0 until n) o[i] = (o[i] / top).coerceAtMost(1.5)
        // ±120 ms の範囲の最大（時刻の小さなずれを許す）
        val r = maxOf(1, (120 / hopMs).toInt())
        return DoubleArray(n) { i -> var m = 0.0; for (j in maxOf(0, i - r)..minOf(n - 1, i + r)) if (o[j] > m) m = o[j]; m }
    }

    fun align(lines: List<LyricLine>, o: DoubleArray, hopMs: Double): Result? {
        val timed = lines.filter { it.timeMs >= 0 && it.text.isNotBlank() }
        if (timed.size < 4 || o.size < 100) return null
        fun at(ms: Double): Double { val i = (ms / hopMs).toInt(); return if (i in o.indices) o[i] else 0.0 }
        fun score(off: Double, sc: Double): Double { var s = 0.0; for (l in timed) s += at(l.timeMs * sc + off); return s / timed.size }
        // 全体のずれ
        var bestOff = 0.0; var bestSc = 1.0; var best = -1.0
        val all = ArrayList<Double>()
        var sc = 0.94
        while (sc <= 1.0601) {
            var off = -20_000.0
            while (off <= 20_000.0) { val s = score(off, sc); all += s; if (s > best) { best = s; bestOff = off; bestSc = sc }; off += hopMs * 2 }
            sc += 0.002
        }
        val base = score(0.0, 1.0)
        val mean = all.average(); val sd = sqrt(all.sumOf { (it - mean) * (it - mean) } / all.size).coerceAtLeast(1e-9)
        val confident = (best - mean) / sd > 4.0 && best > base * 1.4 + 0.05 && (abs(bestOff) >= 300 || abs(bestSc - 1.0) > 0.003)
        val off0 = if (confident) bestOff else 0.0; val sc0 = if (confident) bestSc else 1.0
        // 行ごとの微調整（ビタビ）：ずれ δ を ±600 ms、ずれ方の変化に罰、順番は守る
        val steps = (600 / hopMs).toInt()
        val ds = (-steps..steps).map { it * hopMs }
        val m = timed.size; val k = ds.size
        val cost = Array(m) { DoubleArray(k) }; val from = Array(m) { IntArray(k) }
        // 区間ごとのずれ（ビタビ）：曲の途中からずれ方が変わる歌詞（別の版・登録した人の打ち込みのずれ）用。
        // 行ごとのずれ d を ±6 秒から選ぶ。ずれは行から行へゆっくりしか変わらない（1 秒変わるごとに罰 0.6、1 行で 1.5 秒まで）、
        // 動かさないことにも少しだけ有利（1 秒あたり 0.03）。歌い出しの強さの合計が最大になる道を選び、
        // 元より 15% 以上よく合うときだけ使う
        val baseG = timed.map { it.timeMs * sc0 + off0 }
        val dStep = hopMs * 2
        val dn = (6000 / dStep).toInt(); val dk = 2 * dn + 1
        fun dv(j: Int) = (j - dn) * dStep
        val jump = (1500 / dStep).toInt()
        val vc = Array(m) { DoubleArray(dk) }; val vf = Array(m) { IntArray(dk) }
        for (j in 0 until dk) vc[0][j] = -at(baseG[0] + dv(j)) + abs(dv(j)) / 1000 * 0.03
        for (i in 1 until m) for (j in 0 until dk) {
            var bc = Double.MAX_VALUE; var bj = j
            for (q in maxOf(0, j - jump)..minOf(dk - 1, j + jump)) {
                if (baseG[i - 1] + dv(q) + 150 > baseG[i] + dv(j)) continue
                val c = vc[i - 1][q] + abs(dv(j) - dv(q)) / 1000 * 0.6
                if (c < bc) { bc = c; bj = q }
            }
            vc[i][j] = (if (bc == Double.MAX_VALUE) 1e6 else bc) - at(baseG[i] + dv(j)) + abs(dv(j)) / 1000 * 0.03
            vf[i][j] = bj
        }
        val dsel = IntArray(m)
        dsel[m - 1] = (0 until dk).minByOrNull { vc[m - 1][it] } ?: dn
        for (i in m - 1 downTo 1) dsel[i - 1] = vf[i][dsel[i]]
        val before = timed.indices.sumOf { at(baseG[it]) } / m
        val after = timed.indices.sumOf { at(baseG[it] + dv(dsel[it])) } / m
        val useLocal = after > before * 1.15 + 0.03
        val local = DoubleArray(m) { if (useLocal) dv(dsel[it]) else 0.0 }
        val localMoved = local.count { abs(it) >= 200 }
        val base0 = DoubleArray(m) { baseG[it] + local[it] }.toMutableList()
        for (i in 1 until m) if (base0[i] < base0[i - 1] + 150) base0[i] = base0[i - 1] + 150
        val lam = 0.12 / 100.0 // 100 ms 変わるごとに 0.12
        for (j in 0 until k) cost[0][j] = -at(base0[0] + ds[j]) + abs(ds[j]) * lam * 0.5
        for (i in 1 until m) for (j in 0 until k) {
            val t = base0[i] + ds[j]
            var bestC = Double.MAX_VALUE; var bj = 0
            for (q in 0 until k) {
                if (base0[i - 1] + ds[q] + 150 > t) continue
                val c = cost[i - 1][q] + abs(ds[j] - ds[q]) * lam
                if (c < bestC) { bestC = c; bj = q }
            }
            cost[i][j] = (if (bestC == Double.MAX_VALUE) 1e6 else bestC) - at(t) + abs(ds[j]) * lam * 0.5
            from[i][j] = bj
        }
        val pick = IntArray(m)
        pick[m - 1] = (0 until k).minByOrNull { cost[m - 1][it] } ?: steps
        for (i in m - 1 downTo 1) pick[i - 1] = from[i][pick[i]]
        // 寄せた先の方がはっきり歌い出しなら採用、そうでなければ全体のずれだけ
        var moved = 0
        val shift = HashMap<LyricLine, Double>()
        timed.forEachIndexed { i, l ->
            val d = ds[pick[i]]
            val keep = at(base0[i]); val got = at(base0[i] + d)
            shift[l] = if (got > keep * 1.6 + 0.1 && abs(d) <= 400) { if (abs(d) > hopMs) moved++; d } else 0.0
        }
        // 時刻の写し方：歌詞の行は base0 ＋ 寄せた分。空の行などは前後の行のずれを直線で補う
        val origT = timed.map { it.timeMs.toDouble() }
        val newT = timed.indices.map { base0[it] + (shift[timed[it]] ?: 0.0) }
        fun map(t: Long, l: LyricLine?): Long {
            val idx = l?.let { timed.indexOf(it) } ?: -1
            if (idx >= 0) return newT[idx].toLong().coerceAtLeast(0)
            val j = origT.indexOfFirst { it > t }
            val v = when {
                j <= 0 -> t * sc0 + off0 + (if (j == 0) newT[0] - (origT[0] * sc0 + off0) else newT.last() - (origT.last() * sc0 + off0))
                else -> { val a0 = origT[j - 1]; val a1 = origT[j]; val f = (t - a0) / (a1 - a0).coerceAtLeast(1.0); newT[j - 1] + f * (newT[j] - newT[j - 1]) }
            }
            return v.toLong().coerceAtLeast(0)
        }
        moved += localMoved
        val out = lines.map { l ->
            if (l.timeMs < 0) l else {
                val nt = map(l.timeMs, l.takeIf { timed.contains(it) })
                val dt = nt - l.timeMs
                l.copy(timeMs = nt, words = l.words.map { (wt, w) -> (wt + dt).coerceAtLeast(0) to w })
            }
        }.sortedBy { it.timeMs }
        // 合わせた後の一致の度合い（各行の頭での歌い出しの強さの平均）。歌詞の候補どうしを比べる用
        val fit = out.filter { it.timeMs >= 0 && it.text.isNotBlank() }.let { ls -> if (ls.isEmpty()) 0.0 else ls.sumOf { at(it.timeMs.toDouble()) } / ls.size }
        return Result(out, off0.toLong(), sc0, moved, confident || localMoved > 0, fit)
    }

    /** 合わせた行を LRC の文に戻す（タグに保存する用）。 */
    fun toLrc(lines: List<LyricLine>): String = lines.filter { it.timeMs >= 0 }.joinToString("\n") { l ->
        Lrc.format(l.timeMs) + if (l.words.isNotEmpty()) l.words.joinToString("") { (t, w) -> "<" + Lrc.format(t).trim('[', ']') + ">" + w } else l.text
    }
}
