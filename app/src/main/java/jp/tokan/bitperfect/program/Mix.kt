package jp.tokan.bitperfect.program

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** 48kHz・16bit の音。ch: 1か2（交互）。 */
class Pcm(val data: ShortArray, val ch: Int) {
    val frames get() = data.size / ch
    /** 大きさ（dBFS）。0.4秒ごとの平均から、無音と小さい所を除いて測る。 */
    val level: Double by lazy {
        val n = Mix.RATE * 2 / 5 * ch
        val p = (0 until data.size / n).map { b -> var s = 0.0; for (i in b * n until (b + 1) * n) { val x = data[i] / 32768.0; s += x * x }; s / n }.ifEmpty { listOf(data.sumOf { (it / 32768.0).pow(2) } / data.size.coerceAtLeast(1)) }
        val loud = p.filter { it > 1e-5 }.ifEmpty { p }
        val gate = loud.average() / 10
        10 * log10(loud.filter { it >= gate }.average().coerceAtLeast(1e-9))
    }
}

/** 番組の1項目の音声。news: ニュース。title: 場面の音楽を決める種類。 */
class Part(val voice: Pcm, val kind: Kind)
enum class Kind { NEWS, TALK, WEATHER, LINK }

/** 語りに、BGMと短い音楽を重ねて1本の音にする（Android非依存）。曲と同じ1ファイルにするので、DAC・車・アンプのどこへ送っても同じ番組になる。 */
object Mix {
    const val RATE = 48000
    private const val VOICE = -18.0 // 語りの大きさ（約 −16 LUFS）。短い音楽は1dB下、BGMは設定でさらに下げる

    class Clip(val at: Long, val pcm: Pcm, val gain: Float, val len: Long = pcm.frames.toLong(), val from: Long = 0, val fadeIn: Int = 0, val fadeOut: Int = 0)
    /** starts: 各項目の語り出し（ミリ秒）。 */
    class Plan(val clips: List<Clip>, val frames: Long, val starts: List<Long>)

    private fun db(d: Double) = 10.0.pow(d / 20).toFloat()
    private fun sec(s: Double) = (s * RATE).toLong()

    /** first: 番組の頭。end: 番組の終わりの音楽を付ける。bgm: 語りとの差（dB、nullは無し）。 */
    fun plan(parts: List<Part>, tune: (Tune) -> Pcm?, first: Boolean, end: Boolean, jingles: Boolean, bgm: Double?): Plan {
        class Run(val t: Tune, val from: Long, var to: Long)
        val clips = ArrayList<Clip>(); val starts = ArrayList<Long>(); val beds = ArrayList<Run>()
        var t = 0L
        fun jingle(x: Tune): Boolean {
            val p = (if (jingles) tune(x) else null) ?: return false
            clips += Clip(t, p, db(VOICE - 1 - p.level), fadeOut = sec(.3).toInt())
            t += (p.frames - sec(.6)).coerceAtLeast(0)
            return true
        }
        parts.forEachIndexed { i, p ->
            val cut = when {
                i == 0 && first -> jingle(Tune.OPEN)
                p.kind == Kind.NEWS -> jingle(Tune.STING)
                p.kind == Kind.LINK -> false
                else -> jingle(Tune.BREAK)
            }
            if (!cut) t += sec(if (i == 0) .3 else .7)
            starts += t * 1000 / RATE
            clips += Clip(t, p.voice, db((VOICE - p.voice.level).coerceAtMost(18.0)))
            val bed = if (p.kind == Kind.NEWS) Tune.BED_NEWS else Tune.BED_TALK
            val to = t + p.voice.frames
            val last = beds.lastOrNull()
            if (!cut && last?.t == bed) last.to = to else beds += Run(bed, (t - sec(.3)).coerceAtLeast(0), to)
            t = to
        }
        if (bgm != null) for (b in beds) {
            val p = tune(b.t) ?: continue
            clips += Clip(b.from, p, db(VOICE + bgm - p.level), b.to - b.from + sec(.9), fadeIn = sec(.5).toInt(), fadeOut = sec(.9).toInt())
        }
        t += sec(.6)
        if (end) jingle(Tune.END)
        return Plan(clips, maxOf(t + sec(.3), clips.maxOf { it.at + it.len }), starts)
    }

    /** 16bit・ステレオで順に書き出す。短い曲はくり返す。 */
    fun render(p: Plan, write: (ByteArray, Int) -> Unit) {
        val n = 4096
        val f = FloatArray(n * 2); val out = ByteArray(n * 4)
        var at = 0L
        while (at < p.frames) {
            val m = minOf(n.toLong(), p.frames - at).toInt()
            f.fill(0f)
            for (c in p.clips) {
                val a = maxOf(at, c.at); val b = minOf(at + m, c.at + c.len)
                if (a >= b || c.pcm.frames == 0) continue
                var s = ((a - c.at + c.from) % c.pcm.frames).toInt()
                val d = c.pcm.data; val two = c.pcm.ch == 2
                for (x in a until b) {
                    val k = x - c.at
                    var g = c.gain / 32768f
                    if (k < c.fadeIn) g *= k.toFloat() / c.fadeIn
                    val rest = c.len - k
                    if (rest < c.fadeOut) g *= rest.toFloat() / c.fadeOut
                    val o = (x - at).toInt() * 2
                    f[o] += d[if (two) s * 2 else s] * g
                    f[o + 1] += d[if (two) s * 2 + 1 else s] * g
                    if (++s == c.pcm.frames) s = 0
                }
            }
            for (i in 0 until m * 2) {
                val x = f[i]; val y = abs(x)
                val z = if (y <= .8f) x else (if (x < 0) -1 else 1) * (.8f + .19f * tanh((y - .8f) / .19f)) // 音割れを防ぐ
                val v = (z * 32767).toInt()
                out[i * 2] = v.toByte(); out[i * 2 + 1] = (v shr 8).toByte()
            }
            write(out, m * 4)
            at += m
        }
    }

    /** 48kHz にそろえる（窓付きsinc）。 */
    fun resample(src: ShortArray, ch: Int, from: Int): Pcm {
        if (from == RATE) return Pcm(src, ch)
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val g = gcd(from, RATE); val up = RATE / g; val down = from / g
        val cut = .94 * minOf(1.0, RATE.toDouble() / from)
        val half = (16 / cut).toInt()
        val taps = Array(up) { ph ->
            val w = DoubleArray(half * 2) { k -> val x = k - half + 1 - ph.toDouble() / up
                (if (abs(x) < 1e-9) cut else sin(PI * cut * x) / (PI * x)) * (if (abs(x) >= half) 0.0 else .5 + .5 * cos(PI * x / half)) }
            val s = w.sum(); FloatArray(w.size) { (w[it] / s).toFloat() }
        }
        val n = src.size / ch
        val out = ShortArray((n.toLong() * up / down).toInt() * ch)
        for (i in 0 until out.size / ch) {
            val p = i.toLong() * down; val base = (p / up).toInt() - half + 1; val w = taps[(p % up).toInt()]
            for (c in 0 until ch) {
                var s = 0f
                for (k in w.indices) { val j = base + k; if (j in 0 until n) s += src[j * ch + c] * w[k] }
                out[i * ch + c] = s.toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return Pcm(out, ch)
    }
}
