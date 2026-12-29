package jp.tokan.bitperfect

import android.content.Context
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 曲の調（キー）とテンポ（版 158〜。歌詞の訳を曲の雰囲気とリズムに合わせるため）。
 * 曲の 10〜70 秒（60 秒ぶん）だけをデコードして見る（端末で 1 秒ほど）。
 * 結果は filesDir/music_profiles.json に覚える（版184〜。それまではメモリだけで、おすすめの解析が毎回やり直しだった）。
 *  - 調：11 kHz に落とした音の短時間フーリエ変換から 12 音の強さ（クロマ）を集め、Krumhansl–Kessler の長調・短調の型と
 *    24 通り比べて一番似ているもの
 *  - テンポ：スペクトルの立ち上がり（フラックス）の自己相関が一番強い間隔（60〜180 BPM、120 付近を少し優先）
 */
object MusicProfile {
    /** loud＝60 秒ぶんの平均の音の大きさ（dBFS）、bright＝音の明るさ（スペクトルの重心、Hz。5 kHz までで見る）。版 172〜。 */
    data class Profile(val key: String, val minor: Boolean, val bpm: Int, val keyConfidence: Double, val relative: String? = null,
                       val loud: Double = 0.0, val bright: Double = 0.0,
                       /** ビートの強さ（0〜1。拍の立ち上がりがどれだけ規則的で強いか。版184〜。分からなければ −1）。 */
                       val beat: Double = -1.0) {
        fun describe(): String = "key " + key + (if (minor) " minor" else " major") + (relative?.let { " or its relative $it (same notes; judge the mood from the lyrics)" } ?: "") +
            (if (keyConfidence < 0.5) " (uncertain)" else "") +
            ", about $bpm BPM (" + (if (bpm < 85) "slow" else if (bpm < 125) "medium" else "fast") + ")"
    }

    private val memo = HashMap<String, Profile?>()
    private var loaded = false
    private var dirty = 0
    private var file: java.io.File? = null

    /** 覚えている解析結果（曲の長さが変わったファイルは別の曲とみなす）。 */
    private fun mkey(t: Track) = t.uri.toString() + "|" + t.durationMs / 1000

    fun load(ctx: Context) = synchronized(memo) {
        if (loaded) return@synchronized
        loaded = true
        val f = java.io.File(ctx.filesDir, "music_profiles.json"); file = f
        runCatching {
            val o = org.json.JSONObject(f.readText())
            o.keys().forEach { k -> val a = o.getJSONArray(k)
                // 前に解析できなかった曲（空）は起動ごとに 1 回やり直す（ALAC は版188 から読める）
                if (a.length() > 0) memo[k] = Profile(a.getString(0), a.getBoolean(1), a.getInt(2), a.getDouble(3),
                    a.optString(4).ifEmpty { null }, a.getDouble(5), a.getDouble(6), a.optDouble(7, -1.0)).let { if (a.optInt(8) < KEY_VERSION) it.copy(keyConfidence = OLD_KEY) else it } }
        }
    }

    /** 新しく解析した結果をファイルへ書く。 */
    fun save() = synchronized(memo) {
        if (dirty == 0) return@synchronized
        val f = file ?: return@synchronized
        val o = org.json.JSONObject()
        memo.forEach { (k, p) -> o.put(k, if (p == null) org.json.JSONArray() else org.json.JSONArray().put(p.key).put(p.minor).put(p.bpm).put(p.keyConfidence)
            .put(p.relative ?: "").put(p.loud).put(p.bright).put(p.beat).put(KEY_VERSION)) }
        runCatching { f.writeText(o.toString()) }; dirty = 0
    }

    fun cached(t: Track): Profile? = synchronized(memo) { memo[mkey(t)] }
    /** 解析が済んでいるか（調の求め方が古い結果は、テンポなどを使いながら少しずつ解析し直す）。 */
    fun known(t: Track): Boolean = synchronized(memo) { memo.containsKey(mkey(t)) && memo[mkey(t)]?.keyConfidence != OLD_KEY }
    private const val KEY_VERSION = 2   // 版190：調の求め方を直した
    private const val OLD_KEY = -1.0    // 前の求め方の調（信用しない）

    private val names = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
    private val major = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val minorP = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) { var bit = n shr 1; while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }; j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            for (s in 0 until n step len) for (k in 0 until len / 2) {
                val wr = cos(ang * k); val wi = sin(ang * k)
                val a = s + k; val b = a + len / 2
                val tr = re[b] * wr - im[b] * wi; val ti = re[b] * wi + im[b] * wr
                re[b] = re[a] - tr; im[b] = im[a] - ti; re[a] += tr; im[a] += ti
            }
            len *= 2
        }
    }

    /** 端末内の曲の調とテンポ（ネットの曲・解析できないときは null）。 */
    private val busy = HashMap<String, Any>()
    /** 同じ曲を同時に解析しない（2 つ目は 1 つ目の結果を待つ）。 */
    fun of(ctx: Context, t: Track): Profile? {
        val lock = synchronized(busy) { busy.getOrPut(t.uri.toString()) { Any() } }
        return synchronized(lock) { ofNow(ctx, t) }
    }
    private fun ofNow(ctx: Context, t: Track): Profile? {
        load(ctx)
        if (known(t)) return cached(t)
        if (t.isRemote || t.live || t.podcast) return null
        val t0 = System.currentTimeMillis()
        val p = runCatching { analyse(ctx, t) }.onFailure { DiagLog.add("profile", "music profile failed: ${it.message}") }.getOrNull() ?: cached(t)?.copy(keyConfidence = 0.0)
        synchronized(memo) { memo[mkey(t)] = p; dirty++ }
        if (dirty >= 20) save()
        p?.let { DiagLog.add("profile", "music profile: ${it.describe()}, ${System.currentTimeMillis() - t0} ms") }
        return p
    }

    private fun analyse(ctx: Context, t: Track): Profile? = PcmSources.open(ctx, t.uri).use { src ->
        val fmt = src.output; val ch = fmt.channels; val fs = fmt.sampleRate
        val dec = max(1, fs / 11025); val rate = fs.toDouble() / dec
        val lp1 = Biquad().apply { lowPass(rate * 0.45, fs.toDouble(), 0.5412) }; val lp2 = Biquad().apply { lowPass(rate * 0.45, fs.toDouble(), 1.3066) }
        val skip = fs * 10L; val take = (rate * 60).toInt()
        val mono = DoubleArray(take); var n = 0; var frame = 0L
        val buf = ByteArray(8192 * fmt.frameBytes); val x = FloatArray(8192 * ch)
        loop@ while (n < take) {
            val r = src.read(buf); if (r <= 0) break
            val cnt = PcmCodec.toFloat(buf, r, fmt, x) / ch
            for (i in 0 until cnt) {
                var m = 0.0; for (c in 0 until ch) m += x[i * ch + c]
                val y = lp2.process(lp1.process(m / ch))
                if (frame >= skip && (frame - skip) % dec == 0L) { mono[n++] = y; if (n >= take) break@loop }
                frame++
            }
        }
        if (n < rate * 15) return@use null
        val N = 4096; val hop = 1024
        val win = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / N) }
        val logSum = DoubleArray(N / 2)
        var cSum = 0.0; var cMag = 0.0
        val flux = ArrayList<Double>()
        var prev = DoubleArray(N / 2)
        val re = DoubleArray(N); val im = DoubleArray(N)
        var pos = 0
        while (pos + N <= n) {
            for (i in 0 until N) { re[i] = mono[pos + i] * win[i]; im[i] = 0.0 }
            fft(re, im)
            val mag = DoubleArray(N / 2) { k -> sqrt(re[k] * re[k] + im[k] * im[k]) }
            var fl = 0.0
            for (k in 1 until N / 2) {
                val hz = k * rate / N
                val lm = ln(1 + 100 * mag[k])
                fl += max(0.0, lm - ln(1 + 100 * prev[k]))
                cSum += hz * mag[k]; cMag += mag[k]
                logSum[k] += lm
            }
            prev = mag; pos += hop
        }
        // 12 音の強さ：音の高さ（半音）ごとに平均し、上下 6 半音の平均との差を取ってから 12 音にまとめる（版190）。
        // それまでは点を足すだけで、含まれる点の数が多い音ほど強く見え、雑音でも「A♭ 短調」になっていた
        val lowNote = 45; val notes = 96 - lowNote // 110〜2093 Hz（MIDI 45〜95）
        val nv = DoubleArray(notes); val nc = IntArray(notes)
        for (k in 1 until N / 2) { val i = Math.round(69 + 12 * ln(k * rate / N / 440.0) / ln(2.0)).toInt() - lowNote; if (i in 0 until notes) { nv[i] += logSum[k]; nc[i]++ } }
        for (i in 0 until notes) if (nc[i] > 0) nv[i] /= nc[i].toDouble()
        val chroma = DoubleArray(12); val cc = IntArray(12)
        for (i in 0 until notes) { val a = max(0, i - 6); val b = min(notes, i + 7); var m = 0.0; for (j in a until b) m += nv[j]
            val pc = (i + lowNote) % 12; chroma[pc] += nv[i] - m / (b - a); cc[pc]++ }
        for (i in 0 until 12) chroma[i] /= max(1, cc[i]).toDouble()
        // テンポ用の立ち上がり：細かい刻み（約 23 ms）で別に計算
        run {
            val n2 = 1024; val h2 = 256
            val w2 = DoubleArray(n2) { 0.5 - 0.5 * cos(2 * PI * it / n2) }
            val r2 = DoubleArray(n2); val i2 = DoubleArray(n2); var pv = DoubleArray(n2 / 2); var q = 0
            while (q + n2 <= n) {
                for (i in 0 until n2) { r2[i] = mono[q + i] * w2[i]; i2[i] = 0.0 }
                fft(r2, i2)
                var fl = 0.0
                val mg = DoubleArray(n2 / 2) { k -> sqrt(r2[k] * r2[k] + i2[k] * i2[k]) }
                for (k in 1 until n2 / 2) fl += max(0.0, ln(1 + 100 * mg[k]) - ln(1 + 100 * pv[k]))
                flux += fl; pv = mg; q += h2
            }
        }
        // 調：24 通りの型との相関
        fun corr(a: DoubleArray, b: DoubleArray, shift: Int): Double {
            val ma = a.average(); val mb = b.average(); var s = 0.0; var sa = 0.0; var sb = 0.0
            for (i in 0 until 12) { val x1 = a[(i + shift) % 12] - ma; val y1 = b[i] - mb; s += x1 * y1; sa += x1 * x1; sb += y1 * y1 }
            return s / sqrt(sa * sb + 1e-12)
        }
        var best = -2.0; var second = -2.0; var bk = 0; var bm = false
        for (k in 0 until 12) for (mi in listOf(false, true)) {
            val c = corr(chroma, if (mi) minorP else major, k)
            if (c > best) { second = best; best = c; bk = k; bm = mi } else if (c > second) second = c
        }
        // 平行調（同じ音を使う長調・短調。例：C 短調と E♭ 長調）は音の強さだけでは見分けにくい。差が小さければ両方を伝える
        val relK = if (bm) (bk + 3) % 12 else (bk + 9) % 12
        val relC = corr(chroma, if (bm) major else minorP, relK)
        val relative = if (best - relC < 0.15) names[relK] + (if (bm) " major" else " minor") else null
        // テンポ：フラックスの自己相関
        val fr = rate / 256
        val f = flux.toDoubleArray(); val mean = f.average(); for (i in f.indices) f[i] = max(0.0, f[i] - mean)
        var bestLag = 0; var bestV = -1.0
        val lo = (fr * 60 / 180).toInt().coerceAtLeast(1); val hi = (fr * 60 / 60).toInt()
        for (lag in lo..min(hi, f.size / 2)) {
            var s = 0.0; for (i in 0 until f.size - lag) s += f[i] * f[i + lag]
            val bpm = 60 * fr / lag
            val w = 1.0 - 0.3 * (ln(bpm / 120) / ln(2.0)).let { it * it }
            if (s * w > bestV) { bestV = s * w; bestLag = lag }
        }
        // 山の位置を前後の値で補間して細かく
        var lagF = bestLag.toDouble()
        if (bestLag in 2 until f.size / 2 - 1) {
            fun ac(l: Int): Double { var s = 0.0; for (i in 0 until f.size - l) s += f[i] * f[i + l]; return s }
            val a0 = ac(bestLag - 1); val a1 = ac(bestLag); val a2 = ac(bestLag + 1)
            val den = a0 - 2 * a1 + a2; if (den < 0) lagF = bestLag + 0.5 * (a0 - a2) / den
        }
        val bpm = if (bestLag > 0) Math.round(60 * fr / lagF).toInt() else 0
        // ビートの強さ：一拍の間隔での自己相関 ÷ ずらさないときの自己相関（拍がはっきり規則的に刻まれているほど 1 に近い）
        val beat = if (bestLag > 0) { var s0 = 0.0; var s1 = 0.0
            for (i in f.indices) s0 += f[i] * f[i]; for (i in 0 until f.size - bestLag) s1 += f[i] * f[i + bestLag]
            (s1 / (s0 + 1e-12)).coerceIn(0.0, 1.0) } else -1.0
        var sq = 0.0; for (i in 0 until n) sq += mono[i] * mono[i]
        val loud = 10 * kotlin.math.log10(sq / n + 1e-12)
        Profile(names[bk], bm, bpm, ((best - second) * 10).coerceIn(0.0, 1.0), relative, loud, if (cMag > 0) cSum / cMag else 0.0, beat)
    }
}
