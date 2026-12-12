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
data class DlnaRenderer(
    val name: String, val location: String, val avTransport: String, val rendering: String?, val connMgr: String? = null,
    val renderingType: String? = null,  // RenderingControl の版（:1 / :2 / :3）。SOAP の宛先はこの文字列で書く
    val renderingScpd: String? = null,  // RenderingControl の説明 XML（音量の範囲・使える命令が書いてある）
    val model: String = "",             // メーカーと型番（記録用）
)

/**
 * アンプの音量の仕様（アンプ自身が公開している RenderingControl の説明 XML から読む）。
 * max：音量の最大値（規格では最小 0・刻み 1、最大はメーカーが決める）。hasDb：dB で読める（GetVolumeDB）。canMute：消音できる。
 */
data class AmpCaps(val max: Int, val hasDb: Boolean, val canMute: Boolean, val canSet: Boolean)

/** アンプに渡す形式：protocolInfo（http-get:*:mime:DLNA情報）と、HTTP で返す Content-Type。 */
data class CastFormat(val protocolInfo: String, val mime: String, val dlnaFeatures: String)

/**
 * DLNA のコントローラー（DMC）。アンプに「この URL を再生して」と指示し、再生・一時停止・シーク・位置取得を行う。
 * アンプは元のファイルをそのまま取りに来て自分でデコードするので、スマホ側の OS ミキサーは通らない。
 */
object Renderers {
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
    private const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"

    /**
     * SSDP で MediaRenderer を探す。応答が来たものから並行して機器情報を読み、見つかった順に onFound で知らせる。
     */
    fun discover(ctx: android.content.Context, timeoutMs: Int = 3500, onFound: (DlnaRenderer) -> Unit = {}): List<DlnaRenderer> {
        val locations = LinkedHashSet<String>()
        val found = java.util.Collections.synchronizedList(ArrayList<DlnaRenderer>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val net = Lan.findHomeNetwork(ctx)
        val wifi = ctx.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        // 機種によっては、これが無いと Wi-Fi の同報（マルチキャスト）を受け取らない
        val lock = runCatching { wifi?.createMulticastLock("tuneingam-ssdp")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        DiagLog.add("cast", "search: wifi=${net != null}, multicastLock=${lock != null}")
        var replies = 0
        try {
            java.net.MulticastSocket(null as java.net.SocketAddress?).use { sock ->
                sock.reuseAddress = true
                sock.bind(java.net.InetSocketAddress(0))
                // Wi-Fi に結びつける（VPN・モバイルデータが既定の通信路でも家の機器に届くように）
                net?.let { n -> runCatching { n.bindSocket(sock) }.onFailure { DiagLog.add("cast", "bind to wifi failed: $it") } }
                sock.timeToLive = 4
                sock.soTimeout = 300
                val group = InetAddress.getByName("239.255.255.250")
                // MediaRenderer で答えない機種もあるので、AVTransport と rootdevice でも聞く（機器説明に AVTransport があるものだけ残す）
                val msgs = listOf("urn:schemas-upnp-org:device:MediaRenderer:1", AVT, "upnp:rootdevice").map { st ->
                    ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n").toByteArray() }
                fun sendAll() = msgs.forEach { m -> runCatching { sock.send(DatagramPacket(m, m.size, group, 1900)) }.onFailure { DiagLog.add("cast", "send failed: $it") } }
                sendAll()
                val buf = ByteArray(4096)
                val start = System.currentTimeMillis(); var resent = false
                while (System.currentTimeMillis() < start + timeoutMs) {
                    if (!resent && System.currentTimeMillis() > start + 1000) { sendAll(); resent = true } // UDP は落ちることがあるので 1 秒後にもう一度
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                    replies++
                    val loc = String(pkt.data, 0, pkt.length).lineSequence()
                        .firstOrNull { it.startsWith("LOCATION:", true) }
                        ?.substringAfter(':')?.trim() ?: continue
                    if (locations.add(loc)) pool.execute {
                        runCatching { describe(loc) }
                            .onFailure { DiagLog.add("cast", "describe failed ($loc): $it") }
                            .getOrNull().let { r ->
                                if (r == null) { DiagLog.add("cast", "not a player (no AVTransport): $loc"); return@execute }
                                synchronized(found) { if (found.none { it.avTransport == r.avTransport }) { found += r; onFound(r) } }
                                DiagLog.add("cast", "found: ${r.name} (${r.model}) $loc")
                            }
                    }
                }
            }
        } catch (e: Exception) {
            DiagLog.add("cast", "search failed: $e")
        } finally {
            runCatching { lock?.release() }
        }
        pool.shutdown()
        pool.awaitTermination(6, java.util.concurrent.TimeUnit.SECONDS)
        DiagLog.add("cast", "search done: $replies replies, ${locations.size} devices, ${found.size} players")
        return found.toList()
    }

    /** 機器説明 XML の URL から直接読む（前回使ったアンプをすぐ一覧に出すため）。 */
    fun describe(location: String): DlnaRenderer? {
        var name: String? = null; var urlBase: String? = null
        var avt: String? = null; var rc: String? = null; var cm: String? = null
        var rcType: String? = null; var rcScpd: String? = null; var maker = ""; var model = ""
        var svcType: String? = null; var svcControl: String? = null; var svcScpd: String? = null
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
                            "manufacturer" -> if (maker.isEmpty()) maker = t
                            "modelName" -> if (model.isEmpty()) model = t
                            "SCPDURL" -> svcScpd = t
                            "URLBase" -> urlBase = t
                            "serviceType" -> svcType = t
                            "controlURL" -> svcControl = t
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (p.name == "service") {
                            val ty = svcType ?: ""
                            if (ty.startsWith("urn:schemas-upnp-org:service:AVTransport:") && avt == null) avt = svcControl
                            if (ty.startsWith("urn:schemas-upnp-org:service:RenderingControl:") && rc == null) { rc = svcControl; rcType = ty; rcScpd = svcScpd }
                            if (ty.startsWith("urn:schemas-upnp-org:service:ConnectionManager:") && cm == null) cm = svcControl
                            svcType = null; svcControl = null; svcScpd = null
                        }
                        tag = ""
                    }
                }
            }
        }
        val base = URL(urlBase ?: location)
        val a = avt ?: return null
        return DlnaRenderer(name ?: location, location, URL(base, a).toString(), rc?.let { URL(base, it).toString() }, cm?.let { URL(base, it).toString() },
            renderingType = rcType, renderingScpd = rcScpd?.let { URL(base, it).toString() }, model = listOf(maker, model).filter { it.isNotBlank() }.joinToString(" "))
    }

    // ---- 操作 ----

    fun setUri(r: DlnaRenderer, url: String, t: Track, f: CastFormat) {
        soap(r.avTransport, AVT, "SetAVTransportURI",
            "<InstanceID>0</InstanceID><CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(didl(url, t, f))}</CurrentURIMetaData>")
    }

    /** アンプが受け付ける形式の一覧（GetProtocolInfo の Sink）。取れなければ空。 */
    private val sinkCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    fun sinkProtocols(r: DlnaRenderer): List<String> {
        sinkCache[r.avTransport]?.let { return it }
        val c = r.connMgr ?: return emptyList()
        val x = soap(c, CM, "GetProtocolInfo", "")
        val l = (value(x, "Sink") ?: "").replace("&amp;", "&").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (l.isNotEmpty()) sinkCache[r.avTransport] = l
        return l
    }

    // 同じ形式の別表記（古い DLNA 機器は特定の表記しか受け付けないことがある）
    private val mimeGroups = listOf(
        listOf("audio/flac", "audio/x-flac"),
        listOf("audio/mp4", "audio/x-m4a", "audio/m4a", "audio/aac", "audio/x-aac", "audio/mp4a-latm"),
        listOf("audio/mpeg", "audio/mp3", "audio/x-mpeg", "audio/mpeg3"),
        listOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave"),
        listOf("audio/aiff", "audio/x-aiff"),
        listOf("audio/x-ms-wma"),
        listOf("audio/x-dsf", "audio/dsf", "audio/x-dsd", "audio/dsd"),
        listOf("audio/x-dff", "audio/dff"),
        listOf("audio/ogg", "audio/x-ogg", "application/ogg"),
        listOf("audio/opus"),
    )

    /**
     * ファイルの形式に合う、アンプが受け付ける表記を選ぶ。
     * 一覧が取れない機器なら標準の表記で送る。一覧にあるのに該当なし → null（この形式は非対応）。
     */
    fun chooseFormat(sinks: List<String>, mime: String): CastFormat? {
        val group = mimeGroups.firstOrNull { mime.lowercase() in it } ?: listOf(mime.lowercase())
        fun features(fourth: String): String {
            val parts = fourth.split(';').filter { it.isNotEmpty() && it != "*" && !it.startsWith("DLNA.ORG_OP") && !it.startsWith("DLNA.ORG_FLAGS") && !it.startsWith("DLNA.ORG_CI") }
            return (parts + listOf("DLNA.ORG_OP=01", "DLNA.ORG_CI=0", "DLNA.ORG_FLAGS=01700000000000000000000000000000")).joinToString(";")
        }
        val usable = sinks.filter { it.startsWith("http-get:", true) }
        if (usable.isEmpty()) return CastFormat("http-get:*:$mime:${features("*")}", mime, features("*"))
        val hit = usable.firstOrNull { it.split(':').getOrNull(2)?.lowercase() in group } ?: return null
        val m = hit.split(':')[2]
        val fourth = hit.split(':').drop(3).joinToString(":")
        val f = features(fourth)
        return CastFormat("http-get:*:$m:$f", m, f)
    }

    fun play(r: DlnaRenderer) = soap(r.avTransport, AVT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
    fun pause(r: DlnaRenderer) = soap(r.avTransport, AVT, "Pause", "<InstanceID>0</InstanceID>")
    fun stop(r: DlnaRenderer) = soap(r.avTransport, AVT, "Stop", "<InstanceID>0</InstanceID>")
    /** シーク。機器により受け付ける時刻の書き方が違うため、順に試す。全部駄目なら最後のエラーを投げる。 */
    fun seek(r: DlnaRenderer, ms: Long) {
        val t = ms / 1000
        val h = t / 3600; val m = (t / 60) % 60; val sec = t % 60
        var last: Exception? = null
        for (target in listOf("%d:%02d:%02d".format(h, m, sec), "%02d:%02d:%02d".format(h, m, sec), "%d:%02d:%02d.000".format(h, m, sec))) {
            try { soap(r.avTransport, AVT, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$target</Target>"); return }
            catch (e: Exception) { last = e }
        }
        throw last ?: IOException("Seek failed")
    }

    /** 再生位置と曲の長さ（ms）。 */
    fun position(r: DlnaRenderer): Pair<Long, Long> = positionInfo(r).let { it.first to it.second }

    /** 再生位置・曲の長さ（ms）・いま鳴っている URL（TrackURI。返さない機器は空）。 */
    fun positionInfo(r: DlnaRenderer): Triple<Long, Long, String> {
        val x = soap(r.avTransport, AVT, "GetPositionInfo", "<InstanceID>0</InstanceID>")
        return Triple(parseHms(value(x, "RelTime")), parseHms(value(x, "TrackDuration")), unesc(value(x, "TrackURI") ?: ""))
    }

    /** 次の曲を先に知らせる（対応機器は今の曲が終わるとすぐ続ける）。url を空にすると取り消し。非対応の機器は例外。 */
    fun setNextUri(r: DlnaRenderer, url: String, t: Track?, f: CastFormat?) {
        val meta = if (t != null && f != null && url.isNotEmpty()) esc(didl(url, t, f)) else ""
        soap(r.avTransport, AVT, "SetNextAVTransportURI", "<InstanceID>0</InstanceID><NextURI>${esc(url)}</NextURI><NextURIMetaData>$meta</NextURIMetaData>")
    }

    private fun unesc(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    /** PLAYING / PAUSED_PLAYBACK / STOPPED / TRANSITIONING / NO_MEDIA_PRESENT。 */
    fun state(r: DlnaRenderer): String =
        value(soap(r.avTransport, AVT, "GetTransportInfo", "<InstanceID>0</InstanceID>"), "CurrentTransportState") ?: ""

    // ---- 補助 ----

    private fun didl(url: String, t: Track, f: CastFormat): String {
        val dur = if (t.durationMs > 0) " duration=\"${hms(t.durationMs)}.000\"" else ""
        val art = t.artUrl?.let { "<upnp:albumArtURI>${esc(it)}</upnp:albumArtURI>" } ?: ""
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\"><item id=\"1\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${esc(t.displayTitle)}</dc:title><dc:creator>${esc(t.displayArtist)}</dc:creator>" +
            "<upnp:artist>${esc(t.displayArtist)}</upnp:artist><upnp:album>${esc(t.displayAlbum)}</upnp:album>$art" +
            "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"${esc(f.protocolInfo)}\"$dur>${esc(url)}</res></item></DIDL-Lite>"
    }

    // ---- 音量（UPnP RenderingControl。DLNA の再生機器は規格上これを持つ。チャンネルは全体＝Master）----

    /** アンプの説明 XML から音量の仕様を読む。RenderingControl が無い・音量の命令が無ければ null。 */
    fun ampCaps(r: DlnaRenderer): AmpCaps? {
        if (r.rendering == null) return null
        val scpd = r.renderingScpd?.let { runCatching { get(it) }.getOrNull() }
        if (scpd == null) return AmpCaps(100, hasDb = false, canMute = true, canSet = true) // 説明が読めない：規格の範囲で試す
        val actions = Regex("<(?:\\w+:)?action>.*?<(?:\\w+:)?name>\\s*([^<]+?)\\s*</", RegexOption.DOT_MATCHES_ALL).findAll(scpd).map { it.groupValues[1] }.toSet()
        if ("GetVolume" !in actions) return null
        val volVar = Regex("<(?:\\w+:)?stateVariable[^>]*>(?:(?!</(?:\\w+:)?stateVariable>).)*?<(?:\\w+:)?name>\\s*Volume\\s*</(?:\\w+:)?name>(.*?)</(?:\\w+:)?stateVariable>", RegexOption.DOT_MATCHES_ALL).find(scpd)?.groupValues?.get(1) ?: ""
        val max = value(volVar, "maximum")?.toIntOrNull()?.takeIf { it > 0 } ?: 100
        return AmpCaps(max, hasDb = "GetVolumeDB" in actions, canMute = "SetMute" in actions && "GetMute" in actions, canSet = "SetVolume" in actions)
    }

    private fun rcType(r: DlnaRenderer) = r.renderingType ?: RC
    private const val MASTER = "<InstanceID>0</InstanceID><Channel>Master</Channel>"

    fun getVolume(r: DlnaRenderer): Int = value(soap(r.rendering!!, rcType(r), "GetVolume", MASTER), "CurrentVolume")?.toIntOrNull() ?: throw IOException("GetVolume: no value")
    fun setVolume(r: DlnaRenderer, v: Int) { soap(r.rendering!!, rcType(r), "SetVolume", "$MASTER<DesiredVolume>$v</DesiredVolume>") }
    fun getMute(r: DlnaRenderer): Boolean = value(soap(r.rendering!!, rcType(r), "GetMute", MASTER), "CurrentMute").let { it == "1" || it.equals("true", true) }
    fun setMute(r: DlnaRenderer, on: Boolean) { soap(r.rendering!!, rcType(r), "SetMute", "$MASTER<DesiredMute>${if (on) 1 else 0}</DesiredMute>") }
    /** dB 表示用（規格の単位は 1/256 dB）。読めなければ null。 */
    fun getVolumeDb(r: DlnaRenderer): Float? = runCatching {
        value(soap(r.rendering!!, rcType(r), "GetVolumeDB", MASTER), "CurrentVolume")?.toIntOrNull()?.let { it.toShort() / 256f }
    }.getOrNull()

    private fun soap(control: String, service: String, action: String, args: String): String {
        Lan.require(control)
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$service\">$args</u:$action></s:Body></s:Envelope>"
        val c = (Lan.open(URL(control)) as HttpURLConnection).apply {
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
        val c = (Lan.open(URL(url)) as HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 8000 }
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

    /**
     * ファイル先頭の中身から形式を判定する（拡張子や Android の登録情報は誤っていることがあるため、これを最優先）。
     */
    fun sniffMime(h: ByteArray): String? {
        fun at(i: Int, tag: String) = h.size >= i + tag.length && (tag.indices).all { h[i + it] == tag[it].code.toByte() }
        return when {
            at(0, "fLaC") -> "audio/flac"
            at(4, "ftyp") -> "audio/mp4"
            at(0, "RIFF") && at(8, "WAVE") -> "audio/wav"
            at(0, "FORM") && (at(8, "AIFF") || at(8, "AIFC")) -> "audio/aiff"
            at(0, "OggS") -> if (String(h, Charsets.ISO_8859_1).contains("OpusHead")) "audio/opus" else "audio/ogg"
            at(0, "DSD ") -> "audio/x-dsf"
            at(0, "FRM8") -> "audio/x-dff"
            h.size >= 4 && h[0] == 0x30.toByte() && h[1] == 0x26.toByte() && h[2] == 0xB2.toByte() && h[3] == 0x75.toByte() -> "audio/x-ms-wma"
            at(0, "ID3") -> "audio/mpeg"
            h.size >= 2 && h[0] == 0xFF.toByte() && (h[1].toInt() and 0xE0) == 0xE0 ->
                if ((h[1].toInt() and 0x06) == 0) "audio/aac" else "audio/mpeg" // ADTS の AAC / MPEG オーディオ
            else -> null
        }
    }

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
