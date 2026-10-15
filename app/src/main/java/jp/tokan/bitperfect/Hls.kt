package jp.tokan.bitperfect

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HLS（.m3u8）のネットラジオを、音声データ（AAC の ADTS / MP3）の連続したバイト列として読む。Android に依存しない。
 *  - マスタープレイリストなら音声だけの版（なければ帯域の最も高い版）を選ぶ
 *  - 生放送：最新の数セグメントから始め、目標時間ごとにプレイリストを読み直して続きを取る
 *  - セグメントは MPEG-TS（AAC / MP3 を取り出す）または ID3 付きの生 AAC / MP3。AES-128 の暗号化にも対応
 *  - fMP4（CMAF）のセグメントは未対応（IOException）
 */
class HlsStream(url: String, private val ua: String = "TokanPlayer") : InputStream() {
    private var mediaUrl: String
    private var lastSeq = -1L
    private var targetMs = 6000L
    private var ended = false
    @Volatile private var closed = false
    private var cur = ByteArray(0)
    private var pos = 0
    private val pending = ArrayDeque<Pair<Long, String>>() // (番号, URL)
    private var key: Triple<String, ByteArray?, ByteArray?>? = null // (URI, 鍵, IV 指定)
    private val keyCache = HashMap<String, ByteArray>()
    private var segKeys = HashMap<Long, Triple<String, ByteArray?, ByteArray?>?>()

    init {
        mediaUrl = Hls.chooseMedia(url, ua)
    }

    override fun read(): Int {
        if (!fill()) return -1
        return cur[pos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, cur.size - pos)
        System.arraycopy(cur, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() { closed = true }

    /** 手元のデータが尽きたら次のセグメントを取る。生放送で新しいセグメントがまだなければ待つ。 */
    private fun fill(): Boolean {
        while (pos >= cur.size) {
            if (closed) return false
            if (pending.isEmpty()) {
                if (ended) return false
                val before = lastSeq
                refresh()
                if (pending.isEmpty()) {
                    if (ended) return false
                    Thread.sleep((targetMs / 2).coerceIn(1000, 5000))
                    if (lastSeq == before) continue
                }
                continue
            }
            val (seq, u) = pending.removeFirst()
            var data = Hls.get(u, ua)
            segKeys.remove(seq)?.let { k -> data = decrypt(data, k, seq) }
            cur = Hls.demux(data); pos = 0
        }
        return true
    }

    private fun refresh() {
        val text = String(Hls.get(mediaUrl, ua), Charsets.UTF_8)
        var seq = 0L
        var t = 6.0
        var k: Triple<String, ByteArray?, ByteArray?>? = key
        val segs = ArrayList<Triple<Long, String, Triple<String, ByteArray?, ByteArray?>?>>()
        var n = 0L
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = line.substringAfter(':').trim().toLongOrNull() ?: 0
                line.startsWith("#EXT-X-TARGETDURATION:") -> t = line.substringAfter(':').trim().toDoubleOrNull() ?: 6.0
                line.startsWith("#EXT-X-ENDLIST") -> ended = true
                line.startsWith("#EXT-X-KEY:") -> {
                    val a = Hls.attrs(line.substringAfter(':'))
                    k = when (a["METHOD"]) {
                        "NONE", null -> null
                        "AES-128" -> Triple(URL(URL(mediaUrl), a["URI"] ?: throw IOException("HLS key without URI")).toString(), null,
                            a["IV"]?.removePrefix("0x")?.removePrefix("0X")?.let(Hls::hex))
                        else -> throw IOException("This station uses DRM (${a["METHOD"]}) and can't be played")
                    }
                }
                line.isEmpty() || line.startsWith("#") -> {}
                else -> { segs += Triple(seq + n, URL(URL(mediaUrl), line).toString(), k); n++ }
            }
        }
        key = k
        targetMs = (t * 1000).toLong()
        // 初回は生放送の先頭付近（最後の 3 つ）から。2 回目以降は新しいものだけ
        val fresh = if (lastSeq < 0) (if (ended) segs else segs.takeLast(3)) else segs.filter { it.first > lastSeq }
        for ((s, u, kk) in fresh) { pending.addLast(s to u); segKeys[s] = kk }
        if (fresh.isNotEmpty()) lastSeq = fresh.last().first
        else if (segs.isNotEmpty() && lastSeq > segs.last().first + 1000) lastSeq = segs.last().first // 番号が振り直された
    }

    private fun decrypt(data: ByteArray, k: Triple<String, ByteArray?, ByteArray?>, seq: Long): ByteArray {
        val keyBytes = keyCache.getOrPut(k.first) { Hls.get(k.first, ua) }
        val iv = k.third ?: ByteArray(16).also { b -> for (i in 0 until 8) b[15 - i] = (seq shr (8 * i)).toByte() }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }
}

object Hls {
    fun isPlaylistType(contentType: String?) = contentType?.lowercase()?.let { "mpegurl" in it || "scpls" in it } == true

    /** HLS のプレイリストか、昔ながらの .m3u / .pls（中の URL が本当の配信先）かを見分ける。 */
    sealed class Kind { class Live(val url: String) : Kind(); class Direct(val url: String) : Kind() }

    fun classify(url: String, ua: String): Kind {
        val text = String(get(url, ua), Charsets.UTF_8)
        if ("#EXT-X-" in text) return Kind.Live(url)
        // .pls（File1=...）または単純な .m3u（URL の並び）
        val u = text.lineSequence().map { it.trim() }.mapNotNull { l ->
            when {
                l.startsWith("File", true) && '=' in l -> l.substringAfter('=').trim()
                l.startsWith("http://") || l.startsWith("https://") -> l
                else -> null
            }
        }.firstOrNull() ?: throw IOException("The station's playlist has no stream")
        if (u.startsWith("http://")) Lan.allowPublicHttp(u)
        return Kind.Direct(u)
    }

    /** マスタープレイリストなら音声の版を選ぶ。メディアプレイリストならそのまま。 */
    fun chooseMedia(url: String, ua: String): String {
        val text = String(get(url, ua), Charsets.UTF_8)
        if ("#EXT-X-STREAM-INF" !in text) return url
        val lines = text.lines().map { it.trim() }
        // 音声だけの別トラック（EXT-X-MEDIA TYPE=AUDIO）があれば最優先
        lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map { attrs(it.substringAfter(':')) }
            .firstOrNull { it["TYPE"] == "AUDIO" && it["URI"] != null && it["DEFAULT"] != "NO" }
            ?.let { return URL(URL(url), it["URI"]).toString() }
        data class V(val bw: Long, val audioOnly: Boolean, val uri: String)
        val vs = ArrayList<V>()
        for (i in lines.indices) if (lines[i].startsWith("#EXT-X-STREAM-INF:")) {
            val a = attrs(lines[i].substringAfter(':'))
            val uri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
            val codecs = a["CODECS"].orEmpty()
            vs += V(a["BANDWIDTH"]?.toLongOrNull() ?: 0, codecs.isEmpty() || !(codecs.contains("avc") || codecs.contains("hvc") || codecs.contains("hev")), URL(URL(url), uri).toString())
        }
        val best = vs.filter { it.audioOnly }.maxByOrNull { it.bw } ?: vs.minByOrNull { it.bw } ?: return url
        return chooseMedia(best.uri, ua) // 入れ子のマスターにも対応
    }

    /** 属性リスト（KEY=VALUE,KEY="VALUE"）。 */
    fun attrs(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""").findAll(s).forEach { m[it.groupValues[1]] = it.groupValues[2].trim('"') }
        return m
    }

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun get(url0: String, ua: String): ByteArray {
        var url = url0
        repeat(6) {
            Lan.require(url)
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 20000; instanceFollowRedirects = false; setRequestProperty("User-Agent", ua)
            }
            try {
                when (val code = c.responseCode) {
                    in 200..299 -> return c.inputStream.use { it.readBytes() }
                    301, 302, 303, 307, 308 -> {
                        val next = URL(URL(url), c.getHeaderField("Location") ?: throw IOException("Redirect without location")).toString()
                        if (next.startsWith("http://")) Lan.allowPublicHttp(next)
                        url = next
                    }
                    else -> throw IOException("The station returned HTTP $code")
                }
            } finally { c.disconnect() }
        }
        throw IOException("Too many redirects")
    }

    /** セグメント → 音声データ（ADTS / MP3 のフレーム列）。 */
    fun demux(seg: ByteArray): ByteArray {
        if (seg.size >= 188 && seg[0] == 0x47.toByte() && (seg.size < 376 || seg[188] == 0x47.toByte())) return demuxTs(seg)
        var p = 0
        // 先頭の ID3 タグ（時刻情報）を飛ばす
        while (p + 10 <= seg.size && seg[p] == 'I'.code.toByte() && seg[p + 1] == 'D'.code.toByte() && seg[p + 2] == '3'.code.toByte()) {
            val size = ((seg[p + 6].toInt() and 0x7F) shl 21) or ((seg[p + 7].toInt() and 0x7F) shl 14) or ((seg[p + 8].toInt() and 0x7F) shl 7) or (seg[p + 9].toInt() and 0x7F)
            p += 10 + size
        }
        if (seg.size > p + 8 && String(seg, p + 4, 4, Charsets.US_ASCII) in setOf("ftyp", "styp", "moof")) {
            throw IOException("This station uses fMP4 segments, which aren't supported yet")
        }
        return if (p == 0) seg else seg.copyOfRange(minOf(p, seg.size), seg.size)
    }

    /** MPEG-TS から音声（AAC ADTS：0x0F、MP3：0x03/0x04）の PES の中身を取り出す。 */
    fun demuxTs(ts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(ts.size)
        var pmtPid = -1
        var audioPid = -1
        var p = 0
        while (p + 188 <= ts.size) {
            if (ts[p] != 0x47.toByte()) { p++; continue } // 同期を取り直す
            val b1 = ts[p + 1].toInt() and 0xFF; val b2 = ts[p + 2].toInt() and 0xFF; val b3 = ts[p + 3].toInt() and 0xFF
            val pid = ((b1 and 0x1F) shl 8) or b2
            val pusi = b1 and 0x40 != 0
            val afc = (b3 shr 4) and 3
            var o = p + 4
            if (afc == 2 || afc == 0) { p += 188; continue }
            if (afc == 3) o += 1 + (ts[o].toInt() and 0xFF)
            val end = p + 188
            if (o < end) when {
                pid == 0 && pusi -> { // PAT
                    val s = o + 1 + (ts[o].toInt() and 0xFF)
                    if (s + 12 <= end) pmtPid = ((ts[s + 10].toInt() and 0x1F) shl 8) or (ts[s + 11].toInt() and 0xFF)
                }
                pid == pmtPid && pusi -> { // PMT
                    val s = o + 1 + (ts[o].toInt() and 0xFF)
                    val secLen = ((ts[s + 1].toInt() and 0x0F) shl 8) or (ts[s + 2].toInt() and 0xFF)
                    val progInfo = ((ts[s + 10].toInt() and 0x0F) shl 8) or (ts[s + 11].toInt() and 0xFF)
                    var q = s + 12 + progInfo
                    val qEnd = minOf(end, s + 3 + secLen - 4)
                    while (q + 5 <= qEnd) {
                        val type = ts[q].toInt() and 0xFF
                        val epid = ((ts[q + 1].toInt() and 0x1F) shl 8) or (ts[q + 2].toInt() and 0xFF)
                        val esInfo = ((ts[q + 3].toInt() and 0x0F) shl 8) or (ts[q + 4].toInt() and 0xFF)
                        if (audioPid < 0 && type in intArrayOf(0x0F, 0x03, 0x04)) audioPid = epid
                        q += 5 + esInfo
                    }
                }
                pid == audioPid -> {
                    var d = o
                    if (pusi && d + 9 <= end && ts[d] == 0.toByte() && ts[d + 1] == 0.toByte() && ts[d + 2] == 1.toByte()) {
                        d += 9 + (ts[d + 8].toInt() and 0xFF) // PES ヘッダーを飛ばす
                    }
                    if (d < end) out.write(ts, d, end - d)
                }
            }
            p += 188
        }
        if (audioPid < 0) throw IOException("No AAC/MP3 audio in this station's stream")
        return out.toByteArray()
    }
}
