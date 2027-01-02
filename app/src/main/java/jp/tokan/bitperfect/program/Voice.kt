package jp.tokan.bitperfect.program

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import jp.tokan.bitperfect.PcmCodec
import jp.tokan.bitperfect.PcmSources
import jp.tokan.bitperfect.R
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 番組の音楽。端末の曲に差し替えられる。 */
enum class Tune(val label: String, val res: Int) {
    OPEN("オープニング", R.raw.program_jingle_open), STING("ニュースの前の短い音楽", R.raw.program_sting), BREAK("雑談・天気の前の音楽", R.raw.program_sting_talk),
    END("エンディング", R.raw.program_jingle_end), BED_NEWS("ニュースのBGM", R.raw.program_bed_news), BED_TALK("雑談・天気・曲紹介のBGM", R.raw.program_bed_talk);

    private val bed get() = this == BED_NEWS || this == BED_TALK

    fun file(ctx: Context) = File(ctx.filesDir, "program/music/$name")
    fun uri(ctx: Context): Uri = file(ctx).takeIf { it.exists() }?.let { Uri.fromFile(it) } ?: Uri.parse("android.resource://${ctx.packageName}/$res")

    /** 48kHz にして読み込む。短い音楽は20秒、BGMは90秒まで。 */
    fun load(ctx: Context): Pcm = PcmSources.open(ctx, uri(ctx)).use { src ->
        val f = src.output; val max = f.sampleRate * f.channels * (if (bed) 90 else 20)
        val buf = ByteArray(f.frameBytes * 4096); val x = FloatArray(f.channels * 4096)
        var out = ShortArray(minOf(max, f.sampleRate * f.channels * 30)); var n = 0
        while (n < max) {
            val b = src.read(buf)
            if (b <= 0) break
            val c = PcmCodec.toFloat(buf, b, f, x)
            if (n + c > out.size) out = out.copyOf(maxOf(out.size * 2, n + c))
            for (i in 0 until c) out[n + i] = (x[i] * 32767).toInt().coerceIn(-32768, 32767).toShort()
            n += c
        }
        if (n == 0) throw IOException("音楽を読めません")
        val two = if (f.channels <= 2) out.copyOf(n) else ShortArray(n / f.channels * 2) { out[it / 2 * f.channels + it % 2] }
        Mix.resample(two, minOf(f.channels, 2), f.sampleRate)
    }
}

/** BGMの大きさ（語りとの差、dB）。 */
val LEVELS = listOf<Pair<String, Double?>>("なし" to null, "小さめ" to -24.0, "標準" to -19.0, "大きめ" to -14.0)

/** 現在地。天気の予報区が分かればよいので、おおよその位置だけを使う。ワーカースレッドから呼ぶ。 */
@SuppressLint("MissingPermission")
fun locate(ctx: Context): Location? {
    if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
    val lm = ctx.getSystemService(LocationManager::class.java)
    val providers = lm.getProviders(true).filter { it != LocationManager.GPS_PROVIDER }
    if (Build.VERSION.SDK_INT >= 30) for (p in listOf("fused", LocationManager.NETWORK_PROVIDER)) {
        if (p !in providers) continue
        val got = CompletableFuture<Location?>()
        val cancel = CancellationSignal()
        lm.getCurrentLocation(p, cancel, { it.run() }) { got.complete(it) }
        try { got.get(10, TimeUnit.SECONDS)?.let { return it } } catch (e: TimeoutException) { cancel.cancel() }
    }
    return providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
}

/** Geminiの放送風の音声で作り、無料枠が尽きたら端末の音声で続ける。戻り値は使った音声。ワーカースレッドから呼ぶ。 */
class Narrator(private val ctx: Context, private val ai: Gemini?, private val delivery: Delivery, private val host: Cast, private val auto: Map<String, Map<String, String>>, private val user: Map<String, String>) : AutoCloseable {
    private val models = if (ai == null || delivery == Delivery.DEVICE) ArrayDeque() else ArrayDeque(listOf("gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts"))
    private val device by lazy { Voice(ctx) }
    private var usedDevice = false
    private var solo = false
    var problem: String? = null; private set

    /** 続けて読む項目を1回で音声にし、間の無音で1項目1ファイルに分ける。分けられなければ先頭のファイルにまとめて残す。light: 上位の音声の無料枠を残すため、軽い方から使う。 */
    fun save(items: List<List<Line>>, files: List<File>, light: Boolean = false): String {
        val texts = items.map { l -> l.map { it.copy(text = Yomi.read(it.text, auto, user)) } }
        val sizes = texts.map { l -> l.sumOf { Studio.plain(it.text).length } }
        val lines = texts.flatMapIndexed { i, l -> if (i == texts.lastIndex) l else l.dropLast(1) + l.last().let { it.copy(text = it.text + "\n<long pause>") } }
        var again = false
        while (models.isNotEmpty()) {
          val model = if (light) models.last() else models.first()
          try {
            val said = if (solo) lines.map { it.copy(who = null) } else lines
            val wav = ai!!.speak(model, said, host) { delivery.styleOf(it, host) }
            val sec = Wav.seconds(wav)
            val rate = sizes.sum() / sec
            // 普通は1秒に5〜8字。速すぎれば読み飛ばし、遅すぎれば繰り返しを疑う
            if (!again && rate !in 3.0..10.0) { again = true; Diary.write(ctx, "音声 読み飛ばしか繰り返しの疑い（%.0f秒、1秒に%.1f字）。作り直します".format(sec, rate)); continue }
            val parts = Wav.split(wav, sizes) { Diary.write(ctx, "音声 分けられません（$it）") } ?: listOf(wav)
            Diary.write(ctx, "音声 $model ${said.map { it.who ?: host }.distinct().joinToString("と") { it.label }} ${items.size}項目を${parts.size}ファイルに保存（%.0f秒、1秒に%.1f字）".format(sec, rate))
            files.drop(parts.size).forEach { it.delete() }
            parts.forEachIndexed { i, b ->
                val tmp = File(files[i].path + ".tmp")
                tmp.writeBytes(b)
                if (!tmp.renameTo(files[i])) throw IOException("音声を保存できませんでした")
            }
            return delivery.label
          } catch (e: GeminiException) {
            // 二人での読み上げを受け付けない場合は、一人に戻して続ける
            if (!solo && e.message.orEmpty().startsWith("Gemini 400") && "API key" !in e.message.orEmpty()) { solo = true; Diary.write(ctx, "音声 二人で読めないため一人で続けます（${e.message}）") }
            else { problem = e.message; models.remove(model) }
          }
          catch (e: IOException) { problem = e.message; models.remove(model) }
        }
        usedDevice = true
        Diary.write(ctx, "音声 端末の音声で${items.size}項目を作成（${problem ?: "設定どおり"}）")
        texts.forEachIndexed { i, l -> device.save(Studio.plain(l.joinToString("\n") { it.text }), files[i]) }
        return Delivery.DEVICE.label
    }

    override fun close() { if (usedDevice) device.close() }
}

/** 端末の音声合成で原稿を音声ファイルにする。ワーカースレッドから呼ぶ。 */
class Voice(ctx: Context) : AutoCloseable {
    private val ready = CompletableFuture<Int>()
    private val tts = TextToSpeech(ctx) { ready.complete(it) }

    fun save(text: String, file: File) {
        if (ready.get(20, TimeUnit.SECONDS) != TextToSpeech.SUCCESS) throw IOException("音声合成を開始できません")
        if (tts.setLanguage(Locale.JAPAN) < 0) throw IOException("日本語の音声データがありません。端末の「テキスト読み上げ」設定で追加してください")
        val done = CompletableFuture<Boolean>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.complete(true) }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { done.complete(false) }
            override fun onError(id: String?, code: Int) { done.complete(false) }
        })
        val tmp = File(file.path + ".tmp")
        if (tts.synthesizeToFile(text.take(TextToSpeech.getMaxSpeechInputLength()), null, tmp, "s") != TextToSpeech.SUCCESS ||
            !done.get(120, TimeUnit.SECONDS) || !tmp.renameTo(file)) throw IOException("音声を作れませんでした")
    }

    override fun close() = tts.shutdown()
}
