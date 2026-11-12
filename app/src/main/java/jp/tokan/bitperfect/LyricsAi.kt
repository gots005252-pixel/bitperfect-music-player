package jp.tokan.bitperfect

import android.content.Context
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * AI で歌詞の時刻を合わせる（版 153〜。設定の「AI と翻訳」に鍵があり、「歌詞の時刻合わせ」がオンのとき）。
 * 音の大きさの手がかり（LyricsSync）では「どの行を歌っているか」を見分けられないので、言葉を聞き取れる AI を使う：
 *  1. 曲をデコードし、歌声の帯域（中央の成分 (L+R)/2 の 100 Hz〜7 kHz）を 16 kHz・モノラルにする
 *  2. OpenAI / Groq があれば書き起こし（Whisper、言葉ごとの時刻）→ 歌詞の文字・単語と順番を守って照合し、行ごとの歌い出しを出す
 *     無ければ Gemini に音声と歌詞の行を渡して、行ごとの歌い出しをもらう
 *  3. 当てにならない値を除く：前後 5 行の中央値から 1.5 秒以上外れた行・順番が逆戻りする行を捨てる。残りが歌詞の 3 割（6 行）未満なら使わない
 *  4. 時刻付きの歌詞（LRC）：残った行のずれ量（中央値で滑らかにしたもの）で区間ごとに動かす（LyricsSync.pinShift）
 *     時刻の無い歌詞：残った行を固定点にして、間の行は歌声の手がかりで埋める（LyricsSync.solve）
 * 送るのは歌声の音声（3〜5 分で約 6〜10 MB）と歌詞の行だけ。結果はメモリにだけ持つ（タグへの保存は利用者が選ぶ）。
 */
object LyricsAi {
    private const val RATE = 16_000

    /** 曲を歌声の帯域の 16 kHz モノラルにする（最大 10 分）。 */
    private fun vocals(ctx: Context, t: Track): ShortArray? = runCatching {
        PcmSources.open(ctx, t.uri).use { src ->
            val fmt = src.output
            val ch = fmt.channels
            val hp = Biquad().apply { highPass(100.0, fmt.sampleRate.toDouble(), 0.707) }
            val lp1 = Biquad().apply { lowPass(7000.0, fmt.sampleRate.toDouble(), 0.5412) }
            val lp2 = Biquad().apply { lowPass(7000.0, fmt.sampleRate.toDouble(), 1.3066) }
            val step = fmt.sampleRate.toDouble() / RATE
            val out = ShortArray(RATE * 600)
            var n = 0; var pos = 0.0; var idx = 0L; var prev = 0.0; var peak = 1e-6
            val tmp = DoubleArray(RATE * 600)
            val buf = ByteArray(8192 * fmt.frameBytes); val x = FloatArray(8192 * ch)
            loop@ while (true) {
                val r = src.read(buf); if (r <= 0) break
                val cnt = PcmCodec.toFloat(buf, r, fmt, x) / ch
                for (i in 0 until cnt) {
                    var m = 0.0; for (c in 0 until min(ch, 2)) m += x[i * ch + c]; m /= min(ch, 2)
                    val y = lp2.process(lp1.process(hp.process(m)))
                    // 直線補間で 16 kHz に
                    while (pos <= idx) {
                        if (n >= tmp.size) break@loop
                        val fr = pos - (idx - 1)
                        val v = prev + (y - prev) * fr
                        tmp[n++] = v; if (abs(v) > peak) peak = abs(v)
                        pos += step
                    }
                    prev = y; idx++
                }
            }
            val g = 0.7 * 32767 / peak
            for (i in 0 until n) out[i] = (tmp[i] * g).toInt().coerceIn(-32768, 32767).toShort()
            out.copyOf(n)
        }
    }.onFailure { DiagLog.add("ai", "vocals for timing failed: ${it.message}") }.getOrNull()

    private fun hira(c: Char) = if (c in 'ァ'..'ヶ') c - 0x60 else c

    /** 照合用の単位：日本語・中国語・韓国語は 1 文字ずつ（カタカナはひらがなに）、それ以外は単語。記号は捨てる。 */
    private fun tokens(s: String): List<String> {
        val out = ArrayList<String>(); val w = StringBuilder()
        fun flush() { if (w.isNotEmpty()) { out += w.toString().lowercase(); w.setLength(0) } }
        for (ch in java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)) {
            when {
                ch in 'ぁ'..'ゖ' || ch in 'ァ'..'ヶ' || ch in '一'..'鿿' || ch in '가'..'힣' || ch == 'ー' -> { flush(); out += hira(ch).toString() }
                ch.isLetterOrDigit() || ch == '\'' -> w.append(ch)
                else -> flush()
            }
        }
        flush(); return out
    }

    private fun same(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length < 4 || b.length < 4 || abs(a.length - b.length) > 1) return false
        // 1 文字違いまで同じとみなす（英単語の聞き違い・綴りの揺れ）
        var i = 0; var j = 0; var diff = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++; continue }
            if (++diff > 1) return false
            when { a.length > b.length -> i++; b.length > a.length -> j++; else -> { i++; j++ } }
        }
        return diff + (a.length - i) + (b.length - j) <= 1
    }

    /** 書き起こしの言葉と歌詞を順番を守って照合（最長共通部分列）し、行の番号 → 歌い出し（ミリ秒）。 */
    fun matchWords(lines: List<String>, words: List<Pair<Long, String>>): Map<Int, Long> {
        val lt = ArrayList<String>(); val lineOf = ArrayList<Int>(); val posInLine = ArrayList<Int>()
        lines.forEachIndexed { li, s -> tokens(s).forEachIndexed { k, tk -> lt += tk; lineOf += li; posInLine += k } }
        val at = ArrayList<String>(); val atT = ArrayList<Long>()
        for ((i, wd) in words.withIndex()) {
            val tk = tokens(wd.second)
            val next = words.getOrNull(i + 1)?.first ?: (wd.first + 400)
            val dur = (next - wd.first).coerceIn(80, 1500)
            tk.forEachIndexed { k, s -> at += s; atT += wd.first + dur * k / max(1, tk.size) }
        }
        val n = lt.size; val m = at.size
        if (n == 0 || m == 0 || n.toLong() * m > 12_000_000L) return emptyMap()
        val dp = Array(n + 1) { ShortArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0)
            dp[i][j] = if (same(lt[i], at[j])) (dp[i + 1][j + 1] + 1).toShort() else max(dp[i + 1][j].toInt(), dp[i][j + 1].toInt()).toShort()
        val pairs = ArrayList<Pair<Int, Int>>()
        var i = 0; var j = 0
        while (i < n && j < m) {
            if (same(lt[i], at[j]) && dp[i][j].toInt() == dp[i + 1][j + 1] + 1) { pairs += i to j; i++; j++ }
            else if (dp[i + 1][j] >= dp[i][j + 1]) i++ else j++
        }
        // 連続して一致した所だけ使う（日本語 3 文字・英語 2 語以上）
        val keep = BooleanArray(pairs.size)
        var a = 0
        while (a < pairs.size) {
            var b = a
            while (b + 1 < pairs.size && pairs[b + 1].first == pairs[b].first + 1 && pairs[b + 1].second == pairs[b].second + 1) b++
            val cjk = lt[pairs[a].first].length == 1
            if (b - a + 1 >= (if (cjk) 3 else 2)) for (k in a..b) keep[k] = true
            a = b + 1
        }
        val out = HashMap<Int, Long>()
        for ((k, p) in pairs.withIndex()) {
            if (!keep[k]) continue
            val li = lineOf[p.first]
            if (li in out) continue
            val unit = if (lt[p.first].length == 1) 150 else 300
            out[li] = (atT[p.second] - posInLine[p.first] * unit).coerceAtLeast(0)
        }
        return out
    }

    /** 当てにならない値を除く：前後 5 行の中央値から 1.5 秒以上外れたもの、順番が逆戻りするもの。 */
    private fun clean(raw: Map<Int, Long>, ref: (Int) -> Long?): Map<Int, Long> {
        val ks = raw.keys.sorted()
        val d = ks.associateWith { k -> raw[k]!! - (ref(k) ?: raw[k]!!) }
        val out = LinkedHashMap<Int, Long>()
        var last = -1L
        for ((n, k) in ks.withIndex()) {
            val win = ks.subList(max(0, n - 2), min(ks.size, n + 3)).map { d[it]!! }.sorted()
            val med = win[win.size / 2]
            if (abs(d[k]!! - med) > 1500) continue
            val t = raw[k]!!
            if (t < last) continue
            out[k] = t; last = t
        }
        return out
    }

    /**
     * 歌詞 l を AI で合わせ直す。使えなければ null（呼び出し側は今の結果のまま）。f は曲の特徴（時刻の無い歌詞の間を埋める用）。
     */
    fun align(ctx: Context, t: Track, l: Lyrics, f: LyricsSync.Features?): Lyrics? {
        if (t.isRemote || !AiClient.useFor(ctx, "timing")) return null
        val viaWhisper = AiClient.canTranscribe(ctx)
        if (!viaWhisper && !AiClient.canListen(ctx)) return null
        fun sungOf(b: List<LyricLine>) = b.indices.filter { b[it].text.isNotBlank() && !b[it].text.startsWith('\u0000') }
        var src = l.original ?: l
        var base = src.lines.let { LyricsStore.fixLeadIn(it) ?: it }
        var sung = sungOf(base)
        if (sung.size < 4) return null
        val pcm = vocals(ctx, t) ?: return null
        val wav = AiClient.wav(pcm, RATE)
        var texts = sung.map { base[it].text }
        val lang = LyricsTranslate.script(texts.joinToString(" "))?.takeIf { it != "latin" }
        // 書き起こし（精度が高い）→ 使えない・使い切ったら Gemini
        var how = "transcription"
        val words = if (viaWhisper) AiClient.transcribeWords(ctx, wav, lang) else null
        var raw: Map<Int, Long>? = words?.let { matchWords(texts, it) }?.takeIf { it.size >= 4 }
        // 版 164〜：時刻付きの歌詞が複数ある（タグと LRCLIB の登録）なら、聞き取った言葉の時刻に一番近いものを土台にする
        // （タグの時刻が数秒ずれていて、音の強さだけでは見分けられない曲がある）
        if (words != null && l.synced) {
            class Alt(val src: Lyrics, val base: List<LyricLine>, val sung: List<Int>, val raw: Map<Int, Long>, val err: Long)
            fun alt(x: Lyrics): Alt? {
                val b = x.lines.let { LyricsStore.fixLeadIn(it) ?: it }; val sg = sungOf(b); if (sg.size < 4) return null
                val r = matchWords(sg.map { b[it].text }, words); if (r.size < max(6, (sg.size * 0.3).toInt())) return null
                val e = r.map { (k, v) -> abs(v - b[sg[k]].timeMs) }.sorted()
                return Alt(x, b, sg, r, e[e.size / 2])
            }
            val others = if (t.isRemote) emptyList() else LyricsFetch.candidates(t).mapNotNull { Lrc.parse(it, fromTag = false, source = "LRCLIB")?.takeIf { x -> x.synced } }
            val alts = (listOf(src) + others).distinctBy { it.text }.mapNotNull { alt(it) }
            alts.forEach { DiagLog.add("lyrics", "AI timing: ${it.src.source} entry is ${it.err} ms from the heard words (median)") }
            alts.minByOrNull { it.err }?.let { b -> if (b.src !== src) DiagLog.add("lyrics", "AI timing: using the ${b.src.source} entry as the base")
                src = b.src; base = b.base; sung = b.sung; texts = sung.map { base[it].text }; raw = b.raw }
        }
        if (raw == null && AiClient.canListen(ctx)) { how = "Gemini"; raw = AiClient.geminiAlign(ctx, wav, texts) }
        if (raw == null) return null
        // 歌詞の行の番号（空行を除いた並び）→ 元の行の番号
        val byLine = raw.mapKeys { sung[it.key] }
        val synced = l.synced && base.any { it.timeMs >= 0 }
        val good = clean(byLine) { k -> if (synced) base[k].timeMs.takeIf { it >= 0 } else null }
        val need = max(6, (sung.size * 0.3).toInt())
        DiagLog.add("lyrics", "AI timing ($how): ${raw.size} lines placed, ${good.size} kept of ${sung.size} (need $need)")
        if (good.size < need) return null
        val out = if (synced) {
            // ずれ量を前後 5 行の中央値で滑らかにして、その量で区間ごとに動かす
            val ks = good.keys.sorted()
            val d = ks.associateWith { good[it]!! - base[it].timeMs }
            val pins = ks.withIndex().associate { (n, k) ->
                val win = ks.subList(max(0, n - 2), min(ks.size, n + 3)).map { d[it]!! }.sorted()
                k to (base[k].timeMs + win[win.size / 2]).coerceAtLeast(0)
            }
            LyricsSync.pinShift(base.map { it.copy(pinned = false) }, pins).map { it.copy(pinned = false) }
        } else {
            val probe = base.mapIndexed { k, x -> x.copy(timeMs = good[k] ?: -1, pinned = false) }
            val s = f?.let { LyricsSync.solve(probe, it, hint = false, extraAnchors = good) }
            if (s != null) LyricsSync.apply(probe, s)
            else {
                // 曲の特徴が無ければ、固定した行の間を音の数で割り振る
                val u = base.map { LyricsSync.units(it.text) }
                val ks = good.keys.sorted()
                base.mapIndexed { k, x ->
                    val b = ks.lastOrNull { it <= k }; val a = ks.firstOrNull { it >= k }
                    val tt = when {
                        b != null && a != null && a != b -> good[b]!! + ((good[a]!! - good[b]!!) * (b until k).sumOf { u[it] } / (b until a).sumOf { u[it] }.coerceAtLeast(1.0)).toLong()
                        b != null -> good[b]!! + ((b until k).sumOf { u[it] } * 280).toLong()
                        else -> (good[a!!]!! - ((k until a).sumOf { u[it] } * 280).toLong()).coerceAtLeast(0)
                    }
                    x.copy(timeMs = tt, conf = if (k in good) 1f else 0.6f)
                }
            }
        }
        return src.copy(lines = out, text = LyricsAlign.toLrc(out), synced = true, aligned = true, changed = true, estimated = false,
            byAi = how, original = l.original ?: l)
    }
}
