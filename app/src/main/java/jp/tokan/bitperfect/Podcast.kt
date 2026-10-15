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

/** feedUrl が空のものはランキング由来（開くときに appleId から照会する）。 */
data class PodcastShow(val feedUrl: String, val title: String, val author: String = "", val artUrl: String? = null, val genre: String = "", val appleId: String = "")

data class Episode(
    val id: String,              // guid（なければ音声 URL）
    val title: String,
    val audioUrl: String,
    val pubMs: Long,
    val durationMs: Long,
    val artUrl: String?,
)

/** serial = 連続もの（古い回から順に聴く番組）。 */
class PodcastFeed(val show: PodcastShow, val episodes: List<Episode>, val serial: Boolean = false)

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
    private var dir: File? = null
    private var posPrefs: android.content.SharedPreferences? = null

    /** ランキング・検索の対象にできる国・地域（Apple Podcasts の提供国の主なもの）を世界の地域ごとに。 */
    private val ISO = Locale.getISOCountries().toSet()
    // 世界を 9 つの地域に分け、すべての国・地域（ISO 3166）を収める
    val regionGroups: List<Pair<String, List<String>>> = listOf(
        "East Asia" to "cn jp kr kp tw hk mo mn".split(' '),
        "Southeast Asia & Oceania" to "cc cx id my sg th vn ph kh la mm bn tl au nz pg fj sb vu nc pf ws to ki fm mh pw nr tv gu mp as ck nu wf tk pn nf".split(' '),
        "South & Central Asia" to "in pk bd lk np bt mv af kz uz tm kg tj".split(' '),
        "Middle East & North Africa" to "ae sa qa kw bh om ye iq ir il ps jo lb sy tr cy eg ly tn dz ma eh sd".split(' '),
        "Western & Northern Europe" to "gb ie fr de nl be lu ch at li mc es pt ad it sm va mt gi im je gg is no sj se dk fi fo ax".split(' '),
        "Central & Eastern Europe" to "pl cz sk hu ro bg gr si hr ba rs me mk al md ua by ru lt lv ee ge am az".split(' '),
        "Africa" to "ng gh ke tz ug rw bi et er dj so ss za na bw zw zm mw mz ao cd cg cm ga gq cf td ne ml bf sn gm gw gn sl lr ci tg bj mr cv st mg mu sc km re yt ls sz sh".split(' '),
        "North & Central America" to "us ca mx gl pm bm bs cu jm ht do pr tt bb ag dm lc vc gd kn aw cw sx bq ky tc vg vi ai ms gp mq bl mf gt bz sv hn ni cr pa".split(' '),
        "South America" to "br ar cl co pe ve ec bo py uy gy sr gf fk".split(' '),
    ).map { (g, cs) -> g to cs.filter { it.uppercase() in ISO } }
    val regions = regionGroups.flatMap { it.second }

    /** 選んでいる国・地域（既定は端末の地域。一覧になければ us）。 */
    var region by mutableStateOf("us")
        private set
    private var settings: android.content.SharedPreferences? = null

    fun chooseRegion(cc: String) { region = cc; settings?.edit()?.putString("region", cc)?.apply() }

    /** 国旗の絵文字（地域コード 2 文字から）。 */
    fun flag(cc: String): String = cc.uppercase().map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")

    fun regionName(cc: String): String = Locale("", cc.uppercase()).getDisplayCountry(I18n.locale())

    /** 表示言語を変えたとき：ポッドキャストの対象地域もその言語の地域に合わせる（後から手動で変更可）。 */
    fun followLanguage(lang: String) {
        chartCache.clear()
        val dev = Locale.getDefault().country.lowercase()
        // その言語が話される地域のうち、端末の地域を優先（例：スペイン語＋端末がアルゼンチン → アルゼンチン）
        val (home, spoken) = when (lang) {
            "ja" -> "jp" to listOf("jp")
            "es" -> "es" to listOf("es", "mx", "ar", "cl", "co", "pe")
            "fr" -> "fr" to listOf("fr", "be", "ch", "ca")
            "de" -> "de" to listOf("de", "at", "ch")
            "pt" -> "br" to listOf("br", "pt")
            "it" -> "it" to listOf("it", "ch")
            "zh" -> "cn" to listOf("cn", "tw", "hk", "sg", "my")
            "zh-TW" -> "tw" to listOf("tw", "hk")
            "ko" -> "kr" to listOf("kr")
            "hi", "bn" -> "in" to listOf("in")
            "ur" -> "pk" to listOf("pk", "in")
            "ar" -> "sa" to listOf("sa", "ae", "eg")
            "fa" -> "ae" to listOf("ae")
            "he" -> "il" to listOf("il")
            "tr" -> "tr" to listOf("tr")
            "ru" -> "ru" to listOf("ru")
            "uk" -> "ua" to listOf("ua")
            "pl" -> "pl" to listOf("pl")
            "cs" -> "cz" to listOf("cz")
            "ro" -> "ro" to listOf("ro")
            "hu" -> "hu" to listOf("hu")
            "el" -> "gr" to listOf("gr")
            "nl" -> "nl" to listOf("nl", "be")
            "sv" -> "se" to listOf("se", "fi")
            "da" -> "dk" to listOf("dk")
            "nb" -> "no" to listOf("no")
            "fi" -> "fi" to listOf("fi")
            "id" -> "id" to listOf("id")
            "ms" -> "my" to listOf("my", "sg")
            "vi" -> "vn" to listOf("vn")
            "th" -> "th" to listOf("th")
            "fil" -> "ph" to listOf("ph")
            "sw" -> "ke" to listOf("ke")
            else -> "us" to listOf("us", "gb", "ca", "au", "nz", "ie", "in", "za", "sg", "ph")
        }
        chooseRegion(dev.takeIf { it in spoken } ?: home)
    }

    private fun searchLang() = if (I18n.lang == "ja") "ja_jp" else "en_us"

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "podcasts.json")
        dir = ctx.filesDir
        posPrefs = ctx.getSharedPreferences("podcastPos", Context.MODE_PRIVATE)
        settings = ctx.getSharedPreferences("podcastSettings", Context.MODE_PRIVATE)
        region = settings?.getString("region", null)
            ?: Locale.getDefault().country.lowercase().takeIf { it in regions } ?: "us"
        chartSource = settings?.getString("chart_source", null)?.takeIf { c -> chartSources.any { it.first == c } } ?: "apple"
        try {
            val a = JSONArray(file!!.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).let {
                subs += PodcastShow(it.getString("feed"), it.getString("title"), it.optString("author"), it.optString("art").ifEmpty { null }, appleId = it.optString("id"))
            }
        } catch (_: Exception) {}
        posPrefs!!.all.forEach { (k, v) -> if (v is Long) positions[k] = v }
    }

    private fun saveSubs() {
        val a = JSONArray()
        subs.forEach { a.put(JSONObject().put("feed", it.feedUrl).put("title", it.title).put("author", it.author).put("art", it.artUrl ?: "").put("id", it.appleId)) }
        try { file?.writeText(a.toString()) } catch (_: Exception) {}
    }

    fun isSubscribed(feedUrl: String) = feedUrl.isNotEmpty() && subs.any { it.feedUrl == feedUrl }
    fun isSubscribed(s: PodcastShow) = subs.any { (s.feedUrl.isNotEmpty() && it.feedUrl == s.feedUrl) || (s.appleId.isNotEmpty() && it.appleId == s.appleId) }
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
            o.optString("artworkUrl600").ifEmpty { o.optString("artworkUrl100") }.ifEmpty { null },
            genreName(o.optJSONArray("genreIds")?.optString(0) ?: "", o.optString("primaryGenreName")), o.optString("collectionId"))
    }

    /**
     * 番組検索：Apple（iTunes Search）・fyyd・gpodder.net の 3 つの無料ディレクトリを同時に調べ、重複を除いてまとめる。
     * Apple にない番組（独立系・欧州の番組など）も見つかる。RSS の URL を入れればその番組を直接開ける。
     * limit を小さくすれば入力中の候補に使える。通信スレッドから呼ぶ。
     */
    fun search(term: String, limit: Int = 40): List<PodcastShow> {
        val t = term.trim()
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) {
            Lan.allowPublicHttp(t)
            return listOf(PodcastShow(t, t.substringAfter("://").take(60), tr("RSS feed")))
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val apple = pool.submit<List<PodcastShow>> { searchApple(t, limit) }
            val fy = pool.submit<List<PodcastShow>> { runCatching { searchFyyd(t, minOf(limit, 30)) }.getOrDefault(emptyList()) }
            val gp = pool.submit<List<PodcastShow>> { runCatching { searchGpodder(t, minOf(limit, 30)) }.getOrDefault(emptyList()) }
            val a = runCatching { apple.get(20, java.util.concurrent.TimeUnit.SECONDS) }
            val f = runCatching { fy.get(12, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList())
            val g = runCatching { gp.get(12, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList())
            if (a.isFailure && f.isEmpty() && g.isEmpty()) throw a.exceptionOrNull()!!
            return merge(a.getOrDefault(emptyList()), f, g).take(if (limit < 20) limit else limit * 2)
        } finally { pool.shutdownNow() }
    }

    /** 同じ番組（フィード URL か「題名＋作者」が同じ）を 1 つにまとめる。先に来たものを残す。 */
    private fun merge(vararg lists: List<PodcastShow>): List<PodcastShow> {
        val seen = HashSet<String>()
        val out = ArrayList<PodcastShow>()
        fun norm(u: String) = u.lowercase().substringAfter("://").removePrefix("www.").trimEnd('/')
        for (l in lists) for (p in l) {
            val k1 = if (p.feedUrl.isNotEmpty()) "f:" + norm(p.feedUrl) else null
            val k2 = "t:" + p.title.lowercase().trim() + "|" + p.author.lowercase().trim()
            if ((k1 != null && k1 in seen) || k2 in seen) continue
            k1?.let { seen += it }; seen += k2; out += p
        }
        return out
    }

    /** fyyd（ドイツの無料ポッドキャスト検索、登録不要）。 */
    private fun searchFyyd(term: String, limit: Int): List<PodcastShow> {
        val q = URLEncoder.encode(term, "UTF-8")
        return fyydList("https://api.fyyd.de/0.2/search/podcast?term=$q&count=$limit")
    }

    private fun fyydList(url: String): List<PodcastShow> {
        val d = JSONObject(String(get(url), Charsets.UTF_8)).optJSONArray("data") ?: return emptyList()
        return (0 until d.length()).mapNotNull { i ->
            val o = d.optJSONObject(i) ?: return@mapNotNull null
            val feed = o.optString("xmlURL").ifEmpty { return@mapNotNull null }
            PodcastShow(feed, o.optString("title").trim(), o.optString("author").takeIf { it != "null" }.orEmpty(),
                o.optString("imgURL").ifEmpty { o.optString("thumbImageURL") }.ifEmpty { null })
        }
    }

    /** gpodder.net（オープンソースのポッドキャスト同期サービスの公開ディレクトリ、登録不要）。 */
    private fun searchGpodder(term: String, limit: Int): List<PodcastShow> {
        val q = URLEncoder.encode(term, "UTF-8")
        return gpodderList("https://gpodder.net/search.json?q=$q&scale_logo=256").take(limit)
    }

    private fun gpodderList(url: String): List<PodcastShow> {
        val a = JSONArray(String(get(url), Charsets.UTF_8))
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val feed = o.optString("url").ifEmpty { return@mapNotNull null }
            PodcastShow(feed, o.optString("title").trim(), o.optString("author").takeIf { it != "null" }.orEmpty(),
                o.optString("scaled_logo_url").ifEmpty { o.optString("logo_url") }.ifEmpty { null })
        }.filter { it.title.isNotEmpty() }
    }

    /** ランキングの出どころ。Apple（国別）／fyyd（言語別の話題の番組）／gpodder.net（世界の購読数順）。 */
    val chartSources = listOf("apple" to "Apple", "fyyd" to "fyyd", "gpodder" to "gpodder")
    var chartSource by mutableStateOf("apple")
        private set
    fun chooseChartSource(src: String) { chartSource = src; settings?.edit()?.putString("chart_source", src)?.apply() }

    private val otherCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<PodcastShow>>>()

    /** Apple 以外のランキング（30 分キャッシュ）。fyyd は表示言語の番組（なければ全言語）。 */
    fun otherCharts(src: String): List<PodcastShow> {
        val lang = I18n.lang.substringBefore('-')
        val key = "$src/$lang"
        otherCache[key]?.let { (t, v) -> if (System.currentTimeMillis() - t < 30 * 60_000) return v }
        val list = when (src) {
            "fyyd" -> fyydList("https://api.fyyd.de/0.2/feature/podcast/hot?count=60&language=$lang").ifEmpty {
                fyydList("https://api.fyyd.de/0.2/feature/podcast/hot?count=60")
            }
            else -> gpodderList("https://gpodder.net/toplist/60.json?scale_logo=256")
        }
        if (list.isEmpty()) throw IOException("No shows from $src right now.")
        otherCache[key] = System.currentTimeMillis() to list
        return list
    }

    /** Apple の番組検索（iTunes Search API）。 */
    private fun searchApple(term: String, limit: Int): List<PodcastShow> {
        val q = URLEncoder.encode(term.trim(), "UTF-8")
        val json = JSONObject(String(get("https://itunes.apple.com/search?media=podcast&entity=podcast&country=${country()}&lang=${searchLang()}&limit=$limit&term=$q"), Charsets.UTF_8))
        val r = json.optJSONArray("results") ?: return emptyList()
        return (0 until r.length()).mapNotNull { showOf(r.getJSONObject(it)) }
    }

    private val chartCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<PodcastShow>>>()

    /** 前回取得したランキング（端末内）。画面を開いた瞬間に出すため。 */
    fun cachedCharts(cc: String): List<PodcastShow>? = chartCache[cc]?.second ?: try {
        val a = JSONArray(File(dir ?: return null, "charts_$cc.json").readText())
        (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
            PodcastShow("", o.getString("t"), o.optString("a"), o.optString("art").ifEmpty { null }, genreName(o.optString("gid"), o.optString("g")), o.getString("id"))
        } }
    } catch (_: Exception) { null }

    /**
     * 人気ランキング。Apple の公開ランキングをそのまま使い（照会は番組を開くときまで後回し）、速く出す。
     * 新しい形式で取れない国は件数を減らして再試行し、それでも駄目なら旧形式のランキングを使う。30 分キャッシュ。通信スレッドから呼ぶ。
     */
    fun topCharts(cc: String = region): List<PodcastShow> {
        chartCache[cc]?.let { (t, v) -> if (System.currentTimeMillis() - t < 30 * 60_000) return v }
        var lastErr: Exception? = null
        val list = listOf(100, 50, 25).firstNotNullOfOrNull { n ->
            try {
                val r = JSONObject(String(get("https://rss.marketingtools.apple.com/api/v2/$cc/podcasts/top/$n/podcasts.json"), Charsets.UTF_8))
                    .getJSONObject("feed").optJSONArray("results")?.takeIf { it.length() > 0 } ?: return@firstNotNullOfOrNull null
                (0 until r.length()).map { i -> r.getJSONObject(i).let { o ->
                    val g = o.optJSONArray("genres")?.optJSONObject(0)
                    PodcastShow("", o.optString("name"), o.optString("artistName"),
                        o.optString("artworkUrl100").replace("100x100bb", "300x300bb").ifEmpty { null },
                        genreName(g?.optString("genreId") ?: "", g?.optString("name") ?: ""), o.getString("id"))
                } }
            } catch (e: Exception) { lastErr = e; null }
        } ?: try { legacyCharts(cc) } catch (e: Exception) {
            throw IOException("Top charts aren’t available for ${regionName(cc)} right now. Search still works.", lastErr ?: e)
        }
        chartCache[cc] = System.currentTimeMillis() to list
        try {
            val a = JSONArray()
            list.forEach { a.put(JSONObject().put("t", it.title).put("a", it.author).put("art", it.artUrl ?: "").put("g", it.genre).put("id", it.appleId)) }
            dir?.let { File(it, "charts_$cc.json").writeText(a.toString()) }
        } catch (_: Exception) {}
        return list
    }

    /** 旧形式（iTunes RSS）のランキング。 */
    private fun legacyCharts(cc: String): List<PodcastShow> {
        val e = JSONObject(String(get("https://itunes.apple.com/$cc/rss/toppodcasts/limit=100/json"), Charsets.UTF_8))
            .getJSONObject("feed").getJSONArray("entry")
        return (0 until e.length()).map { i -> e.getJSONObject(i).let { o ->
            val imgs = o.optJSONArray("im:image")
            val cat = o.optJSONObject("category")?.optJSONObject("attributes")
            PodcastShow("", o.getJSONObject("im:name").getString("label"), o.optJSONObject("im:artist")?.optString("label") ?: "",
                imgs?.let { it.optJSONObject(it.length() - 1)?.optString("label") },
                genreName(cat?.optString("im:id") ?: "", cat?.optString("label") ?: ""),
                o.getJSONObject("id").getJSONObject("attributes").getString("im:id"))
        } }.filter { it.appleId.isNotEmpty() }
    }

    /** ランキング由来の番組（フィード URL 未取得）を、Apple の照会で完全な番組情報にする。 */
    fun resolve(show: PodcastShow): PodcastShow {
        if (show.feedUrl.isNotEmpty()) return show
        val r = JSONObject(String(get("https://itunes.apple.com/lookup?entity=podcast&country=${country()}&lang=${searchLang()}&id=${show.appleId}"), Charsets.UTF_8))
            .optJSONArray("results")
        val o = (0 until (r?.length() ?: 0)).map { r!!.getJSONObject(it) }.firstOrNull { it.optString("feedUrl").isNotEmpty() }
            ?: throw IOException("This show doesn’t offer a public feed (it may be exclusive to Apple Podcasts).")
        return showOf(o)!!
    }

    // Apple のジャンル ID → 表示名（選んだ言語で）。知らない ID は Apple の名前をそのまま使う
    private val genres = mapOf(
        "1301" to ("Arts" to "アート"), "1321" to ("Business" to "ビジネス"), "1303" to ("Comedy" to "コメディ"),
        "1304" to ("Education" to "教育"), "1483" to ("Fiction" to "フィクション"), "1511" to ("Government" to "行政"),
        "1512" to ("Health & Fitness" to "健康・フィットネス"), "1487" to ("History" to "歴史"), "1305" to ("Kids & Family" to "キッズ・ファミリー"),
        "1502" to ("Leisure" to "レジャー"), "1310" to ("Music" to "音楽"), "1489" to ("News" to "ニュース"),
        "1314" to ("Religion & Spirituality" to "宗教・スピリチュアル"), "1533" to ("Science" to "科学"), "1324" to ("Society & Culture" to "社会・文化"),
        "1545" to ("Sports" to "スポーツ"), "1309" to ("TV & Film" to "テレビ・映画"), "1318" to ("Technology" to "テクノロジー"),
        "1488" to ("True Crime" to "実録犯罪"),
    )

    private fun genreName(id: String, fallback: String): String =
        when (I18n.lang) { "ja" -> genres[id]?.second; "en" -> genres[id]?.first; else -> null } ?: fallback.ifEmpty { genres[id]?.first ?: "" }

    /** RSS を読み込む。通信スレッドから呼ぶ。 */
    fun fetch(feedUrl: String): PodcastFeed {
        Lan.allowPublicHttp(feedUrl)
        val bytes = get(feedUrl)
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(bytes.inputStream(), null)
        var title = ""; var author = ""; var art: String? = null; var serial = false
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
                        p.name == "itunes:type" -> serial = v.equals("serial", true)
                    }
                    text = StringBuilder()
                }
            }
        }
        val show = subs.firstOrNull { it.feedUrl == feedUrl }?.copy(title = title.ifEmpty { feedUrl }, author = author, artUrl = art)
            ?: PodcastShow(feedUrl, title.ifEmpty { feedUrl }, author, art)
        return PodcastFeed(show, eps.sortedByDescending { it.pubMs }, serial)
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
