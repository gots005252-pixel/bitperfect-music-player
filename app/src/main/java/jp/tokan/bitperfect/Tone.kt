package jp.tokan.bitperfect

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 音色（カセット・レコード・真空管）とイコライザー（低音・高音・声の明瞭化）の設定。
 * 初期値はすべてオフ。オフのままなら処理系は何もしない（加工なしの判定にも含まれる）。
 */
data class ToneSettings(
    val character: String = OFF,  // OFF / CASSETTE / VINYL / TUBE（どれか 1 つ）
    val bassDb: Int = 0,          // 低音（105 Hz 以下のシェルフ）−12〜+12 dB
    val trebleDb: Int = 0,        // 高音（8 kHz 以上のシェルフ）−12〜+12 dB
    val vocal: Boolean = false,   // 声の明瞭化（3 kHz 付近を +3 dB、250 Hz 付近を −1.5 dB）
    val noise: Boolean = true,    // カセットのヒス・レコードの針音も再現する
) {
    val isFlat: Boolean get() = character == OFF && bassDb == 0 && trebleDb == 0 && !vocal

    /** 記録・処理の状態表示用（英語。画面では部分ごとに訳す）。 */
    fun parts(): List<String> = buildList {
        when (character) {
            CASSETTE -> add(if (noise) "Cassette" else "Cassette (no hiss)")
            VINYL -> add(if (noise) "Vinyl" else "Vinyl (no crackle)")
            TUBE -> add("Tube")
        }
        if (bassDb != 0) add("Bass ${signed(bassDb)} dB")
        if (trebleDb != 0) add("Treble ${signed(trebleDb)} dB")
        if (vocal) add("Vocal clarity")
    }

    companion object {
        const val OFF = "off"
        const val CASSETTE = "cassette"
        const val VINYL = "vinyl"
        const val TUBE = "tube"
        val characters = listOf(OFF, CASSETTE, VINYL, TUBE)
        const val MAX_DB = 12
        fun signed(v: Int) = if (v > 0) "+$v" else "−${-v}"
    }
}

/**
 * ToneSettings を実際の音に当てる処理（1 フレームずつ、64bit 浮動小数点）。
 * 係数は設定が変わったときだけ作り直す。configure と process は同じスレッド（書き込みスレッド）から呼ぶ。
 *
 * 音色の作り方（どれも小さな音では元の音量のまま＝傾き 1、大きな音ほど色が付く）：
 * ・カセット：テープの低域の盛り上がり（ヘッドバンプ 70 Hz）、高域の減衰（自己減磁・13 kHz 付近から）、
 *   高域ほど早く飽和する磁気飽和（強調 → 飽和 → 戻し）、回転むら（ワウ 0.6 Hz・フラッター 7 Hz の揺れ）、テープヒス。
 * ・レコード：低域のモノラル化（カッティングの決まりどおり 150 Hz 以下）、左右の分離 約 25 dB、
 *   中低域のふくらみ、16 kHz 付近からの高域減衰、内周の偶数次ひずみ、盤面ノイズと針のパチパチ音。
 * ・真空管：三極管のような非対称の飽和（2 次高調波が主）、低域のわずかなふくらみと、出力トランスのなだらかな高域減衰。
 */
class ToneShaper(private val fs: Int, private val ch: Int) {
    private var cur: ToneSettings? = null
    private val nyq = fs / 2.0
    private fun f(hz: Double) = min(hz, nyq * 0.9) // 低いサンプルレートでも成り立つように

    // ---- イコライザー ----
    private val bass = Array(ch) { Biquad() }
    private val treble = Array(ch) { Biquad() }
    private val presence = Array(ch) { Biquad() }
    private val mud = Array(ch) { Biquad() }
    private var preGain = 1.0 // 持ち上げた分だけ先に下げる（音割れ防止）

    // ---- 音色：非線形の前後の固定フィルター（チャンネルごと）----
    private var before: Array<Array<Biquad>> = emptyArray()
    private var after: Array<Array<Biquad>> = emptyArray()
    private val emph = Array(ch) { Biquad() }     // カセット：飽和の前の高域強調
    private val deemph = Array(ch) { Biquad() }   // カセット：飽和の後の戻し
    private val dc = Array(ch) { Biquad() }       // 偶数次ひずみで生じる直流を除く

    // ---- カセット：回転むら（揺れる遅延）----
    private val ringLen = Integer.highestOneBit((fs * 0.008).toInt().coerceAtLeast(64)) * 2
    private val ring = Array(ch) { DoubleArray(ringLen) }
    private var ringPos = 0
    private val baseDelay = fs * 0.002
    private val wowDepth = 0.0006 / (2 * PI * 0.6) * fs     // 0.06 %（0.6 Hz）
    private val flutterDepth = 0.0004 / (2 * PI * 7.0) * fs // 0.04 %（7 Hz）
    private var wowPhase = 0.0; private var flutterPhase = 0.0; private var wowRate = 0.6

    // ---- ノイズ ----
    private var seed = 0x13579BDF
    private val hissLevel = 10.0.pow(-68 / 20.0) * 1.73   // 約 −68 dBFS（一様乱数の実効値 1/√3 を補正）
    private val surfaceLevel = 10.0.pow(-72 / 20.0) * 1.73
    private val surfaceLp = DoubleArray(ch)
    private val surfaceA = exp(-2 * PI * 2500.0 / fs)
    private val surfaceGain = sqrt((1 + surfaceA) / (1 - surfaceA)) // 1 次ローパスで下がる実効値を戻す
    private val crackle = Array(ch) { Biquad() }
    private var clickEnv = 0.0; private var clickAmp = 0.0; private var clickPan = 0.5
    private val clickDecay = exp(-1.0 / (0.00025 * fs))

    // ---- レコード：低域モノラル化 ----
    private val sideHp = Biquad()

    // ---- 真空管（−6 dBFS の正弦波で 2 次高調波 約 −27 dB、−18 dBFS で約 −45 dB）----
    private val tubeK = 1.0; private val tubeB = 0.2
    private val tubeTb = tanh(tubeK * tubeB)

    /** 設定を当てる（変わったときだけ係数を作り直す）。 */
    fun configure(t: ToneSettings) {
        if (t == cur) return
        val characterChanged = t.character != cur?.character
        cur = t
        val fsd = fs.toDouble()
        for (c in 0 until ch) {
            bass[c].lowShelf(105.0, fsd, t.bassDb.toDouble())
            treble[c].highShelf(f(8000.0), fsd, t.trebleDb.toDouble())
            presence[c].peaking(f(3000.0), fsd, 3.0, 0.9)
            mud[c].peaking(250.0, fsd, -1.5, 0.8)
        }
        val boost = listOf(t.bassDb.toDouble(), t.trebleDb.toDouble(), if (t.vocal) 3.0 else 0.0).maxOrNull()!!.coerceAtLeast(0.0)
        preGain = 10.0.pow(-boost / 20)
        if (!characterChanged) return
        // 音色の固定フィルター
        fun chain(vararg mk: (Biquad) -> Unit) = Array(ch) { Array(mk.size) { i -> Biquad().also(mk[i]) } }
        when (t.character) {
            ToneSettings.CASSETTE -> {
                before = chain({ it.highPass(25.0, fsd, 0.707) }, { it.peaking(70.0, fsd, 1.5, 1.0) })
                after = chain({ it.highShelf(f(6000.0), fsd, -1.5) }, { it.lowPass(f(13_000.0), fsd, 0.6) })
                for (c in 0 until ch) { emph[c].highShelf(f(3000.0), fsd, 4.0); deemph[c].highShelf(f(3000.0), fsd, -4.0) }
            }
            ToneSettings.VINYL -> {
                before = chain({ it.highPass(20.0, fsd, 0.707) }, { it.peaking(180.0, fsd, 1.0, 0.7) })
                after = chain({ it.highShelf(f(10_000.0), fsd, -1.0) }, { it.lowPass(f(16_500.0), fsd, 0.7) })
                sideHp.highPass(150.0, fsd, 0.707)
                for (c in 0 until ch) crackle[c].bandPass(f(2500.0), fsd, 1.0)
            }
            ToneSettings.TUBE -> {
                before = chain({ it.lowShelf(120.0, fsd, 1.0) })
                after = chain({ it.highShelf(f(9000.0), fsd, -1.2) }, { it.lowPass(f(21_000.0), fsd, 0.6) })
            }
            else -> { before = emptyArray(); after = emptyArray() }
        }
        for (c in 0 until ch) dc[c].highPass(8.0, fsd, 0.707)
        reset()
    }

    /** シーク時などに内部状態だけ消す。 */
    fun reset() {
        bass.forEach(Biquad::reset); treble.forEach(Biquad::reset); presence.forEach(Biquad::reset); mud.forEach(Biquad::reset)
        before.forEach { it.forEach(Biquad::reset) }; after.forEach { it.forEach(Biquad::reset) }
        emph.forEach(Biquad::reset); deemph.forEach(Biquad::reset); dc.forEach(Biquad::reset); crackle.forEach(Biquad::reset)
        sideHp.reset(); ring.forEach { it.fill(0.0) }; surfaceLp.fill(0.0); clickEnv = 0.0
    }

    /** 1 フレーム（全チャンネル）をその場で処理する。 */
    fun process(x: DoubleArray) {
        val t = cur ?: return
        if (t.isFlat) return
        if (t.bassDb != 0 || t.trebleDb != 0 || t.vocal) for (c in 0 until ch) {
            var y = x[c] * preGain
            if (t.bassDb != 0) y = bass[c].process(y)
            if (t.trebleDb != 0) y = treble[c].process(y)
            if (t.vocal) { y = mud[c].process(y); y = presence[c].process(y) }
            x[c] = y
        }
        when (t.character) {
            ToneSettings.CASSETTE -> cassette(x, t.noise)
            ToneSettings.VINYL -> vinyl(x, t.noise)
            ToneSettings.TUBE -> tube(x)
        }
    }

    private fun rnd(): Double { // xorshift32 → [-1, 1)
        var s = seed; s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5); seed = s
        return s / 2_147_483_648.0
    }

    private fun cassette(x: DoubleArray, noise: Boolean) {
        // 回転むら：全チャンネル共通の揺れで読み出し位置をずらす（ワウの速さもゆっくり揺らぐ）
        wowRate += (0.6 - wowRate) * 1e-5 + rnd() * 2e-5
        wowPhase += 2 * PI * wowRate / fs; if (wowPhase > 2 * PI) wowPhase -= 2 * PI
        flutterPhase += 2 * PI * 7.0 / fs; if (flutterPhase > 2 * PI) flutterPhase -= 2 * PI
        val d = baseDelay + wowDepth * sin(wowPhase) + flutterDepth * sin(flutterPhase)
        val di = d.toInt(); val frac = d - di
        val mask = ringLen - 1
        for (c in 0 until ch) {
            val r = ring[c]
            r[ringPos] = x[c]
            val a = r[(ringPos - di) and mask]; val b = r[(ringPos - di - 1) and mask]
            var y = a + (b - a) * frac
            for (bq in before[c]) y = bq.process(y)
            if (noise) y += rnd() * hissLevel // ヒスも高域減衰を通るので、テープらしい色になる
            // 磁気飽和：高域を強調してから飽和させ、戻す（高域ほど早く頭打ちになる）
            y = emph[c].process(y)
            y = tanh(y * 0.8) / 0.8
            y = deemph[c].process(y)
            for (bq in after[c]) y = bq.process(y)
            x[c] = y
        }
        ringPos = (ringPos + 1) and mask
    }

    private fun vinyl(x: DoubleArray, noise: Boolean) {
        if (ch >= 2) {
            // 150 Hz 以下はモノラル、左右の分離は約 25 dB
            val m = (x[0] + x[1]) * 0.5
            val s = sideHp.process((x[0] - x[1]) * 0.5) * 0.89
            x[0] = m + s; x[1] = m - s
        }
        // 針のパチパチ：平均で毎秒 4 回の小さな音、まれに大きめの音（左右どちらかに寄る）
        if (noise) {
            val u = (rnd() + 1) * 0.5
            if (u < 4.0 / fs) { clickAmp = 10.0.pow((-55 + 20 * (rnd() + 1) * 0.5) / 20) * (if (rnd() > 0) 1 else -1); clickEnv = 1.0; clickPan = (rnd() + 1) * 0.5 }
            else if (u > 1 - 0.15 / fs) { clickAmp = 10.0.pow(-32 / 20.0) * (if (rnd() > 0) 1 else -1); clickEnv = 1.0; clickPan = (rnd() + 1) * 0.5 }
        }
        val click = clickAmp * clickEnv
        clickEnv *= clickDecay
        for (c in 0 until ch) {
            var y = x[c]
            for (bq in before[c]) y = bq.process(y)
            // 内周のような偶数次ひずみ（ごくわずか）
            y = dc[c].process(y + 0.03 * y * y)
            if (noise) {
                surfaceLp[c] = rnd() * surfaceLevel * surfaceGain * (1 - surfaceA) + surfaceA * surfaceLp[c]
                val w = if (ch >= 2) (if (c == 0) 1 - clickPan else clickPan) * 2 else 1.0
                y += surfaceLp[c] + crackle[c].process(click * w)
            }
            for (bq in after[c]) y = bq.process(y)
            x[c] = y
        }
    }

    private fun tube(x: DoubleArray) {
        for (c in 0 until ch) {
            var y = x[c]
            for (bq in before[c]) y = bq.process(y)
            // 非対称の飽和（小さな音では傾き 1、2 次高調波が主）
            y = (tanh(tubeK * (y + tubeB)) - tubeTb) / (tubeK * (1 - tubeTb * tubeTb))
            y = dc[c].process(y)
            for (bq in after[c]) y = bq.process(y)
            x[c] = y
        }
    }
}
