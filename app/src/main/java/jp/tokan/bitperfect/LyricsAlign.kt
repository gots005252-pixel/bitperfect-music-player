package jp.tokan.bitperfect

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * 歌詞の時刻を、曲の中の歌声に合わせる（言葉を聞き取るのではなく、「歌い出し」を音から見つけて合わせる）。
 *
 * 1) 歌声らしさ：短時間フーリエ変換（約 46 ms）で、左右の中央にある成分（歌声はふつう中央）の 250 Hz〜3.5 kHz の量を出し、
 *    80 ms のメディアンで太鼓のような短い音を消す（歌声は伸びる音なので残る）。
 * 2) 歌い出しの強さ：直後 0.3 秒の平均が直前 0.3 秒の平均よりどれだけ上がったか（上がった分だけ）。
 */
object LyricsAlign {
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

    /** 合わせた行を LRC の文に戻す（タグに保存する用）。 */
    fun toLrc(lines: List<LyricLine>): String = lines.filter { it.timeMs >= 0 }.joinToString("\n") { l ->
        Lrc.format(l.timeMs) + if (l.words.isNotEmpty()) l.words.joinToString("") { (t, w) -> "<" + Lrc.format(t).trim('[', ']') + ">" + w } else l.text
    }
}
