package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs

/** 歌詞の 1 行。timeMs は歌い始めの時刻（時刻の無い歌詞は -1）。words は単語ごとの時刻（拡張 LRC の <mm:ss.xx>、無ければ空）。conf は音から合わせた時刻の確からしさ（0〜1、合わせていなければ 1）。
 * pinned = 利用者が「いまこの行」と示して固定した行（合わせ直しても動かさない）。 */
data class LyricLine(val timeMs: Long, val text: String, val words: List<Pair<Long, String>> = emptyList(), val conf: Float = 1f, val pinned: Boolean = false)

/**
 * 歌詞。text は保存する形（時刻付きなら LRC、無ければふつうの文）。fromTag = 曲のタグに入っていたもの。
 */
data class Lyrics(
    val text: String, val lines: List<LyricLine>, val synced: Boolean, val fromTag: Boolean, val source: String,
    val aligned: Boolean = false,      // 歌声に合わせる処理を済ませたか
    val shiftMs: Long = 0,             // 全体のずれの補正量
    val scale: Double = 1.0,           // 速さの補正
    val moved: Int = 0,                // 行ごとに寄せた行の数
    val changed: Boolean = false,      // 補正で時刻が変わったか（タグに保存し直す価値がある）
    val original: Lyrics? = null,      // 自動補正の前（元に戻す用）
    val byListening: Int = 0,          // 歌声の聞き取りで合わせたとき、一致した言葉の数
    val estimated: Boolean = false,    // 時刻の無い歌詞に、曲の音から時刻を付けた（LyricsSync）
    val byAi: String? = null,          // AI で時刻を合わせた（"transcription" / "Gemini"）
) {
    val pinned: Int get() = lines.count { it.pinned }
}

/**
 * LRC 形式（[mm:ss.xx]歌詞）の読み書き。1 行に時刻が複数あれば同じ歌詞を複数の時刻に置く。
 * [offset:±ms] に対応。拡張 LRC（行の中の <mm:ss.xx>単語）は単語ごとの時刻として読む。
 */
object Lrc {
    private val stamp = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
    private val word = Regex("<(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?>")
    private val offsetTag = Regex("^\\s*\\[offset:\\s*([+-]?\\d+)\\s*]", RegexOption.IGNORE_CASE)

    private fun ms(m: MatchResult): Long {
        val (mm, ss, frac) = m.destructured
        val f = when (frac.length) { 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
        return mm.toLong() * 60_000 + ss.toLong() * 1000 + f
    }

    fun isSynced(text: String) = text.lineSequence().count { stamp.containsMatchIn(it) } >= 3

    fun parse(text: String, fromTag: Boolean, source: String): Lyrics? {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (clean.isEmpty()) return null
        if (!isSynced(clean)) {
            val lines = clean.lines().map { LyricLine(-1, it.trim()) }
            return Lyrics(clean, lines, synced = false, fromTag = fromTag, source = source)
        }
        var offset = 0L
        val out = ArrayList<LyricLine>()
        for (raw in clean.lines()) {
            val off = offsetTag.find(raw)
            if (off != null) { offset = off.groupValues[1].toLongOrNull() ?: 0L; continue }
            val stamps = ArrayList<Long>()
            var rest = raw
            while (true) {
                val m = stamp.find(rest) ?: break
                if (m.range.first != rest.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)) break
                stamps += ms(m); rest = rest.substring(m.range.last + 1)
            }
            if (stamps.isEmpty()) continue // [ti:…] などの情報行・時刻の無い行
            // 拡張 LRC：<時刻>単語
            val words = ArrayList<Pair<Long, String>>()
            val ws = word.findAll(rest).toList()
            if (ws.isNotEmpty()) {
                ws.forEachIndexed { i, m ->
                    val end = if (i + 1 < ws.size) ws[i + 1].range.first else rest.length
                    val w = rest.substring(m.range.last + 1, end)
                    if (w.isNotEmpty()) words += (ms(m) - offset) to w
                }
            }
            val lineText = rest.replace(word, "").trim()
            stamps.forEach { s -> out += LyricLine((s - offset).coerceAtLeast(0), lineText, words) }
        }
        if (out.isEmpty()) return null
        out.sortBy { it.timeMs }
        return Lyrics(clean, out, synced = true, fromTag = fromTag, source = source)
    }

    /** 時刻 positionMs に歌っている行（まだ始まっていなければ -1）。 */
    fun current(lines: List<LyricLine>, positionMs: Long): Int {
        var lo = 0; var hi = lines.size - 1; var ans = -1
        while (lo <= hi) { val mid = (lo + hi) ushr 1; if (lines[mid].timeMs <= positionMs) { ans = mid; lo = mid + 1 } else hi = mid - 1 }
        return ans
    }

    /**
     * 画面に出す行。LRC の空の行は「ここで歌が止まる」という印なので、
     *  - 次の歌まで 6 秒以上あく所だけ「♪ 間奏」として出し、短い息継ぎの空行は出さない（前の行が続く）
     *  - 最初の歌詞が 3 秒以降なら、先頭に「♪ 前奏」を置く（歌い出しまでの間）
     *  - 最後の空行は「♪」として出す（後奏）
     */
    fun display(lines: List<LyricLine>): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        val firstSung = lines.firstOrNull { it.text.isNotBlank() }?.timeMs ?: return lines
        if (firstSung >= 3000) out += LyricLine(0, INTRO)
        lines.forEachIndexed { i, l ->
            if (l.text.isNotBlank()) { out += l; return@forEachIndexed }
            if (l.timeMs < firstSung) return@forEachIndexed // 前奏の空行は先頭の印にまとめた
            val next = lines.drop(i + 1).firstOrNull { it.text.isNotBlank() }
            if (next == null) out += LyricLine(l.timeMs, OUTRO)
            else if (next.timeMs - l.timeMs >= 6000) out += LyricLine(l.timeMs, INTERLUDE)
        }
        return out
    }
    const val INTRO = "\u0000intro"; const val INTERLUDE = "\u0000interlude"; const val OUTRO = "\u0000outro"

    fun format(ms: Long): String = "[%02d:%02d.%02d]".format(ms / 60_000, ms / 1000 % 60, ms / 10 % 100)
}

/**
 * 曲のファイルに埋め込まれた歌詞を読む（音のデータは読まない。先頭のタグ・MP4 の目次だけ）。
 *  - FLAC：VORBIS_COMMENT の LYRICS / UNSYNCEDLYRICS / SYNCEDLYRICS
 *  - MP3・WAV（id3 チャンク）：ID3v2 の SYLT（時刻付き、ミリ秒）／ USLT（時刻付き LRC が入っていることも多い）
 *  - M4A：iTunes の ©lyr
 * 時刻付きのものがあればそちらを優先する。
 */
object LyricsTags {
    fun read(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd -> FileInputStream(pfd.fileDescriptor).channel.use { read(it) } }
    }.getOrNull()

    fun read(ch: FileChannel): String? {
        val head = bytes(ch, 0, 12) ?: return null
        val s4 = String(head, 0, 4, Charsets.ISO_8859_1)
        return when {
            s4 == "fLaC" -> flac(ch, 4)
            s4.startsWith("ID3") -> {
                val size = syncsafe(head, 6) + 10L + (if (head[5].toInt() and 0x10 != 0) 10 else 0)
                val after = bytes(ch, size, 4)
                if (after != null && String(after, Charsets.ISO_8859_1) == "fLaC") flac(ch, size + 4)
                else bytes(ch, 0, size.toInt().coerceAtMost(32 shl 20))?.let { id3(it) }
            }
            String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> mp4(ch)
            s4 == "RIFF" && String(head, 8, 4, Charsets.ISO_8859_1) == "WAVE" -> wav(ch)
            else -> null
        }
    }

    private fun bytes(ch: FileChannel, at: Long, n: Int): ByteArray? {
        if (n < 0 || at < 0 || at + n > ch.size()) return null
        val b = ByteBuffer.allocate(n); ch.position(at)
        while (b.hasRemaining()) if (ch.read(b) <= 0) return null
        return b.array()
    }

    private fun pick(cands: List<String>): String? {
        val c = cands.map { it.trim() }.filter { it.isNotEmpty() }
        return c.firstOrNull { Lrc.isSynced(it) } ?: c.firstOrNull()
    }

    private fun flac(ch: FileChannel, start: Long): String? {
        var p = start
        while (p + 4 <= ch.size()) {
            val h = bytes(ch, p, 4) ?: return null
            val last = h[0].toInt() and 0x80 != 0; val type = h[0].toInt() and 0x7F
            val len = ((h[1].toInt() and 0xFF) shl 16) or ((h[2].toInt() and 0xFF) shl 8) or (h[3].toInt() and 0xFF)
            if (type == 4) {
                val b = bytes(ch, p + 4, len) ?: return null
                val bb = ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val vl = bb.int; bb.position(4 + vl)
                val found = ArrayList<String>()
                repeat(bb.int) {
                    val l = bb.int; val c = String(b, bb.position(), l, Charsets.UTF_8); bb.position(bb.position() + l)
                    val k = c.substringBefore('=').uppercase()
                    if (k == "LYRICS" || k == "UNSYNCEDLYRICS" || k == "SYNCEDLYRICS" || k == "UNSYNCED LYRICS") found += c.substringAfter('=')
                }
                return pick(found)
            }
            if (last) break
            p += 4 + len
        }
        return null
    }

    /** ID3v2.3 / 2.4（2.2 は ULT のみ）。 */
    fun id3(t: ByteArray): String? {
        if (t.size < 10) return null
        val major = t[3].toInt()
        val end = minOf(t.size, 10 + syncsafe(t, 6))
        var p = 10
        val found = ArrayList<String>()
        if (major == 2) {
            while (p + 6 <= end) {
                val id = String(t, p, 3, Charsets.ISO_8859_1); if (t[p].toInt() == 0) break
                val len = ((t[p + 3].toInt() and 0xFF) shl 16) or ((t[p + 4].toInt() and 0xFF) shl 8) or (t[p + 5].toInt() and 0xFF)
                if (p + 6 + len > end) break
                if (id == "ULT") uslt(t.copyOfRange(p + 6, p + 6 + len))?.let { found += it }
                p += 6 + len
            }
            return pick(found)
        }
        if (t[5].toInt() and 0x40 != 0) p += if (major == 3) 4 + be32(t, 10) else syncsafe(t, 10)
        while (p + 10 <= end) {
            if (t[p].toInt() == 0) break
            val id = String(t, p, 4, Charsets.ISO_8859_1)
            val len = if (major == 4) syncsafe(t, p + 4) else be32(t, p + 4)
            if (len < 0 || p + 10 + len > end) break
            val body = t.copyOfRange(p + 10, p + 10 + len)
            when (id) {
                "SYLT" -> sylt(body)?.let { found.add(0, it) }
                "USLT" -> uslt(body)?.let { found += it }
            }
            p += 10 + len
        }
        return pick(found)
    }

    private fun charset(enc: Int) = when (enc) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }
    private fun wide(enc: Int) = enc == 1 || enc == 2

    /** 文字コード enc の終端（0 または 00 00）の位置。 */
    private fun term(b: ByteArray, from: Int, enc: Int): Int {
        var i = from
        if (wide(enc)) { while (i + 1 < b.size) { if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) return i; i += 2 } }
        else while (i < b.size) { if (b[i].toInt() == 0) return i; i++ }
        return b.size
    }

    private fun uslt(b: ByteArray): String? {
        if (b.size < 5) return null
        val enc = b[0].toInt()
        val d = term(b, 4, enc)
        val start = d + if (wide(enc)) 2 else 1
        if (start > b.size) return null
        return String(b, start, b.size - start, charset(enc)).trimEnd('\u0000')
    }

    /** SYLT（時刻の単位がミリ秒のものだけ）を LRC の文に直す。 */
    private fun sylt(b: ByteArray): String? {
        if (b.size < 7) return null
        val enc = b[0].toInt(); val fmt = b[4].toInt()
        if (fmt != 2) return null
        var p = term(b, 6, enc) + if (wide(enc)) 2 else 1
        val sb = StringBuilder()
        var cur = StringBuilder(); var curT = -1L
        while (p < b.size) {
            val e = term(b, p, enc)
            val txt = String(b, p, e - p, charset(enc))
            p = e + if (wide(enc)) 2 else 1
            if (p + 4 > b.size) break
            val ms = be32(b, p).toLong() and 0xFFFFFFFFL; p += 4
            // 改行で行が分かれる。行の頭の時刻を行の時刻にする
            val parts = txt.split('\n')
            parts.forEachIndexed { i, part ->
                if (i > 0 || curT < 0) { if (curT >= 0) sb.append(Lrc.format(curT)).append(cur.toString().trim()).append('\n'); cur = StringBuilder(); curT = ms }
                cur.append(part)
            }
        }
        if (curT >= 0) sb.append(Lrc.format(curT)).append(cur.toString().trim()).append('\n')
        return sb.toString().trim().ifEmpty { null }
    }

    private fun mp4(ch: FileChannel): String? {
        fun walk(from: Long, to: Long, want: String): Pair<Long, Long>? {
            var p = from
            while (p + 8 <= to) {
                val h = bytes(ch, p, 16) ?: bytes(ch, p, 8) ?: return null
                var len = be32(h, 0).toLong() and 0xFFFFFFFFL
                val type = String(h, 4, 4, Charsets.ISO_8859_1)
                var hdr = 8L
                if (len == 1L && h.size >= 16) { len = ByteBuffer.wrap(h, 8, 8).long; hdr = 16 }
                if (len == 0L) len = to - p
                if (len < hdr || p + len > to) return null
                if (type == want) return (p + hdr) to (p + len)
                p += len
            }
            return null
        }
        val moov = walk(0, ch.size(), "moov") ?: return null
        val udta = walk(moov.first, moov.second, "udta") ?: return null
        val meta = walk(udta.first, udta.second, "meta") ?: return null
        // meta は version/flags（4 バイト）付きのことが多い
        val ilst = walk(meta.first + 4, meta.second, "ilst") ?: walk(meta.first, meta.second, "ilst") ?: return null
        val lyr = walk(ilst.first, ilst.second, "©lyr") ?: return null
        val data = walk(lyr.first, lyr.second, "data") ?: return null
        val n = (data.second - data.first - 8).toInt()
        val b = bytes(ch, data.first + 8, n) ?: return null
        return String(b, Charsets.UTF_8).trim().ifEmpty { null }
    }

    private fun wav(ch: FileChannel): String? {
        var p = 12L
        while (p + 8 <= ch.size()) {
            val h = bytes(ch, p, 8) ?: return null
            val id = String(h, 0, 4, Charsets.ISO_8859_1)
            val len = ((h[4].toInt() and 0xFF) or ((h[5].toInt() and 0xFF) shl 8) or ((h[6].toInt() and 0xFF) shl 16) or ((h[7].toInt() and 0xFF) shl 24)).toLong() and 0xFFFFFFFFL
            if (id.equals("id3 ", true) && len in 10..(32L shl 20)) return bytes(ch, p + 8, len.toInt())?.let { id3(it) }
            p += 8 + len + (len and 1)
        }
        return null
    }

    private fun syncsafe(b: ByteArray, p: Int) = ((b[p].toInt() and 0x7F) shl 21) or ((b[p + 1].toInt() and 0x7F) shl 14) or ((b[p + 2].toInt() and 0x7F) shl 7) or (b[p + 3].toInt() and 0x7F)
    private fun be32(b: ByteArray, p: Int) = ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
}

/**
 * ネットから歌詞を探す：LRCLIB（https://lrclib.net、登録不要・無料の公開データベース。時刻付きの LRC が多い）。
 * 曲名・アーティスト・アルバム・長さで探し、長さが ±3 秒以内のものだけを使う（別の版の時刻ずれを避ける）。
 */
object LyricsFetch {
    private const val UA = "Tuneingam/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )"
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String? {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 15000
            setRequestProperty("User-Agent", UA); setRequestProperty("Accept", "application/json")
        }
        try {
            return when (c.responseCode) {
                200 -> c.inputStream.bufferedReader().readText()
                404 -> null
                else -> throw java.io.IOException("LRCLIB: HTTP ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    private fun best(o: JSONObject): String? {
        if (o.optBoolean("instrumental")) return null
        return o.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" } ?: o.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" }
    }

    // 曲名の飾り：(feat. …)・[Remastered]・【TV サイズ】・「 - Remastered 2011」など
    private val titleNoise = Regex("""\s*[(\[（【［〔][^)\]）】］〕]*[)\]）】］〕]|\s+[-–—~〜]\s+.*$""")
    private val featSplit = Regex("""(?i)\s*(?:\bfeat\b\.?|\bft\b\.?|\bfeaturing\b|\bwith\b|\bvs\b\.?|&|＆|,|、|，|/|／|×|\bx\b|\band\b)\s*""")
    private val castWords = Regex("""(?i)\b(original (film |motion picture |broadway |soundtrack )?cast( recording)?|soundtrack|ost|cv[:：].*)\b""")

    private fun norm(s: String) = s.lowercase().replace(Regex("[\\s\\p{Punct}「」『』・〜～ー—–'’\"]+"), "")

    private fun titleVariants(t: Track): List<String> {
        val raw = t.title?.trim().orEmpty().ifEmpty { t.displayTitle }
        return listOf(raw, raw.replace(titleNoise, "").trim()).filter { it.isNotBlank() }.distinct()
    }

    private fun artistVariants(t: Track): List<String> {
        val out = LinkedHashSet<String>()
        listOfNotNull(t.artist, t.albumArtist).map { it.trim() }.filter { it.isNotEmpty() && it != Track.UNKNOWN_ARTIST }.forEach { a ->
            out += a
            // 「Peter, Paul & Mary」のように 1 語ずつに分かれるのはグループ名：分けない。
            // 「Frozen Original Film Cast」は作品名で歌手ではない：分けた名前には使わない
            val parts = a.split(featSplit).map { it.trim() }.filter { it.length >= 2 }
            if (parts.size > 1 && parts.all { ' ' !in it && it.all { c -> c.code < 0x3000 } }) return@forEach
            parts.filter { !castWords.containsMatchIn(it) }.forEach { out += it }
        }
        return out.toList()
    }

    private fun synced(o: JSONObject) = o.optString("syncedLyrics").let { it.isNotBlank() && it != "null" }

    /**
     * 見つかれば歌詞（時刻付きなら LRC）。次の順に探し、時刻付きが見つかった時点でやめる：
     *  1) 曲名・アーティスト（「feat.」で分けた各人・「Original Film Cast」などを除いた名前も）・長さで完全一致（/api/get）
     *  2) 曲名とアーティストで検索 3) 曲名だけで検索（長さ ±3 秒、アーティスト名の一部が合うもの）4) 「曲名 アーティスト」の語で検索
     * どれも長さが ±3 秒以内のものだけ使う。探した経過は動作記録（Log）に残す。
     */
    /** 直近に探した曲の、時刻付きの候補（find が最初に返したもの以外も含む）。 */
    private val cands = HashMap<String, List<String>>()
    fun candidates(t: Track): List<String> = synchronized(cands) { cands[t.uri.toString()].orEmpty() }

    // 同じ曲を同時に探さない（今の曲と次の曲の先読みが重なったとき）。結果は 10 分だけ覚える（通信が失敗したときの「見つからない」は覚えない）
    private val finding = HashMap<String, Any>()
    private val found = HashMap<String, Pair<Long, String?>>()
    fun find(t: Track): String? {
        val k = t.uri.toString()
        val lock = synchronized(finding) { finding.getOrPut(k) { Any() } }
        return synchronized(lock) {
            val hit = synchronized(found) { found[k]?.takeIf { System.currentTimeMillis() - it.first < 600_000 } }
            if (hit != null) return@synchronized hit.second
            failed = false
            val r = findNow(t)
            // 見つからなかったときも、通信の失敗がなければ覚える（先読みと画面の2回目で同じ曲を探し直さない）
            if (r != null || !failed) synchronized(found) { if (found.size > 40) found.clear(); found[k] = System.currentTimeMillis() to r }
            else DiagLog.add("lyrics", "LRCLIB: not cached (request failed)")
            r
        }
    }

    // findNow の中で通信が失敗したか（find の曲ごとの lock の中でだけ使う。別の曲と同時に動いても、失敗側に倒れるだけ）
    @Volatile private var failed = false

    private fun findNow(t: Track): String? {
        val titles = titleVariants(t); val artists = artistVariants(t)
        val durS = t.durationMs / 1000.0
        val artistKeys = artists.map(::norm).filter { it.length >= 2 }
        var plain: String? = null
        val others = LinkedHashSet<String>() // 時刻付きの候補（別の人が登録した別の版）。後で曲の歌声に一番合うものを選ぶ
        fun consider(o: JSONObject, needArtist: Boolean): String? {
            if (o.optBoolean("instrumental")) return null
            if (t.durationMs > 0 && abs(o.optDouble("duration", -100.0) - durS) > 3.0) return null
            if (needArtist && artistKeys.isNotEmpty()) {
                val a = norm(o.optString("artistName"))
                if (artistKeys.none { k -> a.contains(k) || k.contains(a) && a.length >= 2 }) return null
            }
            val b = best(o) ?: return null
            if (synced(o)) return b
            if (plain == null) plain = b
            return null
        }
        fun search(q: String, needArtist: Boolean): String? {
            val arr = runCatching { get("https://lrclib.net/api/search?$q")?.let { JSONArray(it) } }
                .onFailure { failed = true; DiagLog.add("lyrics", "LRCLIB search failed: ${it.message}") }.getOrNull() ?: return null
            DiagLog.add("lyrics", "LRCLIB search ${java.net.URLDecoder.decode(q, "UTF-8")} → ${arr.length()} results")
            val list = (0 until arr.length()).map { arr.getJSONObject(it) }.sortedBy { abs(it.optDouble("duration", 1e9) - durS) }
            var first: String? = null
            for (o in list) consider(o, needArtist)?.let { if (first == null) first = it; others += it }
            return first
        }
        fun done(r: String): String { synchronized(cands) { cands[t.uri.toString()] = (listOf(r) + others).distinct().take(6) }; return r }
        // 1) 完全一致
        if (t.durationMs > 0) for (ti in titles) for (ar in artists.take(4)) {
            val q = "track_name=${enc(ti)}&artist_name=${enc(ar)}&duration=${durS.toLong()}" + (t.album?.let { "&album_name=${enc(it)}" } ?: "")
            val o = runCatching { get("https://lrclib.net/api/get?$q")?.let { JSONObject(it) } }
                .onFailure { failed = true; DiagLog.add("lyrics", "LRCLIB get failed: ${it.message}") }.getOrNull()
            DiagLog.add("lyrics", "LRCLIB get “$ti” / “$ar” → ${if (o == null) "none" else if (synced(o)) "timed" else "plain"}")
            // 見つかっても、同じ曲の別の登録（別の版の時刻）も集めておく
            if (o != null) consider(o, false)?.let { search("track_name=${enc(ti)}&artist_name=${enc(ar)}", false); return done(it) }
        }
        // 2) 曲名＋アーティスト 3) 曲名だけ 4) 語で
        for (ti in titles) for (ar in artists.take(3)) search("track_name=${enc(ti)}&artist_name=${enc(ar)}", false)?.let { return done(it) }
        for (ti in titles) search("track_name=${enc(ti)}", true)?.let { return done(it) }
        for (ti in titles) for (ar in artists.take(2)) search("q=${enc("$ti $ar")}", true)?.let { return done(it) }
        return plain
    }
}

/** 再生画面の歌詞：タグ → ネットの順に探す。アプリが動いている間だけ覚えておく。 */
object LyricsStore {
    private val memo = object : LinkedHashMap<String, Lyrics?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lyrics?>?) = size > 100
    }

    fun cached(t: Track): Lyrics? = synchronized(memo) { memo[t.uri.toString()] }
    fun forget(t: Track) = synchronized(memo) { memo.remove(t.uri.toString()) }

    suspend fun load(ctx: Context, t: Track, online: Boolean): Lyrics? = withContext(Dispatchers.IO) {
        synchronized(memo) { if (memo.containsKey(t.uri.toString()) && (memo[t.uri.toString()] != null || !online)) return@withContext memo[t.uri.toString()] }
        val fromTag = if (!t.isRemote) LyricsTags.read(ctx, t.uri)?.let { Lrc.parse(it, fromTag = true, source = "Tag") } else null
        val r = fromTag ?: if (online) runCatching { LyricsFetch.find(t) }.getOrNull()?.let { Lrc.parse(it, fromTag = false, source = "LRCLIB") } else null
        synchronized(memo) { memo[t.uri.toString()] = r }
        r
    }

    fun remember(t: Track, l: Lyrics) = synchronized(memo) { memo[t.uri.toString()] = l }

    /** 手で合わせたずれ（ミリ秒。歌詞の時刻に足す）。アプリが動いている間だけ覚える（ずっと残すなら「タグに保存」）。 */
    private val adjust = HashMap<String, Long>()
    fun adjustOf(t: Track): Long = synchronized(adjust) { adjust[t.uri.toString()] ?: 0L }
    fun setAdjust(t: Track, ms: Long) = synchronized(adjust) { if (ms == 0L) adjust.remove(t.uri.toString()) else adjust[t.uri.toString()] = ms }

    /** 曲の特徴（歌い出し・歌声のある所）。端末には保存せず、直近の数曲ぶんをメモリにだけ持つ（行の固定で合わせ直す用）。 */
    private val feats = object : LinkedHashMap<String, LyricsSync.Features>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsSync.Features>?) = size > 3
    }

    private fun features(ctx: Context, t: Track): LyricsSync.Features? {
        synchronized(feats) { feats[t.uri.toString()]?.let { return it } }
        if (t.isRemote) return null
        val t0 = System.currentTimeMillis()
        val f = runCatching {
            PcmSources.open(ctx, t.uri).use { src ->
                val fmt = src.output
                val an = LyricsAlign.Analyzer(fmt.sampleRate, fmt.channels)
                val buf = ByteArray(8192 * fmt.frameBytes)
                val x = FloatArray(8192 * fmt.channels)
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    val count = PcmCodec.toFloat(buf, n, fmt, x)
                    an.feed(x, count / fmt.channels)
                }
                LyricsSync.features(an.energy, an.hopMs, (an.energy.size * an.hopMs).toLong())
            }
        }.onFailure { DiagLog.add("lyrics", "analysis failed: ${it.message}") }.getOrNull() ?: return null
        DiagLog.add("lyrics", "analysed in ${System.currentTimeMillis() - t0} ms")
        synchronized(feats) { feats[t.uri.toString()] = f }
        return f
    }

    /** 最初に自動で合わせた時刻（評価用。利用者が固定点で直して保存したときに、自動の結果とのずれを記録に出す）。 */
    private val autoTimes = HashMap<String, List<LyricLine>>()

    private fun stats(lines: List<LyricLine>): String {
        val sung = lines.filter { it.timeMs >= 0 && it.text.isNotBlank() && !it.text.startsWith('\u0000') }
        if (sung.isEmpty()) return "no lines"
        val c = sung.map { it.conf }.sorted()
        return "${sung.size} lines, confidence median ${"%.2f".format(c[c.size / 2])}, low (<0.5) ${c.count { it < 0.5f }}"
    }

    /**
     * 歌詞を曲に合わせる（版 143〜の方針）。端末内の曲だけ。
     *  - 時刻付きの歌詞（タグ・LRCLIB）：自動では変えない。実曲 79 曲の試験で、音だけで直す方式は正しい時刻の歌詞も
     *    2〜3 割の行で崩してしまったため。ずれていれば、利用者が行を長押しして固定する（pin）か、
     *    「音から自動で合わせる（試験的）」（autoAlign）を選ぶ。
     *  - 時刻の無い歌詞（貼り付け・写真・LRCLIB の時刻なし）：音から時刻を推定する（estimated。粗いので長押しで直す前提）。
     */
    suspend fun align(ctx: Context, t: Track, l: Lyrics): Lyrics = withContext(Dispatchers.Default) {
        if (l.aligned || t.isRemote) return@withContext l
        if (l.synced && l.fromTag) {
            // 版 163〜：タグの時刻付き歌詞が間違っていることがある（例：別の版の時刻・全体に数秒早い）。LRCLIB の時刻付きの登録と比べ、
            // 曲の歌声（歌い出し・歌声のある所）にはっきり良く合うときだけ LRCLIB を使う。差が小さければタグのまま（自分で直して保存した歌詞を守る）
            better(ctx, t, l)?.let { return@withContext align(ctx, t, it) }
        }
        if (l.synced) {
            // よくある時刻の誤り：1 行目だけが曲の頭（0〜1.5 秒）に置かれ、2 行目まで 8 秒以上あく（前奏の間に 1 行目が出てしまう）。
            // そのときは 1 行目を 2 行目の直前（その行を歌う長さの見積もりぶん前）に移す
            val others = if (l.fromTag) emptyList() else LyricsFetch.candidates(t).filter { it != l.text }
                .mapNotNull { Lrc.parse(it, fromTag = false, source = l.source)?.takeIf { x -> x.synced }?.lines }
            val fixed = fixLeadIn(l.lines, others)
            val out = if (fixed != null) {
                DiagLog.add("lyrics", "first line was at the very start; moved to ${fixed.first { it.timeMs >= 0 && it.text.isNotBlank() }.timeMs} ms")
                l.copy(lines = fixed, text = LyricsAlign.toLrc(fixed), aligned = true, changed = true, original = l)
            } else l.copy(aligned = true)
            return@withContext out.also { remember(t, it); synchronized(autoTimes) { autoTimes[t.uri.toString()] = it.lines } }
        }
        val f = features(ctx, t) ?: return@withContext l.copy(aligned = true).also { remember(t, it) }
        val out = estimate(t, l, f)
        synchronized(autoTimes) { autoTimes[t.uri.toString()] = out.lines }
        remember(t, out)
        out
    }

    private val aiTried = HashSet<String>()

    /**
     * AI で時刻を合わせる（鍵があり、設定でオンのとき。1 曲につきアプリの起動中 1 回だけ）。使えなければ l のまま。
     * 曲全体のデコードと AI の返事を待つので 10 秒〜1 分ほどかかる（その間は今の時刻で表示）。
     */
    suspend fun aiAlign(ctx: Context, t: Track, l: Lyrics): Lyrics = withContext(Dispatchers.IO) {
        if (t.isRemote || l.byAi != null) return@withContext l
        val k = t.uri.toString() + "#" + (l.original ?: l).text.hashCode()
        if (!synchronized(aiTried) { aiTried.add(k) }) return@withContext l
        val f = if (!l.synced || l.estimated) features(ctx, t) else null
        val out = runCatching { LyricsAi.align(ctx, t, l, f) }.onFailure { DiagLog.add("lyrics", "AI timing failed: ${it.message}") }.getOrNull() ?: return@withContext l
        synchronized(autoTimes) { autoTimes[t.uri.toString()] = out.lines }
        remember(t, out)
        out
    }

    private suspend fun better(ctx: Context, t: Track, tag: Lyrics): Lyrics? {
        val first = withContext(Dispatchers.IO) { runCatching { LyricsFetch.find(t) }.getOrNull() } ?: return null
        val texts = (listOf(first) + LyricsFetch.candidates(t)).distinct()
        val cands = texts.mapNotNull { Lrc.parse(it, fromTag = false, source = "LRCLIB")?.takeIf { x -> x.synced } }
        if (cands.isEmpty()) return null
        fun words(ls: List<LyricLine>) = ls.filter { it.timeMs >= 0 && !it.text.startsWith('\u0000') }.joinToString(" ") { it.text }.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        val tw = words(tag.lines).toSet()
        val same = cands.filter { c -> val cw = words(c.lines).toSet(); tw.isNotEmpty() && (tw intersect cw).size >= 0.6 * maxOf(tw.size, cw.size) }
        if (same.isEmpty()) { DiagLog.add("lyrics", "tag lyrics: no matching LRCLIB entry to compare"); return null }
        val f = features(ctx, t) ?: return null
        fun times(ls: List<LyricLine>) = LongArray(ls.size) { if (ls[it].text.isNotBlank() && !ls[it].text.startsWith('\u0000')) ls[it].timeMs else -1 }
        fun per(ls: List<LyricLine>) = LyricsSync.cost(ls, times(ls), f) / ls.count { it.timeMs >= 0 && it.text.isNotBlank() }.coerceAtLeast(1)
        val own = per(tag.lines)
        val best = same.map { it to per(it.lines) }.minByOrNull { it.second } ?: return null
        DiagLog.add("lyrics", "tag lyrics fit ${"%.2f".format(own)} per line, LRCLIB ${"%.2f".format(best.second)} (${same.size} entries)")
        if (best.second > own - 0.10) return null
        DiagLog.add("lyrics", "tag lyrics timing looked wrong; using the LRCLIB entry instead")
        return best.first
    }

    /** 1 行目が曲の頭に置かれた誤りを直した行（直す必要が無ければ null）。 */
    fun fixLeadIn(lines: List<LyricLine>, others: List<List<LyricLine>> = emptyList()): List<LyricLine>? {
        val sung = lines.indices.filter { lines[it].timeMs >= 0 && lines[it].text.isNotBlank() && !lines[it].text.startsWith('\u0000') }
        if (sung.size < 3) return null
        val a = sung[0]; val b = sung[1]
        val t0 = lines[a].timeMs; val t1 = lines[b].timeMs
        if (t0 > 3000 || t1 - t0 < 8000) return null
        fun key(x: String) = x.lowercase().filter { it.isLetterOrDigit() }
        // 同じ曲の別の登録（LRCLIB の別の人の時刻）で 1 行目がもっともらしい位置にあれば、その時刻を使う（2 行目との間隔で比べる）
        val fromOthers = others.mapNotNull { o ->
            val os = o.filter { it.timeMs >= 0 && it.text.isNotBlank() && !it.text.startsWith('\u0000') }
            if (os.size < 3 || key(os[0].text) != key(lines[a].text) || key(os[1].text) != key(lines[b].text)) return@mapNotNull null
            val lead = os[1].timeMs - os[0].timeMs
            if (os[0].timeMs > 3000 && lead in 1500L..12000L) t1 - lead else null
        }.sorted()
        if (fromOthers.isNotEmpty()) {
            val nt = fromOthers[fromOthers.size / 2].coerceIn(t0, t1 - 1000)
            return lines.mapIndexed { i, x -> if (i == a) x.copy(timeMs = nt, words = x.words.map { (w, s) -> (w + nt - t0) to s }) else x }
        }
        // 2 行目以降の行の間隔の中央値と、1 行目の音の数から、1 行目を歌う長さを見積もる（2〜8 秒）
        val gaps = sung.zipWithNext { x, y -> lines[y].timeMs - lines[x].timeMs }.drop(1).filter { it in 800..12000 }.sorted()
        val typical = gaps.getOrNull(gaps.size / 2) ?: 3500L
        val est = (LyricsSync.units(lines[a].text) * 260).toLong().coerceIn(1500, typical * 2)
        val nt = (t1 - est.coerceIn(2000, 8000)).coerceAtLeast(t0)
        return lines.mapIndexed { i, x -> if (i == a) x.copy(timeMs = nt, words = x.words.map { (w, s) -> (w + nt - t0) to s }) else x }
    }

    /** 「音から自動で合わせる（試験的）」：時刻付きの歌詞を、これまでの方式（全体のずれ・区間のずれ・音から作る）で合わせ直す。 */
    suspend fun autoAlign(ctx: Context, t: Track, l: Lyrics): Lyrics = withContext(Dispatchers.Default) {
        val base = l.original ?: l
        if (!base.synced || t.isRemote) return@withContext l
        val f = features(ctx, t) ?: return@withContext l
        val out = alignTimed(t, base.copy(aligned = false), f)
        remember(t, out)
        out
    }

    private fun estimate(t: Track, l: Lyrics, f: LyricsSync.Features): Lyrics {
        val s = LyricsSync.solve(l.lines, f, hint = false)
        if (s == null) { DiagLog.add("lyrics", "estimate failed (too few lines)"); return l.copy(aligned = true) }
        val lines = LyricsSync.apply(l.lines, s)
        DiagLog.add("lyrics", "estimated timing for ${t.displayTitle}: ${stats(lines)}, ${"%.0f".format(s.rateMsPerUnit)} ms per syllable")
        return l.copy(lines = lines, text = LyricsAlign.toLrc(lines), synced = true, aligned = true, changed = true, estimated = true, original = l)
    }

    private fun alignTimed(t: Track, l: Lyrics, f: LyricsSync.Features): Lyrics {
        class Pick(val src: Lyrics, val lines: List<LyricLine>, val cost: Double, val how: String, val r: LyricsAlign.Result?)
        val sungCount = l.lines.count { it.text.isNotBlank() && it.timeMs >= 0 }.coerceAtLeast(1)
        fun timesOf(ls: List<LyricLine>) = LongArray(ls.size) { if (ls[it].text.isNotBlank() && !ls[it].text.startsWith('\u0000')) ls[it].timeMs else -1 }
        fun tryOne(src: Lyrics, tag: String): List<Pick> {
            val out = ArrayList<Pick>()
            out += Pick(src, src.lines, LyricsSync.cost(src.lines, timesOf(src.lines), f), "$tag original", null)
            LyricsAlign.align(src.lines, f.onset, f.hopMs)?.let { r -> out += Pick(src, r.lines, LyricsSync.cost(r.lines, timesOf(r.lines), f), "$tag shift", r) }
            LyricsSync.solve(src.lines, f, hint = true)?.let { s ->
                val ls = LyricsSync.apply(src.lines, s)
                out += Pick(src, ls, LyricsSync.cost(ls, timesOf(ls), f), "$tag sync", null)
            }
            return out
        }
        val picks = ArrayList(tryOne(l, "this"))
        if (!l.fromTag) for (txt in LyricsFetch.candidates(t)) {
            if (txt == l.text) continue
            val cl = Lrc.parse(txt, fromTag = false, source = l.source)?.takeIf { it.synced } ?: continue
            picks += tryOne(cl, "other")
        }
        picks.forEach { DiagLog.add("lyrics", "fit ${it.how}: ${"%.2f".format(it.cost / sungCount)} per line") }
        val orig = picks.first()
        val best = picks.minByOrNull { it.cost } ?: orig
        val better = best !== orig && best.cost < orig.cost - 0.05 * sungCount
        if (!better) {
            DiagLog.add("lyrics", "aligned ${t.displayTitle}: original timing kept")
            return l.copy(aligned = true)
        }
        val switched = best.src !== l
        val r = best.r
        val moved = best.lines.zip(best.src.lines).count { (a, b) -> a.timeMs >= 0 && b.timeMs >= 0 && abs(a.timeMs - b.timeMs) >= 200 }
        val shift = best.lines.zip(best.src.lines).filter { (a, b) -> a.timeMs >= 0 && b.timeMs >= 0 }.map { (a, b) -> a.timeMs - b.timeMs }.sorted().let { if (it.isEmpty()) 0L else it[it.size / 2] }
        DiagLog.add("lyrics", "aligned ${t.displayTitle}: ${best.how}${if (switched) " (other LRCLIB entry)" else ""}, median shift $shift ms, lines moved $moved, ${stats(best.lines)}")
        return best.src.copy(lines = best.lines, text = LyricsAlign.toLrc(best.lines), aligned = true, changed = true,
            shiftMs = shift, scale = r?.scale ?: 1.0, moved = moved, original = l.copy(aligned = true))
    }

    /**
     * 「いまこの行を歌っている」：その行を時刻 ms に固定し、ほかの行を合わせ直す（前の固定もそのまま残る）。
     *  - 時刻付きの歌詞：固定点のずれ量で動かす（音は使わない。LyricsSync.pinShift）。元の LRC の時刻が基準
     *  - 音から推定した歌詞：固定点を守って音から推定し直す（LyricsSync.solve）。曲の特徴が無ければ null
     */
    suspend fun pin(ctx: Context, t: Track, l: Lyrics, line: LyricLine, ms: Long): Lyrics? = withContext(Dispatchers.Default) {
        val i = l.lines.indexOf(line).takeIf { it >= 0 } ?: return@withContext null
        val pins = HashMap<Int, Long>()
        l.lines.forEachIndexed { k, x -> if (x.pinned && x.timeMs >= 0) pins[k] = x.timeMs }
        pins[i] = ms.coerceAtLeast(0)
        val out: List<LyricLine> = if (!l.estimated) {
            // 基準は元の LRC（自動で直した結果が混ざらないように）。行の数が合わなければ今の時刻を基準にする
            val base = (l.original ?: l).lines.takeIf { it.size == l.lines.size && it.indices.all { k -> it[k].text == l.lines[k].text } } ?: l.lines
            LyricsSync.pinShift(base.map { it.copy(pinned = false) }, pins)
        } else {
            val f = features(ctx, t) ?: return@withContext null
            val probe = l.lines.mapIndexed { k, x -> if (k in pins) x.copy(timeMs = pins[k]!!, pinned = true) else x.copy(pinned = false) }
            val s = LyricsSync.solve(probe, f, hint = true) ?: return@withContext null
            LyricsSync.apply(probe, s)
        }
        DiagLog.add("lyrics", "pinned line ${i + 1} at $ms ms (${out.count { it.pinned }} pinned, ${if (l.estimated) "re-estimated from the vocals" else "shift by pins"})")
        val nl = l.copy(lines = out, text = LyricsAlign.toLrc(out), synced = true, aligned = true, changed = true, original = l.original ?: l)
        remember(t, nl)
        nl
    }

    /** 利用者が渡した歌詞の文（貼り付け・写真の文字認識）を使う。時刻が無ければ、端末内の曲なら音から時刻を付ける。 */
    suspend fun useText(ctx: Context, t: Track, text: String, source: String): Lyrics? {
        val l = Lrc.parse(LyricsInput.clean(text), fromTag = false, source = source) ?: return null
        DiagLog.add("lyrics", "lyrics from $source: ${l.lines.size} lines, ${if (l.synced) "timed" else "not timed"}")
        remember(t, l)
        return align(ctx, t, l)
    }

    /** 「タグに保存」のとき：固定点で直した歌詞なら、最初の自動の結果とのずれを記録に出す（合わせ方の評価用）。 */
    fun logSaved(t: Track, saved: List<LyricLine>) {
        val auto = synchronized(autoTimes) { autoTimes[t.uri.toString()] } ?: return
        val pins = saved.count { it.pinned }
        val pairs = saved.filter { it.timeMs >= 0 && it.text.isNotBlank() }.mapNotNull { s -> auto.firstOrNull { it.text == s.text && abs(it.timeMs - s.timeMs) < 30_000 }?.let { abs(it.timeMs - s.timeMs) } }
        if (pairs.isEmpty()) return
        val e = pairs.sorted()
        DiagLog.add("lyrics", "eval on save: $pins pinned, auto vs saved median ${e[e.size / 2]} ms, within 300 ms ${100 * e.count { it <= 300 } / e.size}%, over 1 s ${e.count { it > 1000 }}")
    }
}
