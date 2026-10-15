package jp.tokan.bitperfect

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 標本化周波数の変換（例 48kHz・96kHz → CD の 44.1kHz）。Android に依存しない。
 * カイザー窓付き sinc 補間（片側 32 ゼロ交差、阻止域 約 −100 dB 以上）。
 * 比が整数比（48000:44100 = 160:147 など）なので、位相ごとの係数を前もって計算しておく（速い）。
 * 入力はチャンネル交互の float。少しずつ流し込める。
 */
class Resampler(inRate: Int, outRate: Int, private val channels: Int) {
    private val up: Int     // L：出力側
    private val down: Int   // M：入力側（出力 1 標本で入力が M/L 進む）
    private val taps: Int   // 1 出力あたりの係数の数
    private val half: Int   // 係数の中心より前の数
    private val coef: Array<FloatArray> // 位相（0..L-1）ごとの係数
    private var hist = Array(channels) { FloatArray(0) }
    private var histStart = 0L          // hist[0] の入力上の位置
    private var k = 0L                  // 次の出力の番号

    init {
        val g = gcd(inRate, outRate)
        up = outRate / g; down = inRate / g
        require(up <= 4096) { "Unsupported sample rate ratio" }
        val fcut = 0.5 * minOf(1.0, outRate.toDouble() / inRate) * 0.97
        val width = 32 / (2 * fcut) // 片側の幅（入力標本）
        half = ceil(width).toInt()
        taps = 2 * half + 1
        val beta = 9.0
        val i0b = besselI0(beta)
        coef = Array(up) { ph ->
            val frac = ph.toDouble() / up // 出力位置の入力上の端数
            FloatArray(taps) { j ->
                val x = (j - half) - frac // 入力標本の位置 − 出力位置
                if (kotlin.math.abs(x) >= width) 0f else {
                    val r = x / width
                    val w = besselI0(beta * sqrt(1 - r * r)) / i0b
                    val s = if (x == 0.0) 1.0 else sin(2 * PI * fcut * x) / (2 * PI * fcut * x)
                    (2 * fcut * s * w).toFloat()
                }
            }
        }
    }

    /** [input]（frames × channels）を入れ、作れた分の出力を返す。[last] なら残りも出し切る（足りない入力は 0）。 */
    fun process(input: FloatArray, frames: Int, last: Boolean = false): FloatArray {
        val old = hist[0].size
        for (c in 0 until channels) {
            val h = hist[c].copyOf(old + frames)
            for (i in 0 until frames) h[old + i] = input[i * channels + c]
            hist[c] = h
        }
        val end = histStart + hist[0].size
        var out = FloatArray(((frames.toLong() * up / down).toInt() + 8) * channels)
        var o = 0
        while (true) {
            val pos = k * down          // 出力位置 × L（入力単位）
            val base = pos / up         // 出力位置の整数部（入力標本の番号）
            val ph = (pos % up).toInt()
            val first = base - half
            val lastIdx = base + half
            if (!last && lastIdx >= end) break
            if (last && base >= end) break
            val cf = coef[ph]
            for (c in 0 until channels) {
                val h = hist[c]
                var acc = 0f
                var j = 0
                var idx = first - histStart
                while (j < taps) {
                    if (idx >= 0 && idx < h.size) acc += h[idx.toInt()] * cf[j]
                    j++; idx++
                }
                if (o >= out.size) out = out.copyOf(out.size * 2)
                out[o++] = acc
            }
            k++
        }
        // もう使わない入力を捨てる
        val need = (k * down) / up - half
        val drop = (need - histStart).toInt().coerceIn(0, hist[0].size)
        if (drop > 0) { for (c in 0 until channels) hist[c] = hist[c].copyOfRange(drop, hist[c].size); histStart += drop }
        return out.copyOf(o)
    }

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    private fun besselI0(x: Double): Double {
        var sum = 1.0; var term = 1.0; var n = 1
        while (term > 1e-12 * sum) { term *= (x / (2 * n)) * (x / (2 * n)); sum += term; n++ }
        return sum
    }
}
