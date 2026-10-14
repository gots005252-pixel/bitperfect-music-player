package jp.tokan.bitperfect

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/** ネットワーク上の再生機器（AV アンプ・ネットワークプレーヤー等の DLNA/UPnP MediaRenderer）。 */
data class DlnaRenderer(val name: String, val location: String, val avTransport: String, val rendering: String?)

/**
 * DLNA のコントローラー（DMC）。アンプに「この URL を再生して」と指示し、再生・一時停止・シーク・位置取得を行う。
 * アンプは元のファイルをそのまま取りに来て自分でデコードするので、スマホ側の OS ミキサーは通らない。
 */
object Renderers {
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"

    /** SSDP で MediaRenderer を探す。 */
    fun discover(timeoutMs: Int = 3000): List<DlnaRenderer> {
        val locations = LinkedHashSet<String>()
        DatagramSocket().use { sock ->
            sock.soTimeout = 400
            val group = InetAddress.getByName("239.255.255.250")
            for (st in listOf("urn:schemas-upnp-org:device:MediaRenderer:1", AVT)) {
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n").toByteArray()
                repeat(2) { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
            }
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
        return locations.mapNotNull { runCatching { describe(it) }.getOrNull() }.distinctBy { it.avTransport }
    }

    private fun describe(location: String): DlnaRenderer? {
        var name: String? = null; var urlBase: String? = null
        var avt: String? = null; var rc: String? = null
        var svcType: String? = null; var svcControl: String? = null
        get(location).byteInputStream().use { input ->
            val p = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); setInput(input, null) }
            var tag = ""
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> tag = p.name
                    XmlPullParser.TEXT -> {
                        val t = p.text.trim()
                        if (t.isNotEmpty()) when (tag) {
                            "friendlyName" -> if (name == null) name = t
                            "URLBase" -> urlBase = t
                            "serviceType" -> svcType = t
                            "controlURL" -> svcControl = t
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (p.name == "service") {
                            val ty = svcType ?: ""
                            if (ty.startsWith("urn:schemas-upnp-org:service:AVTransport:") && avt == null) avt = svcControl
                            if (ty.startsWith("urn:schemas-upnp-org:service:RenderingControl:") && rc == null) rc = svcControl
                            svcType = null; svcControl = null
                        }
                        tag = ""
                    }
                }
            }
        }
        val base = URL(urlBase ?: location)
        val a = avt ?: return null
        return DlnaRenderer(name ?: location, location, URL(base, a).toString(), rc?.let { URL(base, it).toString() })
    }

    // ---- 操作 ----

    fun setUri(r: DlnaRenderer, url: String, t: Track, mime: String) {
        soap(r.avTransport, AVT, "SetAVTransportURI",
            "<InstanceID>0</InstanceID><CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(didl(url, t, mime))}</CurrentURIMetaData>")
    }

    fun play(r: DlnaRenderer) = soap(r.avTransport, AVT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
    fun pause(r: DlnaRenderer) = soap(r.avTransport, AVT, "Pause", "<InstanceID>0</InstanceID>")
    fun stop(r: DlnaRenderer) = soap(r.avTransport, AVT, "Stop", "<InstanceID>0</InstanceID>")
    fun seek(r: DlnaRenderer, ms: Long) =
        soap(r.avTransport, AVT, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${hms(ms)}</Target>")

    /** 再生位置と曲の長さ（ms）。 */
    fun position(r: DlnaRenderer): Pair<Long, Long> {
        val x = soap(r.avTransport, AVT, "GetPositionInfo", "<InstanceID>0</InstanceID>")
        return parseHms(value(x, "RelTime")) to parseHms(value(x, "TrackDuration"))
    }

    /** PLAYING / PAUSED_PLAYBACK / STOPPED / TRANSITIONING / NO_MEDIA_PRESENT。 */
    fun state(r: DlnaRenderer): String =
        value(soap(r.avTransport, AVT, "GetTransportInfo", "<InstanceID>0</InstanceID>"), "CurrentTransportState") ?: ""

    // ---- 補助 ----

    private fun didl(url: String, t: Track, mime: String): String {
        val dur = if (t.durationMs > 0) " duration=\"${hms(t.durationMs)}.000\"" else ""
        val art = t.artUrl?.let { "<upnp:albumArtURI>${esc(it)}</upnp:albumArtURI>" } ?: ""
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"1\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${esc(t.displayTitle)}</dc:title><dc:creator>${esc(t.displayArtist)}</dc:creator>" +
            "<upnp:artist>${esc(t.displayArtist)}</upnp:artist><upnp:album>${esc(t.displayAlbum)}</upnp:album>$art" +
            "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mime:*\"$dur>${esc(url)}</res></item></DIDL-Lite>"
    }

    private fun soap(control: String, service: String, action: String, args: String): String {
        Lan.require(control)
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$service\">$args</u:$action></s:Body></s:Envelope>"
        val c = (URL(control).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 4000; readTimeout = 8000
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"$service#$action\"")
        }
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
            if (code !in 200..299) {
                val err = value(text, "errorDescription") ?: value(text, "errorCode") ?: "HTTP $code"
                throw IOException("$action failed: $err")
            }
            return text
        } finally { c.disconnect() }
    }

    private fun get(url: String): String {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 8000 }
        try { return c.inputStream.use { String(it.readBytes()) } } finally { c.disconnect() }
    }

    /** 応答 XML から要素の文字列を取り出す（名前空間の接頭辞は無視）。 */
    private fun value(xml: String, tag: String): String? =
        Regex("<(?:\\w+:)?$tag(?:\\s[^>]*)?>([^<]*)</(?:\\w+:)?$tag>").find(xml)?.groupValues?.get(1)?.trim()

    private fun hms(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
    }

    private fun parseHms(s: String?): Long {
        val p = s?.split(':') ?: return 0
        if (p.size != 3) return 0
        val h = p[0].toLongOrNull() ?: return 0
        val m = p[1].toLongOrNull() ?: return 0
        val sec = p[2].toDoubleOrNull() ?: return 0
        return ((h * 3600 + m * 60) * 1000 + sec * 1000).toLong()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** 拡張子から MIME 型を推定（アンプに渡す形式情報）。 */
    fun mimeOf(t: Track, contentType: String?): String {
        contentType?.takeIf { it.startsWith("audio/") }?.let { return it }
        val ext = (t.ext.ifEmpty { t.uri.lastPathSegment?.substringAfterLast('.', "") ?: "" }).lowercase().substringBefore('?')
        return when (ext) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "aac", "mp4", "alac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "aif", "aiff" -> "audio/aiff"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "dsf" -> "audio/x-dsf"
            "dff" -> "audio/x-dff"
            "wma" -> "audio/x-ms-wma"
            else -> "audio/mpeg"
        }
    }
}
