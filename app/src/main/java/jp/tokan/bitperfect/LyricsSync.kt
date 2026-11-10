package jp.tokan.bitperfect

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * 歌詞の時刻を「曲の音から作る」合わせ方（版 142〜）。
 *
 * 考え方：歌詞の文字と時刻を分けて扱う。時刻は曲の歌声から作り、ネットの歌詞の時刻（あれば）は「この辺りのはず」という
 * 弱い手がかり（ヒント）にとどめる。時刻の無い歌詞（貼り付け・写真の文字認識など）もここで時刻付きになる。
 *
 * 各行の歌い出しの時刻を、次の点数の合計が一番小さくなるように、順番を守ったまま一度に決める（動的計画法）：
 *  - 歌い出しらしさ：その時刻で歌声（左右中央の 250 Hz〜3.5 kHz）が立ち上がっているほど得
 *  - 行の長さ：行の音の数（日本語はかな、英語は音節の見積もり）× その曲の歌う速さ より極端に短いと損
 *  - 歌のある区間：行が歌っているはずの間に歌声が無い、行の歌い終わりの後に歌声が続いている（歌詞の無い歌がある）と損
 *  - ヒント：隣り合う行の間隔は、ネットの歌詞の間隔から大きく変わらないほど得。ただし途中で一度だけ大きくずれる
 *    （別の版で前奏・間奏の長さが違う）ことは、上限つきの損で許す
 *  - 固定点：利用者が「いまこの行」と示した行は、その時刻から動かさない（2〜3 か所示せば全体が締まる）
 * 行ごとの信頼度：その行を 0.5 秒以上ずらしたときに点数がどれだけ悪くなるか（前後からの最良の道の和で求める）。
 * 小さければ「音からは決めきれない」ので、画面で薄く出す。
 */
object LyricsSync {
    /** 曲の特徴。onset は歌い出しの強さ（LyricsAlign.onsets）、voice は歌声のある度合い（0〜1）。どちらも hopMs ごと。 */
    class Features(val onset: DoubleArray, val voice: DoubleArray, val hopMs: Double, val durationMs: Long)

    /** 合わせた結果。times・conf は入力の行と同じ並び（空の行は -1 / 0）。cost は小さいほど良い。 */
    class Solution(val times: LongArray, val conf: FloatArray, val cost: Double, val rateMsPerUnit: Double)

    fun features(energy: List<Float>, hopMs: Double, durationMs: Long): Features {
        val n = energy.size
        val onset = LyricsAlign.onsets(energy, hopMs)
        if (n < 10) return Features(onset, DoubleArray(n), hopMs, durationMs)
        // 200 ms の移動平均 → 曲ごとの分布から「歌声あり」の境目を決める（静かな 20% と大きい 90% の間の 45%）
        val w = max(1, (100 / hopMs).toInt())
        val pre = DoubleArray(n + 1); for (i in 0 until n) pre[i + 1] = pre[i] + energy[i]
        val sm = DoubleArray(n) { i -> val a = max(0, i - w); val b = min(n, i + w + 1); (pre[b] - pre[a]) / (b - a) }
        val sorted = sm.sortedArray()
        val lo = sorted[(n * 0.2).toInt()]; val hi = sorted[(n * 0.9).toInt().coerceAtMost(n - 1)]
        val span = (hi - lo).coerceAtLeast(1e-3)
        val thr = lo + 0.45 * span; val soft = 0.12 * span
        val voice = DoubleArray(n) { 1.0 / (1.0 + exp(-(sm[it] - thr) / soft)) }
        return Features(onset, voice, hopMs, durationMs)
    }

    /** 行の「音の数」の見積もり：かな 1、小さいかな 0、漢字 1.8、英語は単語ごとの母音のまとまり、数字 1。 */
    fun units(text: String): Double {
        var u = 0.0
        val small = "ぁぃぅぇぉゃゅょゎァィゥェォャュョヮ"
        var latin = StringBuilder()
        fun flushLatin() {
            if (latin.isEmpty()) return
            val w = latin.toString().lowercase()
            var groups = 0; var inV = false
            for (ch in w) { val v = ch in "aeiouy"; if (v && !inV) groups++; inV = v }
            if (w.length > 2 && w.endsWith("e") && !w.endsWith("le") && groups > 1) groups--
            u += max(1, groups); latin = StringBuilder()
        }
        for (ch in text) {
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'' -> { latin.append(ch); continue }
                else -> flushLatin()
            }
            when {
                ch in small -> {}
                ch in 'ぁ'..'ゟ' || ch in 'ァ'..'ヿ' -> u += 1.0 // 「ー」「っ」も 1 拍
                ch in '一'..'鿿' || ch == '々' -> u += 1.8
                ch.isDigit() -> u += 1.0
                ch in 'ｦ'..'ﾝ' -> u += 1.0
            }
        }
        flushLatin()
        return max(1.0, u)
    }

    private const val INF = 1e18

    /**
     * lines の歌い出しの時刻を決める。hint = 元の時刻を手がかりに使うか（元が時刻付きのとき）。
     * anchors：行の番号（lines の中の位置）→ 固定する時刻（ミリ秒）。
     */
    fun solve(lines: List<LyricLine>, f: Features, hint: Boolean, extraAnchors: Map<Int, Long> = emptyMap()): Solution? {
        // 固定した行（利用者が示した行）はそのまま固定点にする
        val anchors = HashMap(extraAnchors)
        lines.forEachIndexed { i, l -> if (l.pinned && l.timeMs >= 0 && i !in anchors) anchors[i] = l.timeMs }
        val idx = lines.indices.filter { lines[it].text.isNotBlank() && !lines[it].text.startsWith('\u0000') }
        val m = idx.size
        if (m < 2 || f.onset.size < 100) return null
        val step = 4 // 4 hops（約 46 ms）ごとの格子で探し、最後に細かく詰める
        val cellMs = f.hopMs * step
        val cells = f.onset.size / step
        if (cells < 20) return null
        val onC = DoubleArray(cells) { c -> var b = 0.0; for (k in c * step until min(f.onset.size, c * step + step)) b = max(b, f.onset[k]); b }
        val vC = DoubleArray(cells) { c -> var s = 0.0; var n = 0; for (k in c * step until min(f.voice.size, c * step + step)) { s += f.voice[k]; n++ }; if (n == 0) 0.0 else s / n }
        val vPre = DoubleArray(cells + 1); for (c in 0 until cells) vPre[c + 1] = vPre[c] + vC[c]
        fun voicedSec(a: Int, b: Int): Double { val x = a.coerceIn(0, cells); val y = b.coerceIn(0, cells); return if (y <= x) 0.0 else (vPre[y] - vPre[x]) * cellMs / 1000 }
        fun mean(a: Int, b: Int): Double { val x = a.coerceIn(0, cells); val y = b.coerceIn(0, cells); return if (y <= x) 0.0 else (vPre[y] - vPre[x]) / (y - x) }

        val w = DoubleArray(m) { units(lines[idx[it]].text) }
        // 歌う速さ（1 音あたりの秒数）：歌声のある時間 ÷ 音の数の合計。極端な値は抑える
        val rate = (vPre[cells] * cellMs / 1000 / w.sum()).coerceIn(0.12, 0.6)
        val sung = DoubleArray(m) { w[it] * rate } // 秒
        val sungC = IntArray(m) { (sung[it] * 1000 / cellMs).toInt().coerceAtLeast(1) }
        val h = DoubleArray(m) { if (hint && lines[idx[it]].timeMs >= 0) lines[idx[it]].timeMs / cellMs else Double.NaN }
        val anc = IntArray(m) { -1 }
        anchors.forEach { (li, ms) -> val k = idx.indexOf(li); if (k >= 0) anc[k] = (ms / cellMs).toInt().coerceIn(0, cells - 1) }
        val rise = (400 / cellMs).toInt().coerceAtLeast(1)

        // 各行が置けるセルの範囲（ヒントや固定点があれば絞る）
        val loC = IntArray(m) { 0 }; val hiC = IntArray(m) { cells - 1 }
        val hintWin = (30_000 / cellMs).toInt()
        for (i in 0 until m) {
            if (!h[i].isNaN()) { loC[i] = max(0, h[i].toInt() - hintWin); hiC[i] = min(cells - 1, h[i].toInt() + hintWin) }
            if (anc[i] >= 0) { val tol = max(1, (120 / cellMs).toInt()); loC[i] = max(0, anc[i] - tol); hiC[i] = min(cells - 1, anc[i] + tol) }
        }

        fun node(i: Int, c: Int): Double {
            var s = -1.0 * onC[c] - 0.6 * (mean(c, c + rise) - mean(c - rise, c))
            if (!h[i].isNaN()) s += 0.05 * min(abs(c - h[i]) * cellMs / 1000, 30.0)
            return s
        }
        fun edge(i: Int, a: Int, b: Int): Double {
            val spanS = (b - a) * cellMs / 1000
            val r = spanS / sung[i]
            var s = 0.0
            if (r < 1.0) { val l = ln(r.coerceAtLeast(0.05)); s += 2.0 * l * l }
            // 歌っているはずの間に歌声が無い
            val singEnd = a + min(b - a, (sungC[i] * 0.8).toInt())
            s += 0.5 * ((singEnd - a) * cellMs / 1000 - voicedSec(a, singEnd))
            // 歌い終わりの後、次の行まで歌声が続いている（歌詞に無い歌、または行の置き違い）
            s += 0.5 * voicedSec(a + (sungC[i] * 1.3).toInt(), b)
            if (!h[i].isNaN() && !h[i + 1].isNaN()) {
                val dd = abs((b - h[i + 1]) - (a - h[i])) * cellMs / 1000
                s += min(3.0 * dd, 3.0) // 実曲での調整（版 143）：0.8/2.0 より正しい時刻を崩しにくい
            }
            return s
        }
        fun tail(i: Int, a: Int): Double { // 最後の行：曲の終わりまで
            val spanS = (cells - a) * cellMs / 1000
            val r = spanS / sung[i]
            var s = 0.0
            if (r < 1.0) { val l = ln(r.coerceAtLeast(0.05)); s += 2.0 * l * l }
            val singEnd = a + min(cells - a, (sungC[i] * 0.8).toInt())
            s += 0.5 * ((singEnd - a) * cellMs / 1000 - voicedSec(a, singEnd))
            s += 0.25 * voicedSec(a + (sungC[i] * 1.3).toInt(), cells)
            return s
        }
        // 隣の行までの間隔の候補：12 秒までは 1 セルずつ、40 秒までは 4 セルずつ
        val minGap = max(1, (150 / cellMs).toInt())
        val fine = (12_000 / cellMs).toInt(); val far = (40_000 / cellMs).toInt()
        val gaps = (minGap..fine).toMutableList().apply { var g = fine + 4; while (g <= far) { add(g); g += 4 } }.toIntArray()

        // 前向き：F[i][c] = 行 0..i を置いて行 i が c のときの最良
        val F = Array(m) { FloatArray(cells) { Float.POSITIVE_INFINITY } }
        val from = Array(m) { IntArray(cells) { -1 } }
        // 先頭の行の前に歌声があれば損（歌詞の前に歌がある）
        for (c in loC[0]..hiC[0]) F[0][c] = (node(0, c) + 0.3 * voicedSec(0, c - rise)).toFloat()
        for (i in 0 until m - 1) {
            val Fi = F[i]; val Fn = F[i + 1]; val fn = from[i + 1]
            for (a in loC[i]..hiC[i]) {
                val fa = Fi[a]; if (fa == Float.POSITIVE_INFINITY) continue
                for (g in gaps) {
                    val b = a + g
                    if (b > hiC[i + 1]) break
                    if (b < loC[i + 1]) continue
                    val v = fa + edge(i, a, b).toFloat()
                    if (v < Fn[b]) { Fn[b] = v; fn[b] = a }
                }
            }
            for (b in loC[i + 1]..hiC[i + 1]) if (Fn[b] != Float.POSITIVE_INFINITY) Fn[b] += node(i + 1, b).toFloat()
        }
        var bestEnd = -1; var bestV = Double.MAX_VALUE
        for (c in loC[m - 1]..hiC[m - 1]) { val fv = F[m - 1][c]; if (fv == Float.POSITIVE_INFINITY) continue; val v = fv + tail(m - 1, c); if (v < bestV) { bestV = v; bestEnd = c } }
        if (bestEnd < 0) return null
        val pick = IntArray(m); pick[m - 1] = bestEnd
        for (i in m - 1 downTo 1) pick[i - 1] = from[i][pick[i]].also { if (it < 0) return null }

        // 後ろ向き：B[i][c] = 行 i が c のとき、行 i+1.. の最良（node(i) は含まない）。信頼度に使う
        val B = Array(m) { FloatArray(cells) { Float.POSITIVE_INFINITY } }
        for (c in loC[m - 1]..hiC[m - 1]) B[m - 1][c] = tail(m - 1, c).toFloat()
        for (i in m - 2 downTo 0) {
            for (a in loC[i]..hiC[i]) {
                var best = Float.POSITIVE_INFINITY
                for (g in gaps) {
                    val b = a + g
                    if (b > hiC[i + 1]) break
                    if (b < loC[i + 1]) continue
                    val nb = B[i + 1][b]; if (nb == Float.POSITIVE_INFINITY) continue
                    val v = edge(i, a, b).toFloat() + node(i + 1, b).toFloat() + nb
                    if (v < best) best = v
                }
                B[i][a] = best
            }
        }
        val conf = FloatArray(m)
        val away = max(1, (500 / cellMs).toInt())
        for (i in 0 until m) {
            val star = F[i][pick[i]] + B[i][pick[i]]
            var alt = Float.POSITIVE_INFINITY
            for (c in loC[i]..hiC[i]) if (abs(c - pick[i]) > away) { val v = F[i][c] + B[i][c]; if (v < alt) alt = v }
            val gap = if (alt == Float.POSITIVE_INFINITY) 3.0 else (alt - star).toDouble()
            conf[i] = if (anc[i] >= 0) 1f else (1 - exp(-gap / 0.8)).toFloat().coerceIn(0f, 1f)
        }
        // 細かく詰める：前後 1 セルの範囲で、最も強い歌い出しの位置へ（順番は守る）
        val times = LongArray(lines.size) { -1 }
        var prev = -1L
        for (i in 0 until m) {
            val c = pick[i]
            var bk = c * step; var bv = -1.0
            for (k in max(0, c * step - step)..min(f.onset.size - 1, c * step + step)) if (f.onset[k] > bv) { bv = f.onset[k]; bk = k }
            var t = if (anc[i] >= 0) anchors[idx[i]]!! else (bk * f.hopMs).toLong()
            if (t <= prev + 150) t = prev + 150
            times[idx[i]] = t; prev = t
        }
        val confAll = FloatArray(lines.size); for (i in 0 until m) confAll[idx[i]] = conf[i]
        return Solution(times, confAll, bestV, rate * 1000)
    }

    /**
     * 固定点だけで時刻付きの歌詞を直す（音は使わない。版 143〜）。base は元の歌詞（LRC の時刻）、pins は行の番号 → 利用者が示した時刻。
     * 各行は、近い固定点の「ずれ量」（示した時刻 − 元の時刻）だけ動かす。2 つの固定点でずれ量が違うとき（別の版で前奏・間奏の
     * 長さが違う）は、その間で行間が一番あいた所（間奏）で切り替える。行の順番は変えない。
     * 実曲 79 曲（JamendoLyrics）での試験：別の版の時刻（全体 +2 秒、後半さらに +5 秒、揺れ ±0.25 秒）を固定点 2 つで直すと、
     * 行頭の誤差 0.3 秒以内 78%・1 秒以内 93%（音を使う合わせ方は 49%・57%）。
     */
    fun pinShift(base: List<LyricLine>, pins: Map<Int, Long>): List<LyricLine> {
        val ps = pins.keys.filter { it in base.indices && base[it].timeMs >= 0 }.sorted()
        if (ps.isEmpty()) return base
        val d = ps.associateWith { pins[it]!! - base[it].timeMs }
        var last = -1L
        return base.mapIndexed { i, l ->
            if (l.timeMs < 0) return@mapIndexed l
            val before = ps.lastOrNull { it <= i }; val after = ps.firstOrNull { it >= i }
            val shift = when {
                before == null -> d[after!!]!!
                after == null || after == before -> d[before]!!
                else -> {
                    var gapAt = before + 1; var gap = -1L
                    for (k in before + 1..after) { if (base[k].timeMs < 0 || base[k - 1].timeMs < 0) continue; val g = base[k].timeMs - base[k - 1].timeMs; if (g > gap) { gap = g; gapAt = k } }
                    if (i < gapAt) d[before]!! else d[after]!!
                }
            }
            var t = if (i in pins) pins[i]!! else (l.timeMs + shift).coerceAtLeast(0)
            if (t < last) t = last // 順番は守る（同時刻は可）
            last = t
            l.copy(timeMs = t, pinned = i in pins, conf = 1f, words = l.words.map { (wt, w) -> (wt + (t - l.timeMs)).coerceAtLeast(0) to w })
        }
    }

    /** times（lines と同じ並び）の点数。元の時刻・別の合わせ方の結果を同じ物差しで比べる用。小さいほど良い。 */
    fun cost(lines: List<LyricLine>, times: LongArray, f: Features): Double {
        val probe = lines.mapIndexed { i, l -> l.copy(timeMs = times[i]) }
        val fixed = HashMap<Int, Long>()
        probe.forEachIndexed { i, l -> if (l.text.isNotBlank() && !l.text.startsWith('\u0000') && l.timeMs >= 0) fixed[i] = l.timeMs }
        return solve(probe.map { it.copy(pinned = false) }, f, hint = false, extraAnchors = fixed)?.cost ?: Double.MAX_VALUE
    }

    /**
     * 合わせた結果を歌詞に写す。空の行（LRC の「歌が止まる」印）は、元の時刻があれば前後の行の動きに合わせて補い、
     * 無ければ前の行の歌い終わりの見積もりに置く。単語ごとの時刻は行と同じだけずらす。
     */
    fun apply(lines: List<LyricLine>, s: Solution): List<LyricLine> {
        val sung = lines.indices.filter { s.times[it] >= 0 }
        if (sung.isEmpty()) return lines
        return lines.mapIndexed { i, l ->
            val nt = s.times[i]
            if (nt >= 0) {
                val dt = if (l.timeMs >= 0) nt - l.timeMs else 0L
                l.copy(timeMs = nt, conf = s.conf[i], words = if (l.timeMs >= 0) l.words.map { (wt, w) -> (wt + dt).coerceAtLeast(0) to w } else l.words)
            } else {
                val before = sung.lastOrNull { it < i }; val after = sung.firstOrNull { it > i }
                val t = when {
                    l.timeMs >= 0 && before != null && after != null && lines[before].timeMs >= 0 && lines[after].timeMs >= 0 -> {
                        val a0 = lines[before].timeMs.toDouble(); val a1 = lines[after].timeMs.toDouble()
                        val fr = ((l.timeMs - a0) / (a1 - a0).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                        (s.times[before] + fr * (s.times[after] - s.times[before])).toLong()
                    }
                    before != null -> s.times[before] + (units(lines[before].text) * s.rateMsPerUnit * 1.1).toLong()
                    else -> -1L
                }
                l.copy(timeMs = if (after != null && t >= s.times[after]) s.times[after] - 1 else t)
            }
        }.filter { it.timeMs >= 0 || it.text.isNotBlank() }.sortedBy { it.timeMs }
    }
}
