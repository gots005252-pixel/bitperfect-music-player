package jp.tokan.bitperfect

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * 音色（カセット・レコード・真空管）と声の明瞭化の設定（再生画面のボタンで切り替える）。
 * 初期値はすべてオフ。オフのままなら処理系は何もしない（加工なしの判定にも含まれる）。
 */
data class ToneSettings(
    val character: String = OFF,  // OFF / CASSETTE / VINYL / TUBE（どれか 1 つ）
    val vocal: Boolean = false,   // 声の明瞭化
    val noise: Boolean = true,    // カセットのヒス・レコードの盤面ノイズと針音も再現する
    val mono: Boolean = false,    // モノラル（左右を混ぜて両方から同じ音を出す）
) {
    val isFlat: Boolean get() = character == OFF && !vocal && !mono

    /** 記録・処理の状態表示用（英語。画面では部分ごとに訳す）。 */
    fun parts(): List<String> = buildList {
        when (character) {
            CASSETTE -> add(if (noise) "Cassette" else "Cassette (no hiss)")
            VINYL -> add(if (noise) "Vinyl" else "Vinyl (no crackle)")
            TUBE -> add("Tube")
        }
        if (vocal) add("Vocal clarity")
        if (mono) add("Mono")
    }

    companion object {
        const val OFF = "off"
        const val CASSETTE = "cassette"
        const val VINYL = "vinyl"
        const val TUBE = "tube"
        val characters = listOf(OFF, CASSETTE, VINYL, TUBE)
    }
}

/**
 * ToneSettings を実際の音に当てる処理（1 フレームずつ、64bit 浮動小数点）。
 * 係数は設定が変わったときだけ作り直す。configure と process は同じスレッド（書き込みスレッド）から呼ぶ。
 *
 * 値は実機の仕様・測定値のうち「普及機の、はっきり分かる側」に合わせ、数値モデルで確かめてある（各定数のコメント）。
 * デジタルとの対応：テープの MOL（3 次高調波 3%）＝ −6 dBFS、レコードの +12 dB 溝 ＝ −2 dBFS、真空管アンプの定格出力 ＝ 0 dBFS。
 *
 * 個体差（vary）：実物は 1 本ごと・1 枚ごと・1 台ごとに状態が違うので、曲ごとに決まった乱数で値を範囲内でばらつかせる
 * （同じ曲は毎回同じ「テープ・盤・アンプ」になり、シークしても変わらない）。範囲は各定数のコメント。
 */
class ToneShaper(private val fs: Int, private val ch: Int) {
    private val monoMix = MonoMixer(fs.toDouble())
    private var cur: ToneSettings? = null
    private val fsd = fs.toDouble()
    private fun f(hz: Double) = min(hz, fs / 2.0 * 0.9) // 低いサンプルレートでも成り立つように
    /** 白色雑音は帯域が広いほど、1 サンプルあたりの量が同じでも聞こえる帯域の量が減る。44.1 kHz と同じ聞こえ方にそろえる */
    private val noiseScale = sqrt(fs / 44_100.0)

    // ---------------- 声の明瞭化（放送のプレゼンス補正の考え方：明瞭度に効く 3 kHz 付近を +5 dB、こもる 250 Hz 付近を −2 dB）
    private val presence = Array(ch) { Biquad().apply { peaking(f(3000.0), fsd, 5.0, 1.0) } }
    private val mud = Array(ch) { Biquad().apply { peaking(250.0, fsd, -2.0, 0.8) } }
    private val vocalPre = 10.0.pow(-3.0 / 20)

    // ---------------- 回転むら（カセット・レコード共通）：揺れる遅延で音程をわずかに上下させる
    private val ringLen = Integer.highestOneBit((fs * 0.008).toInt().coerceAtLeast(64)) * 2
    private val ring = Array(ch) { DoubleArray(ringLen) }
    private var ringPos = 0
    private val baseDelay = fs * 0.002
    private var p1 = 0.0; private var p2 = 0.0; private var rate1 = 1.0
    private var hz1 = 1.0; private var dev1 = 0.0; private var hz2 = 1.0; private var dev2 = 0.0

    // ---------------- カセット（ベルト駆動の普及型ウォークマン＋ノーマル（Type I）テープ、ノイズリダクションなし）
    // 周波数特性：−3 dB が 約 30 Hz と 約 11 kHz、14 kHz で 約 −6 dB。ヘッドバンプ 70 Hz で +2 dB
    private val casHp = Array(ch) { Biquad().apply { highPass(30.0, fsd, 0.707) } }
    private val casBump = Array(ch) { Biquad() }   // vary：60〜80 Hz、+1.5〜+3 dB
    private val casErase = Array(ch) { Biquad().apply { highShelf(f(6000.0), fsd, -2.0) } }
    private val casLp = Array(ch) { Biquad().apply { lowPass(f(13_500.0), fsd, 0.707) } }
    // 録音の高域強調＝再生の時定数 120 µs（1326 Hz）の逆。高域ほど先に飽和する（10 kHz は 約 15 dB 早い）
    private val casEmph = Array(ch) { Biquad().apply { shelf1(1326.0, f(17_000.0), fsd) } }
    private val casDeemph = Array(ch) { Biquad().apply { shelf1(f(17_000.0), 1326.0, fsd) } }
    private var casDrive = 1.38      // 315 Hz・−6 dBFS で 3 次高調波 3%（MOL の定義）。vary：録音レベル 0〜+4 dB 高め（家庭での録音・ダビング）
    private var hissAmp = 6.53e-3 * noiseScale  // 6.53e-3 で A 特性 −60 dBFS。vary：−58〜−52 dBFS(A)（Type I・NR なし S/N 46〜52 dB、ダビングで +3 dB）
    // アジマス（ヘッドの傾き）のずれ：トラック幅 w の上下で読み取りの時刻が w·tanθ / v ずれ、その幅で平均される（高域が sinc 状に落ちる）。
    // w = 0.61 mm、v = 47.6 mm/s。vary：θ = 8〜14 分（別の機械で録ったテープでよくある量）→ 30〜52 µs。ほかの損失と合わせ −3 dB が 約 8〜6.5 kHz。
    // テープの走行で傾きが揺れる（±15%、0.3〜1.5 Hz）ので、高域がゆらゆら変わる
    private val azLen = Integer.highestOneBit((fs * 0.0002).toInt().coerceAtLeast(8)) * 2
    private val azRing = Array(ch) { DoubleArray(azLen) }
    private var azPos = 0; private var azTau = 0.0; private var azHz = 0.8; private var azPh = 0.0
    // ドロップアウト（磁性体の欠け・テープの浮き）：vary で毎分 1〜6 回、深さ 1.5〜6 dB（高域は全量、低域は半分）、30〜200 ms
    private var dropRate = 0.0; private var dropRemain = 0; private var dropDepth = 1.0; private var dropG = 1.0
    private val dropSplit = Array(ch) { Biquad().apply { lowPass(f(2000.0), fsd, 0.707) } }
    private val dropSmooth = exp(-1.0 / (0.005 * fs))

    // ---------------- レコード（普及型プレーヤー＋ MM カートリッジ、聴き込んだ盤）
    private val sideHp = Biquad().apply { highPass(150.0, fsd, 0.707) }        // 150 Hz 以下はモノラル（カッティングの慣例）
    private val sideHs = Biquad().apply { highShelf(f(5000.0), fsd, -1.75) }  // 左右の分離：1 kHz で 22 dB、10 kHz で 15 dB
    private val sideGain = 0.853
    private val vinDcM = Biquad().apply { highPass(8.0, fsd, 0.707) }
    private val vinDcS = Biquad().apply { highPass(8.0, fsd, 0.707) }
    // 2 次ひずみ：外周で横振動（左右同相）は +12 dB の溝で 約 1.6%、縦振動（左右逆相）は 約 4%（縦方向はひずみやすい）。
    // 内周ほど溝の速さが落ちてひずむ（外周 146 mm と内周 60 mm で速さ 2.4 倍）→ vary：曲の盤上の位置 inner = 1〜2.4 倍
    private val h2LateralBase = 0.04; private val h2VerticalBase = 0.10
    private var inner = 1.0
    // トレーシングひずみ：針先が細かい溝を追い切れず、3 kHz 以上（サ行・シンバル）が濁る。内周ほど強い（2 次 約 1.5%×inner、−12 dBFS の高域）
    private val traceHp = Array(2) { Biquad().apply { highPass(f(3000.0), fsd, 0.707) } }
    private val traceK = 0.12
    // 個体差：フォノイコライザーの RIAA 偏差 ±1 dB（200 Hz 以下）
    private val vinRiaa = Array(ch) { Biquad() }
    private val vinHp = Array(ch) { Biquad().apply { highPass(20.0, fsd, 0.707) } }              // サブソニック
    private val vinInner = Array(ch) { Biquad() }   // 内周の高域損失：10 kHz 以上 −1.5 dB × inner
    private val vinTip = Array(ch) { Biquad().apply { peaking(f(16_000.0), fsd, 2.5, 1.5) } }   // 針先の質量による高域の山
    private val surfaceA = exp(-2 * PI * 2500.0 / fs)
    private var surfaceAmp = 3.26e-3 * noiseScale   // 3.26e-3 で盤面ノイズ −62 dBFS。vary：盤の傷み具合で −64〜−54 dBFS
    private var crackRate = 6.0; private var crackLo = -50.0; private var popRate = 0.3; private var popDb = -24.0
    private val surfaceLp = DoubleArray(ch)
    private val crackle = Array(ch) { Biquad().apply { bandPass(f(2500.0), fsd, 1.0) } }
    private var clickEnv = 0.0; private var clickAmp = 0.0; private var clickPan = 0.5
    private val clickDecay = exp(-1.0 / (0.00025 * fs))

    // ---------------- 真空管（シングル三極管アンプ、出力インピーダンス 約 2.5 Ω で一般的なスピーカーを鳴らしたとき）
    // 2 次高調波（ドライブ段＋出力段）：−20 dBFS で 約 3%、−12 で 約 7%、−6 で 約 13%、0 dBFS で 約 19%（3 次 4%）。
    // Stereophile の SE300B 測定で定格付近 H2 約 20% に合わせ、レベルに比例して下がる形。vary：真空管の個体差で ±15〜20%
    private val tubeK = 1.15; private var tubeB = 0.48
    private var tubeTb = tanh(tubeK * tubeB)
    // 電源の電圧降下（整流管とチョーク）：大きな音が続くと最大 約 1 dB 音が詰まる（20 ms で効き 300 ms で戻る）。vary ±30%
    private var sagK = 0.345; private var sagEnv = 0.0
    private val sagAtt = exp(-1.0 / (0.020 * fs)); private val sagRel = exp(-1.0 / (0.300 * fs))
    // 出力トランスの鉄心の飽和：低音（70 Hz 以下）ほどひずむ。30 Hz・−6 dBFS で 3 次 約 2.5〜5%。vary 1.3〜1.8
    private val tubeLow = Array(ch) { Biquad().apply { lowPass(70.0, fsd, 0.707) } }
    private var coreK = 1.5
    private val tubeHp = Array(ch) { Biquad().apply { highPass(25.0, fsd, 0.707) } }            // 出力トランスの低域
    private val tubeBump = Array(ch) { Biquad() }   // スピーカーの共振で持ち上がる低域：55 Hz +2.2 dB。vary：+1.5〜+3 dB
    private val tubeHs = Array(ch) { Biquad().apply { highShelf(f(6000.0), fsd, 1.7) } }       // ボイスコイルのインピーダンス上昇
    private val tubeLp = Array(ch) { Biquad().apply { lowPass(f(20_000.0), fsd, 0.6) } }        // 出力トランスの高域
    private val tubeDc = Array(ch) { Biquad().apply { highPass(8.0, fsd, 0.707) } }

    private var seed = 0x13579BDF
    private val frame = DoubleArray(ch)
    private var casWfV = 1.0; private var vinEccV = 1.0

    /** 曲ごとの個体差を決める（key が同じなら同じ値）。 */
    fun vary(key: Long) {
        var h = key * -0x61c8864680b583ebL + 0x2545F4914F6CDD1DL
        fun u(): Double { h = h xor (h ushr 33); h *= -0x4b47d5a1b5f5a6e3L; h = h xor (h ushr 29); return (h ushr 11) / 9.007199254740992E15 }
        fun r(a: Double, b: Double) = a + (b - a) * u()
        // カセット
        casBump.forEach { it.peaking(r(60.0, 80.0), fsd, r(1.5, 3.0), 1.0) }
        casDrive = 1.38 * 10.0.pow(r(0.0, 4.0) / 20)
        hissAmp = 6.53e-3 * noiseScale * 10.0.pow((60 + r(-58.0, -52.0)) / 20)
        val theta = r(8.0, 14.0) / 60 * PI / 180
        azTau = 0.61e-3 * tan(theta) / 47.6e-3 * fs
        dropRate = r(1.0, 6.0) / 60
        val casWf = r(1.4, 2.2) // 0.2% × → 0.28〜0.44% WRMS（普及型ポータブル・カーステレオの仕様 0.3〜0.5%）
        // レコード
        inner = r(1.0, 2.4)
        vinInner.forEach { it.highShelf(f(10_000.0), fsd, -1.5 * inner) }
        val riaa = r(-1.0, 1.0); vinRiaa.forEach { it.lowShelf(200.0, fsd, riaa) }
        val wear = u()  // 0＝きれいな盤 〜 1＝傷んだ盤
        surfaceAmp = 3.26e-3 * noiseScale * 10.0.pow((62 + (-64 + 10 * wear)) / 20)
        crackRate = 3 + 17 * wear; crackLo = -52 + 6 * wear; popRate = 0.1 + 0.7 * wear; popDb = r(-30.0, -18.0)
        val vinEcc = r(0.5, 1.33) // 偏心 ±0.15〜0.4%（中心穴のずれ）
        // 真空管
        tubeB = 0.48 * r(0.85, 1.2); tubeTb = tanh(tubeK * tubeB)
        sagK = 0.345 * r(0.7, 1.3)
        coreK = r(1.3, 1.8)
        tubeBump.forEach { it.peaking(55.0, fsd, r(1.5, 3.0), 1.4) }
        casWfV = casWf; vinEccV = vinEcc
        applyWobble()
    }
    private fun applyWobble() {
        when (cur?.character) {
            // 基準：ワウ ±0.35%（0.7 Hz）、フラッター ±0.30%（6.5 Hz）→ 0.2% WRMS。これを個体差で 1.4〜2.2 倍
            ToneSettings.CASSETTE -> { hz1 = 0.7; dev1 = 0.0035 * casWfV; hz2 = 6.5; dev2 = 0.0030 * casWfV }
            // 偏心 ±0.3%（33⅓ 回転＝0.556 Hz）× 0.5〜1.33、ベルトのフラッター ±0.08%（9 Hz）
            ToneSettings.VINYL -> { hz1 = 0.556; dev1 = 0.003 * vinEccV; hz2 = 9.0; dev2 = 0.0008 }
            else -> { dev1 = 0.0; dev2 = 0.0 }
        }
        rate1 = hz1
    }

    /** 設定を当てる（音色が変わったときは内部状態を消して切り替える）。 */
    fun configure(t: ToneSettings) {
        if (t == cur) return
        val changed = t.character != cur?.character
        cur = t
        if (changed) { applyWobble(); reset() }
    }

    fun reset() {
        listOf(presence, mud, casHp, casBump, casErase, casLp, casEmph, casDeemph, vinHp, vinInner, vinTip, crackle,
            tubeHp, tubeBump, tubeHs, tubeLp, tubeDc, dropSplit, vinRiaa, traceHp, tubeLow).forEach { a -> a.forEach(Biquad::reset) }
        sideHp.reset(); sideHs.reset(); vinDcM.reset(); vinDcS.reset()
        ring.forEach { it.fill(0.0) }; surfaceLp.fill(0.0); clickEnv = 0.0; monoMix.reset()
        azRing.forEach { it.fill(0.0) }; dropRemain = 0; dropG = 1.0; sagEnv = 0.0
    }

    /** 1 フレーム（全チャンネル）をその場で処理する。 */
    fun process(x: DoubleArray) {
        val t = cur ?: return
        if (t.isFlat) return
        if (t.vocal) for (c in 0 until ch) x[c] = presence[c].process(mud[c].process(x[c] * vocalPre))
        when (t.character) {
            ToneSettings.CASSETTE -> { wobble(x); cassette(x, t.noise) }
            ToneSettings.VINYL -> { wobble(x); vinyl(x, t.noise) }
            ToneSettings.TUBE -> tube(x)
        }
        // モノラル：最後に左右を混ぜる（音色のノイズ・針音も左右同じになる）
        if (t.mono && ch >= 2) { val m = monoMix.process(x[0], x[1]); x[0] = m; x[1] = m }
    }


    private fun rnd(): Double { // xorshift32 → [-1, 1)
        var s = seed; s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5); seed = s
        return s / 2_147_483_648.0
    }

    /** 回転むら：全チャンネル共通の揺れで読み出し位置をずらす（遅い揺れの速さもわずかにふらつかせる）。 */
    private fun wobble(x: DoubleArray) {
        rate1 += (hz1 - rate1) * 2e-5 + rnd() * 4e-5
        p1 += 2 * PI * rate1 / fs; if (p1 > 2 * PI) p1 -= 2 * PI
        p2 += 2 * PI * hz2 / fs; if (p2 > 2 * PI) p2 -= 2 * PI
        // 音程の変化の割合 dev は、遅延の振幅 dev / (2π f) 秒に当たる
        val d = baseDelay + dev1 / (2 * PI * hz1) * fs * sin(p1) + dev2 / (2 * PI * hz2) * fs * sin(p2)
        val di = d.toInt(); val frac = d - di
        val mask = ringLen - 1
        for (c in 0 until ch) {
            val r = ring[c]
            r[ringPos] = x[c]
            val a = r[(ringPos - di) and mask]; val b = r[(ringPos - di - 1) and mask]
            x[c] = a + (b - a) * frac
        }
        ringPos = (ringPos + 1) and mask
    }

    private fun cassette(x: DoubleArray, noise: Boolean) {
        // アジマスの揺れ：ゆっくりした乱れ（0.3〜1.5 Hz 程度）で ±15%
        azHz = (azHz + rnd() * 2e-4).coerceIn(0.3, 1.5)
        azPh += 2 * PI * azHz / fs; if (azPh > 2 * PI) azPh -= 2 * PI
        val azWander = sin(azPh)
        val len = (azTau * (1 + 0.15 * azWander)).coerceIn(1.0, azLen - 2.0)
        val n = len.toInt(); val frac = len - n
        // ドロップアウト
        if (dropRemain > 0) dropRemain-- else if ((rnd() + 1) * 0.5 < dropRate / fs) {
            dropRemain = (fs * (0.03 + 0.17 * (rnd() + 1) * 0.5)).toInt(); dropDepth = 10.0.pow(-(1.5 + 4.5 * (rnd() + 1) * 0.5) / 20)
        }
        val dTarget = if (dropRemain > 0) dropDepth else 1.0
        dropG = dTarget + (dropG - dTarget) * dropSmooth
        val dLow = sqrt(dropG)
        for (c in 0 until ch) {
            // アジマス：直近 len サンプル分の平均（端数は直線で）
            val r = azRing[c]; r[azPos] = x[c]
            var acc = 0.0
            for (k in 0 until n) acc += r[(azPos - k) and (azLen - 1)]
            acc += frac * r[(azPos - n) and (azLen - 1)]
            var y = casBump[c].process(casHp[c].process(acc / len))
            // 磁気飽和：録音の高域強調 → 飽和 →（テープ上でヒスが乗る）→ 再生の 120 µs 補正
            y = casEmph[c].process(y)
            y = tanh(casDrive * y) / casDrive
            if (noise) y += rnd() * hissAmp
            y = casDeemph[c].process(y)
            y = casLp[c].process(casErase[c].process(y))
            if (dropG < 0.9999) { val lo = dropSplit[c].process(y); y = lo * dLow + (y - lo) * dropG } else dropSplit[c].process(y)
            x[c] = y
        }
        azPos = (azPos + 1) and (azLen - 1)
    }

    private fun vinyl(x: DoubleArray, noise: Boolean) {
        if (ch >= 2) {
            // 左右を和（横振動）と差（縦振動）に分け、縦の方を強くひずませる。差は 150 Hz 以下を消し（モノラル）、分離を狭める
            var m = (x[0] + x[1]) * 0.5
            var s = (x[0] - x[1]) * 0.5
            val hf = traceHp[0].process(m)
            m = vinDcM.process(m + h2LateralBase * inner * m * m + traceK * inner * hf * hf)
            s = vinDcS.process(s + h2VerticalBase * inner * s * s)
            s = sideHs.process(sideHp.process(s)) * sideGain
            x[0] = m + s; x[1] = m - s
        } else if (ch == 1) {
            val hf = traceHp[0].process(x[0])
            x[0] = vinDcM.process(x[0] + h2LateralBase * inner * x[0] * x[0] + traceK * inner * hf * hf)
        }
        // 針音：小さな音（毎秒 3〜20 回、−52〜−28 dBFS）と、まれな大きめの音（毎秒 0.1〜0.8 回、−34〜−14 dBFS）。盤の傷み具合で増える。左右どちらかに寄る
        if (noise) {
            val u = (rnd() + 1) * 0.5
            if (u < crackRate / fs) { clickAmp = 10.0.pow((crackLo + 18 * (rnd() + 1) * 0.5) / 20) * (if (rnd() > 0) 1 else -1); clickEnv = 1.0; clickPan = (rnd() + 1) * 0.5 }
            else if (u > 1 - popRate / fs) { clickAmp = 10.0.pow((popDb + 4 * rnd()) / 20) * (if (rnd() > 0) 1 else -1); clickEnv = 1.0; clickPan = (rnd() + 1) * 0.5 }
        }
        val click = clickAmp * clickEnv
        clickEnv *= clickDecay
        for (c in 0 until ch) {
            var y = vinTip[c].process(vinInner[c].process(vinRiaa[c].process(vinHp[c].process(x[c]))))
            if (noise) {
                surfaceLp[c] = rnd() * surfaceAmp * (1 - surfaceA) + surfaceA * surfaceLp[c]
                val w = if (ch >= 2 && c < 2) (if (c == 0) 1 - clickPan else clickPan) * 2 else 1.0
                y += surfaceLp[c] + crackle[c].process(click * w)
            }
            x[c] = y
        }
    }

    private fun tube(x: DoubleArray) {
        var pk = 0.0
        for (c in 0 until ch) { val a = if (x[c] < 0) -x[c] else x[c]; if (a > pk) pk = a }
        val p2 = pk * pk * 0.5 // 正弦波の平均パワー相当
        sagEnv = p2 + (sagEnv - p2) * (if (p2 > sagEnv) sagAtt else sagRel)
        val sag = 1 / (1 + sagK * sqrt(sagEnv))
        for (c in 0 until ch) {
            // 非対称の飽和（小さな音では傾き 1、2 次高調波が主）
            var y = x[c] * sag
            // 出力トランスの低域の飽和（対称＝3 次）
            val lo = tubeLow[c].process(y)
            y += tanh(coreK * lo) / coreK - lo
            y = (tanh(tubeK * (y + tubeB)) - tubeTb) / (tubeK * (1 - tubeTb * tubeTb))
            y = tubeDc[c].process(y)
            x[c] = tubeLp[c].process(tubeHs[c].process(tubeBump[c].process(tubeHp[c].process(y))))
        }
    }

    init { vary(0L) }

    // ---------------- アンプへ送るとき（LocalServer）用：float の塊をその場で処理し、0 dBFS を超えないように抑える
    private var limEnv = 1.0
    private val limRelease = exp(-1.0 / (0.15 * fs))

    /** x（インターリーブ、±1）を frames フレーム分処理する。リミッター付き（音色で持ち上がった分の音割れ防止）。 */
    fun processBlock(x: FloatArray, frames: Int, t: ToneSettings) {
        configure(t)
        var p = 0
        for (i in 0 until frames) {
            for (c in 0 until ch) frame[c] = x[p + c].toDouble()
            process(frame)
            var peak = 0.0
            for (c in 0 until ch) { val a = if (frame[c] < 0) -frame[c] else frame[c]; if (a > peak) peak = a }
            val want = if (peak * limEnv > 1.0) 1.0 / peak else 1.0
            limEnv = if (want < limEnv) want else want - (want - limEnv) * limRelease
            for (c in 0 until ch) x[p + c] = (frame[c] * limEnv).toFloat()
            p += ch
        }
    }
}

/** 音色の個体差を決める曲ごとの鍵（スマホで再生してもアンプへ送っても同じ値になる）。 */
fun toneKey(uri: android.net.Uri): Long = uri.toString().fold(1125899906842597L) { h, c -> 31 * h + c.code }

/** 1 次のシェルフ（零点 zeroHz・極 poleHz、直流で 0 dB）。テープの 120 µs のような時定数の補正に使う。 */
fun Biquad.shelf1(zeroHz: Double, poleHz: Double, fs: Double) {
    val k = 2 * fs
    val wz = k * tan(PI * zeroHz / fs); val wp = k * tan(PI * poleHz / fs)
    val a0 = 1 + k / wp
    set((1 + k / wz) / a0, (1 - k / wz) / a0, 0.0, (1 - k / wp) / a0, 0.0)
}

/**
 * 聴感上の違和感が少ないモノラル化。
 * 単純な (L+R)/2 だと、左右で違う音（片側だけの楽器・広がった残響）は 3 dB 小さくなり、
 * 左右で時間差のある録音（離れたマイク）は特定の周波数が打ち消し合って音がこもる（くし形フィルター）。
 * そこで M=(L+R)/2 を 5 帯域（200 / 600 / 1800 / 5000 Hz の 4 次リンクウィッツ・ライリーで分割、合計すると平坦）に分け、
 * 帯域ごとに「左右の平均パワー」と「M のパワー」の比で M を持ち上げ、元のステレオと同じ大きさに戻す。
 *  - 中央の音（L=R）：補正 0 dB（そのまま）
 *  - 片側だけの音・無相関の残響：+3 dB で元の大きさに戻る
 *  - 打ち消し合った帯域：最大 +6 dB まで（完全に逆相の成分は元に戻せない。持ち上げ過ぎるとノイズが目立つため上限を設ける）
 * パワーは 40 ms、補正量は dB で 80 ms かけて滑らかに動かすので、音量が揺れる「ポンピング」を感じにくい。
 * 出力は左右に同じ信号なので、スピーカーの左右の干渉やハウリングのような響きは生じない。
 */
class MonoMixer(private val fs: Double) {
    private val xo = doubleArrayOf(200.0, 600.0, 1800.0, 5000.0)
    private val nb = xo.size + 1
    // M 用：LR4（バターワース 2 段）の LP/HP と、下側の帯域に上側の分割点の位相をそろえるオールパス
    private val mLp = Array(xo.size) { i -> Array(2) { Biquad().apply { lowPass(xo[i], fs, SQ) } } }
    private val mHp = Array(xo.size) { i -> Array(2) { Biquad().apply { highPass(xo[i], fs, SQ) } } }
    private val mAp = Array(xo.size) { i -> Array(xo.size - 1 - i) { j -> Biquad().apply { allPass(xo[i + 1 + j], fs, SQ) } } }
    // S 用：パワーを測るだけなので位相合わせは不要
    private val sLp = Array(xo.size) { i -> Array(2) { Biquad().apply { lowPass(xo[i], fs, SQ) } } }
    private val sHp = Array(xo.size) { i -> Array(2) { Biquad().apply { highPass(xo[i], fs, SQ) } } }
    private val pm = DoubleArray(nb); private val ps = DoubleArray(nb); private val gdb = DoubleArray(nb)
    private val mb = DoubleArray(nb); private val sb = DoubleArray(nb)
    private val aPow = exp(-1.0 / (0.040 * fs)); private val aGain = exp(-1.0 / (0.080 * fs))

    fun reset() {
        listOf(mLp, mHp, mAp, sLp, sHp).forEach { a -> a.forEach { b -> b.forEach(Biquad::reset) } }
        pm.fill(0.0); ps.fill(0.0); gdb.fill(0.0)
    }

    private fun split(x: Double, lp: Array<Array<Biquad>>, hp: Array<Array<Biquad>>, ap: Array<Array<Biquad>>?, out: DoubleArray) {
        var rest = x
        for (i in xo.indices) {
            var l = lp[i][1].process(lp[i][0].process(rest))
            if (ap != null) for (a in ap[i]) l = a.process(l)
            out[i] = l
            rest = hp[i][1].process(hp[i][0].process(rest))
        }
        out[xo.size] = rest
    }

    fun process(l: Double, r: Double): Double {
        split((l + r) * 0.5, mLp, mHp, mAp, mb)
        split((l - r) * 0.5, sLp, sHp, null, sb)
        var y = 0.0
        for (b in 0 until nb) {
            pm[b] = mb[b] * mb[b] + (pm[b] - mb[b] * mb[b]) * aPow
            ps[b] = sb[b] * sb[b] + (ps[b] - sb[b] * sb[b]) * aPow
            // 10·log10((PM+PS)/PM) = 必要な持ち上げ量（dB）。0〜+6 dB に制限
            val want = (10 * log10((pm[b] + ps[b] + EPS) / (pm[b] + EPS))).coerceIn(0.0, MAX_DB)
            gdb[b] = want + (gdb[b] - want) * aGain
            y += mb[b] * 10.0.pow(gdb[b] / 20)
        }
        return y
    }

    private companion object {
        const val SQ = 0.7071067811865476
        const val MAX_DB = 6.0
        const val EPS = 1e-12
    }
}
