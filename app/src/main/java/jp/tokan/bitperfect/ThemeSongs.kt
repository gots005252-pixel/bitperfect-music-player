package jp.tokan.bitperfect

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * アニメ・ドラマ・映画の主題歌を見分ける。
 *  1. Wikidata（Wikipedia の情報を整理した無料のデータベース）に「主題歌」として登録された曲の一覧と照らし合わせる
 *     （曲名とアーティストの両方が一致したものだけ）。一覧は端末内に置き、1 週間ごとに取り直す
 *  2. 曲のタグ（ジャンル「Anime」「Soundtrack」、曲名・アルバム名の「主題歌」「OP」「劇場版」「ドラマ」など）
 */
object ThemeSongs {
    data class Entry(val type: String, val song: String, val performer: String, val work: String)

    private const val UA = "Tuneingam/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )"

    /** 作品の種類（ja / en の名前から）：anime / drama / film。それ以外（ゲームなど）は null。 */
    private fun classify(typeLabel: String): String? {
        val t = typeLabel.lowercase()
        return when {
            t.contains("アニメ") || t.contains("anime") || t.contains("animated") || t.contains("animation") -> "anime"
            t.contains("映画") || t.contains("film") || t.contains("movie") -> "film"
            t.contains("ドラマ") || t.contains("drama") || t.contains("テレビ番組") || t.contains("television series") || t.contains("連続テレビ小説") || t.contains("テレビシリーズ") -> "drama"
            else -> null
        }
    }

    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "theme_songs.json")

    /** Wikidata の主題歌の一覧（端末内に置いたもの。古ければ取り直す。取れなければ手元のもの・空）。 */
    fun entries(ctx: Context): List<Entry> {
        val f = cacheFile(ctx)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 7L * 24 * 3600 * 1000
        if (!fresh) runCatching { download() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { list ->
            val arr = JSONArray(); list.forEach { e -> arr.put(JSONArray().put(e.type).put(e.song).put(e.performer).put(e.work)) }
            runCatching { f.writeText(arr.toString()) }
            return list
        }
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i -> arr.getJSONArray(i).let { Entry(it.getString(0), it.getString(1), it.getString(2), it.getString(3)) } }
        }.getOrDefault(emptyList())
    }

    private fun download(): List<Entry> {
        // 作品（?work）の「主題歌（P942）」の曲と、その歌い手（P175）、作品の種類（P31）
        val q = """
            SELECT ?songLabel ?perfLabel ?workLabel ?typeLabel WHERE {
              ?work wdt:P942 ?song ; wdt:P31 ?type .
              OPTIONAL { ?song wdt:P175 ?perf . }
              SERVICE wikibase:label { bd:serviceParam wikibase:language "ja,en". }
            }
        """.trimIndent()
        val url = "https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(q, "UTF-8")
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 90000
            setRequestProperty("User-Agent", UA); setRequestProperty("Accept", "application/sparql-results+json")
        }
        val text = try { if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else return emptyList() } finally { c.disconnect() }
        val rows = org.json.JSONObject(text).getJSONObject("results").getJSONArray("bindings")
        val out = LinkedHashSet<Entry>()
        for (i in 0 until rows.length()) {
            val r = rows.getJSONObject(i)
            fun v(k: String) = r.optJSONObject(k)?.optString("value").orEmpty()
            val type = classify(v("typeLabel")) ?: continue
            val song = v("songLabel"); if (song.isBlank() || Regex("^Q\\d+$").matches(song)) continue // 名前の無い項目は ID になる
            out += Entry(type, song, v("perfLabel").takeUnless { Regex("^Q\\d+$").matches(it) }.orEmpty(), v("workLabel").takeUnless { Regex("^Q\\d+$").matches(it) }.orEmpty())
        }
        return out.toList()
    }

    // ------------------------------------------------ Wikipedia（アーティストごとの曲の記事）から
    //
    // 手持ちのアーティストごとに、Wikipedia の「〇〇の楽曲」（英語版は「〇〇 songs」）の記事を見て、
    // 手持ちの曲と同じ曲名の記事だけ、記事の冒頭（タイアップ欄を含む）と分類から
    // 「ドラマ『HERO』主題歌」「映画『〜』主題歌」「アニメ『〜』オープニングテーマ」などを読み取る。
    // 結果は端末内に置き（60 日で取り直す）、新しく増えたアーティストだけ調べる。

    data class Hit(val key: String, val type: String, val work: String)

    private fun artistFile(ctx: Context) = File(ctx.filesDir, "theme_songs_artists3.json")
    @Volatile private var building: Thread? = null
    @Volatile private var progress = ""
    private val cache = HashMap<String, Pair<Long, List<Hit>>>()
    private var cacheLoaded = false

    /** 調べている途中なら「Wikipedia で確認中（n/m）」。 */
    fun status(): String = if (building?.isAlive == true) progress else ""

    /** 調べた結果が増えるたびに増える番号（自動のプレイリストを作り直すきっかけ）。 */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** 調べた結果の版（端末内のファイルの更新時刻。保存したプレイリストが古いか見るため）。 */
    fun dataStamp(ctx: Context): Long = listOf(cacheFile(ctx), artistFile(ctx), trackFile(ctx)).sumOf { if (it.exists()) it.lastModified() / 1000 else 0L }

    @Volatile private var pending: List<Track>? = null

    /** 調べている途中か（常駐サービスで、スタンバイ中も止めずに続けるため）。 */
    val busy get() = building?.isAlive == true
    @Volatile var done = 0; private set
    @Volatile var total = 0; private set

    /** ライブラリを読んだ後、裏で Wikipedia を調べておく（開いたときに待たせないように）。調べている途中に曲が増えたら、終わってから続けて調べる。 */
    fun prefetch(ctx: Context, all: List<Track>) {
        synchronized(this) {
            if (building?.isAlive == true) { pending = all; return }
            val app = ctx.applicationContext
            // 曲の形が前回の確認から変わっておらず、確認から 1 日以内なら省く（起動のたびに全曲を見直さない）。
            // 期限切れ（作品データ 7 日・歌手 60 日・曲 90 日）の取り直しは、翌日以降の確認で行われる
            val p = app.getSharedPreferences("background", Context.MODE_PRIVATE)
            val sig0 = SmartLists.signature(all)
            val age = System.currentTimeMillis() - p.getLong("themeCheckedAt", 0)
            if (p.getLong("themeCheckedSig", 0) == sig0 && age in 0 until 24L * 3600 * 1000) {
                DiagLog.add("bg", "theme-song check skipped (library unchanged, last checked ${age / 60_000} min ago)")
                return
            }
            building = Thread {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                var list: List<Track>? = all
                DiagLog.add("bg", "theme-song check started (${all.size} songs)")
                while (list != null) {
                    val stampBefore = dataStamp(app)
                    val errorsBefore = errors
                    runCatching { entries(app) }
                    runCatching { scanTracks(app, list) }.onFailure { lastError = it.toString(); errors++ }
                    runCatching { scanArtists(app, list) }
                    // 結果が実際に変わったときだけ知らせる（一覧の作り直しのきっかけ）
                    if (dataStamp(app) != stampBefore) version.value++
                    // 通信の失敗が無く最後まで見られたときだけ「確認済み」とする（失敗があれば次回もう一度）
                    if (errors == errorsBefore) p.edit().putLong("themeCheckedSig", SmartLists.signature(list)).putLong("themeCheckedAt", System.currentTimeMillis()).apply()
                    list = synchronized(this) { pending.also { pending = null } }
                }
                progress = ""
                DiagLog.add("bg", "theme-song check finished")
            }.apply { isDaemon = true; start() }
        }
    }

    private fun loadCache(ctx: Context) = synchronized(cache) {
        if (cacheLoaded) return@synchronized
        cacheLoaded = true
        runCatching {
            val o = org.json.JSONObject(artistFile(ctx).readText())
            for (a in o.keys()) {
                val v = o.getJSONObject(a); val arr = v.getJSONArray("s")
                cache[a] = v.getLong("t") to (0 until arr.length()).map { i -> arr.getJSONArray(i).let { Hit(it.getString(0), it.getString(1), it.getString(2)) } }
            }
        }
    }

    private fun saveCache(ctx: Context) = synchronized(cache) {
        val o = org.json.JSONObject()
        for ((a, v) in cache) {
            val arr = JSONArray(); v.second.forEach { h -> arr.put(JSONArray().put(h.key).put(h.type).put(h.work)) }
            o.put(a, org.json.JSONObject().put("t", v.first).put("s", arr))
        }
        runCatching { artistFile(ctx).writeText(o.toString()) }
    }

    /** 調べ済みの結果：曲名の形 → (種類, 作品名) の一覧（アーティストごと）。 */
    private fun hitsFor(ctx: Context, artist: String): List<Hit> { loadCache(ctx); return synchronized(cache) { cache[artist]?.second.orEmpty() } }

    private fun scanArtists(ctx: Context, all: List<Track>) {
        loadCache(ctx)
        val rules = NameRules.load(ctx)
        // アーティスト → その人の曲（曲名の形）。「A feat. B」「A & B」は A でも調べる
        val byArtist = LinkedHashMap<String, MutableSet<String>>()
        for (t in all) {
            if (t.podcast || t.live) continue
            val names = listOfNotNull(t.artist, t.albumArtist).map { NameRules.apply(rules, it) }
                .flatMap { listOf(it) + it.split(artistSplit) }
                .map { it.trim() }.filter { it.length >= 2 && !Regex("(?i)^(various artists?|v\\.?a\\.?|オムニバス|unknown.*|<unknown>)$").matches(it) }.distinct()
            for (n in names) byArtist.getOrPut(n) { HashSet() } += CoverMatch.variants(t.displayTitle)
        }
        val now = System.currentTimeMillis()
        val todo = byArtist.keys.filter { a -> synchronized(cache) { cache[a] }?.let { now - it.first > 60L * 24 * 3600 * 1000 } ?: true }
            .sortedByDescending { byArtist[it]!!.size }.take(3000)
        if (todo.isNotEmpty()) RipService.start(ctx)
        var done = 0
        for (a in todo) {
            while (RipService.driveBusy) Thread.sleep(5000) // CD ドライブを使っている間は休む
            progress = I18n.f("Checking Wikipedia… ({0}/{1} artists)", done, todo.size)
            this.done = done; this.total = todo.size
            val hits = runCatching { scanArtist(a, byArtist[a]!!) }.getOrNull() // 通信できないときは記録しない（次の機会に）
            if (hits != null) synchronized(cache) { cache[a] = now to hits }
            done++
            if (done % 15 == 0) saveCache(ctx)
        }
        if (todo.isNotEmpty()) saveCache(ctx)
    }

    /** 1 人分：Wikipedia の「〇〇の楽曲」の記事のうち手持ちの曲を調べる。 */
    private fun scanArtist(artist: String, mine: Set<String>): List<Hit> {
        val out = ArrayList<Hit>()
        val cjk = artist.any { it.code >= 0x2E80 }
        val sources = ArrayList<Pair<String, String>>()
        sources += "ja" to "Category:${artist}の楽曲"
        sources += "ja" to "Category:${artist}のシングル"
        if (!cjk) sources += "en" to "Category:${artist} songs"
        for ((lang, cat) in sources) {
            // 手持ちの曲と同じ曲名の記事だけ
            val pages = categoryPages(lang, cat).filter { p -> CoverMatch.variants(parseTitle(p).first).any { it in mine } }
            for (chunk in pages.chunked(20)) out += pageHits(lang, chunk, mine)
        }
        return out.distinct()
    }

    private fun categoryPages(lang: String, cat: String): List<String> {
        val pages = ArrayList<String>()
        var cont: String? = null
        do {
            val j = api(lang, "action=query&list=categorymembers&cmlimit=500&cmtype=page&cmnamespace=0&cmtitle=" + URLEncoder.encode(cat, "UTF-8") +
                (cont?.let { "&cmcontinue=" + URLEncoder.encode(it, "UTF-8") } ?: "")) ?: throw java.io.IOException("wikipedia")
            val arr = j.optJSONObject("query")?.optJSONArray("categorymembers") ?: break
            for (i in 0 until arr.length()) pages += arr.getJSONObject(i).optString("title")
            cont = j.optJSONObject("continue")?.optString("cmcontinue")?.takeIf { it.isNotEmpty() }
        } while (cont != null && pages.size < 3000)
        return pages
    }

    /** 記事の冒頭（タイアップ欄を含む）と分類から、主題歌の種類と作品名。 */
    private fun pageHits(lang: String, titles: List<String>, mine: Set<String>): List<Hit> {
        val q = "action=query&prop=revisions|categories&rvprop=content&rvslots=main&rvsection=0&cllimit=max&clshow=!hidden&titles=" +
            URLEncoder.encode(titles.joinToString("|"), "UTF-8")
        val j = api(lang, q) ?: api(lang, q.replace("&rvsection=0", "")) ?: throw java.io.IOException("wikipedia")
        val arr = j.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            val song = parseTitle(p.optString("title")).first
            val key = CoverMatch.variants(song).firstOrNull { it in mine } ?: continue
            val text = p.optJSONArray("revisions")?.optJSONObject(0)?.optJSONObject("slots")?.optJSONObject("main")?.optString("content").orEmpty().take(12000)
            val found = LinkedHashMap<String, String>()
            textTypes(text, song).forEach { (t, w) -> if (found[t].isNullOrEmpty()) found[t] = w }
            val cats = p.optJSONArray("categories")
            if (cats != null) for (k in 0 until cats.length()) {
                val c = cats.getJSONObject(k).optString("title")
                if (Regex("(?i)(主題歌|テーマ曲|テーマソング|アニメソング|cmソング|ｃｍソング|コマーシャルソング|theme song|songs written for (films|animated films)|anime songs|film theme|television theme|drama theme|commercial|advertising jingles)").containsMatchIn(c))
                    catType(c)?.let { found.putIfAbsent(it, "") }
            }
            found.forEach { (t, w) -> out += Hit(key, t, w) }
        }
        return out
    }

    private val themeWord = Regex("(主題歌|テーマソング|テーマ曲|オープニングテーマ|エンディングテーマ|オープニング曲|エンディング曲|CMソング|ＣＭソング|CM曲|CMイメージソング|コマーシャルソング|イメージソング|(?i:theme song|opening theme|ending theme|theme tune|title song|commercial song|commercial jingle))")

    /** CM（コマーシャル）の言葉。 */
    private val cmWord = Regex("CM|ＣＭ|コマーシャル|テレビ広告|広告ソング|(?i:\\bcommercials?\\b|\\badvert)")

    /** 記事の文章から「（作品の種類）『作品名』主題歌」を読み取る。 */
    internal fun textTypes(raw: String, song: String = ""): List<Pair<String, String>> {
        val text = raw.replace(Regex("(?s)<ref[^>/]*/>|<ref[^>]*>.*?</ref>|<!--.*?-->"), "")
            .replace(Regex("\\[\\[(?:[^\\]|]*\\|)?([^\\]]*)\\]\\]"), "$1").replace("'''", "").replace("''", "")
            .replace(Regex("<br\\s*/?>"), "\n")
        val out = ArrayList<Pair<String, String>>()
        for (m in themeWord.findAll(text)) {
            // 同じ文（。・改行・「. 」で区切る）の中で、前を優先して種類の言葉を探す
            val s0 = text.lastIndexOfAny(charArrayOf('。', '\n'), m.range.first).let { if (it < 0) 0 else it + 1 }.coerceAtLeast(m.range.first - 90)
            val before = text.substring(s0, m.range.first)
            val e0 = Regex("[。\\n]|\\. ").find(text, m.range.last + 1)?.range?.first ?: text.length
            val after = text.substring(m.range.last + 1, minOf(e0, m.range.last + 1 + 90))
            if (Regex("挿入歌|(?i)insert song").containsMatchIn(before.takeLast(6))) continue
            // 同じ文に「」で別の曲名（カップリング曲など）だけが書かれていれば、その曲のこと
            if (song.isNotEmpty()) {
                // 「カップヌードル」のCMソング のような商品名（すぐ後に CM の言葉が続くもの）は曲名ではないので除く
                val sent = before + m.value + after
                val names = Regex("「([^」]{1,100})」").findAll(sent).filter { q -> !cmWord.containsMatchIn(sent.substring(q.range.last + 1).take(5)) }
                    .map { it.groupValues[1] }.toList()
                if (names.isNotEmpty() && names.none { sameTitle(it, song) }) continue
            }
            // 「CMソング」「コマーシャルソング」などはそれだけで CM。「イメージソング」は前に CM・広告の言葉があるときだけ
            val type = (if (cmWord.containsMatchIn(m.value)) "cm" else null)
                ?: (if (m.value == "イメージソング") (if (cmWord.containsMatchIn(before.takeLast(40))) "cm" else null) else null)
                ?: (if (m.value == "イメージソング") continue else null)
                ?: kind(before, last = true) ?: kind(after, last = false) ?: continue
            val work = Regex("『([^』]{1,60})』").findAll(before).lastOrNull()?.groupValues?.get(1)
                ?: Regex("『([^』]{1,60})』").find(after)?.groupValues?.get(1) ?: ""
            out += type to work.replace(Regex("\\|.*"), "").trim()
        }
        return out
    }

    private val kindWords = listOf(
        "anime" to Regex("アニメ|anime|animated"),
        "film" to Regex("映画|劇場版|劇場公開|ロードショー|\\bfilm\\b|\\bmovie\\b|motion picture"),
        "drama" to Regex("ドラマ|連続テレビ小説|朝ドラ|月9|日曜劇場|木曜劇場|金曜ドラマ|土曜ドラマ|大河|\\bdrama\\b|television series|tv series|dorama"),
    )

    /** 作品の種類の言葉のうち、主題歌の言葉にいちばん近いもの（前の文なら最後、後ろの文なら最初）。「劇場版アニメ」はアニメ。 */
    private fun kind(s: String, last: Boolean): String? {
        val t = s.lowercase()
        val pos = kindWords.mapNotNull { (k, r) -> val ms = r.findAll(t).toList(); (if (last) ms.lastOrNull() else ms.firstOrNull())?.let { k to it.range.first } }
        if (pos.isEmpty()) return null
        val best = if (last) pos.maxByOrNull { it.second }!! else pos.minByOrNull { it.second }!!
        // 「劇場版アニメ」「アニメ映画」のようにすぐ近くにアニメがあればアニメ
        val anime = pos.firstOrNull { it.first == "anime" }
        return if (anime != null && kotlin.math.abs(anime.second - best.second) <= 6) "anime" else best.first
    }

    private var lastCall = 0L
    internal fun api(lang: String, params: String): org.json.JSONObject? {
        // Bluetooth で再生中は間隔を空ける（Wi-Fi と Bluetooth は同じ 2.4 GHz 帯を分け合い、通信が続くと音が途切れやすい）
        synchronized(this) { val w = lastCall + (if (PlayerEngine.btPlaying) 1200 else 100) - System.currentTimeMillis(); if (w > 0) Thread.sleep(w); lastCall = System.currentTimeMillis() }
        val url = "https://$lang.wikipedia.org/w/api.php?format=json&formatversion=2&maxlag=5&$params"
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 30000; setRequestProperty("User-Agent", UA) }
        return try {
            if (c.responseCode != 200) null
            else org.json.JSONObject(c.inputStream.bufferedReader().readText()).takeIf { !it.has("error") }
        } finally { c.disconnect() }
    }

    /** カテゴリ名から作品の種類（ja・en）。 */
    private fun catType(name: String): String? {
        val n = name.lowercase()
        return when {
            n.contains("アニメ") || n.contains("anime") || n.contains("animated") -> "anime"
            n.contains("映画") || n.contains("film") || n.contains("movie") -> "film"
            n.contains("ドラマ") || n.contains("drama") || n.contains("連続テレビ小説") || n.contains("television") -> "drama"
            n.contains("cmソング") || n.contains("cm曲") || n.contains("コマーシャル") || n.contains("commercial") || n.contains("ｃｍ") -> "cm"
            else -> null
        }
    }

    /** 記事名「曲名 (アーティストの曲)」→ (曲名, アーティスト)。 */
    internal fun parseTitle(t: String): Pair<String, String> {
        val m = Regex("^(.*?)\\s*[（(]([^()（）]+)[)）]\\s*$").find(t) ?: return t to ""
        val song = m.groupValues[1].trim(); val d = m.groupValues[2].trim()
        val artist = d.replace(Regex("(の(楽曲|曲|シングル|歌|アルバム|作品))$"), "")
            .replace(Regex("(?i)\\s*(song|single)$"), "").trim()
        val noArtist = artist.isEmpty() || Regex("^(曲|楽曲|シングル|歌|song|single|\\d{4}年?.*)$", RegexOption.IGNORE_CASE).matches(artist)
        return song to if (noArtist) "" else artist
    }

    // ------------------------------------------------ Wikipedia の全文検索（曲ごと）から
    //
    // ドラマ・映画・アニメの記事には「主題歌 - 星野源「恋」」のように曲とアーティストが書かれている。
    // 手持ちの曲ごとに「曲名・アーティスト・主題歌」を全部含む記事を検索し、
    // 見つかった記事の分類（「2016年のテレビドラマ」「日本のアニメ映画」など）から種類と作品名を決める。

    private fun trackFile(ctx: Context) = File(ctx.filesDir, "theme_songs_tracks3.json")
    private val tcache = HashMap<String, Array<String>>() // キー → [調べた時刻, 種類, 作品名]（種類が空＝主題歌ではない）
    private var tcacheLoaded = false
    @Volatile private var searched = 0
    @Volatile private var errors = 0
    @Volatile private var lastError = ""

    /** 通信がうまくいかなかったときの説明（一覧のメモに出す）。 */
    fun problem(): String = if (errors > 0 && errors * 2 >= searched) "Wikipedia: " + lastError else ""

    /** 「A feat. B」「A & B」の区切り。 */
    private val artistSplit = Regex("(?i)\\s*(feat\\.?|ft\\.|featuring|×|&|、|,|/| with | x )\\s*")
    private fun primaryArtist(a: String) = a.split(artistSplit).first().trim()

    /** 検索に使う曲名（「(TV サイズ)」「- 2010 Remaster」などを除く）。 */
    private fun queryTitle(s: String): String {
        var t = CoverMatch.cleanTitle(s)
        repeat(3) { t = t.replace(Regex("\\s*[（(\\[【〔][^）)\\]】〕]*[）)\\]】〕]\\s*$"), "").trim() }
        return t.replace(Regex("\\s[-–—~〜]\\s.*$"), "").replace("\"", " ").trim()
    }

    internal fun trackKey(artist: String, title: String) = CoverMatch.norm(primaryArtist(artist)) + "|" + CoverMatch.norm(queryTitle(title))

    private fun loadTracks(ctx: Context) = synchronized(tcache) {
        if (tcacheLoaded) return@synchronized
        tcacheLoaded = true
        runCatching {
            val o = org.json.JSONObject(trackFile(ctx).readText())
            for (k in o.keys()) { val a = o.getJSONArray(k); tcache[k] = arrayOf(a.getString(0), a.getString(1), a.getString(2)) }
        }
    }

    private fun saveTracks(ctx: Context) = synchronized(tcache) {
        val o = org.json.JSONObject()
        for ((k, v) in tcache) o.put(k, JSONArray().put(v[0]).put(v[1]).put(v[2]))
        runCatching { trackFile(ctx).writeText(o.toString()) }
    }

    /** 曲ごとの結果（種類, 作品名）。調べていなければ null。 */
    private fun trackHit(ctx: Context, t: Track): Pair<String, String>? {
        loadTracks(ctx)
        val a = t.artist ?: t.albumArtist ?: return null
        val v = synchronized(tcache) { tcache[trackKey(NameRules.apply(NameRules.load(ctx), a), t.displayTitle)] } ?: return null
        return if (v[1].isEmpty()) null else v[1] to v[2]
    }

    private fun scanTracks(ctx: Context, all: List<Track>) {
        loadTracks(ctx)
        val rules = NameRules.load(ctx)
        val now = System.currentTimeMillis()
        val todo = LinkedHashMap<String, Pair<String, String>>() // キー → (アーティスト, 曲名)
        for (t in all) {
            if (t.podcast || t.live || instrumental((t.title ?: "").lowercase())) continue
            if (t.durationMs in 1..89_999) continue // 1 分半に満たない曲（BGM・ジングル）は調べない
            val a = primaryArtist(NameRules.apply(rules, t.artist ?: t.albumArtist ?: continue))
            if (a.isBlank() || Regex("(?i)^(various artists?|v\\.?a\\.?|オムニバス|unknown.*|<unknown>)$").matches(a)) continue
            val title = queryTitle(t.displayTitle); if (title.isBlank()) continue
            val k = trackKey(a, title)
            val old = synchronized(tcache) { tcache[k] }
            if (old != null && now - (old[0].toLongOrNull() ?: 0) < 90L * 24 * 3600 * 1000) continue
            todo.putIfAbsent(k, a to title)
        }
        if (todo.isNotEmpty()) RipService.start(ctx) // 画面を消しても止めない（通知に進み具合を出す）
        var done = 0
        for (chunk in todo.entries.chunked(10)) {
            while (RipService.driveBusy) Thread.sleep(5000) // CD ドライブを使っている間は休む
            progress = I18n.f("Checking Wikipedia… ({0}/{1} songs)", done, todo.size)
            this.done = done; this.total = todo.size
            // 1) 曲ごとに検索
            val results = LinkedHashMap<String, List<String>>()
            for ((k, at) in chunk) {
                val (a, title) = at
                val flat = CoverMatch.norm(title)
                val short = if (flat.any { it.code >= 0x2E80 }) flat.length <= 2 else flat.length <= 4
                // 短い曲名（「恋」「Hero」など）は「アーティスト 曲名」が続けて書かれている記事だけ
                val q = if (short) "\"$a $title\" 主題歌" else "\"$title\" \"$a\" 主題歌"
                val j = runCatching { api("ja", "action=query&list=search&srnamespace=0&srlimit=6&srprop=&srsearch=" + URLEncoder.encode(q, "UTF-8")) }
                    .onFailure { errors++; lastError = it.javaClass.simpleName + ": " + (it.message ?: "") }.getOrNull()
                searched++
                if (j == null) { if (errors < searched) { errors++; if (lastError.isEmpty()) lastError = "no response" }; continue }
                val arr = j.optJSONObject("query")?.optJSONArray("search")
                results[k] = if (arr == null) emptyList() else (0 until arr.length()).map { arr.getJSONObject(it).optString("title") }
            }
            // 2) 見つかった記事の分類をまとめて取る
            val pages = results.values.flatten().distinct()
            val cats = HashMap<String, List<String>>()
            var incomplete = false // 記事を読めなかった：「主題歌ではない」と決めつけず、次の機会に調べ直す（版195）
            for (pc in pages.chunked(50)) {
                val j = runCatching { api("ja", "action=query&prop=categories&cllimit=max&clshow=!hidden&titles=" + URLEncoder.encode(pc.joinToString("|"), "UTF-8")) }.getOrNull()
                if (j == null) { incomplete = true; errors++; if (lastError.isEmpty()) lastError = "no response"; continue }
                val arr = j.optJSONObject("query")?.optJSONArray("pages") ?: continue
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i); val c = p.optJSONArray("categories") ?: continue
                    cats[p.optString("title")] = (0 until c.length()).map { c.getJSONObject(it).optString("title").substringAfter(':') }
                }
            }
            // 3) 検索の順に（上位 3 件）、作品・曲の記事の本文で「主題歌」として書かれているか確かめる
            val need = LinkedHashSet<String>()
            for ((_, ps) in results) for (p in ps.take(3)) { if (workInfo(p, cats[p].orEmpty()) != null) need += p }
            val texts = HashMap<String, String>()
            for (pc in need.toList().chunked(10)) {
                val j = runCatching { api("ja", "action=query&prop=revisions&rvprop=content&rvslots=main&titles=" + URLEncoder.encode(pc.joinToString("|"), "UTF-8")) }.getOrNull()
                if (j == null) { incomplete = true; errors++; if (lastError.isEmpty()) lastError = "no response"; continue }
                val arr = j.optJSONObject("query")?.optJSONArray("pages") ?: continue
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    texts[p.optString("title")] = p.optJSONArray("revisions")?.optJSONObject(0)?.optJSONObject("slots")?.optJSONObject("main")?.optString("content").orEmpty()
                }
            }
            for ((k, ps) in results) {
                val (a, title) = chunk.first { it.key == k }.value
                var hit: Pair<String, String>? = null
                for (p in ps.take(3)) {
                    val w = workInfo(p, cats[p].orEmpty()) ?: continue
                    val text = texts[p] ?: continue
                    hit = if (w.song) (if (sameTitle(w.name, title)) textTypes(text.take(15000), title).firstOrNull() else null)
                        else songContext(text, title, a)?.let { ty -> ty.ifEmpty { w.types.singleOrNull() }?.let { it to w.name } }
                    if (hit != null) break
                }
                if (hit == null && incomplete) continue
                synchronized(tcache) { tcache[k] = arrayOf(now.toString(), hit?.first ?: "", hit?.second ?: "") }
            }
            done += chunk.size
            if (done % 100 == 0) { saveTracks(ctx); version.value++ }
        }
        if (todo.isNotEmpty()) saveTracks(ctx)
    }

    private val personCat = Regex("存命人物|\\d+年生|\\d+年没|歌手|俳優|声優|タレント|ミュージシャン|作曲家|作詞家|編曲家|音楽プロデューサー|映画監督|演出家|脚本家|音楽グループ|バンド|ユニット|アイドルグループ|レコード会社|音楽番組|紅白歌合戦|ランキング|ヒットチャート|の音楽$|ディスコグラフィ")

    data class WorkInfo(val name: String, val types: Set<String>, val song: Boolean)

    /** 作品の記事（種類の候補）か曲の記事なら情報。人物・グループ・音楽番組などの記事は null。 */
    internal fun workInfo(title: String, cats: List<String>): WorkInfo? {
        if (cats.any { personCat.containsMatchIn(it) }) return null
        val song = cats.any { Regex("の楽曲$|のシングル$|の曲$|楽曲$|年のシングル$").containsMatchIn(it) }
        val paren = Regex("[（(]([^()（）]+)[)）]\\s*$").find(title)?.groupValues?.get(1).orEmpty()
        val types = LinkedHashSet<String>()
        for (c in cats + paren) {
            if (Regex("アニメ").containsMatchIn(c)) types += "anime"
            else if (Regex("テレビドラマ|連続ドラマ|ドラマ作品|連続テレビ小説|大河ドラマ|日曜劇場|月9|ドラマ$").containsMatchIn(c)) types += "drama"
            else if (Regex("映画作品|\\d+年の映画|映画$|の映画").containsMatchIn(c) && !c.endsWith("映画音楽")) types += "film"
        }
        if (!song && types.isEmpty()) return null
        return WorkInfo(title.replace(Regex("\\s*[（(][^()（）]+[)）]\\s*$"), ""), types, song)
    }

    private val insertWord = Regex("挿入歌|劇中歌|イメージソング|イメージ・ソング|CMソング|CM曲|挿入曲|(?i:insert song|image song)")

    internal fun cleanWiki(raw: String) = raw.replace(Regex("(?s)<ref[^>/]*/>|<ref[^>]*>.*?</ref>|<!--.*?-->"), "")
        .replace(Regex("\\[\\[(?:[^\\]|]*\\|)?([^\\]]*)\\]\\]"), "$1").replace("'''", "").replace("''", "")
        .replace(Regex("<br\\s*/?>"), "\n")

    /**
     * 作品の記事の本文で、その曲（曲名とアーティストが同じ行・前後の行にある所）が「主題歌・オープニング・エンディング」として書かれているか。
     * 書かれていなければ（挿入歌などを含む）null。書かれていれば作品の種類（その行の言葉 → 見出し「テレビドラマ」「テレビアニメ」「映画」などの順で探す）、
     * 種類が分からなければ空文字。
     */
    /**
     * 曲名が同じか（冗長に比べる）：全角半角・大文字小文字・記号・ひらがな／カタカナの違い、
     * 「(TV size)」「- Remaster」などの付け足し、括弧の有無を無視する。短い曲名（2 文字以下）は完全に同じときだけ。
     */
    internal fun sameTitle(a: String, b: String): Boolean {
        val na = CoverMatch.norm(a); val nb = CoverMatch.norm(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (minOf(na.length, nb.length) <= 2) return false
        return CoverMatch.variants(a).any { it.length >= 3 && it in CoverMatch.variants(b) }
    }

    /** アーティストの名前が文中にあるか（「The」の有無・記号・かな・「〜 feat. 〜」の主な名前などの違いを無視）。 */
    internal fun artistIn(text: String, artist: String): Boolean {
        val t = CoverMatch.norm(text)
        val vs = (CoverMatch.artistVariants(artist) + CoverMatch.artistVariants(primaryArtist(artist))).map { CoverMatch.norm(it) }.filter { it.length >= 2 }
        return vs.any { t.contains(it) }
    }

    private val quoted = Regex("[「『\"“]([^」』\"”]{1,100})[」』\"”]")

    internal fun songContext(raw: String, title: String, artist: String): String? {
        val lines = cleanWiki(raw).split('\n')
        val tn = CoverMatch.norm(title)
        if (tn.isEmpty()) return null
        val heads = sortedMapOf<Int, String>()
        for ((i, line) in lines.withIndex()) {
            val h = Regex("^(=+)\\s*(.*?)\\s*=+$").find(line.trim())
            if (h != null) { val lv = h.groupValues[1].length; heads.keys.filter { it >= lv }.toList().forEach { heads.remove(it) }; heads[lv] = h.groupValues[2]; continue }
            // 曲名は「」『』などで囲まれた名前として、まるごと同じものだけ（別の曲名の一部に含まれるだけのものは除く）
            val q = quoted.findAll(line).firstOrNull { sameTitle(it.groupValues[1], title) } ?: continue
            val prev = lines.subList(maxOf(0, i - 2), i).filter { !it.trim().startsWith("=") }.joinToString(" ")
            val next = lines.subList(minOf(lines.size, i + 1), minOf(lines.size, i + 4)).takeWhile { !it.trim().startsWith("=") }.joinToString(" ")
            // アーティストも同じ曲の記述（同じ行・すぐ前後の行）にあること：曲名とアーティストの組で確かめる
            if (artist.isNotBlank() && !artistIn("$prev $line $next", artist)) continue
            val idx = q.range.first
            val near = (prev + " " + line.substring(0, idx)).takeLast(120)
            val tm = themeWord.findAll(near).lastOrNull() ?: continue
            // 主題歌の言葉より後（曲名に近い所）に挿入歌などの言葉があれば挿入歌
            if (insertWord.findAll(near).any { it.range.first > tm.range.first }) continue
            if (cmWord.containsMatchIn(tm.value)) return "cm"
            return kind(near, last = true) ?: heads.values.reversed().firstNotNullOfOrNull { kind(it, last = true) } ?: ""
        }
        return null
    }

    // ------------------------------------------------ タグから

    private val wordRe = HashMap<String, Regex>()
    private fun has(text: String, k: String): Boolean =
        if (k.all { it.code < 0x2E80 }) synchronized(wordRe) { wordRe.getOrPut(k) { Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(k) + "(?![\\p{L}\\p{N}])") } }.containsMatchIn(text)
        else text.contains(k)

    private fun titleNotes(title: String): String =
        (Regex("[（(\\[【〔「『<〈]([^）)\\]】〕」』>〉]*)").findAll(title).map { it.groupValues[1] } + Regex("\\s[-–—~〜]\\s(.*)$").findAll(title).map { it.groupValues[1] }).joinToString(" ")

    /** サウンドトラック（劇伴）のアルバムか。 */
    private fun soundtrackAlbum(album: String, genre: String): Boolean =
        listOf("サウンドトラック", "サントラ", "soundtrack", "ost", "o.s.t", "original score", "score", "bgm", "劇伴", "music collection", "ミュージックコレクション", "音楽集").any { has(album, it) } ||
            genre.contains("soundtrack") || genre.contains("score") || genre.contains("サウンドトラック")

    /** 主題歌・挿入歌であることを示す言葉（曲名・アルバム名）。 */
    private val themeMarks = listOf("主題歌", "オープニング", "エンディング", "opテーマ", "edテーマ", "op", "ed", "opening", "ending", "theme song", "テーマソング", "tvサイズ", "tv size", "tv ver", "tv edit")

    /** 歌の入らない版（カラオケ・インスト）。 */
    private fun instrumental(title: String) =
        listOf("instrumental", "inst.", "inst", "off vocal", "off-vocal", "karaoke", "カラオケ", "backing track", "without vocal", "オリジナル・カラオケ").any { has(title, it) }

    /** 作品の種類を示す言葉（曲名・アルバム名・ジャンル）。 */
    private fun typeHit(type: String, text: String, genre: String): Boolean = when (type) {
        "anime" -> genre.contains("anime") || genre.contains("アニメ") || genre.contains("アニソン") ||
            listOf("アニメ", "anime", "アニソン", "tvアニメ", "tv anime", "劇場アニメ").any { has(text, it) }
        "drama" -> genre.contains("drama") || genre.contains("ドラマ") ||
            listOf("ドラマ", "drama", "日曜劇場", "連続テレビ小説", "朝ドラ", "月9", "大河ドラマ", "tvドラマ").any { has(text.replace(Regex("ドラマ(チック|ティック)|dramatic"), ""), it) }
        else -> genre.contains("film") || genre.contains("movie") ||
            listOf("映画", "劇場版", "movie", "the movie", "motion picture", "film").any { has(text, it) }
    }

    /**
     * タグから主題歌を選ぶ（劇伴＝サウンドトラックの BGM は入れない）：
     *  - 作品の種類の言葉がある曲のうち
     *    ・サウンドトラックのアルバムでは：曲名に「主題歌・OP・ED・テーマ・TV サイズ」などがある曲か、
     *      アルバムの主な作曲者とは別のアーティストの 2 分以上の曲（劇伴の中の歌）だけ
     *    ・そうでないアルバム（シングル・主題歌集など）では：その曲（ただし歌の入らない版は除く）
     *  - アニメは他の 2 つと重ならないように：アニメの言葉があればドラマ・映画には入れない
     */
    private fun tagMatches(type: String, all: List<Track>): List<Track> {
        val byAlbum = all.groupBy { (it.album ?: "") + "\u0001" + (it.albumArtist ?: "") }
        val out = ArrayList<Track>()
        for ((_, ts) in byAlbum) {
            val album = (ts.first().album ?: "").lowercase()
            val genres = ts.mapNotNull { it.genre?.lowercase() }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: ""
            val ost = soundtrackAlbum(album, genres)
            val counts = ts.mapNotNull { it.artist }.groupingBy { it }.eachCount()
            val mainArtist = counts.maxByOrNull { it.value }?.key
            // 劇伴（主な作曲者が半分以上）のアルバムか、いろいろな人の曲を集めたサントラか
            val scoreAlbum = ost && (counts[mainArtist] ?: 0) >= 3 && (counts[mainArtist] ?: 0) * 2 >= ts.size
            for (t in ts) {
                val title = (t.title ?: "").lowercase()
                val genre = (t.genre ?: "").lowercase()
                // 曲名そのものの言葉（「ドラマチック」「夏の日のドラマ」など）は使わず、括弧の中・「 - 」の後ろとアルバム名だけ
                val text = titleNotes(title) + " " + album
                // 括弧の中・アルバム名に作品の種類の言葉があれば、それだけで決める（ジャンルより優先）
                val said = listOf("anime", "drama", "film").filter { typeHit(it, text, "") }
                if (said.isNotEmpty()) {
                    if (type !in said) continue
                    if (type != "anime" && "anime" in said) continue // 「劇場版アニメ」などはアニメへ
                } else {
                    // ジャンル（「Anime」など）だけ：曲名に主題歌の印があるか、シングルの表題曲（曲名＝アルバム名）のときだけ
                    if (!typeHit(type, "", genre)) continue
                    if (type != "anime" && typeHit("anime", "", genre)) continue
                    if (!themeMarks.any { has(title, it) } && CoverMatch.norm(title) != CoverMatch.norm(album)) continue
                }
                // 挿入歌・イメージソング・CM ソングなど（主題歌でないもの）は入れない
                if (Regex("挿入歌|劇中歌|イメージソング|イメージ・ソング|cmソング|insert song|image song").containsMatchIn(text) &&
                    !Regex("主題歌|オープニング|エンディング|\\bop\\b|\\bed\\b|theme song").containsMatchIn(titleNotes(title))) continue
                if (instrumental(title)) continue
                val marked = themeMarks.any { has(title, it) }
                val a = t.artist ?: ""
                // 劇伴の中の「歌」：主な作曲者と別のアーティストで、オーケストラ・作曲者の名義ではなく、そのアルバムに 2 曲以下、2 分以上
                val singer = a.isNotEmpty() && a != mainArtist && (counts[a] ?: 0) <= 2 && (t.durationMs == 0L || t.durationMs >= 120_000) &&
                    !Regex("(?i)(orchestra|symphony|philharmonic|ensemble|choir|quartet|strings|交響楽団|管弦楽|オーケストラ|フィルハーモニー|合唱|楽団)").containsMatchIn(a) &&
                    (mainArtist == null || !a.contains(mainArtist) && !mainArtist.contains(a))
                val ok = when {
                    marked -> true
                    scoreAlbum -> singer          // 劇伴：歌だけ
                    ost -> false                  // いろいろな人の曲を集めたサントラ：主題歌の印がある曲だけ
                    else -> true                  // シングル・主題歌集など
                }
                if (ok) out += t
            }
        }
        return out
    }

    /**
     * 曲ごとの主題歌の種類（種類 → 作品名）。1 曲が別の種類の一覧にも入らないよう、確かな情報を優先する：
     *  1. Wikidata の「主題歌」、Wikipedia の曲の記事（「ドラマ『HERO』主題歌」など）
     *  2. 1 が無い曲だけ：Wikipedia の作品の記事の全文検索
     *  3. 1・2 が無い曲だけ：タグ
     */
    fun classify(ctx: Context, all: List<Track>): Map<Track, Map<String, String>> {
        val strong = HashMap<Track, LinkedHashMap<String, String>>()
        val index = HashMap<String, MutableList<Track>>()
        all.forEach { t -> CoverMatch.variants(t.displayTitle).forEach { v -> index.getOrPut(v) { ArrayList() } += t } }
        val rules = NameRules.load(ctx)
        for (e in entries(ctx)) {
            val hits = CoverMatch.variants(e.song).flatMap { index[it].orEmpty() }.distinct()
            for (t in hits) {
                if (instrumental((t.title ?: "").lowercase())) continue
                val names = listOfNotNull(t.artist, t.albumArtist).flatMap { CoverMatch.artistNames(it, rules) }
                val ok = if (e.performer.isNotBlank()) CoverMatch.artistOk(e.performer, names) else {
                    val flat = CoverMatch.norm(e.song); val cjk = flat.any { it.code >= 0x2E80 }
                    ((cjk && flat.length >= 4) || (!cjk && flat.length >= 10)) && CoverMatch.norm(t.displayTitle) == flat
                }
                if (ok) strong.getOrPut(t) { LinkedHashMap() }.let { m -> if (m[e.type].isNullOrEmpty()) m[e.type] = e.work }
            }
        }
        val out = LinkedHashMap<Track, Map<String, String>>()
        for (t in all) {
            if (instrumental((t.title ?: "").lowercase())) continue
            val m = strong[t] ?: LinkedHashMap()
            val keys = CoverMatch.variants(t.displayTitle)
            val names = listOfNotNull(t.artist, t.albumArtist).map { NameRules.apply(rules, it) }
                .flatMap { listOf(it) + it.split(artistSplit) }.map { it.trim() }.distinct()
            names.forEach { n -> hitsFor(ctx, n).filter { it.key in keys }.forEach { h -> if (m[h.type].isNullOrEmpty()) m[h.type] = h.work } }
            if (m.isEmpty()) trackHit(ctx, t)?.let { (ty, w) -> m[ty] = w }
            if (m.isNotEmpty()) out[t] = m
        }
        val fromWiki = out.keys.toSet()
        // タグ：曲名の括弧の中・アルバム名に「CM」「コマーシャル」などがある曲は CM ソング（ほかの種類と重なってもよい）
        for (t in all) {
            if (instrumental((t.title ?: "").lowercase())) continue
            val text = titleNotes(t.title ?: "") + " " + (t.album ?: "")
            if (Regex("CMソング|ＣＭソング|CM曲|CMイメージ|コマーシャルソング|(?<![A-Za-z])C\\.?M(?![A-Za-z])|ＣＭ|(?i:commercial)").containsMatchIn(text)) {
                val m = out.getOrPut(t) { LinkedHashMap() } as LinkedHashMap
                if (m["cm"] == null) m["cm"] = ""
            }
        }
        for (ty in listOf("anime", "drama", "film")) tagMatches(ty, all).forEach { t ->
            if (t in fromWiki) return@forEach
            val m = out.getOrPut(t) { LinkedHashMap() } as LinkedHashMap
            if (m.isEmpty()) m[ty] = "" // タグでは 1 つの種類だけ（アニメが優先）
        }
        lastWiki = fromWiki
        return out
    }

    @Volatile private var lastWiki: Set<Track> = emptySet()

    /** その種類の主題歌（曲 → 作品名。タグで見つけた曲は作品名なし）と、そのうち Wikipedia・Wikidata で分かった曲の数。 */
    fun find(ctx: Context, type: String, all: List<Track>): Pair<Map<Track, String>, Int> {
        val c = classify(ctx, all)
        val out = LinkedHashMap<Track, String>()
        var wiki = 0
        for ((t, m) in c) m[type]?.let { out[t] = it; if (t in lastWiki) wiki++ }
        return out to wiki
    }
}
