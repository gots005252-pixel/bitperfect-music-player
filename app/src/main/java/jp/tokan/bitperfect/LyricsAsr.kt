package jp.tokan.bitperfect

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.Normalizer
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 歌声を聞き取って歌詞の時刻を合わせる。
 *
 * 1) 歌声を抜き出す：カラオケと同じ短時間フーリエ変換で、左右の中央にある成分（ふつう歌声）の 100 Hz〜7.5 kHz だけを残し、
 *    16 kHz・モノラルにする（伴奏の大部分が消え、音声認識が歌詞を拾いやすくなる）。
 * 2) 音声認識：Android の端末内の音声認識（SpeechRecognizer、ネットに出さない）に、マイクではなく 1) の音を渡し、
 *    単語ごとの時刻（Android 14 以降の RecognitionPart）を受け取る。
 * 3) 照合：聞き取った言葉と歌詞を、順番を保ったまま一番多く一致するように並べる（最長共通部分列）。
 *    英語は単語、日本語は文字（カタカナはひらがなに）で比べる。たまたまの一致を除くため、連続して一致した所だけ使う。
 * 4) 時刻：一致した言葉の時刻から各行の歌い出しを求め、一致の無い行は前後の行から補う。
 *    元の歌詞に時刻が無くても、ここで時刻付きになる。
 * 歌は話し声より聞き取りにくいので、全部の言葉が取れるわけではない。一致が少ないときは使わない。
 */
object LyricsAsr {
    class Outcome(val lines: List<LyricLine>?, val matched: Int, val heard: Int, val message: String)

    fun supported(): Boolean = Build.VERSION.SDK_INT >= 34

    fun language(text: String): String =
        if (text.any { Character.UnicodeScript.of(it.code).let { s -> s == Character.UnicodeScript.HIRAGANA || s == Character.UnicodeScript.KATAKANA || s == Character.UnicodeScript.HAN } }) "ja-JP" else "en-US"

    /** 曲から歌声を抜き出して 16 kHz・16bit・モノラルにする。 */
    private fun vocals16k(ctx: Context, t: Track, progress: (Float) -> Unit): ShortArray {
        PcmSources.open(ctx, t.uri).use { src ->
            val fmt = src.output
            val fs = fmt.sampleRate; val ch = fmt.channels
            val n = Integer.highestOneBit((fs * 0.03).toInt().coerceAtLeast(256)) * 2
            val hop = n / 4
            val win = DoubleArray(n) { sqrt(0.5 - 0.5 * cos(2 * PI * it / n)) }
            val fft = FftIo(n)
            val inL = DoubleArray(n); val inR = DoubleArray(n); val out = DoubleArray(n)
            val rl = DoubleArray(n); val il = DoubleArray(n); val rr = DoubleArray(n); val ir = DoubleArray(n)
            val lo = (100.0 * n / fs).toInt().coerceAtLeast(1); val hi = (7500.0 * n / fs).toInt().coerceAtMost(n / 2 - 1)
            val total = if (t.durationMs > 0) t.durationMs * fs / 1000 else 0L
            val res = ShortArray(((if (total > 0) total else fs * 600L) * 16000 / fs + 16000).toInt())
            var resN = 0
            val step = fs / 16000.0; var rpos = 0.0
            var prev = 0.0
            var fill = n - hop; var done = 0L
            val buf = ByteArray(8192 * fmt.frameBytes); val f = FloatArray(8192 * ch)
            val lag = (n - hop).toLong() // 先頭に足した無音のぶん、出てくる音は遅れているので捨てる
            fun emit(x: Double, outIdx: Long) {
                val idx = outIdx - lag
                if (idx < 0) return
                // 線形補間で 16 kHz に（7.5 kHz より上は抜いてあるので折り返しは少ない）
                while (rpos <= idx && resN < res.size) {
                    val fr = (rpos - (idx - 1)).coerceIn(0.0, 1.0)
                    val v = prev + (x - prev) * fr
                    res[resN++] = (v * 32767).toInt().coerceIn(-32768, 32767).toShort()
                    rpos += step
                }
                prev = x
            }
            var outIndex = 0L
            while (true) {
                val bytes = src.read(buf)
                if (bytes <= 0) break
                val count = PcmCodec.toFloat(buf, bytes, fmt, f)
                var p = 0
                for (i in 0 until count / ch) {
                    inL[fill] = f[p].toDouble(); inR[fill] = if (ch >= 2) f[p + 1].toDouble() else f[p].toDouble(); fill++; p += ch
                    if (fill == n) {
                        for (k in 0 until n) { rl[k] = inL[k] * win[k]; il[k] = 0.0; rr[k] = inR[k] * win[k]; ir[k] = 0.0 }
                        fft.run(rl, il, false); fft.run(rr, ir, false)
                        // 中央の成分（左右が似ている所）だけ残す。モノラルの曲はそのまま全部
                        for (k in 0..n / 2) {
                            val inBand = k in lo..hi
                            val pl = rl[k] * rl[k] + il[k] * il[k]; val pr = rr[k] * rr[k] + ir[k] * ir[k]
                            val psi = 2 * (rl[k] * rr[k] + il[k] * ir[k]) / (pl + pr + 1e-20)
                            val m = if (inBand) ((psi - 0.6) / 0.35).coerceIn(0.0, 1.0) else 0.0
                            val cr = m * (rl[k] + rr[k]) * 0.5; val ci = m * (il[k] + ir[k]) * 0.5
                            rl[k] = cr; il[k] = ci
                            if (k in 1 until n / 2) { rl[n - k] = cr; il[n - k] = -ci }
                        }
                        fft.run(rl, il, true)
                        System.arraycopy(out, hop, out, 0, n - hop); java.util.Arrays.fill(out, n - hop, n, 0.0)
                        for (k in 0 until n) out[k] += rl[k] * win[k] / (n * 2.0)
                        for (k in 0 until hop) emit(out[k], outIndex++)
                        System.arraycopy(inL, hop, inL, 0, n - hop); System.arraycopy(inR, hop, inR, 0, n - hop); fill = n - hop
                    }
                }
                done += count / ch
                if (total > 0) progress((done.toFloat() / total).coerceAtMost(1f) * 0.3f)
            }
            // 音量をそろえる（認識しやすい大きさに。ピークを −3 dBFS に）
            var pk = 1
            for (i in 0 until resN) { val a = abs(res[i].toInt()); if (a > pk) pk = a }
            val g = 23_000.0 / pk
            for (i in 0 until resN) res[i] = (res[i] * g).toInt().coerceIn(-32768, 32767).toShort()
            return res.copyOf(resN)
        }
    }

    /** 端末内の音声認識に音を渡し、聞き取った言葉と時刻を受け取る。 */
    @RequiresApi(34)
    private suspend fun recognize(ctx: Context, pcm: ShortArray, lang: String, progress: (Float) -> Unit): Pair<List<Pair<String, Long>>, String?> {
        val words = ArrayList<Pair<String, Long>>()
        val err = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<String?> { cont ->
                if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) { cont.resume("On-device speech recognition isn’t available on this phone"); return@suspendCancellableCoroutine }
                val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
                val pipe = ParcelFileDescriptor.createPipe()
                var finished = false
                fun finish(e: String?) {
                    if (finished) return; finished = true
                    runCatching { rec.destroy() }; runCatching { pipe[0].close() }
                    if (cont.isActive) cont.resume(e)
                }
                fun take(b: Bundle?) {
                    val parts = b?.getParcelableArrayList(SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart::class.java) ?: return
                    for (p in parts) words += p.rawText to p.timestampMillis
                }
                rec.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onSegmentResults(segmentResults: Bundle) { take(segmentResults) }
                    override fun onEndOfSegmentedSession() { finish(null) }
                    override fun onResults(results: Bundle?) { take(results); finish(null) }
                    override fun onError(error: Int) {
                        DiagLog.add("lyrics", "speech recognition error $error")
                        if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE || error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) {
                            runCatching { rec.triggerModelDownload(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)) }
                            finish("The speech recognition language data isn’t on this phone yet (download started). Try again later.")
                        } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) finish("Speech recognition needs the microphone permission")
                        else if (words.isNotEmpty()) finish(null) else finish("Speech recognition failed (error $error)")
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                    .putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, true)
                rec.startListening(intent)
                // 書き込みは別スレッド（パイプが詰まると待つ）。書き終えて閉じると認識の区切りが終わる
                Thread {
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { os ->
                            val chunk = 3200 // 0.1 秒
                            val b = ByteArray(chunk * 2)
                            var i = 0
                            while (i < pcm.size && !finished) {
                                val m = minOf(chunk, pcm.size - i)
                                for (j in 0 until m) { val v = pcm[i + j].toInt(); b[2 * j] = v.toByte(); b[2 * j + 1] = (v shr 8).toByte() }
                                os.write(b, 0, m * 2)
                                i += m
                                progress(0.3f + 0.7f * i / pcm.size)
                            }
                        }
                    } catch (e: Exception) { DiagLog.add("lyrics", "speech audio feed stopped: ${e.message}") }
                }.apply { isDaemon = true; name = "asr-feed" }.start()
                cont.invokeOnCancellation { android.os.Handler(android.os.Looper.getMainLooper()).post { finish("Cancelled") } }
            }
        }
        return words to err
    }

    // ---------------- 照合
    private class Tok(val s: String, val line: Int, val pos: Int)

    private fun normJa(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
        val sb = StringBuilder()
        for (c in n) {
            val cc = if (c in 'ァ'..'ヶ') (c - 0x60) else c
            if (Character.isLetterOrDigit(cc)) sb.append(cc)
        }
        return sb.toString()
    }

    private fun tokens(text: String, ja: Boolean): List<String> =
        if (ja) normJa(text).map { it.toString() }
        else Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().replace("’", "'").split(Regex("[^\\p{L}\\p{N}']+"))
            .map { it.replace("'", "") }.filter { it.isNotEmpty() }

    private fun same(a: String, b: String, ja: Boolean): Boolean {
        if (a == b) return true
        if (ja || a.length < 4 || b.length < 4) return false
        // 1 文字違いまで（歌で語尾が崩れる・聞き違い）
        if (abs(a.length - b.length) > 1) return false
        var i = 0; var j = 0; var diff = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++ } else { diff++; if (diff > 1) return false; if (a.length > b.length) i++ else if (b.length > a.length) j++ else { i++; j++ } }
        }
        return diff + (a.length - i) + (b.length - j) <= 1
    }

    /** 聞き取った言葉と歌詞を照合して、各行の時刻を出す。 */
    fun match(lines: List<LyricLine>, heard: List<Pair<String, Long>>, ja: Boolean, durationMs: Long): Outcome {
        val lyr = ArrayList<Tok>()
        lines.forEachIndexed { li, l -> tokens(l.text, ja).forEachIndexed { k, s -> lyr += Tok(s, li, k) } }
        val rec = ArrayList<Pair<String, Long>>()
        for ((w, ts) in heard) for (s in tokens(w, ja)) rec += s to ts
        if (lyr.size < 5 || rec.size < 5) return Outcome(null, 0, rec.size, "Too few words heard")
        // 最長共通部分列（O(n·m)、歌詞 1000 × 聞き取り 1000 程度まで）
        val n = lyr.size; val m = rec.size
        if (n.toLong() * m > 6_000_000L) return Outcome(null, 0, m, "Song too long to match")
        val dp = Array(n + 1) { ShortArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            dp[i][j] = if (same(lyr[i].s, rec[j].first, ja)) (dp[i + 1][j + 1] + 1).toShort() else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
        val pairs = ArrayList<Pair<Int, Long>>() // 歌詞の語の番号 → 時刻
        var i = 0; var j = 0
        while (i < n && j < m) {
            if (same(lyr[i].s, rec[j].first, ja) && dp[i][j] == (dp[i + 1][j + 1] + 1).toShort()) { pairs += i to rec[j].second; i++; j++ }
            else if (dp[i + 1][j] >= dp[i][j + 1]) i++ else j++
        }
        // 連続して一致した所だけ（日本語は 3 文字、英語は 2 語以上続いた所）。時刻が逆戻りするものも除く
        val run = if (ja) 3 else 2
        val keep = ArrayList<Pair<Int, Long>>()
        var s = 0
        while (s < pairs.size) {
            var e = s
            while (e + 1 < pairs.size && pairs[e + 1].first == pairs[e].first + 1) e++
            if (e - s + 1 >= run) for (q in s..e) keep += pairs[q]
            s = e + 1
        }
        val mono = ArrayList<Pair<Int, Long>>()
        for (p in keep) if (mono.isEmpty() || p.second >= mono.last().second) mono += p
        val needed = maxOf(6, (lines.count { it.text.isNotBlank() } * 0.3).toInt())
        val anchoredLines = mono.map { lyr[it.first].line }.distinct().size
        DiagLog.add("lyrics", "speech: heard ${rec.size} tokens, matched ${pairs.size}, kept ${mono.size}, lines anchored $anchoredLines")
        if (anchoredLines < needed) return Outcome(null, mono.size, rec.size, "Too few lyrics recognised")
        // 行ごとの歌い出し：その行の最初の一致の時刻から、行の頭までの語数ぶん戻す（1 語 0.3 秒・1 文字 0.15 秒）
        val per = if (ja) 150L else 300L
        val start = LongArray(lines.size) { -1 }
        for ((ti, ts) in mono) {
            val tk = lyr[ti]
            if (start[tk.line] < 0) start[tk.line] = (ts - tk.pos * per).coerceAtLeast(0)
        }
        // 一致の無い行：前後の一致した行の間を、元の時刻（あれば）か語数で割り振る
        val idx = lines.indices.filter { start[it] >= 0 }
        val out = lines.indices.map { li -> start[li] }.toLongArray()
        val tokCount = lines.map { tokens(it.text, ja).size.coerceAtLeast(1) }
        for (li in lines.indices) {
            if (out[li] >= 0) continue
            val a = idx.lastOrNull { it < li }; val b = idx.firstOrNull { it > li }
            out[li] = when {
                a != null && b != null -> {
                    val oa = lines[a].timeMs; val ob = lines[b].timeMs; val ol = lines[li].timeMs
                    val f = if (oa >= 0 && ob > oa && ol >= 0) (ol - oa).toDouble() / (ob - oa)
                    else (a until li).sumOf { tokCount[it] }.toDouble() / (a until b).sumOf { tokCount[it] }
                    start[a] + ((start[b] - start[a]) * f.coerceIn(0.0, 1.0)).toLong()
                }
                a != null -> start[a] + (if (lines[li].timeMs >= 0 && lines[a].timeMs >= 0) lines[li].timeMs - lines[a].timeMs else (a until li).sumOf { tokCount[it] } * per)
                b != null -> (start[b] - (if (lines[li].timeMs >= 0 && lines[b].timeMs >= 0) lines[b].timeMs - lines[li].timeMs else (li until b).sumOf { tokCount[it] } * per)).coerceAtLeast(0)
                else -> 0
            }
        }
        for (k in 1 until out.size) if (out[k] < out[k - 1] + 100) out[k] = out[k - 1] + 100
        val res = lines.mapIndexed { li, l -> l.copy(timeMs = out[li].coerceAtMost(maxOf(durationMs, out[li])), words = emptyList()) }
        return Outcome(res, mono.size, rec.size, "OK")
    }

    /** 全体：歌声を抜き出し → 聞き取り → 照合。 */
    suspend fun align(ctx: Context, t: Track, l: Lyrics, progress: (Float) -> Unit): Outcome {
        if (Build.VERSION.SDK_INT < 34) return Outcome(null, 0, 0, "Needs Android 14 or later")
        if (t.isRemote) return Outcome(null, 0, 0, "Only songs on this phone")
        val text = l.lines.joinToString("\n") { it.text }
        val ja = language(text) == "ja-JP"
        val pcm = withContext(Dispatchers.Default) { runCatching { vocals16k(ctx, t, progress) }.getOrNull() } ?: return Outcome(null, 0, 0, "Couldn’t read the song")
        val (heard, err) = recognize(ctx, pcm, language(text), progress)
        DiagLog.add("lyrics", "speech: ${heard.size} parts, last at ${heard.lastOrNull()?.second ?: 0} ms, song ${t.durationMs} ms" + (err?.let { ", $it" } ?: ""))
        if (heard.isEmpty()) return Outcome(null, 0, 0, err ?: "Nothing recognised")
        return withContext(Dispatchers.Default) { match(l.lines, heard, ja, t.durationMs) }
    }
}

/** 基数 2 の FFT（長さは 2 のべき乗、逆変換も。スケーリングは呼ぶ側）。 */
private class FftIo(private val n: Int) {
    private val cosT = DoubleArray(n / 2) { cos(-2 * PI * it / n) }
    private val sinT = DoubleArray(n / 2) { sin(-2 * PI * it / n) }
    private val rev = IntArray(n).also { r -> val bits = Integer.numberOfTrailingZeros(n); for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits) }

    fun run(r: DoubleArray, i: DoubleArray, inverse: Boolean) {
        for (k in 0 until n) { val j = rev[k]; if (j > k) { var t = r[k]; r[k] = r[j]; r[j] = t; t = i[k]; i[k] = i[j]; i[j] = t } }
        var len = 2
        while (len <= n) {
            val step = n / len; val h = len / 2; var s = 0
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
}
