package jp.tokan.bitperfect

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.net.URLEncoder
import java.text.Normalizer

/**
 * 好きなテーマ（「雨」「ドライブ」「80年代 洋楽」「失恋」「クリスマス」「ビートルズ」など）でプレイリストを作る。
 * 生成 AI は使わず、次の手がかりを合わせて点数をつけ、DJ のように並べる：
 *  1. テーマの言葉と、その言い換え（日本語・英語）が、曲名・アルバム名・ジャンルにあるか
 *  2. Wikipedia の「〜を題材とした楽曲」「Songs about 〜」に載っている曲（曲名とアーティストの組で照合）
 *  3. 年代（「80年代」「1990s」）・洋楽／邦楽・ジャンル（ロック・ジャズなど）・アーティスト名の指定
 */
object ThemeLists {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("themes", Context.MODE_PRIVATE)

    /** 作ったテーマの一覧が変わるたびに増える（画面の更新用）。 */
    var version by mutableIntStateOf(0)

    fun list(ctx: Context): List<String> = runCatching {
        val a = org.json.JSONArray(prefs(ctx).getString("list", "[]")); (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    fun add(ctx: Context, theme: String) {
        val t = theme.trim(); if (t.isEmpty()) return
        val l = (listOf(t) + list(ctx).filter { it != t }).take(30)
        prefs(ctx).edit().putString("list", org.json.JSONArray(l).toString()).apply(); version++
    }

    /** テーマの言葉を変える（一覧の同じ位置のまま）。 */
    fun rename(ctx: Context, old: String, new: String) {
        val n = new.trim(); if (n.isEmpty() || n == old) return
        val l = list(ctx).map { if (it == old) n else it }.distinct().let { if (n in it) it else listOf(n) + it }
        prefs(ctx).edit().putString("list", org.json.JSONArray(l).toString()).apply(); version++
    }

    fun remove(ctx: Context, theme: String) {
        prefs(ctx).edit().putString("list", org.json.JSONArray(list(ctx).filter { it != theme }).toString()).apply(); version++
    }

    // ------------------------------------------------ 言い換え（日本語 ⇔ 英語）

    private val synonyms: List<List<String>> = listOf(
        listOf("雨", "梅雨", "傘", "rain", "rainy", "raindrops", "umbrella", "storm"),
        listOf("雪", "snow", "snowfall", "白い冬", "winter"),
        listOf("夏", "summer", "サマー", "夏休み", "海", "beach", "sunshine", "花火"),
        listOf("冬", "winter", "ウィンター", "雪", "snow", "cold"),
        listOf("春", "spring", "スプリング", "桜", "さくら", "サクラ", "cherry", "blossom"),
        listOf("秋", "autumn", "fall", "紅葉", "枯葉", "leaves", "september", "october"),
        listOf("桜", "さくら", "サクラ", "cherry blossom", "sakura"),
        listOf("海", "sea", "ocean", "beach", "波", "wave", "surf", "島", "island"),
        listOf("夜", "night", "ナイト", "midnight", "真夜中", "月", "moon", "星", "star", "stars"),
        listOf("朝", "morning", "モーニング", "sunrise", "夜明け", "dawn"),
        listOf("星", "star", "stars", "スター", "流れ星", "galaxy", "銀河"),
        listOf("空", "sky", "スカイ", "青空", "blue sky", "雲", "cloud"),
        listOf("太陽", "sun", "サン", "sunshine", "サンシャイン"),
        listOf("風", "wind", "ウィンド", "breeze"),
        listOf("恋", "恋愛", "ラブ", "love", "ラヴ", "愛", "kiss", "キス", "heart", "ハート", "darling", "baby"),
        listOf("失恋", "別れ", "さよなら", "サヨナラ", "goodbye", "good-bye", "farewell", "涙", "tears", "broken", "lonely", "alone", "ひとり", "未練"),
        listOf("涙", "tears", "crying", "cry", "泣"),
        listOf("友情", "友達", "友", "friend", "friends", "friendship", "仲間"),
        listOf("青春", "youth", "young", "学校", "school", "放課後"),
        listOf("卒業", "graduation", "旅立", "farewell", "桜"),
        listOf("旅", "旅行", "travel", "journey", "trip", "voyage", "汽車", "train"),
        listOf("ドライブ", "drive", "driving", "highway", "road", "ハイウェイ", "車", "car", "route"),
        listOf("東京", "tokyo", "トーキョー", "都会", "city", "シティ", "銀座", "渋谷", "新宿"),
        listOf("都会", "city", "シティ", "town", "street", "街"),
        listOf("故郷", "ふるさと", "home", "hometown", "country", "田舎", "帰"),
        listOf("家族", "family", "ファミリー", "母", "mother", "mama", "父", "father", "papa", "子供", "child"),
        listOf("母", "mother", "mama", "mom", "お母さん", "おふくろ"),
        listOf("父", "father", "papa", "dad", "お父さん", "おやじ"),
        listOf("クリスマス", "christmas", "xmas", "サンタ", "santa", "聖夜", "holy night", "jingle", "silent night"),
        listOf("誕生日", "birthday", "バースデー", "バースデイ"),
        listOf("結婚", "wedding", "ウェディング", "marry", "bride", "花嫁"),
        listOf("元気", "応援", "がんばれ", "頑張", "cheer", "fight", "ファイト", "勇気", "courage", "run", "走"),
        listOf("癒し", "癒", "relax", "リラックス", "chill", "calm", "やすらぎ", "heal"),
        listOf("眠り", "睡眠", "sleep", "lullaby", "子守", "dream", "夢", "おやすみ", "good night"),
        listOf("夢", "dream", "dreams", "ドリーム", "dreamer"),
        listOf("希望", "hope", "ホープ", "未来", "future", "明日", "tomorrow"),
        listOf("自由", "freedom", "free", "フリーダム"),
        listOf("平和", "peace", "ピース", "imagine"),
        listOf("花", "flower", "flowers", "フラワー", "rose", "薔薇", "バラ", "ひまわり", "向日葵", "sunflower"),
        listOf("猫", "cat", "キャット", "ねこ", "ネコ"),
        listOf("犬", "dog", "ドッグ", "いぬ"),
        listOf("電車", "train", "トレイン", "列車", "汽車", "駅", "station", "railroad"),
        listOf("飛行機", "airplane", "plane", "jet", "flight", "fly", "空港", "airport"),
        listOf("手紙", "letter", "レター", "mail"),
        listOf("電話", "phone", "telephone", "call"),
        listOf("思い出", "memories", "memory", "メモリー", "remember", "yesterday", "昔", "あの頃", "過去"),
        listOf("ダンス", "dance", "dancing", "ディスコ", "disco", "踊"),
        listOf("パーティー", "party", "パーティ", "celebration", "celebrate"),
        listOf("天使", "angel", "エンジェル"),
        listOf("神", "god", "heaven", "天国", "祈", "pray", "prayer", "gospel"),
        listOf("お酒", "酒", "wine", "ワイン", "whiskey", "beer", "bar", "バー"),
        listOf("ハワイ", "hawaii", "aloha", "アロハ", "hula", "フラ"),
    )

    private val genres: List<Pair<List<String>, List<String>>> = listOf(
        listOf("ロック", "rock") to listOf("rock"),
        listOf("ジャズ", "jazz") to listOf("jazz"),
        listOf("クラシック", "classical", "classic") to listOf("classical", "classic", "クラシック"),
        listOf("ポップス", "ポップ", "pop") to listOf("pop"),
        listOf("フォーク", "folk") to listOf("folk", "フォーク"),
        listOf("演歌", "enka") to listOf("enka", "演歌"),
        listOf("アニソン", "アニメ", "anime") to listOf("anime", "アニメ", "アニソン"),
        listOf("ボサノバ", "bossa") to listOf("bossa"),
        listOf("ソウル", "soul", "r&b", "rnb") to listOf("soul", "r&b", "rnb"),
        listOf("ヒップホップ", "hip hop", "hiphop", "ラップ", "rap") to listOf("hip hop", "hip-hop", "rap"),
        listOf("カントリー", "country") to listOf("country"),
        listOf("ブルース", "blues") to listOf("blues"),
        listOf("レゲエ", "reggae") to listOf("reggae"),
        listOf("メタル", "metal") to listOf("metal"),
        listOf("テクノ", "techno", "edm", "エレクトロ", "electronic") to listOf("techno", "edm", "electronic", "electro", "house"),
        listOf("シティポップ", "city pop") to listOf("city pop"),
        listOf("サントラ", "サウンドトラック", "soundtrack") to listOf("soundtrack", "サウンドトラック"),
        listOf("ピアノ", "piano") to listOf("piano"),
        listOf("アイドル", "idol") to listOf("idol", "アイドル"),
    )

    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase().trim()

    /** テーマの言葉に分ける（空白・読点・「の」「な」などで）。 */
    private fun terms(theme: String): List<String> =
        norm(theme).split(Regex("[\\s、，,・/／]+|(?<=\\p{IsHan}|\\p{IsKatakana})の(?=\\p{IsHan}|\\p{IsKatakana})")).map { it.trim() }.filter { it.isNotEmpty() }

    // ------------------------------------------------ Wikipedia の「〜を題材とした楽曲」「Songs about 〜」

    private fun wikiSongs(ja: List<String>, en: List<String>): List<Triple<String, String, String>> { // (曲名, 歌手, カテゴリ名)
        val out = ArrayList<Triple<String, String, String>>()
        fun members(lang: String, cat: String) = runCatching {
            val j = ThemeSongs.api(lang, "action=query&list=categorymembers&cmlimit=500&cmtype=page&cmnamespace=0&cmtitle=" + URLEncoder.encode(cat, "UTF-8"))
            val arr = j?.optJSONObject("query")?.optJSONArray("categorymembers") ?: return@runCatching emptyList<String>()
            (0 until arr.length()).map { arr.getJSONObject(it).optString("title") }
        }.getOrDefault(emptyList()).also { PlaylistLog.line("Wikipedia $lang “$cat”: ${it.size} pages") }
        // カテゴリの名前を探す（決め打ちせず、検索で「〜を題材とした楽曲」「Songs about 〜」を）
        fun cats(lang: String, q: String, must: Regex): List<String> = runCatching {
            val j = ThemeSongs.api(lang, "action=query&list=search&srnamespace=14&srlimit=10&srsearch=" + URLEncoder.encode(q, "UTF-8"))
            val arr = j?.optJSONObject("query")?.optJSONArray("search") ?: return@runCatching emptyList<String>()
            (0 until arr.length()).map { arr.getJSONObject(it).optString("title") }.filter { must.containsMatchIn(it) }
        }.getOrDefault(emptyList())
        for (w in ja.take(4)) for (c in cats("ja", "$w 題材 楽曲", Regex("(題材|テーマ).*(楽曲|歌|曲)|(楽曲|歌)"))
            .filter { it.contains(w) }.take(3)) members("ja", c).forEach { p -> ThemeSongs.parseTitle(p).let { (s, a) -> out += Triple(s, a, c.substringAfter(':')) } }
        for (w in en.take(4)) for (c in cats("en", "songs about $w", Regex("(?i)^Category:Songs about")).filter { it.contains(w, true) }.take(3))
            members("en", c).forEach { p -> ThemeSongs.parseTitle(p).let { (s, a) -> out += Triple(s, a, c.substringAfter(':')) } }
        return out
    }

    /** 洋楽／邦楽の指定があるテーマか（アーティストの国が分かるたびに作り直す）。 */
    fun usesRegion(theme: String) = parse(theme).let { it.west || it.jp }

    /** CM ソングのテーマか（「CM」「CMソング」「コマーシャル」など）。 */
    fun isCm(theme: String) = terms(theme).any { cmTerm.matches(it) }
    private val cmTerm = Regex("^(cm|ｃｍ|cmソング|cm曲|コマーシャル|コマーシャルソング|commercial|commercials|cf|cmソングス)$")

    // ------------------------------------------------ 作る

    // ------------------------------------------------ テーマの読み取り

    /** 洋楽・邦楽の言い方（英語の言葉は単語全体が一致したときだけ）。 */
    private val westWords = setOf("洋楽", "western", "海外", "english", "american", "british", "uk", "us", "usa", "英語", "アメリカ", "イギリス", "英国", "米国", "欧米", "international", "foreign")
    private val jpWords = setOf("邦楽", "japanese", "日本", "j-pop", "jpop", "jポップ", "和製", "日本語", "japan")
    /** 意味を持たない言葉（「曲」「ヒット」「名曲」など）。 */
    private val noise = setOf("曲", "歌", "ソング", "songs", "song", "playlist", "プレイリスト", "music", "ミュージック", "hits", "hit", "ヒット", "ヒット曲", "名曲", "best", "ベスト", "定番",
        "集", "the", "and", "of", "&", "with", "s", "'s", "’s", "years", "era", "時代", "頃", "ごろ", "あたり")

    /** テーマから読み取った条件。 */
    private class Query(
        val years: List<IntRange>,       // 年代（複数可・どれかに入れば可）
        val west: Boolean, val jp: Boolean,
        val genres: List<String>,        // ジャンルの指定（タグのジャンルで照合）
        val topics: List<String>,        // 残りの言葉（題材・雰囲気・アーティスト名など）
        val dropped: List<String>,       // 意味を持たないとして外した言葉
        val countries: Set<String>? = null, // 国の指定（English → 英語圏、American → アメリカ、British → イギリス）。null＝洋楽全体
    )

    private fun parse(theme: String): Query {
        val n = norm(theme).replace('’', '\'')
        val years = ArrayList<IntRange>()
        // 「1980〜1999」「1985-1995」
        Regex("((?:19|20)\\d\\d)\\s*[~〜～-]\\s*((?:19|20)\\d\\d)").findAll(n).forEach { m -> years += m.groupValues[1].toInt()..m.groupValues[2].toInt() }
        // 「80年代」「1990s」「00's」「2000年代」「80s」
        val decadeRe = Regex("(?<!\\d)((?:19|20)?)(\\d)0\\s*(?:年代|'?s)(?![a-z])")
        decadeRe.findAll(n).forEach { m ->
            val c = m.groupValues[1].ifEmpty { if (m.groupValues[2].toInt() >= 3) "19" else "20" }
            val from = (c + m.groupValues[2] + "0").toInt(); years += from..from + 9
        }
        // 「昭和」「平成」「令和」
        if (n.contains("昭和")) years += 1960..1988
        if (n.contains("平成")) years += 1989..2018
        if (n.contains("令和")) years += 2019..2099
        // 「1985年」「1985」だけの年
        Regex("(?<![\\d~〜～-])((?:19|20)\\d\\d)(?:年)?(?![\\d年代s~〜～-])").findAll(n).forEach { m -> val y = m.groupValues[1].toInt(); if (years.none { y in it }) years += y..y }
        var west = false; var jp = false
        val cs = LinkedHashSet<String>()
        val gs = ArrayList<String>(); val topics = ArrayList<String>(); val dropped = ArrayList<String>()
        for (t0 in terms(theme)) {
            var t = t0.replace('’', '\'')
            t = t.replace(Regex("((?:19|20)\\d\\d)\\s*[~〜～-]\\s*((?:19|20)\\d\\d)"), " ").replace(decadeRe, " ")
                .replace(Regex("昭和|平成|令和"), " ").replace(Regex("(?<!\\d)(?:19|20)\\d\\d年?"), " ")
            // 日本語の複合語（「80年代洋楽」）は言葉の一部でも、英語は単語全体で
            for (w in westWords) if (t.trim() == w || (w.any { it.code >= 0x2E80 } && t.contains(w))) {
                west = true
                when (w) {
                    "english", "英語" -> cs += ArtistRegion.ENGLISH
                    "american", "us", "usa", "アメリカ", "米国" -> cs += ArtistRegion.US
                    "british", "uk", "イギリス", "英国" -> cs += ArtistRegion.UK
                }
                t = t.replace(w, " ")
            }
            for (w in jpWords) if (t.trim() == w || (w.any { it.code >= 0x2E80 } && t.contains(w))) { jp = true; t = t.replace(w, " ") }
            for ((ks, g) in genres) for (k in ks) if (t.trim() == k || (k.length >= 2 && k.any { it.code >= 0x2E80 } && t.contains(k))) { gs += g; t = t.replace(k, " ") }
            for (w in t.split(Regex("\\s+")).map { it.trim('\'', '.', '-') }.filter { it.isNotEmpty() }) {
                if (w in noise || w.all { it.isDigit() }) dropped += w else topics += w
            }
        }
        return Query(years.distinct(), west && !jp, jp && !west, gs.distinct(), topics.distinct(), dropped, cs.takeIf { it.isNotEmpty() && west && !jp })
    }

    /** 言葉を段階的に広げる：1 段目＝その言葉、2 段目＝言い換え、3 段目＝言い換えから連想される言葉。 */
    private fun expand(topics: List<String>): Triple<List<String>, List<String>, List<String>> {
        fun groupsOf(t: String) = synonyms.filter { g -> g.any { it == t || (t.length >= 2 && (it.contains(t) || t.contains(it) && it.length >= 2)) } }
        val t1 = LinkedHashSet(topics)
        val t2 = LinkedHashSet<String>(); topics.forEach { t -> groupsOf(t).forEach { g -> g.forEach { if (it !in t1) t2 += it } } }
        val t3 = LinkedHashSet<String>(); t2.forEach { w -> synonyms.filter { g -> w in g }.forEach { g -> g.forEach { if (it !in t1 && it !in t2) t3 += it } } }
        return Triple(t1.toList(), t2.toList(), t3.toList())
    }

    // ------------------------------------------------ 作る

    fun build(ctx: Context, theme: String, all: List<Track>): SmartLists.Result {
        val log = PlaylistLog::line
        val rules = NameRules.load(ctx)
        val q = parse(theme)
        log("## Reading the theme “$theme”")
        log("terms: " + terms(theme).joinToString(" | "))
        log("years: " + (q.years.joinToString { if (it.first == it.last) "${it.first}" else "${it.first}–${it.last}" }.ifEmpty { "—" }) +
            " · region: " + (if (q.west) "Western (not Japan / Asia)" + (q.countries?.let { " · countries " + it.joinToString() } ?: "") else if (q.jp) "Japanese" else "any") +
            " · genres: " + q.genres.joinToString().ifEmpty { "—" })
        log("topic words: " + q.topics.joinToString().ifEmpty { "— (filters only)" } + if (q.dropped.isNotEmpty()) " · ignored: " + q.dropped.joinToString() else "")
        if (q.west || q.jp) {
            val by = all.groupBy { (SmartLists.regionOf(it)?.area ?: "?") + " by " + SmartLists.regionWhy(it) }.mapValues { it.value.size }
            log("region judged: " + by.entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value}" })
            log("artist countries from Wikidata: ${ArtistRegion.checked} checked this session, ${ArtistRegion.pending} still to check" + if (ArtistRegion.running) " (checking now; lists are remade as results arrive)" else "")
            if (ArtistRegion.failures > 0) log("artist country check: ${ArtistRegion.failures} failed requests, last error: ${ArtistRegion.lastError}")
            all.filter { SmartLists.regionWhy(it) == "Wikidata" }.groupBy { SmartLists.regionOf(it)?.area }.forEach { (a, ts) ->
                log("confirmed $a: " + ts.map { it.displayArtist + " " + SmartLists.regionOf(it)?.countries?.joinToString("/") }.distinct().take(40).joinToString())
            }
            all.filter { !SmartLists.western(it) && SmartLists.regionWhy(it).startsWith("song titles") }.map { it.displayArtist }.distinct().take(30)
                .takeIf { it.isNotEmpty() }?.let { log("Japanese from song titles (Latin-letter names): " + it.joinToString()) }
            all.filter { SmartLists.western(it) && SmartLists.regionWhy(it) != "Wikidata" }.map { it.displayArtist }.distinct().take(40)
                .takeIf { it.isNotEmpty() }?.let { log("Western without Wikidata confirmation: " + it.joinToString()) }
        }

        // 年が無い曲は、同じアルバムの他の曲の年で補う（それでも無ければ年代の指定に当てられない）
        val albumYear = HashMap<String, Int>()
        all.forEach { t -> if (t.year > 0) albumYear.merge((t.album ?: "") + "\u0000" + (t.albumArtist ?: t.artist ?: ""), t.year) { a, b -> minOf(a, b) } }
        fun yearOf(t: Track): Int = if (t.year > 0) t.year else albumYear[(t.album ?: "") + "\u0000" + (t.albumArtist ?: t.artist ?: "")] ?: 0
        // ジャンルが無い曲は、同じアーティストの他の曲のジャンルで補う（類推）
        val artistGenres = HashMap<String, MutableSet<String>>()
        all.forEach { t -> val g = (t.genre ?: "").lowercase(); if (g.isNotBlank()) artistGenres.getOrPut(t.displayArtist.lowercase()) { HashSet() } += g }
        fun genreOk(t: Track, infer: Boolean): Boolean {
            if (q.genres.isEmpty()) return true
            val g = (t.genre ?: "").lowercase()
            if (q.genres.any { g.contains(it) }) return true
            return infer && artistGenres[t.displayArtist.lowercase()].orEmpty().any { ag -> q.genres.any { ag.contains(it) } }
        }
        val withYear = all.count { yearOf(it) > 0 }
        log("library: ${all.size} songs · with a year ${withYear} (${all.count { it.year <= 0 && yearOf(it) > 0 }} filled from the album) · Western ${all.count { SmartLists.western(it) }} · with a genre ${all.count { !it.genre.isNullOrBlank() }}")

        /** 絞り込み。slack＝年代の前後に何年まで許すか、infer＝ジャンルをアーティストから類推するか。落ちた理由を数える。 */
        val drops = LinkedHashMap<String, Int>()
        fun pass(t: Track, slack: Int, infer: Boolean, count: Boolean = false): Boolean {
            fun no(why: String): Boolean { if (count) drops.merge(why, 1, Int::plus); return false }
            if (q.years.isNotEmpty()) {
                val y = yearOf(t)
                if (y <= 0) return no("no year")
                if (q.years.none { y in (it.first - slack)..(it.last + slack) }) return no("year outside")
            }
            val rg = SmartLists.regionOf(t)
            if (q.west && !SmartLists.western(t)) return no("not Western")
            if (q.jp && rg?.area != "JP" && (rg != null || SmartLists.western(t))) return no("not Japanese")
            // 国の指定（English / American / British）：国が分かっているアーティストだけ国で絞る（分からなければ洋楽として残す）
            val qc = q.countries
            if (qc != null && rg != null && rg.countries.isNotEmpty() && rg.countries.none { it in qc }) return no("other country")
            if (!genreOk(t, infer)) return no("genre")
            return true
        }

        val (t1, t2, t3) = expand(q.topics)
        if (q.topics.isNotEmpty()) {
            log("words · 1 exact: " + t1.joinToString())
            log("words · 2 synonyms: " + t2.joinToString().ifEmpty { "—" })
            log("words · 3 associated (used only if too few): " + t3.take(40).joinToString().ifEmpty { "—" })
        }

        val score = HashMap<Track, Double>(); val why = HashMap<Track, String>()
        fun add(t: Track, s: Double, reason: String) { score[t] = (score[t] ?: 0.0) + s; if (why[t] == null) why[t] = reason }
        fun wordHits(words: List<String>, weight: Double, label: String): Int {
            if (words.isEmpty()) return 0
            var n = 0
            for (t in all) {
                val h = SmartLists.hit(t, words)
                if (h > 0) {
                    n++
                    val w = words.firstOrNull { w -> (t.title ?: "").lowercase().contains(w) }
                    add(t, h * weight, (w?.let { I18n.f("“{0}” in the title", it) } ?: tr("Matches the theme")) + label)
                }
            }
            return n
        }
        val target = 15
        var stage = "strict"
        if (q.topics.isNotEmpty()) {
            val n1 = wordHits(t1, 3.0, ""); val n2 = wordHits(t2, 2.0, "")
            log("title/album/genre hits · exact $n1 · synonyms $n2 (before filters)")
            // アーティスト名・アルバム名の指定
            val artistHit = all.filter { t -> q.topics.any { p -> p.length >= 2 && listOfNotNull(t.artist, t.albumArtist).any { a -> CoverMatch.artistOk(p, CoverMatch.artistNames(a, rules)) } } }
            artistHit.forEach { add(it, 4.0, it.displayArtist) }
            if (artistHit.isNotEmpty()) log("artist name hits: ${artistHit.size} (" + artistHit.map { it.displayArtist }.distinct().take(5).joinToString() + ")")
            // CM ソング
            if (q.topics.any { cmTerm.matches(it) }) {
                val cm = runCatching { ThemeSongs.find(ctx, "cm", all).first }.getOrNull().orEmpty()
                cm.forEach { (t, w) -> add(t, 6.0, tr("CM song") + if (w.isNotEmpty()) " · $w" else "") }
                log("CM songs (Wikipedia/tags): ${cm.size}")
            }
            // Wikipedia の「〜を題材とした楽曲」（曲名とアーティストの組）
            val jaWords = (t1 + t2).filter { w -> w.any { it.code >= 0x2E80 } }
            val enWords = (t1 + t2).filter { w -> w.none { it.code >= 0x2E80 } && w.length >= 3 }
            val wiki = wikiSongs(jaWords, enWords)
            if (wiki.isNotEmpty()) {
                val index = HashMap<String, MutableList<Track>>()
                all.forEach { t -> CoverMatch.variants(t.displayTitle).forEach { v -> index.getOrPut(v) { ArrayList() } += t } }
                var m = 0
                for ((song, artist, cat) in wiki) {
                    for (t in CoverMatch.variants(song).flatMap { index[it].orEmpty() }.distinct()) {
                        if (!ThemeSongs.sameTitle(song, t.displayTitle)) continue
                        val names = listOfNotNull(t.artist, t.albumArtist).flatMap { CoverMatch.artistNames(it, rules) }
                        val ok = if (artist.isNotBlank()) CoverMatch.artistOk(artist, names) else CoverMatch.norm(song).length >= 6
                        if (ok) { add(t, 6.0, "Wikipedia: $cat"); m++ }
                    }
                }
                log("Wikipedia song lists: ${wiki.size} songs listed, $m in your library")
            }
        }
        // AI（鍵があり、設定でオンのとき）：条件に合う曲の一覧（曲名・アーティスト・年）を渡し、テーマに合う曲を選んでもらう。
        // 曲名の言葉に頼らず、歌の内容・雰囲気・よく知られた使われ方で選べる。送るのは曲名・アーティスト・年だけ（最大 1,500 曲）
        if (q.topics.isNotEmpty() && AiClient.available(ctx) && AiClient.useFor(ctx, "playlists")) {
            val cands = all.filter { pass(it, 0, true) }.distinctBy { (it.displayTitle + "\u0000" + it.displayArtist).lowercase() }
            val pick = cands.sortedByDescending { score[it] ?: 0.0 }.take(1500)
            var got = 0; var calls = 0
            for (chunk in pick.chunked(300)) {
                val listText = chunk.mapIndexed { i, t -> "$i\t${t.displayTitle}\t${t.displayArtist}" + (yearOf(t).takeIf { it > 0 }?.let { "\t$it" } ?: "") }.joinToString("\n")
                val prompt = "Playlist theme: \"" + q.topics.joinToString(" ") + "\". Below are songs (number, title, artist, year). " +
                    "Using what you know about each song (its subject, mood, lyrics' theme, and well-known uses such as films, dramas or ads), " +
                    "choose the songs that clearly fit the theme. Do not choose a song only because one word of its title looks related. " +
                    "If you do not know a song, leave it out. Reply with a JSON array of the chosen numbers only.\n" + listText
                val arr = AiClient.array(AiClient.text(ctx, prompt, "theme list")) ?: break
                calls++
                for (k in 0 until arr.length()) chunk.getOrNull(arr.optInt(k, -1))?.let { add(it, 5.0, tr("Chosen by AI")); got++ }
            }
            log("AI picks: $got of ${pick.size} candidates ($calls requests)")
        }
        // 段階 1：言葉（そのまま＋言い換え）×すべての条件
        var pool: Map<Track, Double> = if (q.topics.isEmpty()) emptyMap() else score.filterKeys { pass(it, 0, false) }
        if (q.topics.isEmpty()) {
            stage = "filters only"
            pool = all.filter { pass(it, 0, false, count = true) }.associateWith { 1.0 }
            log("step 1 · filters only: ${pool.size} songs")
        } else {
            log("step 1 · words + synonyms with all filters: ${pool.size} songs")
            // 段階 2：連想される言葉まで広げる
            if (pool.size < target && t3.isNotEmpty()) {
                val n3 = wordHits(t3, 1.0, " · " + tr("associated word"))
                pool = score.filterKeys { pass(it, 0, false) }; stage = "associated words"
                log("step 2 · + associated words ($n3 hits): ${pool.size} songs")
            }
        }
        // 段階 3：ジャンルをアーティストから類推、年代を前後 2 年まで
        if (pool.size < target && (q.genres.isNotEmpty() || q.years.isNotEmpty())) {
            val before = pool.size
            pool = if (q.topics.isEmpty()) all.filter { pass(it, 2, true) }.associateWith { 1.0 } else score.filterKeys { pass(it, 2, true) }
            if (pool.size > before) { stage += " + nearby years / artist genres"; log("step 3 · years ±2, genre from the artist's other songs: ${pool.size} songs") }
        }
        // 段階 4：言葉に合う曲が条件の中に無い → 条件（年代・洋楽・ジャンル）だけで選ぶ
        var fallbackNote: String? = null
        if (pool.isEmpty() && q.topics.isNotEmpty() && (q.years.isNotEmpty() || q.west || q.jp || q.genres.isNotEmpty())) {
            pool = all.filter { pass(it, 0, true, count = true) }.associateWith { 1.0 }
            stage = "filters only (no song matched the words)"
            fallbackNote = I18n.f("No song matched “{0}”, so songs were picked by year / region / genre only.", q.topics.joinToString(" "))
            log("step 4 · no word matched inside the filters → filters only: ${pool.size} songs")
        }
        if (drops.isNotEmpty()) log("removed by filters: " + drops.entries.joinToString { "${it.key} ${it.value}" })
        if (stage.startsWith("filters only")) pool.keys.forEach { t ->
            if (why[t] == null) why[t] = listOfNotNull(yearOf(t).takeIf { it > 0 }?.let { y -> "$y" + if (t.year <= 0) " (album)" else "" },
                if (q.west || q.jp) (if (q.west) tr("Western") else tr("Japanese")) + " (" + SmartLists.regionWhy(t) + ")" else null,
                if (q.genres.isNotEmpty()) t.genre?.takeIf { it.isNotBlank() } else null).joinToString(" · ")
        }
        log("stage used: $stage · pool ${pool.size}")

        if (pool.isEmpty()) {
            val st = ThemeSongs.status()
            if (q.topics.any { cmTerm.matches(it) } && st.isNotEmpty())
                return SmartLists.Result(emptyList(), st + "\n" + tr("CM songs are found from Wikipedia articles of your songs. The list fills in automatically as the check goes on."))
            val hint = when {
                q.years.isNotEmpty() && withYear < all.size / 2 -> " " + I18n.f("Only {0} of your songs have a year in their tags.", withYear)
                else -> ""
            }
            return SmartLists.Result(emptyList(), I18n.f("No songs matched “{0}”. Try another word (e.g. rain, drive, love, 80s, jazz, an artist name).", theme) + hint)
        }
        val seq = if (pool.size > 50) SmartLists.djSequence(pool, pool.keys.toList(), { false }, 50, java.util.Random(theme.hashCode().toLong()))
            else pool.entries.sortedByDescending { it.value }.map { it.key }
        val fromWiki = seq.count { why[it]?.startsWith("Wikipedia") == true }
        val cond = listOfNotNull(
            q.years.takeIf { it.isNotEmpty() }?.joinToString(" / ") { if (it.first == it.last) "${it.first}" else if (it.last - it.first == 9 && it.first % 10 == 0) "${it.first}s" else "${it.first}–${it.last}" },
            if (q.west) tr("Western") else if (q.jp) tr("Japanese") else null,
            q.genres.joinToString(" / ").takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
        val unconfirmed = if (q.west || q.jp) seq.count { SmartLists.regionWhy(it) != "Wikidata" } else 0
        val note = listOfNotNull(
            fallbackNote,
            if ((q.west || q.jp) && ArtistRegion.running) I18n.f("Checking artists’ countries on Wikidata ({0} left). The list is remade automatically as it goes.", ArtistRegion.pending) else null,
            I18n.f("Theme “{0}”: {1} matched", theme, countLabel(pool.size, "song")) + if (pool.size > 50) " " + tr("(50 picked)") else "",
            cond.takeIf { it.isNotEmpty() }?.let { tr("Conditions:") + " " + it },
            if (fromWiki > 0) I18n.f("{0} from Wikipedia song lists", fromWiki) else null,
            if (unconfirmed > 0) I18n.f("{0} songs judged by name only (country not confirmed yet)", unconfirmed) else null,
            (t1 + t2).take(12).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { tr("Words:") + " " + it },
        ).joinToString("\n")
        return SmartLists.Result(seq, note, reasons = seq.associate { it.uri.toString() to (why[it] ?: "") }.filterValues { it.isNotEmpty() })
    }
}
