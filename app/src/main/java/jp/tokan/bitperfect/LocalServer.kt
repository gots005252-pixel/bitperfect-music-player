package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * 端末内の曲を、同じ Wi-Fi の AV アンプへ渡すための小さな HTTP サーバー。
 * ・配るのは、いま送ろうとしている曲だけ（推測できないランダムな URL）
 * ・家庭内 LAN 以外からの接続は拒否
 * ・ファイルは加工せずそのまま送る（Range 指定に対応＝アンプ側でシーク可能）
 */
object LocalServer {
    private class Entry(val uri: Uri, val mime: String, val features: String, val pcm: Boolean = false, val startMs: Long = 0, val durationMs: Long = 0, val remote: Boolean = false, val tone: Boolean = false)

    /** アンプへ送るときの音色（再生画面のボタン）。配信中に変えると、アンプが先読みした分のあとから効く。 */
    @Volatile var castTone = ToneSettings()

    /** 動作記録（アンプからの要求と応答）。再生画面の Log に出す。 */
    @Volatile var log: (String) -> Unit = {}
    /** アンプが最後にファイルを取りに来た時刻（elapsedRealtime）。アンプが読み込み中かどうかの判断に使う。 */
    @Volatile var lastRequestAt = 0L

    private var socket: ServerSocket? = null
    private val files = ConcurrentHashMap<String, Entry>()
    private val rnd = SecureRandom()
    private lateinit var appCtx: Context

    /** この曲を配る URL（Wi-Fi の IPv4 アドレス）。Wi-Fi につながっていなければ例外。 */
    @Synchronized
    fun urlFor(ctx: Context, uri: Uri, f: CastFormat, ext: String): String {
        appCtx = ctx.applicationContext
        val ip = wifiAddress() ?: throw IOException("Not connected to Wi-Fi")
        val s = socket ?: ServerSocket(0).also { socket = it; acceptLoop(it) }
        if (files.size > 50) files.clear()
        val token = ByteArray(12).also(rnd::nextBytes).joinToString("") { "%02x".format(it) }
        files[token] = Entry(uri, f.mime, f.dlnaFeatures)
        // 拡張子で形式を判断する機器があるため、元ファイルの拡張子を付ける
        return "http://$ip:${s.localPort}/m/$token.${ext.lowercase().ifEmpty { "bin" }}"
    }

    /**
     * アンプが元の形式に対応していないときの予備：スマホでデコードした PCM を WAV として流す URL。
     * startMs から始まる（シークはこの URL を作り直して行う）。
     */
    @Synchronized
    fun urlForPcm(ctx: Context, uri: Uri, f: CastFormat, startMs: Long, durationMs: Long, tone: Boolean = false): String {
        appCtx = ctx.applicationContext
        val ip = wifiAddress() ?: throw IOException("Not connected to Wi-Fi")
        val s = socket ?: ServerSocket(0).also { socket = it; acceptLoop(it) }
        if (files.size > 50) files.clear()
        val token = ByteArray(12).also(rnd::nextBytes).joinToString("") { "%02x".format(it) }
        files[token] = Entry(uri, f.mime, f.dlnaFeatures, pcm = true, startMs = startMs, durationMs = durationMs, tone = tone)
        return "http://$ip:${s.localPort}/m/$token.wav"
    }

    /**
     * インターネット上の音声（ポッドキャスト等）をアンプへ中継する URL。
     * 古いアンプは https や配信元の多段リダイレクトに対応しないことが多いため、アプリが取りに行って LAN 内の http で渡す。
     */
    @Synchronized
    fun urlForRemote(ctx: Context, url: String, f: CastFormat, ext: String): String {
        appCtx = ctx.applicationContext
        val ip = wifiAddress() ?: throw IOException("Not connected to Wi-Fi")
        val s = socket ?: ServerSocket(0).also { socket = it; acceptLoop(it) }
        if (files.size > 50) files.clear()
        val token = ByteArray(12).also(rnd::nextBytes).joinToString("") { "%02x".format(it) }
        files[token] = Entry(Uri.parse(url), f.mime, f.dlnaFeatures, remote = true)
        return "http://$ip:${s.localPort}/m/$token.${ext.lowercase().ifEmpty { "mp3" }}"
    }

    /** 配信元へ接続（リダイレクトは http⇔https をまたいでも 6 回までたどる）。range は "bytes=…"。 */
    fun openRemote(url0: String, range: String?): java.net.HttpURLConnection {
        var url = url0
        repeat(7) {
            Lan.require(url)
            val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 20000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Tuneingam/1.0 (Android; podcast)")
                if (range != null) setRequestProperty("Range", range)
            }
            when (c.responseCode) {
                301, 302, 303, 307, 308 -> {
                    val next = java.net.URL(java.net.URL(url), c.getHeaderField("Location") ?: throw IOException("Redirect without location")).toString()
                    if (url.startsWith("http://") || url0.startsWith("http://")) Lan.allowPublicHttp(next)
                    c.disconnect(); url = next
                }
                else -> return c
            }
        }
        throw IOException("Too many redirects")
    }

    private fun serveRemote(out: OutputStream, method: String, e: Entry, range: String?) {
        val c = openRemote(e.uri.toString(), range)
        try {
            val code = c.responseCode
            if (code !in 200..299) { log("→ source returned HTTP $code"); return status(out, "502 Bad Gateway") }
            val len = c.getHeaderField("Content-Length")
            val cr = c.getHeaderField("Content-Range")
            val head = StringBuilder(if (code == 206) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: ${e.mime}\r\n")
            if (len != null) head.append("Content-Length: $len\r\n")
            if (cr != null) head.append("Content-Range: $cr\r\n")
            if (c.getHeaderField("Accept-Ranges") == "bytes" || code == 206) head.append("Accept-Ranges: bytes\r\n")
            head.append("transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: ${e.features}\r\nConnection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            log("→ $code relayed from ${c.url.host}${len?.let { ", $it bytes" } ?: ""}")
            if (method == "HEAD") return out.flush()
            c.inputStream.use { it.copyTo(out, 64 * 1024) }
            out.flush()
        } finally { c.disconnect() }
    }

    private fun wifiAddress(): String? = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress

    private fun acceptLoop(ss: ServerSocket) = thread(name = "LocalServer", isDaemon = true) {
        while (!ss.isClosed) {
            val c = try { ss.accept() } catch (_: IOException) { break }
            // アンプへの送り出しは音の途切れに直結するので、解析などの裏の処理より優先して動かす（版179）
            thread(isDaemon = true) {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
                try { handle(c) } catch (_: Exception) {} finally { runCatching { c.close() } }
            }
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 30_000
        runCatching { c.tcpNoDelay = true; c.sendBufferSize = 512 * 1024 } // 送り出しを一時的に待たされても、送信側にためておける量を増やす
        if (!Lan.isLocal(c.inetAddress)) { log("Refused connection from ${c.inetAddress.hostAddress} (outside home network)"); return }
        val input = BufferedInputStream(c.getInputStream())
        val lines = ArrayList<String>()
        val sb = StringBuilder()
        while (true) { // ヘッダーを空行まで読む
            val b = input.read()
            if (b < 0) return
            if (b == '\n'.code) { val l = sb.toString().trimEnd('\r'); sb.clear(); if (l.isEmpty()) break; lines += l } else sb.append(b.toChar())
            if (lines.size > 100 || sb.length > 8192) return
        }
        val req = lines.firstOrNull()?.split(' ') ?: return
        val method = req.getOrNull(0) ?: return
        val path = req.getOrNull(1) ?: return
        val out = c.getOutputStream()
        val token = path.substringAfter("/m/", "").substringBefore('.')
        val e = files[token]
        val rangeHdr = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
        lastRequestAt = android.os.SystemClock.elapsedRealtime()
        log("Amp requested $method ${path.substringAfterLast('.')}${rangeHdr?.let { " ($it)" } ?: ""} from ${c.inetAddress.hostAddress}")
        if ((method != "GET" && method != "HEAD") || e == null) { log("→ 404 (unknown file)"); return status(out, "404 Not Found") }
        if (e.pcm) return servePcm(out, method, e)
        if (e.remote) return serveRemote(out, method, e, rangeHdr?.let { if (it.startsWith("bytes", true)) it else null })
        val afd = try { appCtx.contentResolver.openAssetFileDescriptor(e.uri, "r") } catch (x: Exception) { log("→ cannot open file: ${x.message}"); null }
            ?: return status(out, "404 Not Found")
        afd.use {
            val fileTotal = if (afd.length >= 0) afd.length else afd.parcelFileDescriptor.statSize
            // FLAC：大きなジャケット画像や余白（PADDING）の付いたファイルで止まるアンプがあるため、
            // 曲情報（STREAMINFO・VORBIS_COMMENT）だけを残した頭に差し替えて送る（音のデータはそのまま）
            // MP4 / M4A：目次（moov）が後ろにあるファイルは、目次を先頭に移した形で送る（位置表もずらす）
            val parts: List<Mp4Faststart.Part>? = when {
                e.mime.contains("flac", true) -> runCatching { slimFlacHeader(afd) }.getOrNull()?.let { (h, at) ->
                    listOf(Mp4Faststart.Part.Bytes(h), Mp4Faststart.Part.Range(at, fileTotal - at))
                }
                (e.mime.contains("mp4", true) || e.mime.contains("m4a", true) || e.mime.contains("aac", true)) && fileTotal > 0 ->
                    runCatching { mp4Faststart(afd, fileTotal) }.getOrNull()?.also { log("MP4: index moved to the front for the amp") }
                else -> null
            }
            val total = parts?.sumOf { when (it) { is Mp4Faststart.Part.Bytes -> it.b.size.toLong(); is Mp4Faststart.Part.Range -> it.len } } ?: fileTotal
            val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter('=')?.trim()
            var start = 0L; var end = total - 1
            if (range != null && total > 0) {
                val (a, b) = range.substringBefore(',').split('-').let { it[0] to it.getOrElse(1) { "" } }
                if (a.isEmpty()) { start = (total - (b.toLongOrNull() ?: 0)).coerceAtLeast(0) } else {
                    start = a.toLongOrNull() ?: 0; end = b.toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
                }
                if (start >= total) return status(out, "416 Range Not Satisfiable", "Content-Range: bytes */$total\r\n")
            }
            val len = if (total >= 0) end - start + 1 else -1
            val head = StringBuilder()
            head.append(if (range != null && total > 0) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: ${e.mime}\r\n")
            if (len >= 0) head.append("Content-Length: $len\r\n")
            if (range != null && total > 0) head.append("Content-Range: bytes $start-$end/$total\r\n")
            head.append("Accept-Ranges: bytes\r\ntransferMode.dlna.org: Streaming\r\n")
            head.append("contentFeatures.dlna.org: ${e.features}\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray())
            log("→ ${if (range != null && total > 0) "206" else "200"} ${e.mime}, ${if (len >= 0) "$len bytes" else "unknown length"}")
            if (method == "HEAD") return out.flush()
            var left = if (len >= 0) len else Long.MAX_VALUE
            FileInputStream(afd.fileDescriptor).use { fis ->
                val buf = ByteArray(64 * 1024)
                fun copy(from: Long, n0: Long) {
                    fis.channel.position(afd.startOffset + from)
                    var n = n0
                    while (n > 0 && left > 0) {
                        val k = fis.read(buf, 0, minOf(buf.size.toLong(), n, left).toInt())
                        if (k <= 0) break
                        out.write(buf, 0, k); n -= k; left -= k
                    }
                }
                if (parts == null) copy(start, Long.MAX_VALUE)
                else {
                    // 仮想ファイル：部品を順につなげたもの。start から先を送る
                    var pos = 0L
                    for (pt in parts) {
                        if (left <= 0) break
                        val plen = when (pt) { is Mp4Faststart.Part.Bytes -> pt.b.size.toLong(); is Mp4Faststart.Part.Range -> pt.len }
                        if (start < pos + plen) {
                            val skip = (start - pos).coerceAtLeast(0)
                            when (pt) {
                                is Mp4Faststart.Part.Bytes -> { val n = minOf(plen - skip, left).toInt(); out.write(pt.b, skip.toInt(), n); left -= n }
                                is Mp4Faststart.Part.Range -> copy(pt.from + skip, plen - skip)
                            }
                        }
                        pos += plen
                    }
                }
            }
            out.flush()
        }
    }

    private fun mp4Faststart(afd: android.content.res.AssetFileDescriptor, size: Long): List<Mp4Faststart.Part>? =
        FileInputStream(afd.fileDescriptor).use { fis ->
            val ch = fis.channel
            Mp4Faststart.plan(size) { at, n ->
                val want = minOf(n.toLong(), size - at).toInt().coerceAtLeast(0)
                val bb = java.nio.ByteBuffer.allocate(maxOf(want, 16))
                var p = afd.startOffset + at
                while (bb.position() < want) { val k = ch.read(bb, p); if (k <= 0) break; p += k }
                bb.array()
            }
        }

    /**
     * FLAC の頭（"fLaC" とメタデータ）を、STREAMINFO と VORBIS_COMMENT（64KB 未満）だけに作り直す。
     * 戻り値：(新しい頭, 元ファイルでの音声データの開始位置)。FLAC でなければ例外。
     */
    private fun slimFlacHeader(afd: android.content.res.AssetFileDescriptor): Pair<ByteArray, Long> {
        FileInputStream(afd.fileDescriptor).use { fis ->
            val ch = fis.channel
            ch.position(afd.startOffset)
            val inp = java.io.DataInputStream(java.io.BufferedInputStream(fis, 1 shl 16))
            val magic = ByteArray(4); inp.readFully(magic)
            if (String(magic, Charsets.US_ASCII) != "fLaC") throw IOException("not FLAC")
            val keep = ArrayList<Pair<Int, ByteArray>>()
            var pos = 4L
            while (true) {
                val h = inp.readInt()
                val last = h ushr 31 == 1
                val type = (h ushr 24) and 0x7F
                val len = h and 0xFFFFFF
                pos += 4 + len
                if (type == 0 || (type == 4 && len < 65536)) { val b = ByteArray(len); inp.readFully(b); keep += type to b }
                else { var n = len.toLong(); while (n > 0) { val k = inp.skip(n); if (k <= 0) throw IOException("bad FLAC"); n -= k } }
                if (last) break
                if (pos > 64L * 1024 * 1024) throw IOException("bad FLAC")
            }
            if (keep.none { it.first == 0 }) throw IOException("no STREAMINFO")
            val o = java.io.ByteArrayOutputStream()
            o.write(magic)
            keep.sortedBy { it.first }.forEachIndexed { i, (type, b) ->
                val lastFlag = if (i == keep.lastIndex) 0x80 else 0
                o.write(lastFlag or type); o.write(b.size shr 16); o.write(b.size shr 8); o.write(b.size); o.write(b)
            }
            return o.toByteArray() to pos
        }
    }

    /** デコードして WAV（16bit または 24bit、リトルエンディアン）で流す。長さは曲の長さから計算し、過不足は無音／切り捨てで合わせる。 */
    private fun servePcm(out: OutputStream, method: String, e: Entry) {
        PcmSources.open(appCtx, e.uri, e.startMs).use { src ->
            val f = src.output
            // 音色をかけるときは 24bit で送る（加工した値を 16bit に丸めない）
            val bits = if (f.encoding == android.media.AudioFormat.ENCODING_PCM_16BIT && !e.tone) 16 else 24
            val shaper = if (e.tone) ToneShaper(f.sampleRate, f.channels).apply { vary(toneKey(e.uri)) } else null
            val frameOut = bits / 8 * f.channels
            val frames = (e.durationMs - e.startMs).coerceAtLeast(1000) * f.sampleRate / 1000
            val dataLen = (frames * frameOut).coerceAtMost(0xFFFFFFFFL - 36)
            val hdr = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt((36 + dataLen).toInt()); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(f.channels.toShort()); putInt(f.sampleRate)
                putInt(f.sampleRate * frameOut); putShort(frameOut.toShort()); putShort(bits.toShort())
                put("data".toByteArray()); putInt(dataLen.toInt())
            }.array()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: ${e.mime}\r\nContent-Length: ${44 + dataLen}\r\n" +
                "transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: ${e.features}\r\nConnection: close\r\n\r\n").toByteArray())
            log("→ 200 decoded to WAV ${bits}bit / ${f.sampleRate} Hz, ${44 + dataLen} bytes" + if (e.tone) " with character: ${castTone.parts().joinToString(" · ")}" else "")
            if (method == "HEAD") return out.flush()
            out.write(hdr)
            val inBuf = ByteArray(4096 * f.frameBytes)
            val fl = FloatArray(4096 * f.channels)
            val outBuf = ByteArray(fl.size * 3)
            var left = dataLen
            while (left > 0) {
                val n = src.read(inBuf)
                if (n <= 0) break
                val chunk: ByteArray; val len: Int
                if (shaper == null && (f.encoding == android.media.AudioFormat.ENCODING_PCM_16BIT || f.encoding == android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED)) {
                    chunk = inBuf; len = n
                } else { // 32bit 整数 / float、または音色をかけるとき → 24bit 整数
                    val c = PcmCodec.toFloat(inBuf, n, f, fl)
                    shaper?.processBlock(fl, c / f.channels, castTone)
                    var p = 0
                    for (i in 0 until c) {
                        val v = (fl[i].coerceIn(-1f, 1f) * 8388607f).toInt()
                        outBuf[p++] = v.toByte(); outBuf[p++] = (v shr 8).toByte(); outBuf[p++] = (v shr 16).toByte()
                    }
                    chunk = outBuf; len = p
                }
                val w = minOf(len.toLong(), left).toInt()
                out.write(chunk, 0, w); left -= w
            }
            val zeros = ByteArray(8192)
            while (left > 0) { val w = minOf(zeros.size.toLong(), left).toInt(); out.write(zeros, 0, w); left -= w }
            out.flush()
        }
    }

    private fun status(out: OutputStream, s: String, extra: String = "") {
        out.write("HTTP/1.1 $s\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
    }
}
