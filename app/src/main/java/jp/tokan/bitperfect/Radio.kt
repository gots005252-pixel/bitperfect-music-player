package jp.tokan.bitperfect

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer

/** ネットラジオの放送局（Radio Browser の 1 件）。 */
data class Station(
    val id: String,          // stationuuid
    val name: String,
    val url: String,         // 実際の配信 URL（url_resolved）
    val favicon: String?,
    val tags: String,
    val country: String,     // 国コード
    val codec: String,
    val bitrate: Int,
) {
    fun toTrack() = Track(
        uri = Uri.parse(url), fileName = name, title = name,
        artist = listOf(Podcasts.regionName(country.lowercase()).takeIf { country.isNotEmpty() }, tags.split(',').firstOrNull()?.trim()?.ifEmpty { null })
            .filterNotNull().joinToString(" · ").ifEmpty { null },
        album = "Radio", artUrl = favicon, live = true,
    )
}

/**
 * ネットラジオ。放送局の一覧は Radio Browser（radio-browser.info：誰でも無料で使える公開データベース、登録不要）。
 * 再生できるのは MP3 / AAC の配信（Icecast / SHOUTcast と HLS）。fMP4 の HLS・DRM 付きの局は再生時にエラー表示。
 */
object Radio {
    private const val UA = "Tuneingam/1.1 (https://github.com/gots005252-pixel/bitperfect-music-player)"
    private val fallbackServers = listOf("de1.api.radio-browser.info", "fi1.api.radio-browser.info", "de2.api.radio-browser.info")
    @Volatile private var server: String? = null

    val favorites = mutableStateListOf<Station>()
    /** 再生中の局の曲名（ICY メタデータ）。 */
    val nowTitle = mutableStateOf<String?>(null)
    /** 再生対象として登録した配信 URL（PcmSources がライブ配信として開く）。 */
    private val liveUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var file: File? = null

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "radio.json")
        try {
            val a = JSONArray(file!!.readText())
            for (i in 0 until a.length()) stationOf(a.getJSONObject(i), saved = true)?.let { favorites += it }
            favorites.forEach { register(it) }
        } catch (_: Exception) {}
    }

    fun isFavorite(s: Station) = favorites.any { it.id == s.id }
    fun toggleFavorite(s: Station) {
        if (isFavorite(s)) favorites.removeAll { it.id == s.id } else favorites.add(0, s)
        try {
            val a = JSONArray()
            favorites.forEach {
                a.put(JSONObject().put("stationuuid", it.id).put("name", it.name).put("url_resolved", it.url).put("favicon", it.favicon ?: "")
                    .put("tags", it.tags).put("countrycode", it.country).put("codec", it.codec).put("bitrate", it.bitrate))
            }
            file?.writeText(a.toString())
        } catch (_: Exception) {}
    }

    /** 利用者が選んだ局：ライブ配信として扱い、http の局でもその配信元への通信を許す。 */
    fun register(s: Station) = register(s.url)
    fun register(url: String) {
        liveUrls += url
        if (url.startsWith("http://")) Lan.allowPublicHttp(url)
    }

    fun isLive(uri: Uri) = uri.toString() in liveUrls

    // ---- 一覧（Radio Browser） ----

    /** 国の人気局（再生回数順）。 */
    fun popular(cc: String, limit: Int = 120): List<Station> =
        query("stations/search?countrycode=${cc.uppercase()}&hidebroken=true&order=clickcount&reverse=true&limit=$limit")

    /** 局名・タグで検索（世界中）。 */
    fun search(term: String, limit: Int = 100): List<Station> {
        val q = URLEncoder.encode(term.trim(), "UTF-8")
        val byName = query("stations/search?name=$q&hidebroken=true&order=clickcount&reverse=true&limit=$limit")
        val byTag = runCatching { query("stations/search?tag=$q&hidebroken=true&order=clickcount&reverse=true&limit=40") }.getOrDefault(emptyList())
        return (byName + byTag).distinctBy { it.id }
    }

    /** 再生したことを Radio Browser に知らせる（人気順の集計に使われる。推奨されている作法）。 */
    fun click(s: Station) { runCatching { get("url/${s.id}") } }

    private fun query(path: String): List<Station> {
        val a = JSONArray(String(get(path), Charsets.UTF_8))
        return (0 until a.length()).mapNotNull { stationOf(a.getJSONObject(it)) }.distinctBy { it.url }
    }

    private fun stationOf(o: JSONObject, saved: Boolean = false): Station? {
        val url = o.optString("url_resolved").ifEmpty { o.optString("url") }.trim()
        if (url.isEmpty() || !(url.startsWith("http://") || url.startsWith("https://"))) return null
        val codec = o.optString("codec").uppercase()
        // 再生できる形式だけ（HLS・不明な形式は除く。保存済みは残す）
        if (!saved) {
            // 音声が AAC / MP3 の局（HLS も含む）。映像付き HLS も音声だけ取り出して再生する
            if (codec.isNotEmpty() && codec != "UNKNOWN" && !codec.contains("AAC") && !codec.contains("MP3")) return null
        }
        return Station(
            o.optString("stationuuid"), o.optString("name").trim().ifEmpty { return null }, url,
            o.optString("favicon").takeIf { it.startsWith("https://") }, o.optString("tags"), o.optString("countrycode"), codec, o.optInt("bitrate"),
        )
    }

    private fun get(path: String): ByteArray {
        val servers = listOfNotNull(server) + fallbackServers.shuffled()
        var last: Exception? = null
        for (h in servers.distinct()) {
            try {
                val c = (URL("https://$h/json/$path").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000; readTimeout = 12000; setRequestProperty("User-Agent", UA)
                }
                try {
                    if (c.responseCode != 200) throw IOException("Radio Browser: HTTP ${c.responseCode}")
                    val b = c.inputStream.use { it.readBytes() }
                    server = h
                    return b
                } finally { c.disconnect() }
            } catch (e: Exception) { last = e }
        }
        throw IOException("Couldn’t reach the radio directory.", last)
    }

    // ---- 配信を開く ----

    /** 配信に接続（リダイレクトをたどる）。ICY メタデータの間隔と Content-Type も返す。 */
    internal fun connect(url0: String): Triple<InputStream, Int, HttpURLConnection> {
        var url = url0
        repeat(6) {
            Lan.require(url)
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 20000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA); setRequestProperty("Icy-MetaData", "1")
            }
            when (val code = c.responseCode) {
                in 200..299 -> {
                    val metaInt = c.getHeaderField("icy-metaint")?.trim()?.toIntOrNull() ?: 0
                    return Triple(BufferedInputStream(c.inputStream, 1 shl 16), metaInt, c)
                }
                301, 302, 303, 307, 308 -> {
                    val next = URL(URL(url), c.getHeaderField("Location") ?: throw IOException("Redirect without location")).toString()
                    c.disconnect()
                    if (next.startsWith("http://")) Lan.allowPublicHttp(next)
                    url = next
                }
                else -> { c.disconnect(); throw IOException("The station returned HTTP $code") }
            }
        }
        throw IOException("Too many redirects")
    }
}

/**
 * ライブ配信（ネットラジオ）のデコーダー。MP3 / AAC のフレームを自前で切り出して MediaCodec に渡す。
 * 長さは不定（durationMs = 0）。通信が途切れたら数回つなぎ直し、それでも駄目なら IOException。
 */
private const val LIVE_UA = "Tuneingam/1.1 (https://github.com/gots005252-pixel/bitperfect-music-player)"

class LiveSource(private val url: String) : PcmSource {
    private var conn: java.io.Closeable
    private var frames: StreamFrames
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var pend = ByteArray(0); private var pendPos = 0; private var pendLen = 0
    private var pts = 0L
    private var closed = false

    override val source: SourceInfo
    override lateinit var output: PcmFormat
    override val decoderName: String

    private var first: StreamFrames.Frame? = null

    /** 配信を開く。HLS（.m3u8）や .m3u / .pls のプレイリストなら中身をたどる。 */
    private fun open(): Triple<InputStream, Int, java.io.Closeable> {
        val path = url.substringBefore('?').lowercase()
        fun viaPlaylist(): Triple<InputStream, Int, java.io.Closeable> = when (val k = Hls.classify(url, LIVE_UA)) {
            is Hls.Kind.Live -> HlsStream(k.url, LIVE_UA).let { Triple(it, 0, it) }
            is Hls.Kind.Direct -> Radio.connect(k.url).let { (i, m, c) -> Triple(i, m, java.io.Closeable { c.disconnect() }) }
        }
        if (path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".pls")) return viaPlaylist()
        val (input, metaInt, c) = Radio.connect(url)
        if (Hls.isPlaylistType(c.contentType)) { c.disconnect(); return viaPlaylist() }
        return Triple(input, metaInt, java.io.Closeable { c.disconnect() })
    }

    init {
        val (input, metaInt, c) = open()
        conn = c
        frames = StreamFrames(input, metaInt) { Radio.nowTitle.value = it }
        var started: MediaCodec? = null
        try {
            first = frames.next() ?: throw IOException("The station sent no audio")
            val mime = if (frames.kind == StreamFrames.Kind.AAC) "audio/mp4a-latm" else "audio/mpeg"
            val fmt = MediaFormat.createAudioFormat(mime, frames.sampleRate, frames.channels)
            if (frames.kind == StreamFrames.Kind.AAC) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(frames.aacConfig()))
            source = SourceInfo(if (frames.kind == StreamFrames.Kind.AAC) "AAC" else "MP3", false, frames.sampleRate, frames.channels, null, 0)
            codec = Decoders.start(mime, fmt, basic = true).also { started = it }
            decoderName = codec.name
            var guard = 0
            while (!this::output.isInitialized) { pump(); if (++guard > 2000) throw IOException("Decoder did not start") }
        } catch (e: Exception) {
            runCatching { c.close() }
            started?.let { d -> runCatching { d.release() } }
            throw if (e is IOException) e else IOException("Cannot decode the stream: ${e.message}", e)
        }
    }

    private fun nextFrame(): StreamFrames.Frame {
        first?.let { first = null; return it }
        var tries = 0
        while (true) {
            try {
                frames.next()?.let { return it }
                throw IOException("The stream ended")
            } catch (e: IOException) {
                // つなぎ直す（同じ形式のはず。違えばデコーダーが受け付けずエラーになる）。つながらなければ間をあけて 3 回まで（版195）
                runCatching { conn.close() }
                var again: Triple<InputStream, Int, java.io.Closeable>? = null
                while (again == null) {
                    if (closed || ++tries > 3) throw IOException("Lost the radio stream: ${e.message}", e)
                    Thread.sleep(1000L * tries)
                    again = try { open() } catch (_: IOException) { null }
                }
                conn = again!!.third
                frames = StreamFrames(again!!.first, again!!.second) { Radio.nowTitle.value = it }
            }
        }
    }

    private fun pump() {
        val i = codec.dequeueInputBuffer(5_000)
        if (i >= 0) {
            val f = nextFrame()
            val ib = codec.getInputBuffer(i)!!
            ib.clear(); ib.put(f.data, f.offset, f.length)
            codec.queueInputBuffer(i, 0, f.length, pts, 0)
            pts += frames.samplesPerFrame * 1_000_000L / maxOf(1, frames.sampleRate)
        }
        val o = codec.dequeueOutputBuffer(info, 5_000)
        when {
            o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> setFormat(codec.outputFormat)
            o >= 0 -> {
                if (info.size > 0) {
                    if (!this::output.isInitialized) setFormat(codec.getOutputFormat(o))
                    val ob = codec.getOutputBuffer(o)!!
                    ob.position(info.offset).limit(info.offset + info.size)
                    if (pend.size < info.size) pend = ByteArray(info.size)
                    ob.get(pend, 0, info.size)
                    pendLen = info.size; pendPos = 0
                }
                codec.releaseOutputBuffer(o, false)
            }
        }
    }

    private fun setFormat(f: MediaFormat) {
        val enc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        val next = PcmFormat(enc, f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        if (this::output.isInitialized && next != output) throw IOException("The station changed its audio format")
        output = next
    }

    override fun read(buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val avail = pendLen - pendPos
            if (avail > 0) {
                val c = minOf(avail, buf.size - n)
                System.arraycopy(pend, pendPos, buf, n, c)
                pendPos += c; n += c
            } else {
                if (n > 0) break // 手元の分を先に渡す（遅延を小さく）
                pump()
            }
        }
        return n
    }

    override fun close() {
        closed = true
        runCatching { codec.stop() }; runCatching { codec.release() }
        runCatching { conn.close() }
    }
}
