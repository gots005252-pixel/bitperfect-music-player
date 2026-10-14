package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/** 曲全体のラウドネス測定結果。lufs = 統合ラウドネス（LUFS）、peak = 最大サンプル値（0〜1）。 */
data class LoudResult(val lufs: Double, val peak: Double)

/**
 * ITU-R BS.1770（放送・ReplayGain 2 と同じ考え方）による曲全体のラウドネス測定。
 * K 特性フィルター → 400 ms ブロック（100 ms ずつずらす）の平均二乗 →
 * 絶対ゲート（−70 LUFS）と相対ゲート（−10 LU）で無音・ごく小さい部分を除いて平均する。
 */
object Loudness {
    // 目標 −14 LUFS：Spotify（標準）・YouTube・Amazon Music・TIDAL と同じ基準。
    // 以前の −18（ReplayGain 2 の基準）は据え置きオーディオ向けで、スマホでは配信アプリより約 4 dB 小さく聞こえた
    const val TARGET_LUFS = -14.0

    /** 曲全体をデコードして測る。onProgress は 0〜1。 */
    fun measure(ctx: Context, track: Track, fmt: PcmFormat, durationMs: Long, onProgress: (Float) -> Unit = {}): LoudResult {
        val fs = fmt.sampleRate.toDouble()
        val ch = fmt.channels
        val pre = Array(ch) { Biquad().apply { kPre(fs) } }
        val rlb = Array(ch) { Biquad().apply { kRlb(fs) } }
        val step = (fs * 0.1).toInt()                 // 100 ms
        val energies = ArrayList<Double>()             // 100 ms ごとの（チャンネル合計の）二乗和
        var acc = 0.0; var n = 0
        var peak = 0.0
        val totalFrames = if (durationMs > 0) durationMs * fmt.sampleRate / 1000 else 0L
        var done = 0L
        PcmSources.open(ctx, track.uri).use { src ->
            val frames = 8192
            val buf = ByteArray(frames * fmt.frameBytes)
            val f = FloatArray(frames * ch)
            while (true) {
                val bytes = src.read(buf)
                if (bytes <= 0) break
                val count = PcmCodec.toFloat(buf, bytes, fmt, f)
                val fr = count / ch
                var p = 0
                for (i in 0 until fr) {
                    for (c in 0 until ch) {
                        val x = f[p + c].toDouble()
                        val a = if (x < 0) -x else x
                        if (a > peak) peak = a
                        val y = rlb[c].process(pre[c].process(x))
                        acc += y * y
                    }
                    p += ch
                    if (++n == step) { energies += acc / step; acc = 0.0; n = 0 }
                }
                done += fr
                if (totalFrames > 0) onProgress((done.toFloat() / totalFrames).coerceAtMost(1f))
            }
        }
        // 400 ms ブロック（100 ms × 4）
        val blocks = DoubleArray(maxOf(0, energies.size - 3)) { i -> (energies[i] + energies[i + 1] + energies[i + 2] + energies[i + 3]) / 4 }
        fun lufs(ms: Double) = -0.691 + 10 * log10(ms + 1e-20)
        val abs = blocks.filter { lufs(it) > -70 }
        if (abs.isEmpty()) return LoudResult(-70.0, peak)
        val relGate = lufs(abs.average()) - 10
        val gated = abs.filter { lufs(it) > relGate }
        return LoudResult(lufs(if (gated.isEmpty()) abs.average() else gated.average()), peak)
    }

    /**
     * 補正量（dB）。目標 LUFS との差。
     * limiter = false（原音＋音量そろえ）のときは、ピークが −0.5 dBFS を超えない所までしか上げない。
     * limiter = true（自動最適化）はリミッターがあるので、ピーク超えを +3 dB まで許す。
     */
    fun gainDb(r: LoudResult, limiter: Boolean): Float {
        val want = TARGET_LUFS - r.lufs
        val headroom = if (r.peak > 0) -20 * log10(r.peak) - 0.5 else 0.0
        return want.coerceAtMost(headroom + if (limiter) 3.0 else 0.0).coerceIn(-15.0, 12.0).toFloat()
    }

    // ---- 測定結果はアプリが動いている間だけメモリに持つ（端末には保存しない）----
    // 次の曲の先読み解析を使うため。件数に上限を付け、古いものから捨てる。

    private const val MAX_ENTRIES = 200
    private val memo = object : LinkedHashMap<String, LoudResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LoudResult>?) = size > MAX_ENTRIES
    }
    private fun key(uri: Uri, durationMs: Long) = "$uri|$durationMs"

    @Suppress("UNUSED_PARAMETER")
    fun cached(ctx: Context, uri: Uri, durationMs: Long): LoudResult? = synchronized(memo) { memo[key(uri, durationMs)] }

    @Suppress("UNUSED_PARAMETER")
    fun save(ctx: Context, uri: Uri, durationMs: Long, r: LoudResult) { synchronized(memo) { memo[key(uri, durationMs)] = r } }

    /** 以前の版が端末に保存した測定結果を消す。 */
    fun deleteOldStore(ctx: Context) {
        try { ctx.deleteSharedPreferences("loudness") } catch (_: Exception) {}
    }

    // ---- BS.1770 の K 特性（任意のサンプルレート用に設計式から係数を計算）----

    private fun Biquad.kPre(fs: Double) {
        val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
        val k = tan(PI * f0 / fs)
        val vh = 10.0.pow(g / 20); val vb = vh.pow(0.4996667741545416)
        val a0 = 1 + k / q + k * k
        set((vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }

    private fun Biquad.kRlb(fs: Double) {
        val f0 = 38.13547087602444; val q = 0.5003270373238773
        val k = tan(PI * f0 / fs)
        val a0 = 1 + k / q + k * k
        set(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }

}
