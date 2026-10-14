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
    private class Entry(val uri: Uri, val mime: String, val features: String)

    /** 動作記録（アンプからの要求と応答）。再生画面の Log に出す。 */
    @Volatile var log: (String) -> Unit = {}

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

    private fun wifiAddress(): String? = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress

    private fun acceptLoop(ss: ServerSocket) = thread(name = "LocalServer", isDaemon = true) {
        while (!ss.isClosed) {
            val c = try { ss.accept() } catch (_: IOException) { break }
            thread(isDaemon = true) { try { handle(c) } catch (_: Exception) {} finally { runCatching { c.close() } } }
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 30_000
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
        log("Amp requested $method ${path.substringAfterLast('.')}${rangeHdr?.let { " ($it)" } ?: ""} from ${c.inetAddress.hostAddress}")
        if ((method != "GET" && method != "HEAD") || e == null) { log("→ 404 (unknown file)"); return status(out, "404 Not Found") }
        val afd = try { appCtx.contentResolver.openAssetFileDescriptor(e.uri, "r") } catch (x: Exception) { log("→ cannot open file: ${x.message}"); null }
            ?: return status(out, "404 Not Found")
        afd.use {
            val total = if (afd.length >= 0) afd.length else afd.parcelFileDescriptor.statSize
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
            FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.position(afd.startOffset + start)
                val buf = ByteArray(64 * 1024)
                var left = if (len >= 0) len else Long.MAX_VALUE
                while (left > 0) {
                    val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n); left -= n
                }
            }
            out.flush()
        }
    }

    private fun status(out: OutputStream, s: String, extra: String = "") {
        out.write("HTTP/1.1 $s\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
    }
}
