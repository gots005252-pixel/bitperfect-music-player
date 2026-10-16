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

    private const val UA = "TokanPlayer/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )"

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

    // ------------------------------------------------ Wikipedia の分類（カテゴリ）から

    private fun wikiFile(ctx: Context) = File(ctx.filesDir, "theme_songs_wiki.json")
    @Volatile private var building: Thread? = null

    /** ライブラリを読んだ後、裏で Wikipedia の主題歌の一覧を用意しておく（開いたときに待たせないように）。 */
    fun prefetch(ctx: Context) {
        if (building?.isAlive == true) return
        val app = ctx.applicationContext
        building = Thread { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); runCatching { wikiEntries(app) }; runCatching { entries(app) } }
            .apply { isDaemon = true; start() }
    }

    private var lastCall = 0L
    private fun api(lang: String, params: String): org.json.JSONObject? {
        synchronized(this) { val w = lastCall + 120 - System.currentTimeMillis(); if (w > 0) Thread.sleep(w); lastCall = System.currentTimeMillis() }
        val url = "https://$lang.wikipedia.org/w/api.php?format=json&formatversion=2&$params"
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 20000; setRequestProperty("User-Agent", UA) }
        return try { if (c.responseCode == 200) org.json.JSONObject(c.inputStream.bufferedReader().readText()) else null } finally { c.disconnect() }
    }

    /** カテゴリ名から作品の種類（ja・en）。 */
    private fun catType(name: String): String? {
        val n = name.lowercase()
        return when {
            n.contains("アニメ") || n.contains("anime") || n.contains("animated") -> "anime"
            n.contains("映画") || n.contains("film") || n.contains("movie") -> "film"
            n.contains("ドラマ") || n.contains("drama") || n.contains("連続テレビ小説") || n.contains("television") || n.contains("テレビ番組") -> "drama"
            else -> null
        }
    }

    /** 名前に「主題歌」などを含むカテゴリを探す（カテゴリの名前は Wikipedia が決めるので、決め打ちせずに探す）。 */
    private fun categories(lang: String, queries: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (q in queries) {
            var off = 0
            while (off < 1000) {
                val j = api(lang, "action=query&list=search&srnamespace=14&srlimit=500&sroffset=$off&srsearch=" + URLEncoder.encode(q, "UTF-8")) ?: break
                val arr = j.optJSONObject("query")?.optJSONArray("search") ?: break
                for (i in 0 until arr.length()) {
                    val t = arr.getJSONObject(i).optString("title")
                    // 曲のカテゴリだけ（「日本のテレビドラマ」のような作品そのもののカテゴリは除く）
                    if (!Regex("(?i)(主題歌|テーマ曲|テーマソング|アニメソング|挿入歌|song|theme)").containsMatchIn(t)) continue
                    catType(t)?.let { out.putIfAbsent(t, it) }
                }
                off = j.optJSONObject("continue")?.optInt("sroffset") ?: break
            }
        }
        return out
    }

    /** カテゴリの記事（曲）。下位のカテゴリも 1 段だけたどる。 */
    private fun members(lang: String, cat: String, depth: Int, seen: MutableSet<String>, max: Int): List<String> {
        if (!seen.add(cat)) return emptyList()
        val pages = ArrayList<String>(); val subs = ArrayList<String>()
        var cont: String? = null
        do {
            val j = api(lang, "action=query&list=categorymembers&cmlimit=500&cmtype=page|subcat&cmtitle=" + URLEncoder.encode(cat, "UTF-8") + (cont?.let { "&cmcontinue=" + URLEncoder.encode(it, "UTF-8") } ?: "")) ?: break
            val arr = j.optJSONObject("query")?.optJSONArray("categorymembers") ?: break
            for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); if (o.optInt("ns") == 14) subs += o.optString("title") else if (o.optInt("ns") == 0) pages += o.optString("title") }
            cont = j.optJSONObject("continue")?.optString("cmcontinue")?.takeIf { it.isNotEmpty() }
        } while (cont != null && pages.size < max)
        if (depth > 0) for (sc in subs.take(40)) { if (pages.size >= max) break; pages += members(lang, sc, depth - 1, seen, max - pages.size) }
        return pages
    }

    /** 記事名「曲名 (アーティストの曲)」→ (曲名, アーティスト)。 */
    internal fun parseTitle(t: String): Pair<String, String> {
        val m = Regex("^(.*?)\\s*[（(]([^()（）]+)[)）]\\s*$").find(t) ?: return t to ""
        val song = m.groupValues[1].trim(); val d = m.groupValues[2].trim()
        val artist = d.replace(Regex("(の(楽曲|曲|シングル|歌|アルバム|作品))$"), "")
            .replace(Regex("(?i)\\s*(song|single)$"), "").trim()
        // 「(曲)」「(シングル)」「(1999年の曲)」のように歌い手の名前が無いもの
        val noArtist = artist.isEmpty() || Regex("^(曲|楽曲|シングル|歌|song|single|\\d{4}年?.*)$", RegexOption.IGNORE_CASE).matches(artist)
        return song to if (noArtist) "" else artist
    }

    /** Wikipedia（日本語・英語）の主題歌のカテゴリの曲。端末内に置き、30 日ごとに取り直す。 */
    fun wikiEntries(ctx: Context): List<Entry> {
        val f = wikiFile(ctx)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 30L * 24 * 3600 * 1000
        if (fresh) return load(f)
        val out = LinkedHashSet<Entry>()
        runCatching {
            for ((lang, qs) in listOf("ja" to listOf("主題歌", "テーマソング", "アニメソング"), "en" to listOf("theme songs", "songs written for films", "anime songs"))) {
                val seen = HashSet<String>()
                for ((cat, type) in categories(lang, qs).entries.take(400)) {
                    val label = cat.substringAfter(':')
                    for (p in members(lang, cat, 1, seen, 3000)) {
                        val (song, artist) = parseTitle(p)
                        if (song.isNotBlank()) out += Entry(type, song, artist, label)
                    }
                    if (out.size > 60000) break
                }
            }
        }
        if (out.isNotEmpty()) save(f, out.toList()) else if (f.exists()) return load(f)
        return out.toList()
    }

    private fun save(f: File, list: List<Entry>) {
        val arr = JSONArray(); list.forEach { e -> arr.put(JSONArray().put(e.type).put(e.song).put(e.performer).put(e.work)) }
        runCatching { f.writeText(arr.toString()) }
    }

    private fun load(f: File): List<Entry> = runCatching {
        val arr = JSONArray(f.readText())
        (0 until arr.length()).map { i -> arr.getJSONArray(i).let { Entry(it.getString(0), it.getString(1), it.getString(2), it.getString(3)) } }
    }.getOrDefault(emptyList())

    // ------------------------------------------------ タグから

    private val wordRe = HashMap<String, Regex>()
    private fun has(text: String, k: String): Boolean =
        if (k.all { it.code < 0x2E80 }) synchronized(wordRe) { wordRe.getOrPut(k) { Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(k) + "(?![\\p{L}\\p{N}])") } }.containsMatchIn(text)
        else text.contains(k)

    /** サウンドトラック（劇伴）のアルバムか。 */
    private fun soundtrackAlbum(album: String, genre: String): Boolean =
        listOf("サウンドトラック", "サントラ", "soundtrack", "ost", "o.s.t", "original score", "score", "bgm", "劇伴", "music collection", "ミュージックコレクション", "音楽集").any { has(album, it) } ||
            genre.contains("soundtrack") || genre.contains("score") || genre.contains("サウンドトラック")

    /** 主題歌・挿入歌であることを示す言葉（曲名・アルバム名）。 */
    private val themeMarks = listOf("主題歌", "オープニング", "エンディング", "opテーマ", "edテーマ", "op", "ed", "opening", "ending", "theme song", "テーマソング", "挿入歌", "tvサイズ", "tv size", "tv ver", "tv edit")

    /** 歌の入らない版（カラオケ・インスト）。 */
    private fun instrumental(title: String) =
        listOf("instrumental", "inst.", "inst", "off vocal", "off-vocal", "karaoke", "カラオケ", "backing track", "without vocal", "オリジナル・カラオケ").any { has(title, it) }

    /** 作品の種類を示す言葉（曲名・アルバム名・ジャンル）。 */
    private fun typeHit(type: String, text: String, genre: String): Boolean = when (type) {
        "anime" -> genre.contains("anime") || genre.contains("アニメ") || genre.contains("アニソン") ||
            listOf("アニメ", "anime", "アニソン", "tvアニメ", "tv anime", "劇場アニメ").any { has(text, it) }
        "drama" -> genre.contains("drama") || genre.contains("ドラマ") ||
            listOf("ドラマ", "drama", "日曜劇場", "連続テレビ小説", "朝ドラ", "月9", "大河ドラマ", "tvドラマ").any { has(text, it) }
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
                val text = "$title $album"
                if (!typeHit(type, text, genre)) continue
                if (type != "anime" && typeHit("anime", text, genre)) continue // アニメ映画・アニメのドラマ CD などはアニメへ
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

    /** その種類の主題歌（曲 → 作品名。タグで見つけた曲は作品名なし）。 */
    fun find(ctx: Context, type: String, all: List<Track>): Pair<Map<Track, String>, Int> {
        val out = LinkedHashMap<Track, String>()
        // 曲名の「形」→ 曲（Wikidata の曲名を速く引くため）
        val index = HashMap<String, MutableList<Track>>()
        all.forEach { t -> CoverMatch.variants(t.displayTitle).forEach { v -> index.getOrPut(v) { ArrayList() } += t } }
        val rules = NameRules.load(ctx)
        val list = entries(ctx) + wikiEntries(ctx)
        for (e in list) {
            if (e.type != type) continue
            val hits = CoverMatch.variants(e.song).flatMap { index[it].orEmpty() }.distinct()
            for (t in hits) {
                if (instrumental((t.title ?: "").lowercase())) continue
                val names = listOfNotNull(t.artist, t.albumArtist).flatMap { CoverMatch.artistNames(it, rules) }
                if (e.performer.isNotBlank()) {
                    // アーティストも一致するものだけ
                    if (CoverMatch.artistOk(e.performer, names)) out.putIfAbsent(t, e.work)
                } else {
                    // 歌い手の分からない記事：ありふれた短い曲名（「Hero」「Story」など）は別の曲のことが多いので、長めの曲名で完全に同じときだけ
                    val flat = CoverMatch.norm(e.song)
                    val cjk = flat.any { it.code >= 0x2E80 }
                    if ((cjk && flat.length >= 4) || (!cjk && flat.length >= 10)) if (CoverMatch.norm(t.displayTitle) == flat) out.putIfAbsent(t, e.work)
                }
            }
        }
        val fromWiki = out.size
        tagMatches(type, all).filter { it !in out }.forEach { out[it] = "" }
        return out to fromWiki
    }
}
