package jp.tokan.bitperfect

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * 音色の設定（再生画面のボタン）。4 つの欄から 1 つずつ選ぶ。
 *  - 音源：原音・AM ラジオ・FM ラジオ・カセットテープ・レコード（音が「どこから来たか」）
 *  - アンプ：原音・ラジカセ・カーオーディオ・真空管アンプ（音を「何で鳴らしたか」）
 *  - スピーカー：ステレオ・モノラル・イヤホン・ヘッドホン（何で聴くか）
 *  - ボーカル：原音・カラオケ（中央の歌声を消す）・ガイド（歌声を約 8 dB だけ残す。ウォークマンの「効果弱」に相当、版182〜）
 * 初期値はすべて原音。原音のままなら処理系は何もしない（加工なしの判定にも含まれる）。
 */
data class ToneSettings(
    val source: String = ORIGINAL,
    val amp: String = ORIGINAL,
    val speaker: String = STEREO,
    val karaoke: Boolean = false,
    /** カラオケのとき、歌声を聞き取れる程度に残す（ガイドボーカル）。karaoke が false なら意味を持たない。 */
    val karaokeGuide: Boolean = false,
) {
    val mono: Boolean get() = speaker == MONO
    val phones: Boolean get() = speaker == EARPHONES || speaker == HEADPHONES
    val isFlat: Boolean get() = source == ORIGINAL && amp == ORIGINAL && speaker == STEREO && !karaoke

    /** 記録・処理の状態表示用（英語。画面では部分ごとに訳す）。 */
    fun parts(): List<String> = buildList {
        sourceLabel(source)?.let(::add)
        ampLabel(amp)?.let(::add)
        speakerLabel(speaker)?.let(::add)
        if (karaoke) add(if (karaokeGuide) "Karaoke (guide vocal)" else "Karaoke")
    }

    companion object {
        const val ORIGINAL = "original"
        const val AM = "am"; const val FM = "fm"; const val CASSETTE = "cassette"; const val VINYL = "vinyl"; const val BAND = "band20k"
        const val BOOMBOX = "boombox"; const val CAR = "car"; const val TUBE = "tube"
        val sources = listOf(ORIGINAL, BAND, AM, FM, CASSETTE, VINYL)
        val amps = listOf(ORIGINAL, BOOMBOX, CAR, TUBE)
        const val STEREO = "stereo"; const val MONO = "mono"; const val EARPHONES = "earphones"; const val HEADPHONES = "headphones"
        val speakers = listOf(STEREO, MONO, EARPHONES, HEADPHONES)
        fun speakerLabel(v: String) = when (v) { MONO -> "Mono"; EARPHONES -> "Earphones"; HEADPHONES -> "Headphones"; else -> null }
        fun sourceLabel(v: String) = when (v) { BAND -> "20 Hz–20 kHz"; AM -> "AM radio"; FM -> "FM radio"; CASSETTE -> "Cassette"; VINYL -> "Vinyl"; else -> null }
        fun ampLabel(v: String) = when (v) { BOOMBOX -> "Boombox"; CAR -> "Car audio"; TUBE -> "Tube amp"; else -> null }
    }
}

/**
 * ToneSettings を実際の音に当てる処理（1 フレームずつ、64bit 浮動小数点）。順番は カラオケ → 音源 → アンプ → スピーカー。
 * configure と process は同じスレッド（書き込みスレッド）から呼ぶ。
 *
 * 音源は「単なるイコライジング」ではなく、当時の代表的な製品・規格の信号の通り道を順にたどる：
 *  - AM：放送局の音声処理（強い自動音量調整＋リミッター）→ 送信の音声帯域 100 Hz〜7.5 kHz（日本の中波）→
 *        変調の −100% で切れる（搬送波が途切れる）→ 受信機の中間周波フィルター（455 kHz セラミック）で 2.6〜4 kHz →
 *        包絡線検波のひずみ → 雑音・空電・フェージング（受信機の AGC で、電波が弱まると雑音が上がる）
 *  - FM：放送局の音声処理（Optimod-FM 型：自動音量調整・リミッター・50 µs の高域強調に合わせた高域リミッター）→
 *        15 kHz で帯域制限 → 受信機のステレオ分離 25〜40 dB → ステレオ雑音（L−R 側に多い、50 µs 補正後の三角雑音）
 *  - カセット：ラジカセで録音（ALC＝自動録音レベル。BA3306 型の時定数：効き 4.7 kΩ×22 µF ≈ 0.1 秒、戻り 1 MΩ×22 µF ≈ 22 秒）→
 *        ノーマル（Type I）テープの磁気飽和・ヒス・変調雑音 → 再生ヘッドのアジマスずれ・ギャップ損失 → 回転むら・ドロップアウト
 *  - レコード：普及型プレーヤー＋MM カートリッジ、聴き込んだ盤（ひずみ・針音・盤面ノイズ・ランブル・偏心）
 * アンプはスピーカーまで含めた鳴り方（ラジカセ：Sony CFS-W301（1987）の 10 cm フルレンジ・80 Hz〜10 kHz・1.7 W/ch（10%）、
 * カーオーディオ：16 cm ドアスピーカー・車室の低音の盛り上がり・右ハンドルの運転席で聴く左右の距離差、真空管：シングル 300B）。
 *
 * 個体差（vary）：実物は 1 本ごと・1 局ごと・1 台ごとに状態が違うので、曲ごとに決まった乱数で値を範囲内でばらつかせる
 * （同じ曲は毎回同じ「テープ・盤・電波・機械」になり、シークしても変わらない）。範囲は各定数のコメント。
 */
class ToneShaper(private val fs: Int, private val ch: Int) {
    private val monoMix = MonoMixer(fs.toDouble())
    private val karaoke = Karaoke(fs, ch)
    private var cur: ToneSettings? = null
    private val fsd = fs.toDouble()
    private fun f(hz: Double) = min(hz, fs / 2.0 * 0.9) // 低いサンプルレートでも成り立つように
    /** 白色雑音は帯域が広いほど、1 サンプルあたりの量が同じでも聞こえる帯域の量が減る。44.1 kHz と同じ聞こえ方にそろえる */
    private val noiseScale = sqrt(fs / 44_100.0)
    private fun bw4(fc: Double) = Array(2) { i -> Biquad().apply { lowPass(f(fc), fsd, if (i == 0) 0.5412 else 1.3066) } } // 4 次バターワース
    private fun Array<Biquad>.chain(x: Double): Double { var y = x; for (b in this) y = b.process(y); return y }
    private fun Biquad.chain1(x: Double) = process(x)

    // ---------------- 回転むら（カセット・レコード共通）：揺れる遅延で音程をわずかに上下させる
    private val ringLen = Integer.highestOneBit((fs * 0.008).toInt().coerceAtLeast(64)) * 2
    private val ring = Array(ch) { DoubleArray(ringLen) }
    private var ringPos = 0
    private val baseDelay = fs * 0.002
    private var p1 = 0.0; private var p2 = 0.0; private var rate1 = 1.0
    private var hz1 = 1.0; private var dev1 = 0.0; private var hz2 = 1.0; private var dev2 = 0.0

    // ================= 放送局の音声処理（AM・FM 共通、左右連動）
    // 自動音量調整（AGC）：0.4 秒の平均で目標へ。下げるのは 1 秒、上げるのは 4 秒。−50 dBFS 未満の無音では止める（ゲート）
    // リミッター：効き 2 ms・戻り 150 ms（Optimod 8000 の資料：10 dB の圧縮で約 2 ms）。最後に安全クリッパー
    private var agcPow = 0.0; private var agcDb = 0.0; private var limG = 1.0
    private val agcAvg = exp(-1.0 / (0.4 * fs)); private val agcDown = exp(-1.0 / (1.0 * fs)); private val agcUp = exp(-1.0 / (4.0 * fs))
    private val limAtt = exp(-1.0 / (0.002 * fs)); private val limRel = exp(-1.0 / (0.150 * fs))
    private var procDrive = 6.0  // vary：局の音作り（AM 8〜12 dB、FM 3〜8 dB をリミッターに押し込む）
    private val procHp = Array(ch) { Biquad().apply { highPass(30.0, fsd, 0.707) } }

    private fun broadcast(x: DoubleArray, n: Int, targetDb: Double) {
        var p = 0.0
        for (c in 0 until n) { x[c] = procHp[c].process(x[c]); p += x[c] * x[c] }
        p /= n
        agcPow = p + (agcPow - p) * agcAvg
        val lvl = 10 * log10(agcPow + 1e-12)
        if (lvl > -50) {
            val want = (targetDb - lvl).coerceIn(-12.0, 12.0)
            agcDb = want + (agcDb - want) * (if (want < agcDb) agcDown else agcUp)
        }
        val g = 10.0.pow((agcDb + procDrive) / 20)
        var pk = 0.0
        for (c in 0 until n) { x[c] *= g; val a = if (x[c] < 0) -x[c] else x[c]; if (a > pk) pk = a }
        val want = if (pk * limG > 0.9) 0.9 / pk else 1.0
        limG = if (want < limG) want + (limG - want) * limAtt else want + (limG - want) * limRel
        for (c in 0 until n) x[c] = softClip(x[c] * limG, 0.85, 1.0)
    }

    // ================= AM ラジオ
    private val amTx = bw4(7500.0)                                     // 送信の音声帯域（日本の中波 100 Hz〜7.5 kHz）
    private val amTxHp = Array(2) { Biquad().apply { highPass(100.0, fsd, 0.707) } }
    private var amIf = bw4(3200.0)                                     // vary：受信機の帯域 2.6〜4.0 kHz（ポータブル〜カーラジオ）
    private var amIfHz = 3200.0
    private val amDc = Biquad().apply { highPass(15.0, fsd, 0.707) }
    private var amSnr = 57.0                                           // vary：S/N 54〜60 dB（100% 変調基準。よく入る局）
    private var amFadeDb = 2.0                                         // vary：フェージングの深さ ±1〜2.5 dB
    private var fadeA = 0.0; private var fadeB = 0.0
    private val fadeLp = exp(-1.0 / (2.0 * fs))
    private var staticRate = 0.1; private var staticEnv = 0.0; private var staticAmp = 0.0  // 空電：毎秒 0.03〜0.15 回、−50〜−40 dB
    private val staticDecay = exp(-1.0 / (0.003 * fs))

    private fun amRadio(x: DoubleArray) {
        var m = 0.0; for (c in 0 until ch) m += x[c]; m /= ch                  // AM はモノラル
        frame1[0] = m; broadcast(frame1, 1, -16.0); m = frame1[0]
        m = amTx.chain(amTxHp.chain(m))
        // 変調：プラス側は 125% まで、マイナス側は −100%（搬送波が 0）で切れる
        m = if (m < -0.95) -0.95 - 0.05 * tanh((-m - 0.95) / 0.05) else min(m, 1.25)
        // 電波の強さ（ゆっくり揺れる）。受信機の AGC が音量をほぼ戻すので、弱まると相対的に雑音が上がる
        if ((rnd() + 1) * 0.5 < 0.3 / fs) fadeA = rnd()          // 平均 3 秒ごとに次の強さへ、2 秒かけて移る
        fadeB = fadeA + (fadeB - fadeA) * fadeLp
        val carrierDb = fadeB * amFadeDb
        val sigG = 10.0.pow(carrierDb * 0.1 / 20); val noiseG = 10.0.pow(-carrierDb * 0.9 / 20)
        if ((rnd() + 1) * 0.5 < staticRate / fs) { staticEnv = 1.0; staticAmp = 10.0.pow((-50 + 10 * (rnd() + 1) * 0.5) / 20) * (if (rnd() > 0) 1 else -1) }
        val st = staticAmp * staticEnv * rnd(); staticEnv *= staticDecay
        // 雑音は受信機のフィルターを通るので、帯域の広さから量を合わせる（100% 変調の正弦波 −3 dBFS が基準）
        val n = rnd() * amNoiseAmp * noiseG + st * noiseG
        var y = amIf.chain(m * sigG + n)
        y = amDc.process(y + 0.03 * y * y)                                    // 包絡線検波のひずみ（2 次 約 1.5%）
        for (c in 0 until ch) x[c] = y * 0.8
    }
    private var amNoiseAmp = 0.0
    private val frame1 = DoubleArray(1)

    // ================= FM ラジオ
    private val fmHfSplit = Array(ch) { Biquad().apply { lowPass(f(2500.0), fsd, 0.707) } }
    private val fmEmph = Array(ch) { Biquad().apply { shelf1(3183.0, f(20_000.0), fsd) } }   // 50 µs（日本の FM）
    private var fmHfG = 1.0
    private val fmHfAtt = exp(-1.0 / (0.003 * fs)); private val fmHfRel = exp(-1.0 / (0.015 * fs)) // Optimod：3 ms／15 ms
    private val fmLp = Array(ch) { bw4(15_000.0) }
    private var fmSep = 0.94                                           // vary：分離 25〜40 dB
    private var fmNoiseAmp = 0.0                                       // vary：ステレオ S/N 68〜74 dB
    private val fmNoiseHp = Biquad().apply { highPass1(3183.0, fsd) }  // 三角雑音 × 50 µs 補正 ＝ 3.2 kHz 以下で下がる形（近似）
    private val fmNoiseLp = bw4(15_000.0)
    // 版 149〜：FM 局の音作り（Optimod 系のプリセットの傾向）。低音を厚く、声の明るさ（3〜5 kHz）を前に、こもる 300 Hz を少し引く
    private val fmBass = Array(ch) { Biquad().apply { lowShelf(110.0, fsd, 3.5) } }
    private val fmMud = Array(ch) { Biquad().apply { peaking(300.0, fsd, -1.5, 0.9) } }
    private val fmPres = Array(ch) { Biquad().apply { peaking(f(4000.0), fsd, 2.5, 0.8) } }

    private fun fmRadio(x: DoubleArray) {
        for (c in 0 until ch) x[c] = fmPres[c].process(fmMud[c].process(fmBass[c].process(x[c])))
        broadcast(x, ch, -18.0)
        // 高域リミッター：50 µs で強調した高域が 100% 変調を超える分だけ、高域を下げる（大きな音でシンバルが引っ込む）
        var pk = 0.0
        for (c in 0 until ch) { val e = fmEmph[c].process(x[c]); val a = if (e < 0) -e else e; if (a > pk) pk = a }
        val want = if (pk > 1.0) 1.0 / pk else 1.0
        fmHfG = if (want < fmHfG) want + (fmHfG - want) * fmHfAtt else want + (fmHfG - want) * fmHfRel
        for (c in 0 until ch) { val lo = fmHfSplit[c].process(x[c]); x[c] = fmLp[c].chain(lo + (x[c] - lo) * fmHfG) }
        val ns = fmNoiseLp.chain(fmNoiseHp.process(rnd())) * fmNoiseAmp
        if (ch >= 2) {
            // 受信の分離と、局の処理でわずかに狭まる広がり（0.8）
            val m = (x[0] + x[1]) * 0.5; val s = (x[0] - x[1]) * 0.5 * fmSep * 0.8 + ns
            x[0] = m + s; x[1] = m - s
        } else x[0] += ns * 0.1
    }

    // ================= カセット（ラジカセで録ったノーマルテープを、ポータブルで再生）
    // ALC：検出は効き 0.1 秒・戻り 22 秒。入力は最大 +10 dB 持ち上げ、ピークを MOL 付近に抑える
    private var alcDet = 0.0
    private val alcAtt = exp(-1.0 / (0.1 * fs)); private val alcRel = exp(-1.0 / (22.0 * fs))
    private var alcThr = 0.5                                           // vary：ALC の設定レベル −2〜+3 dB
    private val alcG0 = 10.0.pow(10.0 / 20)
    private val casHp = Array(ch) { Biquad().apply { highPass(40.0, fsd, 0.707) } }
    private val casBump = Array(ch) { Biquad() }                       // vary：ヘッドバンプ 60〜80 Hz、+1.5〜+3 dB
    private val casRecLp = Array(ch) { Biquad() }                      // vary：ラジカセの録音再生帯域 9〜12 kHz（CFS-W301：80 Hz〜10 kHz）
    private val casErase = Array(ch) { Biquad().apply { highShelf(f(6000.0), fsd, -2.0) } }
    // 録音の高域強調＝再生の時定数 120 µs（1326 Hz）の逆。高域ほど先に飽和する（10 kHz は 約 15 dB 早い）
    private val casEmph = Array(ch) { Biquad().apply { shelf1(1326.0, f(17_000.0), fsd) } }
    private val casDeemph = Array(ch) { Biquad().apply { shelf1(f(17_000.0), 1326.0, fsd) } }
    private val casDrive = 1.38                                       // 315 Hz・−6 dBFS で 3 次高調波 3%（MOL の定義）
    private var hissAmp = 6.53e-3 * noiseScale                         // 6.53e-3 で A 特性 −60 dBFS。vary：−58〜−52 dBFS(A)
    private val modEnv = DoubleArray(ch); private val modA = exp(-1.0 / (0.005 * fs))
    private val modNoise = 10.0.pow(-42.0 / 20) * noiseScale          // 変調雑音：信号の大きさに比例（約 −42 dB）
    // アジマスずれ：トラック幅 0.61 mm の上下で読み取りの時刻が w·tanθ / v（v = 47.6 mm/s）ずれ、その幅で平均される。
    // vary：θ = 6〜12 分 → 22〜45 µs。走行で ±15%、0.3〜1.5 Hz で揺れる
    private val azLen = Integer.highestOneBit((fs * 0.0002).toInt().coerceAtLeast(8)) * 2
    private val azRing = Array(ch) { DoubleArray(azLen) }
    private var azPos = 0; private var azTau = 0.0; private var azHz = 0.8; private var azPh = 0.0
    // ドロップアウト：vary で毎分 1〜6 回、深さ 1.5〜6 dB（高域は全量、低域は半分）、30〜200 ms
    private var dropRate = 0.0; private var dropRemain = 0; private var dropDepth = 1.0; private var dropG = 1.0
    private val dropSplit = Array(ch) { Biquad().apply { lowPass(f(2000.0), fsd, 0.707) } }
    private val dropSmooth = exp(-1.0 / (0.005 * fs))
    private val casMakeup = 10.0.pow(3.0 / 20)

    private fun cassette(x: DoubleArray) {
        // 録音：ALC（左右連動）
        var pk = 0.0; for (c in 0 until ch) { val a = if (x[c] < 0) -x[c] else x[c]; if (a > pk) pk = a }
        val inPk = pk * alcG0
        alcDet = if (inPk > alcDet) inPk + (alcDet - inPk) * alcAtt else alcDet * alcRel
        val alc = alcG0 / maxOf(1.0, alcDet / alcThr)
        // 再生ヘッドの揺れ
        azHz = (azHz + rnd() * 2e-4).coerceIn(0.3, 1.5)
        azPh += 2 * PI * azHz / fs; if (azPh > 2 * PI) azPh -= 2 * PI
        val len = (azTau * (1 + 0.15 * sin(azPh))).coerceIn(1.0, azLen - 2.0)
        val nn = len.toInt(); val frac = len - nn
        if (dropRemain > 0) dropRemain-- else if ((rnd() + 1) * 0.5 < dropRate / fs) {
            dropRemain = (fs * (0.03 + 0.17 * (rnd() + 1) * 0.5)).toInt(); dropDepth = 10.0.pow(-(1.5 + 4.5 * (rnd() + 1) * 0.5) / 20)
        }
        val dT = if (dropRemain > 0) dropDepth else 1.0
        dropG = dT + (dropG - dT) * dropSmooth
        val dLow = sqrt(dropG)
        for (c in 0 until ch) {
            var y = casBump[c].process(casHp[c].process(x[c] * alc))
            // 磁気飽和：録音の高域強調 → 飽和 →（テープ上でヒスと変調雑音が乗る）→ 再生の 120 µs 補正
            y = casEmph[c].process(y)
            y = tanh(casDrive * y) / casDrive
            val a = if (y < 0) -y else y
            modEnv[c] = a + (modEnv[c] - a) * modA
            y += rnd() * (hissAmp + modEnv[c] * modNoise)
            y = casDeemph[c].process(y)
            // 再生ヘッド：アジマス（直近 len サンプル分の平均、端数は直線で）
            val r = azRing[c]; r[azPos] = y
            var acc = 0.0
            for (k in 0 until nn) acc += r[(azPos - k) and (azLen - 1)]
            acc += frac * r[(azPos - nn) and (azLen - 1)]
            y = casRecLp[c].process(casErase[c].process(acc / len))
            if (dropG < 0.9999) { val lo = dropSplit[c].process(y); y = lo * dLow + (y - lo) * dropG } else dropSplit[c].process(y)
            x[c] = y * casMakeup
        }
        azPos = (azPos + 1) and (azLen - 1)
    }

    // ================= レコード（普及型プレーヤー＋ MM カートリッジ、聴き込んだ盤）
    private val sideHp = Biquad().apply { highPass(150.0, fsd, 0.707) }        // 150 Hz 以下はモノラル（カッティングの慣例）
    private val sideHs = Biquad().apply { highShelf(f(5000.0), fsd, -2.5) }   // 左右の分離：1 kHz で 約 14 dB、10 kHz で 約 11 dB（普及型カートリッジ）
    private val sideGain = 0.80
    private val vinDcM = Biquad().apply { highPass(8.0, fsd, 0.707) }
    private val vinDcS = Biquad().apply { highPass(8.0, fsd, 0.707) }
    // 2 次ひずみ：外周で横振動 約 1.6%、縦振動 約 4%（+12 dB の溝）。内周ほど溝が遅くひずむ → vary：盤上の位置 inner = 1〜2.4 倍
    private val h2LateralBase = 0.04; private val h2VerticalBase = 0.10
    private var inner = 1.0
    private val traceHp = Biquad().apply { highPass(f(3000.0), fsd, 0.707) }   // トレーシングひずみ（サ行・シンバルが濁る）
    private val traceK = 0.12
    private val vinRiaa = Array(ch) { Biquad() }                              // フォノイコライザーの偏差 ±1 dB（200 Hz 以下）
    private val vinHp = Array(ch) { Biquad().apply { highPass(20.0, fsd, 0.707) } }
    private val vinInner = Array(ch) { Biquad() }                             // 内周の高域損失：10 kHz 以上 −1.5 dB × inner
    private val vinTip = Array(ch) { Biquad().apply { peaking(f(12_000.0), fsd, 1.5, 1.2) } }   // MM カートリッジの電気共振の山
    private val vinTop = Array(ch) { Biquad().apply { lowPass(f(17_000.0), fsd, 0.8) } }          // その上は落ちる
    private val vinWarm = Array(ch) { Biquad().apply { peaking(160.0, fsd, 2.0, 0.7) } }          // 低い中音の厚み（トーンアームとプレーヤーの鳴き）
    private val surfaceA = exp(-2 * PI * 2500.0 / fs)
    private var surfaceAmp = 3.26e-3 * noiseScale   // 3.26e-3 で −62 dBFS。vary：盤の傷み具合で −62〜−50 dBFS
    private val surfaceLp = DoubleArray(ch)
    private val crackle = Array(ch) { Biquad().apply { bandPass(f(2500.0), fsd, 1.0) } }
    private var clickEnv = 0.0; private var clickAmp = 0.0; private var clickPan = 0.5
    private val clickDecay = exp(-1.0 / (0.00025 * fs))
    private var crackRate = 6.0; private var crackLo = -50.0; private var popRate = 0.3; private var popDb = -24.0
    // ランブル（モーター・軸受けの低い振動）：vary で −52〜−44 dBFS、30 Hz 以下
    private val rumbleLp = Array(2) { Biquad().apply { lowPass(30.0, fsd, 0.707) } }
    private var rumbleAmp = 0.0

    private fun vinyl(x: DoubleArray) {
        if (ch >= 2) {
            var m = (x[0] + x[1]) * 0.5
            var s = (x[0] - x[1]) * 0.5
            val hf = traceHp.process(m)
            m = vinDcM.process(m + h2LateralBase * inner * m * m + traceK * inner * hf * hf)
            s = vinDcS.process(s + h2VerticalBase * inner * s * s)
            s = sideHs.process(sideHp.process(s)) * sideGain
            x[0] = m + s; x[1] = m - s
        } else if (ch == 1) {
            val hf = traceHp.process(x[0])
            x[0] = vinDcM.process(x[0] + h2LateralBase * inner * x[0] * x[0] + traceK * inner * hf * hf)
        }
        // 針音：小さな音（毎秒 5〜30 回）と大きめの音（毎秒 0.2〜1 回）。盤の傷み具合で増える。左右どちらかに寄る
        val u = (rnd() + 1) * 0.5
        if (u < crackRate / fs) { clickAmp = 10.0.pow((crackLo + 10 * (rnd() + 1) * 0.5) / 20) * (if (rnd() > 0) 1 else -1); clickEnv = 1.0; clickPan = (rnd() + 1) * 0.5 }
        else if (u > 1 - popRate / fs) { clickAmp = 10.0.pow((popDb + 4 * rnd()) / 20) * (if (rnd() > 0) 1 else -1); clickEnv = 1.0; clickPan = (rnd() + 1) * 0.5 }
        val click = clickAmp * clickEnv
        clickEnv *= clickDecay
        val rum = rumbleLp.chain(rnd()) * rumbleAmp
        for (c in 0 until ch) {
            var y = vinTop[c].process(vinTip[c].process(vinInner[c].process(vinWarm[c].process(vinRiaa[c].process(vinHp[c].process(x[c]))))))
            surfaceLp[c] = rnd() * surfaceAmp * (1 - surfaceA) + surfaceA * surfaceLp[c]
            val w = if (ch >= 2 && c < 2) (if (c == 0) 1 - clickPan else clickPan) * 2 else 1.0
            y += surfaceLp[c] + crackle[c].process(click * w) + rum
            x[c] = y
        }
    }

    // ================= ラジカセ（Sony CFS-W301 型：10 cm フルレンジ 2 本、80 Hz〜10 kHz、1.7 W/ch（ひずみ 10%））
    private val bbHp = Array(ch) { Biquad() }          // vary：小さな箱の低音の限界 80〜100 Hz（共振で少し山）
    private val bbBox = Array(ch) { Biquad() }         // 樹脂の筐体の鳴き 400〜500 Hz +2 dB
    // 20 Hz〜20 kHz（人の耳の範囲）：その外を 4 次のバターワースで切るだけ（音色・音量・左右はそのまま。ハイレゾの超高域・超低域を落とす）
    private val bandHp1 = Array(ch) { Biquad().apply { highPass(20.0, fsd, 0.5412) } }
    private val bandHp2 = Array(ch) { Biquad().apply { highPass(20.0, fsd, 1.3066) } }
    private val bandLpOn = fs > 44_000
    private val bandLp1 = Array(ch) { Biquad().apply { if (bandLpOn) lowPass(20_000.0, fsd, 0.5412) } }
    private val bandLp2 = Array(ch) { Biquad().apply { if (bandLpOn) lowPass(20_000.0, fsd, 1.3066) } }
    private fun band(x: DoubleArray) {
        for (c in 0 until ch) {
            var y = bandHp2[c].process(bandHp1[c].process(x[c]))
            if (bandLpOn) y = bandLp2[c].process(bandLp1[c].process(y))
            x[c] = y
        }
    }
    private val bbCone = Array(ch) { Biquad() }        // vary：紙コーンの分割振動の山 2.5〜3.5 kHz、+3〜+5 dB
    private val bbLp = Array(ch) { Biquad().apply { lowPass(f(8000.0), fsd, 0.9) } }
    private val bbLp2 = Array(ch) { Biquad().apply { lowPass(f(9500.0), fsd, 0.6) } }
    private val bbHonk = Array(ch) { Biquad().apply { peaking(1200.0, fsd, 2.5, 1.0) } }  // 鼻にかかった中音（小さな紙コーン）
    private var bbEnv = 0.0
    private val bbAtt = exp(-1.0 / (0.005 * fs)); private val bbRel = exp(-1.0 / (0.25 * fs))

    private fun boombox(x: DoubleArray) {
        // 左右のスピーカーが 30 cm ほどしか離れていない：音の広がりを 3 割に
        if (ch >= 2) { val m = (x[0] + x[1]) * 0.5; val s = (x[0] - x[1]) * 0.5 * 0.25; x[0] = m + s; x[1] = m - s }
        var pk = 0.0
        for (c in 0 until ch) {
            x[c] = bbLp2[c].process(bbLp[c].process(bbCone[c].process(bbHonk[c].process(bbBox[c].process(bbHp[c].process(x[c]))))))
            val a = if (x[c] < 0) -x[c] else x[c]; if (a > pk) pk = a
        }
        // 小さなアンプとスピーカーの頭打ち：−10 dBFS を超える山を柔らかく抑える（音割れの雑音は出さない）
        bbEnv = if (pk > bbEnv) pk + (bbEnv - pk) * bbAtt else pk + (bbEnv - pk) * bbRel
        val g = if (bbEnv > 0.316) (0.316 / bbEnv).pow(0.5) else 1.0
        for (c in 0 until ch) x[c] = softClip(x[c] * g, 0.5, 0.8) * 1.25
    }

    // ================= カーオーディオ（カセットデッキ一体のヘッドユニット・内蔵アンプ、16 cm ドアスピーカー、セダン、右ハンドル）
    // 版 149〜：「低音が太く、中音が引っ込み、高音は残る、広い」。ラジカセ（低音が無く、中音が前、高音がこもる、狭い）と逆の性格
    private val carCabin = Array(ch) { Biquad().apply { lowShelf(80.0, fsd, 6.0) } }      // 車室で低音が盛り上がる（80 Hz 以下 +6 dB）
    private val carHp = Array(ch) { Biquad().apply { highPass(35.0, fsd, 0.8) } }        // ドアの 16 cm ウーファーの低音の限界
    private val carBoom = Array(ch) { Biquad() }                                          // vary：車室の定在波 90〜130 Hz、+3〜+5 dB
    private val carDip = Array(ch) { Biquad() }                                           // vary：座席・ガラスの反射の打ち消し 300〜500 Hz、−3〜−5 dB
    private val carGlass = Array(ch) { Biquad().apply { peaking(f(6000.0), fsd, 2.5, 1.0) } } // ダッシュボードのツイーターとガラスの反射で高音が明るい
    private val carAxis = Array(ch) { Biquad().apply { highShelf(f(12_000.0), fsd, -3.0) } }  // 一番上は少し届かない
    private val carLp = Array(ch) { Biquad().apply { lowPass(f(17_000.0), fsd, 0.707) } }
    // 車室の短い反射（ガラス・天井・座席）：1.1・2.3・3.7 ms、−7〜−11 dB。狭い部屋の響き
    private val carTaps = intArrayOf((0.0011 * fs).toInt(), (0.0023 * fs).toInt(), (0.0037 * fs).toInt())
    private val carTapG = doubleArrayOf(0.35, 0.25, 0.2)
    private val carEr = Array(2) { DoubleArray(Integer.highestOneBit((fs * 0.006).toInt().coerceAtLeast(16)) * 2) }
    private var carErPos = 0
    // 走行音（路面・エンジン）：120 Hz 以下のこもった低い音、−56 dBFS（音楽の下でかすかに分かる）
    private val carRoad = Array(2) { Biquad().apply { lowPass(120.0, fsd, 0.707) } }
    private val carRoadAmp = 10.0.pow(-56.0 / 20) / (sqrt(1.0 / 3) * sqrt(120.0 / (fs / 2.0)))
    // 右ハンドルの運転席：右のスピーカーは 約 0.7 m、左は 約 1.4 m → 左は 1.6〜2.4 ms 遅れて 4 dB 小さい。両耳とも両方のスピーカーを聞く
    private val carLen = Integer.highestOneBit((fs * 0.004).toInt().coerceAtLeast(16)) * 2
    private val carRing = DoubleArray(carLen); private var carPos = 0; private var carDelay = 2.0e-3 * fs

    private fun car(x: DoubleArray) {
        for (c in 0 until ch) x[c] = carLp[c].process(carAxis[c].process(carGlass[c].process(carDip[c].process(carBoom[c].process(carHp[c].process(carCabin[c].process(x[c])))))))
        // 車室の反射（左右で少し違う時間に）
        val mask = carEr[0].size - 1
        for (c in 0 until minOf(ch, 2)) {
            val r = carEr[c]; r[carErPos] = x[c]
            var acc = 0.0
            for (k in carTaps.indices) acc += carTapG[k] * r[(carErPos - carTaps[k] - c * 7) and mask]
            x[c] += acc
        }
        carErPos = (carErPos + 1) and mask
        val road = carRoad[0].chain1(rnd()) * carRoadAmp
        for (c in 0 until ch) x[c] = x[c] / 1.5 + road
        if (ch >= 2) {
            carRing[carPos] = x[0]
            val d = carDelay; val di = d.toInt(); val fr = d - di
            val a = carRing[(carPos - di) and (carLen - 1)]; val b = carRing[(carPos - di - 1) and (carLen - 1)]
            val l = (a + (b - a) * fr) * 0.63
            val r = x[1]
            x[0] = (l + 0.45 * r) / 1.2; x[1] = (r + 0.45 * l) / 1.2
            carPos = (carPos + 1) and (carLen - 1)
        }
    }

    // ================= 真空管（シングル 300B 三極管アンプ。版 155〜：中高音を濁らせない）
    // 版 154 までは全帯域を 1 つのひずみに通していたため、中高音どうしが混ざり（混変調）、元に無い音が −12〜−16 dB も出て濁った。
    // いまは：
    //  - 偶数次（2 次）のひずみは 1.6 kHz より下の成分だけにかける（声の太さ・楽器の胴鳴りの帯域）。上の帯域はそのまま通す
    //    （分けた 2 つを足すと元に戻る形なので、ひずみの無いときは原音と同じ）。2 次は y = x + a·x²：振幅に比例して増える
    //    （1 kHz で −20 dBFS 約 1.2%、−12 で 約 3%、−6 で 約 6%）。3 次以上はほとんど出ない
    //  - 大きな山だけ柔らかく丸める（−3 dBFS から。tanh）
    //  - 高音は出力トランスのようになだらかに下げる（10 kHz −1.5 dB、16 kHz −3.5 dB）。低音は平ら（25 Hz 以下だけ切る）
    // 元に無い音（混変調・折り返し）：中高音 2〜6 kHz の 4 音（各 −12 dBFS）で 版 154 −12 dB → 版 155 −43 dB（ラジカセ −37、原音 −59）。
    // 中低音 220〜660 Hz の和音（各 −18 dBFS）では −27 dB（ラジカセ −49、カー −55）＝真空管だけが持つ厚み
    private var tubeA = 0.24
    private val tubeSplit1 = Array(ch) { Biquad().apply { lowPass(1600.0, fsd, 0.5412) } }
    private val tubeSplit2 = Array(ch) { Biquad().apply { lowPass(1600.0, fsd, 1.3066) } }
    private val tubeHp = Array(ch) { Biquad().apply { highPass(25.0, fsd, 0.707) } }
    private val tubeHs = Array(ch) { Biquad().apply { highShelf(f(8000.0), fsd, -1.8) } }
    private val tubeLp = Array(ch) { Biquad().apply { lowPass(f(19_000.0), fsd, 0.6) } }
    private val tubeDc = Array(ch) { Biquad().apply { highPass(8.0, fsd, 0.707) } }

    private fun tube(x: DoubleArray) {
        for (c in 0 until ch) {
            val v = x[c]
            val lo = tubeSplit2[c].process(tubeSplit1[c].process(v))
            val hi = v - lo
            var y = hi + lo + tubeA * lo * lo
            y = tubeDc[c].process(y)
            // −3 dBFS を超える山だけ柔らかく
            val ay = kotlin.math.abs(y)
            if (ay > 0.7) y = kotlin.math.sign(y) * (0.7 + 0.3 * tanh((ay - 0.7) / 0.3))
            x[c] = tubeLp[c].process(tubeHs[c].process(tubeHp[c].process(y)))
        }
    }

    // ================= イヤホン・ヘッドホン（機種を決めずに、どの機種にも当てはまる補正だけをかける）
    // 1) クロスフィード：スピーカーでは両耳が両方のスピーカーを聞くが、イヤホン・ヘッドホンは左右が完全に分かれ、音が頭の中に貼り付く。
    //    反対側の音を 700 Hz 以下・4.5 dB 小さく・0.3 ms（頭の幅の時間差）遅らせて足す（Bauer の値）。
    //    中央の音（L=R）は変わらないように、自分側の同じ成分を差し引く形にする。カーオーディオは両耳の混ざりを含むので重ねない
    // 2) 低音：耳との隙間から低音が漏れる（300 Hz 以下が下がる）。イヤホン +3 dB、ヘッドホン +1.5 dB（120 Hz 以下のシェルフ）
    // 3) イヤホンだけ：耳の穴をふさぐと、開いた耳の 2.7 kHz の共鳴の代わりに 7〜9 kHz に共鳴の山ができる → 8 kHz を −2.5 dB
    private val xfLp = Array(2) { Biquad().apply { lowPass1(700.0, fsd) } }
    private val xfK = 0.373  // 反対側／自分側 = k / (1 − k) = −4.5 dB
    private val xfLen = Integer.highestOneBit((fs * 0.001).toInt().coerceAtLeast(8)) * 2
    private val xfRing = Array(2) { DoubleArray(xfLen) }; private var xfPos = 0; private val xfDelay = 0.0003 * fs
    private val phBassE = Array(ch) { Biquad().apply { lowShelf(120.0, fsd, 3.0) } }
    private val phBassH = Array(ch) { Biquad().apply { lowShelf(120.0, fsd, 1.5) } }
    private val phCanal = Array(ch) { Biquad().apply { peaking(f(8000.0), fsd, -2.5, 2.0) } }

    private fun phones(x: DoubleArray, ear: Boolean, crossfeed: Boolean) {
        if (crossfeed && ch >= 2) {
            val lL = xfLp[0].process(x[0]); val lR = xfLp[1].process(x[1])
            xfRing[0][xfPos] = lL; xfRing[1][xfPos] = lR
            val di = xfDelay.toInt(); val fr = xfDelay - di
            fun dl(r: DoubleArray): Double { val a = r[(xfPos - di) and (xfLen - 1)]; val b = r[(xfPos - di - 1) and (xfLen - 1)]; return a + (b - a) * fr }
            val dL = dl(xfRing[0]); val dR = dl(xfRing[1])
            x[0] = x[0] + xfK * (dR - lL); x[1] = x[1] + xfK * (dL - lR)
            xfPos = (xfPos + 1) and (xfLen - 1)
        }
        for (c in 0 until ch) x[c] = if (ear) phCanal[c].process(phBassE[c].process(x[c])) else phBassH[c].process(x[c])
    }

    // ================= 音量合わせ（AM・FM・カセット）
    // 放送の音声処理やラジカセの ALC は、入ってくる音の大きさに関係なく一定の大きさで出すので、元の曲や他の音源より大きく（小さく）なる。
    // 曲の頭からの平均ラウドネス（K 特性に近いフィルター、−50 dBFS 未満は数えない）を入口と出口で比べ、その差だけを戻す。
    // 平均は曲全体にわたるので、圧縮・ALC の息づきといった音の動きはそのまま残り、全体の大きさだけがそろう。
    // 最初の 8 秒は、−14 LUFS の曲で測った差（AM −0.6 dB・FM −1.7 dB・カセット −2.8 dB）から徐々に切り替える
    private val lmPreI = Biquad().apply { highShelf(f(1682.0), fsd, 4.0) }; private val lmHpI = Biquad().apply { highPass(38.0, fsd, 0.5) }
    private val lmPreO = Biquad().apply { highShelf(f(1682.0), fsd, 4.0) }; private val lmHpO = Biquad().apply { highPass(38.0, fsd, 0.5) }
    private var lmIn = 0.0; private var lmOut = 0.0; private var lmN = 0.0; private var lmGate = 0.0; private var lmG = 1.0
    private val lmGateA = exp(-1.0 / (0.4 * fs)); private val lmSmooth = exp(-1.0 / (1.0 * fs))

    private fun levelIn(x: DoubleArray): Double {
        var m = 0.0; for (c in 0 until ch) m += x[c]
        val y = lmHpI.process(lmPreI.process(m)); return y * y
    }

    private fun levelMatch(x: DoubleArray, pin: Double, initDb: Double) {
        var m = 0.0; for (c in 0 until ch) m += x[c]
        val y = lmHpO.process(lmPreO.process(m)); val pout = y * y
        lmGate = pin + (lmGate - pin) * lmGateA
        if (lmGate > 1e-5 * ch * ch) { lmIn += pin; lmOut += pout; lmN += 1.0 }
        val w = (lmN / (8.0 * fs)).coerceAtMost(1.0)
        val measured = if (lmOut > 0 && lmIn > 0) (10 * log10(lmIn / lmOut)).coerceIn(-12.0, 12.0) else initDb
        val want = 10.0.pow(((1 - w) * initDb + w * measured) / 20)
        lmG = want + (lmG - want) * lmSmooth
        for (c in 0 until ch) x[c] *= lmG
    }

    // ================= 共通
    private var seed = 0x13579BDF
    private val frame = DoubleArray(ch)
    private var casWfV = 1.0; private var vinEccV = 1.0

    private fun rnd(): Double { // xorshift32 → [-1, 1)
        var s = seed; s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5); seed = s
        return s / 2_147_483_648.0
    }

    /** 曲ごとの個体差を決める（key が同じなら同じ値）。 */
    fun vary(key: Long) {
        var h = key * -0x61c8864680b583ebL + 0x2545F4914F6CDD1DL
        fun u(): Double { h = h xor (h ushr 33); h *= -0x4b47d5a1b5f5a6e3L; h = h xor (h ushr 29); return (h ushr 11) / 9.007199254740992E15 }
        fun r(a: Double, b: Double) = a + (b - a) * u()
        // AM
        amIfHz = r(2600.0, 4000.0); amIf = bw4(amIfHz)
        // 雑音は「ラジオと分かる最低限」：静かな所でうっすら聞こえる程度（S/N 54〜60 dB）、空電はまれで小さく、フェージングは浅く
        amSnr = r(54.0, 60.0); amFadeDb = r(1.0, 2.5); staticRate = r(0.03, 0.15)
        // 雑音の量：4 次バターワースの等価雑音帯域 ≈ 1.026 fc。白色（一様乱数、実効値 1/√3）をその帯域に通した値で割る
        amNoiseAmp = 10.0.pow((-3 - amSnr) / 20) / (sqrt(1.0 / 3) * sqrt(1.026 * min(amIfHz, fs / 2.0 * 0.9) / (fs / 2.0)))
        val amDrive = r(8.0, 12.0)
        // FM
        fmSep = run { val sep = 10.0.pow(-r(25.0, 40.0) / 20); (1 - sep) / (1 + sep) }
        // 三角雑音（50 µs 補正後）の等価帯域：15 kHz − f0·atan(15 kHz / f0)、f0 = 3183 Hz
        val fmB = 15_000.0 - 3183.0 * atan(15_000.0 / 3183.0)
        // ステレオの雑音（サーッ）は、静かな所でうっすら分かる程度：S/N 62〜66 dB
        fmNoiseAmp = 10.0.pow((-3 - r(62.0, 66.0)) / 20) / (sqrt(1.0 / 3) * sqrt(min(fmB, fs / 2.0 * 0.8) / (fs / 2.0)))
        // 局の押し込み：8〜12 dB（音量の山と谷が詰まる「放送の音」）
        val fmDrive = r(8.0, 12.0)
        procDrive = if (cur?.source == ToneSettings.AM) amDrive else fmDrive
        amDriveV = amDrive; fmDriveV = fmDrive
        // カセット
        casBump.forEach { it.peaking(r(60.0, 80.0), fsd, r(1.5, 3.0), 1.0) }
        val recLp = r(9000.0, 12_000.0); casRecLp.forEach { it.lowPass(f(recLp), fsd, 0.707) }
        alcThr = 0.5 * 10.0.pow(r(-2.0, 3.0) / 20)
        hissAmp = 6.53e-3 * noiseScale * 10.0.pow((60 + r(-58.0, -52.0)) / 20)
        azTau = 0.61e-3 * tan(r(6.0, 12.0) / 60 * PI / 180) / 47.6e-3 * fs
        dropRate = r(1.0, 6.0) / 60
        casWfV = r(1.4, 2.2) // 0.2% WRMS × → 0.28〜0.44%（普及型ポータブルの仕様 0.3〜0.5%）
        // レコード
        inner = r(1.0, 2.4)
        vinInner.forEach { it.highShelf(f(8000.0), fsd, -1.5 - 1.0 * inner) }
        val riaa = r(-1.0, 1.0); vinRiaa.forEach { it.lowShelf(200.0, fsd, riaa) }
        // 版 149〜：雑音は「レコードと分かる最低限」：盤面のサーッは −70 dBFS（静かな所でやっと分かる）、
        // 小さなプチッは毎秒 1〜2.5 回・−60〜−50 dBFS、大きめのパチッは 20 秒に 1 回ほど・−42〜−36 dBFS。ランブルは −62 dBFS
        surfaceAmp = 3.26e-3 * noiseScale * 10.0.pow((62 - 70) / 20.0)
        crackRate = r(1.0, 2.5); crackLo = -60.0; popRate = r(0.03, 0.07); popDb = r(-42.0, -36.0)
        rumbleAmp = 10.0.pow(-62.0 / 20) / (sqrt(1.0 / 3) * sqrt(30.0 / (fs / 2.0)))
        vinEccV = r(0.5, 1.33)
        // ラジカセ
        // 版 149〜：低音はほとんど出ない（130〜160 Hz で切れる）、筐体の箱鳴り 450〜600 Hz +3 dB
        val bbF = r(130.0, 160.0); bbHp.forEach { it.highPass(bbF, fsd, 1.2) }
        val bbBoxF = r(450.0, 600.0); bbBox.forEach { it.peaking(bbBoxF, fsd, 3.0, 1.6) }
        val coneF = r(2500.0, 3500.0); val coneG = r(3.0, 5.0); bbCone.forEach { it.peaking(f(coneF), fsd, coneG, 1.2) }
        // カーオーディオ
        val boomF = r(50.0, 70.0); val boomG = r(2.0, 3.5); carBoom.forEach { it.peaking(boomF, fsd, boomG, 1.5) }
        val dipF = r(400.0, 800.0); val dipG = -r(3.0, 4.5); carDip.forEach { it.peaking(dipF, fsd, dipG, 0.9) }
        carDelay = r(1.6e-3, 2.4e-3) * fs
        // 真空管
        tubeA = 0.24 * r(0.85, 1.15)
        applySource()
    }
    private var amDriveV = 10.0; private var fmDriveV = 5.0

    private fun applySource() {
        when (cur?.source) {
            // 基準：ワウ ±0.35%（0.7 Hz）、フラッター ±0.30%（6.5 Hz）→ 0.2% WRMS。これを個体差で 1.4〜2.2 倍
            ToneSettings.CASSETTE -> { hz1 = 0.7; dev1 = 0.0035 * casWfV; hz2 = 6.5; dev2 = 0.0030 * casWfV }
            // 偏心 ±0.3%（33⅓ 回転＝0.556 Hz）× 0.5〜1.33、ベルトのフラッター ±0.08%（9 Hz）
            ToneSettings.VINYL -> { hz1 = 0.556; dev1 = 0.003 * vinEccV; hz2 = 9.0; dev2 = 0.0008 }
            else -> { dev1 = 0.0; dev2 = 0.0 }
        }
        rate1 = hz1
        procDrive = if (cur?.source == ToneSettings.AM) amDriveV else fmDriveV
    }

    /** 設定を当てる（音源・アンプが変わったときは内部状態を消して切り替える）。 */
    fun configure(t: ToneSettings) {
        if (t == cur) return
        val changed = t.source != cur?.source || t.amp != cur?.amp || t.speaker != cur?.speaker
        val kChanged = t.karaoke != cur?.karaoke
        cur = t
        if (changed) { applySource(); reset() }
        if (kChanged) karaoke.reset()
        karaoke.depth = if (t.karaokeGuide) GUIDE_DEPTH else 1.0
    }

    fun reset() {
        listOf(procHp, amTx, amTxHp, amIf, fmHfSplit, fmEmph, fmNoiseLp, casHp, casBump, casRecLp, casErase, casEmph, casDeemph, dropSplit,
            vinRiaa, vinHp, vinInner, vinTip, crackle, rumbleLp, bbHp, bbBox, bbCone, bbLp, bbLp2, bandHp1, bandHp2, bandLp1, bandLp2,
            carCabin, carHp, carBoom, carDip, carGlass, carAxis, carLp, tubeHp, tubeHs, tubeLp, tubeDc, tubeSplit1, tubeSplit2,
            fmBass, fmMud, fmPres, vinTop, vinWarm, bbHonk, carRoad,
        ).forEach { a -> a.forEach(Biquad::reset) }
        fmLp.forEach { a -> a.forEach(Biquad::reset) }
        listOf(amDc, fmNoiseHp, sideHp, sideHs, vinDcM, vinDcS, traceHp).forEach(Biquad::reset)
        ring.forEach { it.fill(0.0) }; surfaceLp.fill(0.0); clickEnv = 0.0; monoMix.reset()
        azRing.forEach { it.fill(0.0) }; dropRemain = 0; dropG = 1.0; modEnv.fill(0.0)
        agcPow = 0.0; agcDb = 0.0; limG = 1.0; fmHfG = 1.0; alcDet = 0.0; staticEnv = 0.0
        carRing.fill(0.0); xfRing.forEach { it.fill(0.0) }; carEr.forEach { it.fill(0.0) }; bbEnv = 0.0
        listOf(lmPreI, lmHpI, lmPreO, lmHpO).forEach(Biquad::reset); lmIn = 0.0; lmOut = 0.0; lmN = 0.0; lmGate = 0.0; lmG = 10.0.pow(lmInitDb() / 20)
        listOf(xfLp, phBassE, phBassH, phCanal).forEach { a -> a.forEach(Biquad::reset) }
    }

    private fun lmInitDb() = when (cur?.source) { ToneSettings.AM -> -0.6; ToneSettings.FM -> -1.7; ToneSettings.CASSETTE -> -2.8; else -> 0.0 }

    /** 1 フレーム（全チャンネル）をその場で処理する。 */
    fun process(x: DoubleArray) {
        val t = cur ?: return
        if (t.isFlat) return
        if (t.karaoke) karaoke.process(x)
        when (t.source) {
            ToneSettings.AM -> { val p = levelIn(x); amRadio(x); levelMatch(x, p, -0.6) }
            ToneSettings.FM -> { val p = levelIn(x); fmRadio(x); levelMatch(x, p, -1.7) }
            ToneSettings.CASSETTE -> { val p = levelIn(x); wobble(x); cassette(x); levelMatch(x, p, -2.8) }
            ToneSettings.VINYL -> { wobble(x); vinyl(x) }
            ToneSettings.BAND -> band(x)
        }
        when (t.amp) {
            ToneSettings.BOOMBOX -> boombox(x)
            ToneSettings.CAR -> car(x)
            ToneSettings.TUBE -> tube(x)
        }
        when (t.speaker) {
            // モノラル：最後に左右を混ぜる（ノイズ・針音も左右同じになる）
            ToneSettings.MONO -> if (ch >= 2) { val m = monoMix.process(x[0], x[1]); x[0] = m; x[1] = m }
            ToneSettings.EARPHONES -> phones(x, ear = true, crossfeed = t.amp != ToneSettings.CAR)
            ToneSettings.HEADPHONES -> phones(x, ear = false, crossfeed = t.amp != ToneSettings.CAR)
        }
    }

    /** 回転むら：全チャンネル共通の揺れで読み出し位置をずらす（遅い揺れの速さもわずかにふらつかせる）。 */
    private fun wobble(x: DoubleArray) {
        rate1 += (hz1 - rate1) * 2e-5 + rnd() * 4e-5
        p1 += 2 * PI * rate1 / fs; if (p1 > 2 * PI) p1 -= 2 * PI
        p2 += 2 * PI * hz2 / fs; if (p2 > 2 * PI) p2 -= 2 * PI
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

/** 膝の付いたクリップ：|x| < k はそのまま、k を超えると c に向かって滑らかに飽和する。 */
fun softClip(x: Double, k: Double, c: Double): Double {
    val a = if (x < 0) -x else x
    if (a <= k) return x
    val y = k + (c - k) * tanh((a - k) / (c - k))
    return if (x < 0) -y else y
}

/**
 * カラオケ（ボーカルキャンセラー、版 148〜）：左右の中央にある「伸びる音」（歌声）だけを、声の帯域で取り除く。
 * 短時間フーリエ変換（約 46 ms の窓、4 分の 1 ずつずらす）で、周波数ごとに次の 3 つを掛けた割合だけ中央の成分 (L+R)/2 を差し引く：
 *  - 中央らしさ：左右の似ている度合い 2·Re(L·R*)/(|L|²+|R|²) が 0.8 から効き始め 0.97 で全部（歌声はほぼ真ん中。
 *    少しでも左右に広がった楽器・ステレオ録音のピアノは残す）
 *  - 伸びる音らしさ：中央の成分の大きさを、過去 15 フレーム（約 0.17 秒）の同じ周波数の中央値 H と、同じフレームの前後 8 本の
 *    周波数の中央値 P で比べた √(H²/(H²+P²))。ドラムのような叩く音はほとんど消さない
 *  - 帯域：110〜200 Hz で徐々に効かせ（ベースを残す）、7〜11 kHz で弱める
 * 割合は周波数ごとに時間方向になめらかにする（ちらつき＝ミュージカルノイズを抑える）。
 * 合成曲での比較（版 147 まで → 148）：歌声 −25.1 → −18.4 dB、ドラム −0.7 → −0.3 dB、ベース −1.0 → −0.7 dB、
 * 中央のピアノ −16.3 → −7.8 dB、左に振ったギター −2.5 → −1.0 dB。
 * もともとモノラルの曲（左右がほぼ同じ）は全部消えてしまうので、自動で効かせない。窓の長さぶん（約 46 ms）音が遅れる。
 */
/** ガイドボーカルで中央の成分を差し引く割合（0.6 → 残りは 1−0.6 = 0.4 倍、約 −8 dB）。 */
const val GUIDE_DEPTH = 0.6

class Karaoke(fs: Int, private val ch: Int) {
    /** 差し引く深さ（1 = 全部、GUIDE_DEPTH = 歌声を少し残す）。再生中に切り替えてもよい（なめらかにするので途切れない）。 */
    @Volatile var depth = 1.0
    private var depthS = 1.0
    private val n = Integer.highestOneBit((fs * 0.03).toInt().coerceAtLeast(256)) * 2
    private val hop = n / 4
    private val half = n / 2
    private val win = DoubleArray(n) { sqrt(0.5 - 0.5 * cos(2 * PI * it / n)) }
    private val inBuf = Array(2) { DoubleArray(n) }
    private val outBuf = Array(2) { DoubleArray(n) }
    private val re = Array(2) { DoubleArray(n) }
    private val im = Array(2) { DoubleArray(n) }
    private val sPL = DoubleArray(half + 1); private val sPR = DoubleArray(half + 1); private val sX = DoubleArray(half + 1)
    private val band = DoubleArray(half + 1) { k ->
        val hz = k.toDouble() * fs / n
        when {
            hz < 110 -> 0.0; hz < 200 -> (hz - 110) / 90
            hz < 7000 -> 1.0; hz < 11_000 -> (11_000 - hz) / 4000
            else -> 0.0
        }
    }
    private val kLo = (110.0 * n / fs).toInt().coerceAtLeast(1)
    private val kHi = (11_000.0 * n / fs).toInt().coerceAtMost(half - 1)
    private val HN = 15
    private val hist = Array(HN) { DoubleArray(half + 1) }
    private var hi = 0
    private val mag = DoubleArray(half + 1)
    private val mS = DoubleArray(half + 1)
    private val tmp = DoubleArray(17)
    private var guard = 0.0
    private var fill = 0
    private val cosT = DoubleArray(half) { cos(-2 * PI * it / n) }
    private val sinT = DoubleArray(half) { sin(-2 * PI * it / n) }
    private val rev = IntArray(n).also { r -> val bits = Integer.numberOfTrailingZeros(n); for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits) }

    fun reset() {
        inBuf.forEach { it.fill(0.0) }; outBuf.forEach { it.fill(0.0) }
        sPL.fill(0.0); sPR.fill(0.0); sX.fill(0.0); hist.forEach { it.fill(0.0) }; mS.fill(0.0); guard = 0.0; fill = 0; hi = 0
    }

    fun process(x: DoubleArray) {
        if (ch < 2) return
        for (c in 0 until 2) { inBuf[c][n - hop + fill] = x[c]; x[c] = outBuf[c][fill] }
        if (++fill == hop) { frame(); fill = 0 }
    }

    private fun fft(r: DoubleArray, i: DoubleArray, inverse: Boolean) {
        for (k in 0 until n) { val j = rev[k]; if (j > k) { var t = r[k]; r[k] = r[j]; r[j] = t; t = i[k]; i[k] = i[j]; i[j] = t } }
        var len = 2
        while (len <= n) {
            val step = n / len; val h = len / 2
            var s = 0
            while (s < n) {
                for (k in 0 until h) {
                    val wr = cosT[k * step]; val wi = if (inverse) -sinT[k * step] else sinT[k * step]
                    val a = s + k; val b = a + h
                    val tr = r[b] * wr - i[b] * wi; val ti = r[b] * wi + i[b] * wr
                    r[b] = r[a] - tr; i[b] = i[a] - ti; r[a] += tr; i[a] += ti
                }
                s += len
            }
            len *= 2
        }
    }

    /** a[from..to] の中央値（小さな配列なので挿入ソート）。 */
    private fun median(src: (Int) -> Double, count: Int): Double {
        for (i in 0 until count) {
            val v = src(i); var j = i - 1
            while (j >= 0 && tmp[j] > v) { tmp[j + 1] = tmp[j]; j-- }
            tmp[j + 1] = v
        }
        return tmp[count / 2]
    }

    private fun frame() {
        for (c in 0 until 2) {
            for (k in 0 until n) { re[c][k] = inBuf[c][k] * win[k]; im[c][k] = 0.0 }
            fft(re[c], im[c], false)
        }
        var pm = 0.0; var ps = 0.0
        for (k in 1 until half) {
            val mr = re[0][k] + re[1][k]; val mi = im[0][k] + im[1][k]; val dr = re[0][k] - re[1][k]; val di = im[0][k] - im[1][k]
            pm += mr * mr + mi * mi; ps += dr * dr + di * di
            mag[k] = 0.5 * sqrt(mr * mr + mi * mi)
        }
        depthS += (depth - depthS) * 0.3
        val ratio = ps / (pm + 1e-20)
        val gWant = ((ratio - 0.0005) / 0.0045).coerceIn(0.0, 1.0)
        guard += (gWant - guard) * 0.2
        val hcur = hist[hi]; System.arraycopy(mag, 0, hcur, 0, half + 1); hi = (hi + 1) % HN
        for (k in 1 until half) {
            val lr = re[0][k]; val li = im[0][k]; val rr = re[1][k]; val ri = im[1][k]
            sPL[k] = 0.5 * sPL[k] + 0.5 * (lr * lr + li * li)
            sPR[k] = 0.5 * sPR[k] + 0.5 * (rr * rr + ri * ri)
            sX[k] = 0.5 * sX[k] + 0.5 * (lr * rr + li * ri)
            var target = 0.0
            if (k in kLo..kHi && band[k] > 0) {
                val psi = 2 * sX[k] / (sPL[k] + sPR[k] + 1e-20)
                val c0 = ((psi - 0.8) / 0.17).coerceIn(0.0, 1.0)
                if (c0 > 0) {
                    val H = median({ hist[it][k] }, HN)
                    val P = median({ mag[(k - 8 + it).coerceIn(1, half - 1)] }, 17)
                    val harm = H * H / (H * H + P * P + 1e-30)
                    target = c0 * band[k] * guard * sqrt(harm)
                }
            }
            mS[k] += (target - mS[k]) * (if (target > mS[k]) 0.6 else 0.3)
            val m = mS[k] * depthS
            if (m <= 1e-4) continue
            val cr = m * (lr + rr) * 0.5; val ci = m * (li + ri) * 0.5
            re[0][k] = lr - cr; im[0][k] = li - ci; re[1][k] = rr - cr; im[1][k] = ri - ci
            re[0][n - k] = re[0][k]; im[0][n - k] = -im[0][k]; re[1][n - k] = re[1][k]; im[1][n - k] = -im[1][k]
        }
        val sc = 1.0 / (n * 2.0)
        for (c in 0 until 2) {
            fft(re[c], im[c], true)
            val o = outBuf[c]
            System.arraycopy(o, hop, o, 0, n - hop); java.util.Arrays.fill(o, n - hop, n, 0.0)
            for (k in 0 until n) o[k] += re[c][k] * win[k] * sc
            val ib = inBuf[c]
            System.arraycopy(ib, hop, ib, 0, n - hop)
        }
    }
}

/** 音色の個体差を決める曲ごとの鍵（スマホで再生してもアンプへ送っても同じ値になる）。 */
fun toneKey(uri: android.net.Uri): Long = uri.toString().fold(1125899906842597L) { h, c -> 31 * h + c.code }

/** 1 次のローパス（−6 dB/oct）。 */
fun Biquad.lowPass1(fc: Double, fs: Double) {
    val k = tan(PI * fc / fs)
    set(k / (1 + k), k / (1 + k), 0.0, (k - 1) / (1 + k), 0.0)
}

/** 1 次のハイパス（−6 dB/oct）。 */
fun Biquad.highPass1(fc: Double, fs: Double) {
    val k = tan(PI * fc / fs)
    set(1 / (1 + k), -1 / (1 + k), 0.0, (k - 1) / (1 + k), 0.0)
}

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
