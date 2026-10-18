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
        }.getOrDefault(emptyList())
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

    /** CM ソングのテーマか（「CM」「CMソング」「コマーシャル」など）。 */
    fun isCm(theme: String) = terms(theme).any { cmTerm.matches(it) }
    private val cmTerm = Regex("^(cm|ｃｍ|cmソング|cm曲|コマーシャル|コマーシャルソング|commercial|commercials|cf|cmソングス)$")

    // ------------------------------------------------ 作る

    fun build(ctx: Context, theme: String, all: List<Track>): SmartLists.Result {
        val ts = terms(theme)
        val rules = NameRules.load(ctx)
        // 年代：「80年代」「1980年代」「80s」「1990s」
        var yFrom = 0; var yTo = 0
        Regex("(?:(19|20)?(\\d)0\\s*(?:年代|'?s))").find(norm(theme))?.let { m ->
            val c = m.groupValues[1].ifEmpty { if (m.groupValues[2].toInt() >= 3) "19" else "20" }
            yFrom = (c + m.groupValues[2] + "0").toInt(); yTo = yFrom + 9
        }
        val westOnly = ts.any { it in setOf("洋楽", "western", "海外") }
        val jpOnly = ts.any { it in setOf("邦楽", "j-pop", "jpop", "日本") }
        val gWords = genres.filter { (ks, _) -> ts.any { t -> ks.any { k -> t == k || t.contains(k) } } }.flatMap { it.second }
        // 言葉と言い換え
        val plain = ts.filter { t -> !Regex("\\d0\\s*(年代|'?s)").containsMatchIn(t) && t !in setOf("洋楽", "邦楽", "western", "海外", "日本", "j-pop", "jpop", "曲", "歌", "ソング", "songs", "song", "playlist") }
        val words = LinkedHashSet<String>()
        for (t in plain) { words += t; synonyms.filter { g -> g.any { it == t || (t.length >= 2 && (it.contains(t) || t.contains(it) && it.length >= 2)) } }.forEach { words += it } }
        val jaWords = words.filter { w -> w.any { it.code >= 0x2E80 } }
        val enWords = words.filter { w -> w.none { it.code >= 0x2E80 } && w.length >= 3 }
        // アーティスト名・アルバム名の指定（テーマの言葉そのものがアーティスト名・アルバム名に当たる）
        val artistHit = all.filter { t -> plain.any { p -> p.length >= 2 && listOfNotNull(t.artist, t.albumArtist).any { a -> CoverMatch.artistOk(p, CoverMatch.artistNames(a, rules)) } } }.toSet()

        val score = HashMap<Track, Double>(); val why = HashMap<Track, String>()
        fun add(t: Track, s: Double, reason: String) { score[t] = (score[t] ?: 0.0) + s; if (why[t] == null) why[t] = reason }
        // 1. 曲名・アルバム名・ジャンル
        for (t in all) {
            val h = SmartLists.hit(t, words.toList())
            if (h > 0) add(t, h.toDouble(), words.firstOrNull { w -> (t.title ?: "").lowercase().contains(w) }?.let { I18n.f("“{0}” in the title", it) } ?: tr("Matches the theme"))
        }
        for (t in artistHit) add(t, 4.0, t.displayArtist)
        // 「CM」「コマーシャル」「CMソング」：CM に使われた曲（Wikipedia の曲の記事・タグから）
        if (plain.any { cmTerm.matches(it) })
            runCatching { ThemeSongs.find(ctx, "cm", all).first }.getOrNull()?.forEach { (t, w) -> add(t, 6.0, tr("CM song") + if (w.isNotEmpty()) " · $w" else "") }
        // 2. Wikipedia の「〜を題材とした楽曲」（曲名とアーティストの組）
        val wiki = if (plain.isNotEmpty()) wikiSongs(jaWords, enWords) else emptyList()
        if (wiki.isNotEmpty()) {
            val index = HashMap<String, MutableList<Track>>()
            all.forEach { t -> CoverMatch.variants(t.displayTitle).forEach { v -> index.getOrPut(v) { ArrayList() } += t } }
            for ((song, artist, cat) in wiki) {
                for (t in CoverMatch.variants(song).flatMap { index[it].orEmpty() }.distinct()) {
                    if (!ThemeSongs.sameTitle(song, t.displayTitle)) continue
                    val names = listOfNotNull(t.artist, t.albumArtist).flatMap { CoverMatch.artistNames(it, rules) }
                    val ok = if (artist.isNotBlank()) CoverMatch.artistOk(artist, names) else CoverMatch.norm(song).length >= 6
                    if (ok) add(t, 6.0, "Wikipedia: $cat")
                }
            }
        }
        // 3. 年代・洋楽／邦楽・ジャンルの指定（絞り込み。言葉の指定が無ければ、それだけで選ぶ）
        fun pass(t: Track) = (yFrom == 0 || t.year in yFrom..yTo) && (!westOnly || SmartLists.western(t)) && (!jpOnly || !SmartLists.western(t)) &&
            (gWords.isEmpty() || gWords.any { g -> (t.genre ?: "").lowercase().contains(g) })
        val onlyFilters = plain.isEmpty() || (score.isEmpty() && (yFrom != 0 || westOnly || jpOnly || gWords.isNotEmpty()) && words.all { w -> genres.any { it.first.contains(w) } })
        val pool = if (onlyFilters) all.filter(::pass).associateWith { 1.0 } else score.filterKeys(::pass)
        if (onlyFilters) pool.keys.forEach { why[it] = listOfNotNull(if (yFrom > 0) "${yFrom}s" else null, it.genre).joinToString(" · ") }
        if (pool.isEmpty()) {
            // CM ソングは Wikipedia の確認が終わるまで見つからないことがある（終わると自動で作り直す）
            val st = ThemeSongs.status()
            if (plain.any { cmTerm.matches(it) } && st.isNotEmpty())
                return SmartLists.Result(emptyList(), st + "\n" + tr("CM songs are found from Wikipedia articles of your songs. The list fills in automatically as the check goes on."))
            return SmartLists.Result(emptyList(), I18n.f("No songs matched “{0}”. Try another word (e.g. rain, drive, love, 80s, jazz, an artist name).", theme))
        }
        val seq = if (pool.size > 50) SmartLists.djSequence(pool, pool.keys.toList(), { false }, 50, java.util.Random(theme.hashCode().toLong()))
            else pool.entries.sortedByDescending { it.value }.map { it.key }
        val fromWiki = seq.count { why[it]?.startsWith("Wikipedia") == true }
        val note = listOfNotNull(
            I18n.f("Theme “{0}”: {1} matched", theme, countLabel(pool.size, "song")) + if (pool.size > 50) " " + tr("(50 picked)") else "",
            if (fromWiki > 0) I18n.f("{0} from Wikipedia song lists", fromWiki) else null,
            words.take(12).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { tr("Words:") + " " + it },
        ).joinToString("\n")
        return SmartLists.Result(seq, note, reasons = seq.associate { it.uri.toString() to (why[it] ?: "") }.filterValues { it.isNotEmpty() })
    }
}
