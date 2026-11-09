package jp.tokan.bitperfect

import android.media.AudioFormat
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * 「自動最適化」モードの信号処理。
 *
 * 1. 分析：モノラル化した信号を 8192 点 FFT（50% 重なり）で長時間平均スペクトルにする。
 * 2. 帯域推定：中域（500Hz–4kHz）の平均レベルを基準に、
 *    ・上端 = 基準 −60 dB を上回る最も高い周波数（MP3/AAC の 16kHz 付近のカットオフ等を検出）
 *    ・下端 = 基準 −35 dB を上回る最も低い周波数（超低域のノイズ・DC を除去）
 * 3. フィルター：帯域外を 4 次バターワースのハイパス／ローパスで除去。帯域内は平坦なので音色は変えない。
 * 4. 音量：K 特性に近い重み付けのラウドネスを目標値へ寄せ、ピークはリミッターで 0 dBFS に抑える。
 * 5. 連続可変：再生中も分析を続け、カット周波数と音量を数秒の時定数で滑らかに追従させる。
 */
class Enhancer(
    private val fs: Int,
    private val ch: Int,
    val bandLimit: Boolean = true,   // false なら帯域フィルターは素通し
    val autoGain: Boolean = true,    // false なら音量補正は 0 dB 固定
) {
    companion object {
        const val N = 8192
        private const val HOP = N / 2
        private const val SUB = 256                 // フィルター係数を更新する単位（フレーム）
        const val TARGET_LUFS = Loudness.TARGET_LUFS // 目標ラウドネス（曲全体の解析と同じ基準）
        private const val CEIL = 1.0                // リミッターの上限（0 dBFS。持ち上げたときの音割れ防止。元の音量なら働かない）
    }

    private val nyq = fs / 2.0
    private val binHz = fs.toDouble() / N

    // ---- 分析 ----
    private val window = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / (N - 1)) }
    private val winPow = window.sumOf { it * it }
    private val ring = DoubleArray(N)
    private var ringPos = 0
    private var filled = 0
    private var sinceHop = 0
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    private val spec = DoubleArray(N / 2)          // 長時間平均パワー（平均二乗の単位）
    private var blocks = 0
    private val kWeight = DoubleArray(N / 2) { kWeighting(it * binHz) }
    private val fft = Fft(N)

    // ---- 目標値と現在値 ----
    private var tLo = 18.0; private var tHi = nyq; private var tGainDb = 0.0
    private var cLo = 18.0; private var cHi = nyq; private var cGainDb = 0.0
    private var appliedLo = -1.0; private var appliedHi = -1.0

    /** 画面表示用（推定した帯域と自動ゲイン）。 */
    @Volatile var loHz = 18f; private set
    @Volatile var hiHz = 0f; private set        // 0 = 上側はカットしていない
    @Volatile var gainDb = 0f; private set
    @Volatile var primed = false; private set

    // ---- フィルター（チャンネルごとに HPF 2 段 + LPF 2 段 = 各 4 次）----
    private val hp = Array(ch) { Array(2) { Biquad() } }
    private val lp = Array(ch) { Array(2) { Biquad() } }

    // ---- ラウドネス補償（ISO 226 の等ラウドネス曲線に基づく、小音量時の低域・高域の持ち上げ）----
    private val lcLow = Array(ch) { Biquad() }
    private val lcHigh = Array(ch) { Biquad() }
    private var lcAtten = -1.0                       // 係数を作ったときの減衰量（dB）
    /** 画面表示用：ラウドネス補償による低域の持ち上げ量（dB）。 */
    @Volatile var loudCompDb = 0f; private set
    /** ラウドネス補償を使うか（設定。オフならアプリ内音量を下げても音色は変わらない）。 */
    @Volatile var loudComp = false

    // ---- クロスフィード（Bauer 方式 / bs2b 既定値 700 Hz・4.5 dB）。ステレオのみ ----
    @Volatile var crossfeed = false
    private val cf = Crossfeed(fs)
    private val q4 = doubleArrayOf(0.5411961, 1.3065630)   // 4 次バターワースの各段の Q
    private var limEnv = 1.0
    private val limRelease = exp(-1.0 / (0.15 * fs))
    private var subPos = 0
    private var blockGain = 1.0                   // 音量補正の倍率（SUB フレームごとに更新）
    private val frameBuf = DoubleArray(ch)

    /** 再生前の下見：曲の一部を分析だけして、最初から適切な帯域・音量で始める。 */
    fun prime(x: FloatArray, frames: Int) {
        for (i in 0 until frames) push(mono(x, i))
    }

    /** 下見の終わり。推定値をそのまま現在値にして、再生開始時から効かせる。 */
    fun finishPrime() {
        if (blocks > 0) { cLo = tLo; cHi = tHi; cGainDb = fixedGainDb ?: tGainDb }
        primed = true
        publish()
    }

    /**
     * 加工なしか：音量 0 dB（userGain = 1）で、帯域最適化・音量補正・クロスフィードがすべてオフ。
     * このとき処理系は通さず、デコーダーの出力をそのまま書く（ラウドネス補償も 0 dB なので働かない）。
     */
    fun isIdentity(userGain: Float): Boolean = !bandLimit && !autoGain && !crossfeed && tone.isFlat && userGain == 1f

    /** 音色・イコライザー（再生中もそのまま切り替わる）。 */
    @Volatile var tone = ToneSettings()
    private val shaper = ToneShaper(fs, ch)
    /** 音色の個体差を曲ごとに決める（同じ曲なら同じ値）。 */
    fun toneVary(key: Long) = shaper.vary(key)

    /** 曲全体で測った補正量に固定する（以後、音量は連続追従しない。帯域だけ追従）。 */
    @Volatile private var fixedGainDb: Double? = null
    /** smooth = true なら現在値から数秒かけて滑らかに移る（再生中に解析が終わったとき）。 */
    fun fixGain(db: Float, smooth: Boolean = false) {
        if (!autoGain) return
        fixedGainDb = db.toDouble(); tGainDb = db.toDouble()
        if (!smooth) cGainDb = db.toDouble()
        publish()
    }

    /** 再生位置が飛んだとき（シーク）はフィルターの内部状態だけ消す。推定値は保つ。 */
    fun resetState() {
        hp.forEach { s -> s.forEach(Biquad::reset) }
        lp.forEach { s -> s.forEach(Biquad::reset) }
        lcLow.forEach(Biquad::reset); lcHigh.forEach(Biquad::reset)
        shaper.reset()
        limEnv = 1.0
    }

    /** x（インターリーブの float, ±1）をその場で処理する。userGain はアプリ内音量（線形）。 */
    fun process(x: FloatArray, frames: Int, userGain: Float) {
        updateLoudComp(userGain)
        val lcOn = lcAtten > 0.05
        // イヤホン・ヘッドホンの音色はクロスフィードを含むので、ここでは重ねない
        val cfOn = crossfeed && ch == 2 && !tone.phones
        val t = tone
        shaper.configure(t)
        val toneOn = !t.isFlat
        var p = 0
        for (i in 0 until frames) {
            push(mono(x, i))
            if (subPos == 0) { updateFilters(); blockGain = 10.0.pow(cGainDb / 20) }
            subPos = (subPos + 1) % SUB
            val g = blockGain * userGain
            for (c in 0 until ch) {
                var y = x[p + c].toDouble()
                y = hp[c][0].process(y); y = hp[c][1].process(y)
                y = lp[c][0].process(y); y = lp[c][1].process(y)
                if (lcOn) { y = lcLow[c].process(y); y = lcHigh[c].process(y) }
                frameBuf[c] = y
            }
            if (toneOn) shaper.process(frameBuf)
            if (cfOn) cf.process(frameBuf)
            var peak = 0.0
            for (c in 0 until ch) {
                val y = frameBuf[c] * g
                frameBuf[c] = y
                val a = if (y < 0) -y else y
                if (a > peak) peak = a
            }
            // リミッター：超えそうなら即座に下げ、0.15 秒かけて戻す
            val want = if (peak * limEnv > CEIL) CEIL / peak else 1.0
            limEnv = if (want < limEnv) want else want - (want - limEnv) * limRelease
            for (c in 0 until ch) x[p + c] = (frameBuf[c] * limEnv).toFloat()
            p += ch
        }
        publish()
    }

    private fun mono(x: FloatArray, i: Int): Double {
        var s = 0.0
        val base = i * ch
        for (c in 0 until ch) s += x[base + c]
        return s / ch
    }

    private fun push(v: Double) {
        ring[ringPos] = v
        ringPos = (ringPos + 1) % N
        if (filled < N) filled++
        if (++sinceHop >= HOP && filled == N) {
            sinceHop = 0
            analyze()
        }
    }

    private fun analyze() {
        for (i in 0 until N) {
            re[i] = ring[(ringPos + i) % N] * window[i]
            im[i] = 0.0
        }
        fft.transform(re, im)
        // 下見中は単純平均、再生中は約 3 秒の指数平均
        blocks++
        val a = if (!primed) 1.0 / blocks else 0.03
        val norm = 2.0 / (N * winPow)
        for (k in 1 until N / 2) {
            val pw = (re[k] * re[k] + im[k] * im[k]) * norm
            spec[k] += (pw - spec[k]) * a
        }
        updateTargets()
    }

    private fun db(p: Double) = 10 * log10(p + 1e-20)
    private fun avgDb(k: Int, w: Int): Double {
        var s = 0.0; var n = 0
        for (j in maxOf(1, k - w)..minOf(N / 2 - 1, k + w)) { s += spec[j]; n++ }
        return db(s / n)
    }

    private fun updateTargets() {
        val k500 = (500 / binHz).toInt(); val k4k = (4000 / binHz).toInt()
        var mid = 0.0
        for (k in k500..k4k) mid += spec[k]
        val ref = db(mid / (k4k - k500 + 1))
        if (ref < -110) return // ほぼ無音区間では推定を更新しない

        // 上端：最上部から下へ探して、基準 −60 dB を初めて超える所
        var hiEdge = nyq
        var k = N / 2 - 3
        val kMinHi = (4000 / binHz).toInt()
        while (k > kMinHi && avgDb(k, 2) < ref - 60) k--
        if (k < N / 2 - 3) hiEdge = (k + 2) * binHz
        tHi = if (hiEdge > nyq * 0.9) nyq else (hiEdge * 1.05).coerceAtMost(nyq * 0.95)

        // 下端：20Hz から上へ探して、基準 −35 dB を初めて超える所（20Hz 未満は音楽として扱わず常に除去）
        var kl = maxOf(1, (20 / binHz).toInt())
        val kMaxLo = (200 / binHz).toInt()
        while (kl < kMaxLo && avgDb(kl, 1) < ref - 35) kl++
        tLo = (kl * binHz * 0.7).coerceIn(18.0, 80.0)

        // ラウドネス（K 特性に近い重み付き平均二乗）
        var loud = 0.0
        for (j in 1 until N / 2) loud += spec[j] * kWeight[j]
        // 再生中の概算ラウドネス（BS.1770 と同じ基準に寄せる：チャンネル合計のエネルギー）
        val estLufs = -0.691 + db(loud * ch)
        tGainDb = when {
            !autoGain -> 0.0
            // 連続可変はピークを知らないので、持ち上げは +6 dB まで（リミッターのかけ過ぎを防ぐ）
            else -> fixedGainDb ?: (TARGET_LUFS - estLufs).coerceIn(-15.0, 6.0)
        }
    }

    /** SUB フレームごとに現在値を目標へ寄せ、変化があれば係数を作り直す（ジッパーノイズ防止）。 */
    /**
     * 小音量時のラウドネス補償。アプリ内音量 0 dB を基準（≒ 80 phon）とし、下げた分 A dB に応じて
     * 低域シェルフ（180 Hz）を A × 0.3 dB（最大 +12 dB）、高域シェルフ（10 kHz）を A × 0.04 dB（最大 +2 dB）持ち上げる。
     * 係数は ISO 226:2003 の等ラウドネス曲線から必要量を計算し、その 7 割を目安に当てはめたもの（全量補償はこもりやすい）。
     */
    private fun updateLoudComp(userGain: Float) {
        val a = if (!loudComp || userGain <= 0f) 0.0 else (-20 * log10(userGain.toDouble())).coerceIn(0.0, 60.0)
        if (kotlin.math.abs(a - lcAtten) < 0.1) return
        lcAtten = a
        val low = minOf(a * 0.3, 12.0, a)
        val high = minOf(a * 0.04, 2.0)
        for (c in 0 until ch) {
            lcLow[c].lowShelf(180.0, fs.toDouble(), low)
            lcHigh[c].highShelf(10_000.0, fs.toDouble(), high)
        }
        loudCompDb = low.toFloat()
    }

    private fun updateFilters() {
        val kf = 1 - exp(-SUB / (fs * 1.5))   // 帯域：時定数 1.5 秒（対数軸で補間）
        val kg = 1 - exp(-SUB / (fs * 2.5))   // 音量：時定数 2.5 秒（解析完了時の移行もこの速さで滑らかに）
        cLo = exp(ln(cLo) + (ln(tLo) - ln(cLo)) * kf)
        cHi = exp(ln(cHi) + (ln(tHi) - ln(cHi)) * kf)
        cGainDb += (tGainDb - cGainDb) * kg
        if (appliedLo < 0 || kotlin.math.abs(cLo / appliedLo - 1) > 0.002) {
            for (c in 0 until ch) for (s in 0..1) if (bandLimit) hp[c][s].highPass(cLo, fs.toDouble(), q4[s]) else hp[c][s].bypass()
            appliedLo = cLo
        }
        if (appliedHi < 0 || kotlin.math.abs(cHi / appliedHi - 1) > 0.002) {
            val bypass = !bandLimit || cHi >= nyq * 0.94
            for (c in 0 until ch) for (s in 0..1) if (bypass) lp[c][s].bypass() else lp[c][s].lowPass(cHi, fs.toDouble(), q4[s])
            appliedHi = cHi
        }
    }

    private fun publish() {
        loHz = cLo.toFloat()
        hiHz = if (cHi >= nyq * 0.94) 0f else cHi.toFloat()
        gainDb = cGainDb.toFloat()
    }

    /** ITU-R BS.1770 の K 特性（高域 +4 dB シェルフ＋低域カット）の振幅特性を簡略近似した重み（パワー）。 */
    private fun kWeighting(f: Double): Double {
        if (f < 1) return 0.0
        val hp = (f / 38.0).pow(4).let { it / (1 + it) }            // 低域カット
        val shelf = 1 + 1.585 * (f / 1700.0).pow(2).let { it / (1 + it) } // 高域 +4 dB
        return hp * shelf
    }
}

/** 2 次 IIR（RBJ 方式、転置直接形 II）。係数を途中で変えても破綻しにくい。 */
class Biquad {
    private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
    private var z1 = 0.0; private var z2 = 0.0

    fun lowPass(fc: Double, fs: Double, q: Double) {
        val w = 2 * PI * fc / fs; val cs = cos(w); val al = sin(w) / (2 * q); val a0 = 1 + al
        b0 = (1 - cs) / 2 / a0; b1 = (1 - cs) / a0; b2 = b0; a1 = -2 * cs / a0; a2 = (1 - al) / a0
    }

    fun highPass(fc: Double, fs: Double, q: Double) {
        val w = 2 * PI * fc / fs; val cs = cos(w); val al = sin(w) / (2 * q); val a0 = 1 + al
        b0 = (1 + cs) / 2 / a0; b1 = -(1 + cs) / a0; b2 = b0; a1 = -2 * cs / a0; a2 = (1 - al) / a0
    }

    /** RBJ のオールパス（振幅は平坦、位相だけ回す）。 */
    fun allPass(fc: Double, fs: Double, q: Double) {
        val w = 2 * PI * fc / fs; val cs = cos(w); val al = sin(w) / (2 * q); val a0 = 1 + al
        set((1 - al) / a0, -2 * cs / a0, 1.0, -2 * cs / a0, (1 - al) / a0)
    }

    fun bypass() { b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0 }

    /** RBJ のピーキング（fc を中心に gainDb 増減、幅は q）。 */
    fun peaking(fc: Double, fs: Double, gainDb: Double, q: Double) {
        val a = 10.0.pow(gainDb / 40); val w = 2 * PI * fc / fs; val cs = cos(w); val al = sin(w) / (2 * q)
        val a0 = 1 + al / a
        set((1 + al * a) / a0, -2 * cs / a0, (1 - al * a) / a0, -2 * cs / a0, (1 - al / a) / a0)
    }

    /** RBJ のバンドパス（中心での利得 0 dB）。 */
    fun bandPass(fc: Double, fs: Double, q: Double) {
        val w = 2 * PI * fc / fs; val cs = cos(w); val al = sin(w) / (2 * q); val a0 = 1 + al
        set(al / a0, 0.0, -al / a0, -2 * cs / a0, (1 - al) / a0)
    }

    /** RBJ のシェルフ（傾き S = 1）。gainDb はシェルフ側の増減量。 */
    fun lowShelf(fc: Double, fs: Double, gainDb: Double) = shelf(fc, fs, gainDb, low = true)
    fun highShelf(fc: Double, fs: Double, gainDb: Double) = shelf(fc, fs, gainDb, low = false)

    private fun shelf(fc: Double, fs: Double, gainDb: Double, low: Boolean) {
        val a = 10.0.pow(gainDb / 40); val w = 2 * PI * fc / fs; val cs = cos(w); val sn = sin(w)
        val al = sn / 2 * kotlin.math.sqrt(2.0) // S = 1
        val sa = 2 * kotlin.math.sqrt(a) * al
        val (nb0, nb1, nb2, na0, na1, na2) = if (low) Six(
            a * ((a + 1) - (a - 1) * cs + sa), 2 * a * ((a - 1) - (a + 1) * cs), a * ((a + 1) - (a - 1) * cs - sa),
            (a + 1) + (a - 1) * cs + sa, -2 * ((a - 1) + (a + 1) * cs), (a + 1) + (a - 1) * cs - sa,
        ) else Six(
            a * ((a + 1) + (a - 1) * cs + sa), -2 * a * ((a - 1) + (a + 1) * cs), a * ((a + 1) + (a - 1) * cs - sa),
            (a + 1) - (a - 1) * cs + sa, 2 * ((a - 1) - (a + 1) * cs), (a + 1) - (a - 1) * cs - sa,
        )
        set(nb0 / na0, nb1 / na0, nb2 / na0, na1 / na0, na2 / na0)
    }

    private data class Six(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double)
    fun set(nb0: Double, nb1: Double, nb2: Double, na1: Double, na2: Double) { b0 = nb0; b1 = nb1; b2 = nb2; a1 = na1; a2 = na2 }
    fun reset() { z1 = 0.0; z2 = 0.0 }

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

/**
 * ヘッドホン用クロスフィード（Bauer 方式。bs2b の既定値：700 Hz / 4.5 dB）。
 * 反対側の耳にも低めの音が少し遅れて届くスピーカー再生を近似し、左右に極端に振られた音の「頭の中で鳴る」感じを和らげる。
 * 直接音：高域を相対的に持ち上げる 1 次フィルター、交差音：700 Hz の 1 次ローパス。
 */
class Crossfeed(fs: Int) {
    private val a0Lo: Double; private val b1Lo: Double
    private val a0Hi: Double; private val a1Hi: Double; private val b1Hi: Double
    private val gain: Double
    private var loL = 0.0; private var loR = 0.0
    private var hiL = 0.0; private var hiR = 0.0
    private var inL = 0.0; private var inR = 0.0

    init {
        val fcut = 700.0; val feed = 4.5
        val gbLo = feed * -5 / 6 - 3; val gbHi = feed / 6 - 3
        val gLo = 10.0.pow(gbLo / 20); val gHi = 1 - 10.0.pow(gbHi / 20)
        val fcHi = fcut * 2.0.pow((gbLo - 20 * log10(gHi)) / 12)
        val x = exp(-2 * PI * fcut / fs); a0Lo = gLo * (1 - x); b1Lo = x
        val xh = exp(-2 * PI * fcHi / fs); a0Hi = 1 - gHi * (1 - xh); a1Hi = -xh; b1Hi = xh
        gain = 1 / (1 - gHi + gLo)
    }

    /** f[0] = 左, f[1] = 右 をその場で処理する。 */
    fun process(f: DoubleArray) {
        val l = f[0]; val r = f[1]
        loL = a0Lo * l + b1Lo * loL
        loR = a0Lo * r + b1Lo * loR
        hiL = a0Hi * l + a1Hi * inL + b1Hi * hiL
        hiR = a0Hi * r + a1Hi * inR + b1Hi * hiR
        inL = l; inR = r
        f[0] = (hiL + loR) * gain
        f[1] = (hiR + loL) * gain
    }
}

/** 基数 2 の FFT（その場計算）。 */
class Fft(private val n: Int) {
    private val rev = IntArray(n)
    private val cosT = DoubleArray(n / 2) { cos(2 * PI * it / n) }
    private val sinT = DoubleArray(n / 2) { -sin(2 * PI * it / n) }

    init {
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) rev[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun transform(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2; val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val l = j + half
                    val tr = re[l] * cosT[k] - im[l] * sinT[k]
                    val ti = re[l] * sinT[k] + im[l] * cosT[k]
                    re[l] = re[j] - tr; im[l] = im[j] - ti
                    re[j] += tr; im[j] += ti
                    k += step
                }
                start += size
            }
            size *= 2
        }
    }
}

/** PCM バイト列 ⇔ float（±1）の変換。 */
object PcmCodec {
    /** 戻り値はサンプル数（フレーム数 × チャンネル数）。 */
    fun toFloat(b: ByteArray, n: Int, f: PcmFormat, out: FloatArray): Int {
        val count = n / f.bytesPerSample
        var p = 0
        when (f.encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> for (i in 0 until count) {
                out[i] = ((b[p].toInt() and 0xFF) or (b[p + 1].toInt() shl 8)).toShort() / 32768f; p += 2
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> for (i in 0 until count) {
                out[i] = ((b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or (b[p + 2].toInt() shl 16)) / 8_388_608f; p += 3
            }
            AudioFormat.ENCODING_PCM_32BIT -> for (i in 0 until count) {
                out[i] = (int32(b, p) / 2_147_483_648.0).toFloat(); p += 4
            }
            AudioFormat.ENCODING_PCM_FLOAT -> for (i in 0 until count) {
                out[i] = java.lang.Float.intBitsToFloat(int32(b, p)); p += 4
            }
            AudioFormat.ENCODING_PCM_8BIT -> for (i in 0 until count) {
                out[i] = ((b[p].toInt() and 0xFF) - 128) / 128f; p += 1
            }
        }
        return count
    }

    private var seed = 0x1234567
    private fun tpdf(): Float { // 三角分布ディザ（±1 LSB）
        var x = seed; x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); seed = x
        var y = x; y = y xor (y shl 13); y = y xor (y ushr 17); y = y xor (y shl 5); seed = y
        return ((x ushr 8) + (y ushr 8)) / 16_777_216f - 1f
    }

    /**
     * 戻り値はバイト数。尺度は toFloat と同じ 2 のべき乗（16bit なら 32768）なので、値を変えていなければ
     * 16bit → float → 16bit / 24bit は元の値に正確に戻る（24bit への拡張は下位に 0 が並ぶだけ）。
     * dither = true のときだけ、16bit へ量子化するときに TPDF ディザを加える（音量・処理で値を変えたとき）。
     */
    fun fromFloat(x: FloatArray, count: Int, f: PcmFormat, out: ByteArray, dither: Boolean = true, q: Quantizer16? = null): Int {
        var p = 0
        when (f.encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> if (dither && q != null) {
                // ノイズシェーピング付きディザ（無音ではディザを止める）
                for (i in 0 until count) { val v = q.sample(i % f.channels, x[i] * 32768.0); out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); p += 2 }
            } else for (i in 0 until count) {
                val v = (x[i] * 32768f + (if (dither) tpdf() else 0f)).roundToInt().coerceIn(-32768, 32767)
                out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); p += 2
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> for (i in 0 until count) {
                val v = (x[i] * 8_388_608f).roundToInt().coerceIn(-8_388_608, 8_388_607)
                out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); out[p + 2] = (v shr 16).toByte(); p += 3
            }
            AudioFormat.ENCODING_PCM_32BIT -> for (i in 0 until count) {
                val v = (x[i] * 2_147_483_648.0).roundToLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                put32(out, p, v); p += 4
            }
            AudioFormat.ENCODING_PCM_FLOAT -> for (i in 0 until count) { put32(out, p, java.lang.Float.floatToRawIntBits(x[i])); p += 4 }
            AudioFormat.ENCODING_PCM_8BIT -> for (i in 0 until count) {
                out[p] = ((x[i] * 128f).roundToInt().coerceIn(-128, 127) + 128).toByte(); p += 1
            }
        }
        return p
    }

    /**
     * from の値を to で表したとき、値が一切変わらないか（同じ形式、整数のビット数を増やす、16/24bit 整数 → float）。
     * 「加工なし」の表示とディザの要否に使う。
     */
    fun lossless(from: PcmFormat, to: PcmFormat): Boolean {
        if (from.sampleRate != to.sampleRate || from.channels != to.channels) return false
        if (from.encoding == to.encoding) return true
        val ints = listOf(AudioFormat.ENCODING_PCM_8BIT, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_32BIT)
        return when {
            from.encoding in ints && to.encoding in ints -> to.bytesPerSample >= from.bytesPerSample
            to.encoding == AudioFormat.ENCODING_PCM_FLOAT -> from.bytesPerSample in 1..3 && from.encoding != AudioFormat.ENCODING_PCM_FLOAT
            else -> false
        }
    }

    private fun int32(b: ByteArray, p: Int) =
        (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or ((b[p + 2].toInt() and 0xFF) shl 16) or (b[p + 3].toInt() shl 24)

    private fun put32(o: ByteArray, p: Int, v: Int) {
        o[p] = v.toByte(); o[p + 1] = (v shr 8).toByte(); o[p + 2] = (v shr 16).toByte(); o[p + 3] = (v shr 24).toByte()
    }

}

/**
 * 16bit への量子化（ディザ）。1 本の再生につき 1 つ作り、チャンネルごとに状態を持つ。
 * 16bit しか受けない DAC で音量を下げる・音色をかけると、値を丸めるために ±1 LSB の TPDF ディザを足す。
 * 平らなディザは全帯域に −96 dBFS ほどの「サー」を出し、感度の高いイヤホンで DAC の音量を最大にすると聞こえる。
 *  1) ノイズシェーピング：丸めの誤差を 9 次の誤差帰還で耳の鈍い 15 kHz 以上へ追い出す
 *     （Lipshitz・Vanderkooy・Wannamaker の E 特性フィルター。100 Hz〜6 kHz で −12〜−25 dB、その分 15 kHz 以上が上がる）。
 *     44.1 / 48 kHz 用に作られた係数なので、それより高いサンプルレートでは平らな TPDF のまま（帯域が広く、可聴帯の雑音は元から少ない）
 *  2) 無音ではディザを止める：入力が 50 ms 以上 0.5 LSB 未満（曲間・曲の頭と終わり）のときは、ちょうど 0 を出す
 */
class Quantizer16(private val ch: Int, sampleRate: Int) {
    private val shape = sampleRate <= 50_000
    private val h = doubleArrayOf(2.412, -3.370, 3.937, -4.174, 3.353, -2.205, 1.281, -0.569, 0.0847)
    private val e = Array(ch) { DoubleArray(9) }
    private val pos = IntArray(ch)
    private val gateLen = (sampleRate * 0.05).toInt()
    private val quiet = IntArray(ch)
    private var seed = 0x2F6B3A91

    private fun rnd(): Double { var x = seed; x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); seed = x; return (x ushr 8) / 16_777_216.0 }

    /** v は LSB 単位（16bit の値）。戻り値は丸めた 16bit の値。 */
    fun sample(c: Int, v: Double): Int {
        if (v > -0.5 && v < 0.5) { if (quiet[c] < gateLen) quiet[c]++ } else quiet[c] = 0
        val hist = e[c]
        if (quiet[c] >= gateLen) { hist.fill(0.0); return 0 }
        var u = v
        if (shape) { var k = pos[c]; for (j in 0 until 9) { u -= h[j] * hist[k]; k = if (k == 8) 0 else k + 1 } }
        val y = Math.round(u + rnd() - rnd()).toInt().coerceIn(-32768, 32767)
        if (shape) { pos[c] = if (pos[c] == 0) 8 else pos[c] - 1; hist[pos[c]] = (y - u).coerceIn(-4.0, 4.0) }
        return y
    }
}
