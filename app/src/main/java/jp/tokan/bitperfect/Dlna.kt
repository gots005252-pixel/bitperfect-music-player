package jp.tokan.bitperfect

import android.net.Uri
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/** DLNA（UPnP）のメディアサーバー。NAS や PC の音楽共有など。 */
data class DlnaServer(val name: String, val location: String, val controlUrl: String)

/** サーバー内のフォルダ（コンテナ）1 階層分の中身。 */
data class DlnaPage(val folders: List<DlnaFolder>, val tracks: List<Track>)
data class DlnaFolder(val id: String, val title: String, val childCount: Int)

/**
 * DLNA クライアント（DMP）。
 * 1. SSDP（マルチキャスト）で ContentDirectory を持つサーバーを探す
 * 2. 機器説明 XML から ContentDirectory の制御 URL を得る
 * 3. SOAP の Browse でフォルダをたどり、DIDL-Lite の曲情報を Track にする（再生は HTTP で直接）
 */
object Dlna {
    private const val CD = "urn:schemas-upnp-org:service:ContentDirectory:1"

    fun discover(timeoutMs: Int = 3000): List<DlnaServer> {
        val locations = LinkedHashSet<String>()
        DatagramSocket().use { sock ->
            sock.soTimeout = 400
            val msg = (
                "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                    "ST: urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n"
                ).toByteArray()
            val group = InetAddress.getByName("239.255.255.250")
            repeat(2) { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
            val buf = ByteArray(2048)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val pkt = DatagramPacket(buf, buf.size)
                try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                String(pkt.data, 0, pkt.length).lineSequence()
                    .firstOrNull { it.startsWith("LOCATION:", true) }
                    ?.substringAfter(':')?.trim()?.let { locations += it }
            }
        }
        return locations.mapNotNull { runCatching { describe(it) }.getOrNull() }.distinctBy { it.controlUrl }
    }

    /** 機器説明 XML から名前と ContentDirectory の制御 URL を取り出す。 */
    private fun describe(location: String): DlnaServer? {
        var name: String? = null
        var urlBase: String? = null
        var control: String? = null
        var svcType: String? = null
        var svcControl: String? = null
        http(location).use { input ->
            val p = parser(input)
            var tag = ""
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> tag = p.name
                    XmlPullParser.TEXT -> {
                        val t = p.text.trim()
                        if (t.isEmpty()) continue
                        when (tag) {
                            "friendlyName" -> if (name == null) name = t
                            "URLBase" -> urlBase = t
                            "serviceType" -> svcType = t
                            "controlURL" -> svcControl = t
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (p.name == "service") {
                            if (svcType?.startsWith("urn:schemas-upnp-org:service:ContentDirectory:") == true && control == null) control = svcControl
                            svcType = null; svcControl = null
                        }
                        tag = ""
                    }
                }
            }
        }
        val c = control ?: return null
        return DlnaServer(name ?: location, location, URL(URL(urlBase ?: location), c).toString())
    }

    /** フォルダ直下の一覧を取得（全件をページ送りで）。 */
    fun browse(server: DlnaServer, objectId: String): DlnaPage {
        val folders = mutableListOf<DlnaFolder>()
        val tracks = mutableListOf<Track>()
        var start = 0
        while (start < 5000) {
            val (didl, returned, total) = browseRaw(server.controlUrl, objectId, start, 500)
            parseDidl(didl, folders, tracks)
            start += returned
            if (returned == 0 || start >= total) break
        }
        return DlnaPage(folders, tracks)
    }

    private fun browseRaw(control: String, id: String, start: Int, count: Int): Triple<String, Int, Int> {
        val body = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body><u:Browse xmlns:u="$CD"><ObjectID>${esc(id)}</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag>""" +
            """<Filter>*</Filter><StartingIndex>$start</StartingIndex><RequestedCount>$count</RequestedCount>""" +
            """<SortCriteria></SortCriteria></u:Browse></s:Body></s:Envelope>"""
        Lan.require(control)
        val conn = (URL(control).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 5000; readTimeout = 15000
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"$CD#Browse\"")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            var result = ""; var returned = 0; var total = 0
            conn.inputStream.use { input ->
                val p = parser(input)
                var tag = ""
                while (p.next() != XmlPullParser.END_DOCUMENT) {
                    when (p.eventType) {
                        XmlPullParser.START_TAG -> tag = p.name
                        XmlPullParser.TEXT -> when (tag) {
                            "Result" -> result += p.text
                            "NumberReturned" -> returned = p.text.trim().toIntOrNull() ?: 0
                            "TotalMatches" -> total = p.text.trim().toIntOrNull() ?: 0
                        }
                        XmlPullParser.END_TAG -> tag = ""
                    }
                }
            }
            return Triple(result, returned, total)
        } finally {
            conn.disconnect()
        }
    }

    /** DIDL-Lite（曲・フォルダ一覧の XML）を解析する。 */
    private fun parseDidl(didl: String, folders: MutableList<DlnaFolder>, tracks: MutableList<Track>) {
        if (didl.isBlank()) return
        val p = parser(didl.byteInputStream())
        var inItem = false; var inContainer = false
        var id = ""; var childCount = 0
        var title: String? = null; var artist: String? = null; var creator: String? = null; var album: String? = null
        var art: String? = null; var trackNo = 0; var url: String? = null; var mime = ""; var duration = 0L
        var pendingRes: Pair<String, Long>? = null // (mime, duration) of the <res> being read
        var resBitrate = 0; var resBits = 0; var resRate = 0; var bitrate = 0; var bits = 0; var rate = 0
        var tag = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = p.name
                    when (p.name) {
                        "container" -> {
                            inContainer = true; id = p.getAttributeValue(null, "id") ?: ""
                            childCount = p.getAttributeValue(null, "childCount")?.toIntOrNull() ?: -1; title = null
                        }
                        "item" -> {
                            inItem = true; title = null; artist = null; creator = null; album = null; art = null
                            trackNo = 0; url = null; mime = ""; duration = 0; bitrate = 0; bits = 0; rate = 0
                        }
                        "res" -> {
                            val pi = p.getAttributeValue(null, "protocolInfo") ?: ""
                            pendingRes = pi.split(':').getOrNull(2).orEmpty() to parseDuration(p.getAttributeValue(null, "duration"))
                            // UPnP の bitrate はバイト毎秒
                            resBitrate = (p.getAttributeValue(null, "bitrate")?.toIntOrNull() ?: 0) * 8
                            resBits = p.getAttributeValue(null, "bitsPerSample")?.toIntOrNull() ?: 0
                            resRate = p.getAttributeValue(null, "sampleFrequency")?.toIntOrNull() ?: 0
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val t = p.text.trim()
                    if (t.isEmpty()) continue
                    when (tag) {
                        "title" -> title = t
                        "artist" -> if (artist == null) artist = t
                        "creator" -> creator = t
                        "album" -> album = t
                        "albumArtURI" -> if (art == null) art = t
                        "originalTrackNumber" -> trackNo = t.toIntOrNull() ?: 0
                        "res" -> pendingRes?.let { (m, d) ->
                            // 最初に見つかった音声の <res>（多くはオリジナル形式）を使う
                            if (url == null && m.startsWith("audio/")) { url = t; mime = m; duration = d; bitrate = resBitrate; bits = resBits; rate = resRate }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (p.name) {
                        "container" -> {
                            if (inContainer) folders += DlnaFolder(id, title ?: "(untitled)", childCount)
                            inContainer = false
                        }
                        "item" -> {
                            val u = url
                            if (inItem && u != null) {
                                val name = (title ?: "track") + "." + extOf(mime)
                                tracks += Track(
                                    uri = Uri.parse(u), fileName = name, title = title, artist = artist ?: creator,
                                    album = album, trackNo = trackNo, durationMs = duration, artUrl = art,
                                    bitrate = bitrate, bits = bits, sampleRate = rate,
                                )
                            }
                            inItem = false
                        }
                        "res" -> pendingRes = null
                    }
                    tag = ""
                }
            }
        }
    }

    private fun extOf(mime: String) = when (mime.substringBefore(';').lowercase()) {
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/mp4", "audio/x-m4a", "audio/aac" -> "m4a"
        "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
        "audio/l16" -> "pcm"
        "audio/ogg", "audio/x-ogg" -> "ogg"
        "audio/x-ms-wma" -> "wma"
        "audio/x-aiff", "audio/aiff" -> "aiff"
        "audio/x-dsd", "audio/dsd", "audio/x-dsf" -> "dsf"
        else -> mime.substringAfter('/').take(5)
    }

    private fun parseDuration(s: String?): Long {
        if (s.isNullOrBlank()) return 0
        val parts = s.split(':')
        if (parts.size != 3) return 0
        val h = parts[0].toLongOrNull() ?: 0
        val m = parts[1].toLongOrNull() ?: 0
        val sec = parts[2].toDoubleOrNull() ?: 0.0
        return ((h * 3600 + m * 60) * 1000 + sec * 1000).toLong()
    }

    private fun parser(input: InputStream): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true) // p.name は接頭辞なし（dc:title → title）
        setInput(input, null)
    }

    private fun http(url: String): InputStream {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 8000 }
        return c.inputStream
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
