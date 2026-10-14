package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import android.util.Xml
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

data class PodcastShow(val feedUrl: String, val title: String, val author: String = "", val artUrl: String? = null, val genre: String = "")

data class Episode(
    val id: String,              // guid（なければ音声 URL）
    val title: String,
    val audioUrl: String,
    val pubMs: Long,
    val durationMs: Long,
    val artUrl: String?,
)

class PodcastFeed(val show: PodcastShow, val episodes: List<Episode>)

/**
 * ポッドキャスト。番組は公開 RSS フィード、検索は Apple の iTunes Search API（無料・登録不要）を使う。
 * 登録番組と再生位置は端末内（アプリ専用領域）に保存する。
 */
object Podcasts {
    private const val UA = "TokanPlayer/1.0 (Android; podcast)"
    private const val DONE = -1L

    /** 登録番組（画面がそのまま監視できる状態）。 */
    val subs = mutableStateListOf<PodcastShow>()
    /** エピソードの再生位置（ms）。-1 = 聴き終えた。 */
    val positions = mutableStateMapOf<String, Long>()
    private var file: File? = null
    private var posPrefs: android.content.SharedPreferences? = null

    /** ランキング・検索の対象にできる国・地域（Apple Podcasts の提供国の主なもの）。 */
    val regions = listOf(
        "us", "gb", "ca", "au", "nz", "ie", "in", "za", "ng", "ke",
        "de", "fr", "es", "it", "nl", "be", "ch", "at", "se", "no", "dk", "fi", "pl", "pt", "cz", "gr",
        "br", "mx", "ar", "cl", "co", "pe",
        "jp", "kr", "tw", "hk", "sg", "ph", "id", "th", "vn", "my",
        "ae", "sa", "tr", "il", "eg",
    )

    /** 選んでいる国・地域（既定は端末の地域。一覧になければ us）。 */
    var region by mutableStateOf("us")
        private set
    private var settings: android.content.SharedPreferences? = null

    fun chooseRegion(cc: String) { region = cc; settings?.edit()?.putString("region", cc)?.apply() }

    /** 国旗の絵文字（地域コード 2 文字から）。 */
    fun flag(cc: String): String = cc.uppercase().map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")

    fun regionName(cc: String): String = Locale("", cc.uppercase()).getDisplayCountry(Locale.ENGLISH)

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "podcasts.json")
        posPrefs = ctx.getSharedPreferences("podcastPos", Context.MODE_PRIVATE)
        settings = ctx.getSharedPreferences("podcastSettings", Context.MODE_PRIVATE)
        region = settings?.getString("region", null)
            ?: Locale.getDefault().country.lowercase().takeIf { it in regions } ?: "us"
        try {
            val a = JSONArray(file!!.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).let {
                subs += PodcastShow(it.getString("feed"), it.getString("title"), it.optString("author"), it.optString("art").ifEmpty { null })
            }
        } catch (_: Exception) {}
        posPrefs!!.all.forEach { (k, v) -> if (v is Long) positions[k] = v }
    }

    private fun saveSubs() {
        val a = JSONArray()
        subs.forEach { a.put(JSONObject().put("feed", it.feedUrl).put("title", it.title).put("author", it.author).put("art", it.artUrl ?: "")) }
        try { file?.writeText(a.toString()) } catch (_: Exception) {}
    }

    fun isSubscribed(feedUrl: String) = subs.any { it.feedUrl == feedUrl }
    fun subscribe(s: PodcastShow) { if (!isSubscribed(s.feedUrl)) { subs.add(0, s); saveSubs() } }
    fun unsubscribe(feedUrl: String) { subs.removeAll { it.feedUrl == feedUrl }; saveSubs() }

    // ---- 再生位置 ----

    fun position(uri: String): Long = positions[uri] ?: 0L
    fun isDone(uri: String) = positions[uri] == DONE

    fun savePosition(uri: String, ms: Long) {
        if (positions[uri] == DONE && ms < 5_000) return
        positions[uri] = ms
        posPrefs?.edit()?.putLong(uri, ms)?.apply()
    }

    fun markDone(uri: String) { positions[uri] = DONE; posPrefs?.edit()?.putLong(uri, DONE)?.apply() }

    /** 続きから再生する位置（聴き終えた・ほぼ最後なら頭から）。 */
    fun resumeAt(t: Track): Long {
        val p = position(t.uri.toString())
        return if (p <= 0 || (t.durationMs > 0 && p > t.durationMs - 30_000)) 0 else p
    }

    // ---- 検索・フィード ----

    /** 端末の地域（例 jp / us）。番組検索・ランキングの対象国。 */
    fun country(): String = region

    /** iTunes の検索・照会結果 1 件 → 番組（フィード URL が無いものは除く）。 */
    private fun showOf(o: JSONObject): PodcastShow? {
        val feed = o.optString("feedUrl").ifEmpty { return null }
        return PodcastShow(feed, o.optString("collectionName"), o.optString("artistName"),
            o.optString("artworkUrl600").ifEmpty { o.optString("artworkUrl100") }.ifEmpty { null }, o.optString("primaryGenreName"))
    }

    /** 番組検索（iTunes Search API）。limit を小さくすれば入力中の候補に使える。通信スレッドから呼ぶ。 */
    fun search(term: String, limit: Int = 40): List<PodcastShow> {
        val q = URLEncoder.encode(term.trim(), "UTF-8")
        val json = JSONObject(String(get("https://itunes.apple.com/search?media=podcast&entity=podcast&country=${country()}&lang=en_us&limit=$limit&term=$q"), Charsets.UTF_8))
        val r = json.optJSONArray("results") ?: return emptyList()
        return (0 until r.length()).mapNotNull { showOf(r.getJSONObject(it)) }
    }

    private val chartCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<PodcastShow>>>()

    /**
     * 人気ランキング（Apple の公開ランキング → iTunes 照会でフィード URL とジャンルを補う）。30 分キャッシュ。
     * 通信スレッドから呼ぶ。
     */
    fun topCharts(cc0: String = region): List<PodcastShow> {
        val cc = cc0
        chartCache[cc]?.let { (t, v) -> if (System.currentTimeMillis() - t < 30 * 60_000) return v }
        // 番組数の少ない国では 100 件指定だとサーバーエラーになるため、件数を減らして取り直す
        var lastErr: Exception? = null
        val feed = listOf(100, 50, 25, 10).firstNotNullOfOrNull { n ->
            try {
                JSONObject(String(get("https://rss.marketingtools.apple.com/api/v2/$cc/podcasts/top/$n/podcasts.json"), Charsets.UTF_8))
                    .getJSONObject("feed").optJSONArray("results")?.takeIf { it.length() > 0 }
            } catch (e: Exception) { lastErr = e; null }
        } ?: throw IOException("Top charts aren’t available for ${regionName(cc)} right now. Search still works.", lastErr)
        val ids = (0 until feed.length()).map { feed.getJSONObject(it).getString("id") }
        val byId = HashMap<String, PodcastShow>()
        ids.chunked(50).forEach { chunk ->
            val r = JSONObject(String(get("https://itunes.apple.com/lookup?entity=podcast&country=$cc&lang=en_us&id=" + chunk.joinToString(",")), Charsets.UTF_8))
                .optJSONArray("results") ?: return@forEach
            for (i in 0 until r.length()) r.getJSONObject(i).let { o -> showOf(o)?.let { byId[o.optString("collectionId")] = it } }
        }
        val list = ids.mapNotNull { byId[it] }
        chartCache[cc] = System.currentTimeMillis() to list
        return list
    }

    /** RSS を読み込む。通信スレッドから呼ぶ。 */
    fun fetch(feedUrl: String): PodcastFeed {
        Lan.allowPublicHttp(feedUrl)
        val bytes = get(feedUrl)
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(bytes.inputStream(), null)
        var title = ""; var author = ""; var art: String? = null
        val eps = ArrayList<Episode>()
        var inItem = false; var inImage = false
        var eTitle = ""; var eUrl = ""; var eGuid = ""; var ePub = 0L; var eDur = 0L; var eArt: String? = null
        var text = StringBuilder()
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    text = StringBuilder()
                    when (p.name) {
                        "item" -> { inItem = true; eTitle = ""; eUrl = ""; eGuid = ""; ePub = 0; eDur = 0; eArt = null }
                        "image" -> inImage = true
                        "enclosure" -> if (inItem) {
                            val type = p.getAttributeValue(null, "type") ?: ""
                            val u = p.getAttributeValue(null, "url") ?: ""
                            if (u.isNotEmpty() && (type.isEmpty() || type.startsWith("audio") || type.contains("mpeg") || type.contains("mp4"))) eUrl = u
                        }
                        "itunes:image" -> { // 番組の itunes:image を <image><url> より優先
                            val h = p.getAttributeValue(null, "href")
                            if (h != null) { if (inItem) eArt = h else art = h }
                        }
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> text.append(p.text)
                XmlPullParser.END_TAG -> {
                    val v = text.toString().trim()
                    when {
                        p.name == "item" -> {
                            inItem = false
                            if (eUrl.isNotEmpty()) eps += Episode(eGuid.ifEmpty { eUrl }, eTitle.ifEmpty { "(untitled)" }, eUrl, ePub, eDur, eArt)
                        }
                        p.name == "image" -> inImage = false
                        inItem -> when (p.name) {
                            "title" -> eTitle = v
                            "guid" -> eGuid = v
                            "pubDate" -> ePub = parseDate(v)
                            "itunes:duration" -> eDur = parseDuration(v)
                        }
                        inImage && p.name == "url" -> if (art == null && v.isNotEmpty()) art = v
                        p.name == "title" && title.isEmpty() && !inImage -> title = v
                        p.name == "itunes:author" && author.isEmpty() -> author = v
                    }
                    text = StringBuilder()
                }
            }
        }
        val show = subs.firstOrNull { it.feedUrl == feedUrl }?.copy(title = title.ifEmpty { feedUrl }, author = author, artUrl = art)
            ?: PodcastShow(feedUrl, title.ifEmpty { feedUrl }, author, art)
        return PodcastFeed(show, eps.sortedByDescending { it.pubMs })
    }

    fun toTrack(show: PodcastShow, e: Episode): Track {
        Lan.allowPublicHttp(e.audioUrl)
        return Track(
            uri = Uri.parse(e.audioUrl), fileName = e.title, title = e.title, artist = show.title, album = show.title,
            durationMs = e.durationMs, artUrl = e.artUrl ?: show.artUrl, podcast = true,
        )
    }

    /** GET（リダイレクトは http⇔https をまたいでも 5 回までたどる）。 */
    private fun get(url0: String): ByteArray {
        var url = url0
        repeat(6) {
            Lan.require(url)
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 15000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
            }
            try {
                when (val code = c.responseCode) {
                    in 200..299 -> return c.inputStream.use { it.readBytes() }
                    301, 302, 303, 307, 308 -> {
                        val next = URL(URL(url), c.getHeaderField("Location") ?: throw IOException("Redirect without location")).toString()
                        if (url.startsWith("http://") || url0.startsWith("http://")) Lan.allowPublicHttp(next)
                        url = next
                    }
                    else -> throw IOException("Server error $code")
                }
            } finally { c.disconnect() }
        }
        throw IOException("Too many redirects")
    }

    private val dateFormats = listOf("EEE, dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm Z", "dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm:ss zzz")
    private fun parseDate(s: String): Long {
        for (f in dateFormats) try { return SimpleDateFormat(f, Locale.US).parse(s)?.time ?: continue } catch (_: Exception) {}
        return 0
    }

    private fun parseDuration(s: String): Long {
        if (s.isEmpty()) return 0
        val parts = s.split(':').mapNotNull { it.trim().toDoubleOrNull() }
        if (parts.isEmpty()) return 0
        return (parts.fold(0.0) { acc, v -> acc * 60 + v } * 1000).toLong()
    }
}
