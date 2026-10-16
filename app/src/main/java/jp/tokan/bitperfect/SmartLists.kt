package jp.tokan.bitperfect

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

/**
 * 自動のプレイリスト（編集・CD 書き込みはできない）。その都度、端末の曲から作る。
 *  ranking：再生回数ランキング / shuffle：全曲ランダム / recent：最近リリースされた曲 /
 *  season：季節・天気のおすすめ / news：ニュースのおすすめ
 * 「おすすめ」は、曲名・アルバム名・ジャンル・アーティスト名と、季節・天気・ニュースの言葉を照らし合わせて選ぶ
 * （端末内で決まった手順で選ぶ方式。文章を作る生成 AI は使っていない）。
 */
object SmartLists {
    val kinds = listOf("ranking", "shuffle", "recent", "season", "news")

    fun title(kind: String) = when (kind) {
        "ranking" -> "Your most played"
        "shuffle" -> "All songs, shuffled"
        "recent" -> "Recently released"
        "season" -> "For the season & weather"
        else -> "Picks from the news"
    }

    data class Result(val tracks: List<Track>, val note: String, val counts: Map<String, Int> = emptyMap())

    /** 一覧を作る（通信することがあるので UI スレッド外で呼ぶ）。 */
    fun build(ctx: Context, kind: String, all: List<Track>): Result = when (kind) {
        "ranking" -> {
            val c = PlayHistory.counts(ctx)
            val l = all.filter { (c[it.uri.toString()] ?: 0) > 0 }.sortedByDescending { c[it.uri.toString()] }.take(100)
            Result(l, if (l.isEmpty()) tr("Songs you play for 30 seconds or more are counted.") else tr("Counted when you play a song for 30 seconds or more."), c)
        }
        "shuffle" -> Result(all.shuffled(), I18n.f("{0} in random order", countLabel(all.size, "song")))
        "recent" -> {
            val l = all.filter { it.year > 0 }.sortedWith(compareByDescending<Track> { it.year }.thenByDescending { it.added }.thenBy { it.discNo }.thenBy { it.trackNo }).take(100)
            Result(l, tr("By release year (newest first)"))
        }
        "season" -> season(ctx, all)
        else -> news(ctx, all)
    }

    // ------------------------------------------------ 季節・天気

    // 季節・天気・時間帯の言葉（日本語と英語を同じくらいの量で）。英語は単語単位で照合する
    private val words = mapOf(
        "spring" to listOf("春", "桜", "さくら", "サクラ", "卒業", "旅立", "花びら", "spring", "cherry", "blossom", "bloom", "april", "may", "garden", "flower", "flowers", "fresh", "new day", "butterfly", "green"),
        "rainy" to listOf("雨", "梅雨", "紫陽花", "あじさい", "傘", "雫", "rain", "rainy", "raindrops", "umbrella", "drizzle", "puddle", "grey", "gray", "tears", "purple rain"),
        "summer" to listOf("夏", "海", "花火", "太陽", "夏祭", "ひまわり", "向日葵", "波", "summer", "sun", "sunshine", "beach", "sea", "ocean", "surf", "wave", "waves", "island", "tropical", "hot", "july", "august", "vacation", "holiday"),
        "autumn" to listOf("秋", "紅葉", "夕焼", "枯葉", "月夜", "autumn", "fall", "leaves", "harvest", "october", "september", "november", "sunset", "golden", "moonlight", "harvest moon"),
        "winter" to listOf("冬", "雪", "聖夜", "正月", "白い", "クリスマス", "winter", "snow", "snowfall", "christmas", "xmas", "december", "january", "cold", "frozen", "ice", "silent night", "fireplace"),
        "clear" to listOf("晴", "青空", "太陽", "光", "sun", "sunny", "sunshine", "blue sky", "sky", "shine", "shining", "bright", "light", "daylight", "good day", "beautiful day"),
        "cloudy" to listOf("曇", "雲", "影", "cloud", "clouds", "cloudy", "grey", "gray", "shadow", "overcast", "fog", "mist"),
        "snow" to listOf("雪", "白", "snow", "snowflake", "white", "winter", "frozen"),
        "storm" to listOf("雷", "嵐", "風", "thunder", "storm", "lightning", "wind", "hurricane", "rider on the storm"),
        "night" to listOf("夜", "星", "月", "真夜中", "night", "midnight", "moon", "star", "stars", "dream", "dreams", "nocturne", "after hours", "late"),
        "morning" to listOf("朝", "日の出", "始まり", "morning", "sunrise", "dawn", "wake", "wake up", "breakfast", "new day", "good morning"),
    )
    // 雰囲気（ジャンル）。英語圏のジャンル名も含める
    private val upbeat = listOf("pop", "rock", "dance", "reggae", "latin", "electronic", "anime", "disco", "funk", "ska", "edm", "house")
    private val calm = listOf("jazz", "ballad", "acoustic", "bossa", "soul", "r&b", "ambient", "classical", "piano", "folk", "lounge", "chill")

    private val wordRe = HashMap<String, Regex>()
    /** 言葉が含まれるか。英語などは単語単位（「sun」が「Sunday」に当たらないように）、日本語は文字列で。 */
    private fun has(text: String, k: String): Boolean {
        val latin = k.all { it.code < 0x2E80 }
        if (!latin) return text.contains(k)
        val re = synchronized(wordRe) { wordRe.getOrPut(k) { Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(k.lowercase()) + "(?![\\p{L}\\p{N}])") } }
        return re.containsMatchIn(text)
    }

    /** 曲名（重め）・アルバム名・ジャンルに言葉がいくつ当たるか。日本語 1 文字の言葉は当たりやすいので軽く数える。 */
    private fun hit(t: Track, keys: List<String>): Int {
        val title = (t.title ?: "").lowercase(); val album = (t.album ?: "").lowercase(); val genre = (t.genre ?: "").lowercase()
        return keys.distinct().sumOf { k0 ->
            val k = k0.lowercase(); val w = if (k.length == 1 && k[0].code >= 0x2E80) 1 else 2
            (if (has(title, k)) w else 0) + (if (has(album, k)) 1 else 0) + (if (has(genre, k)) 1 else 0)
        }
    }

    /** 洋楽か（曲名とアーティスト名に日本語の文字が無い）。 */
    private fun western(t: Track): Boolean = (t.displayTitle + " " + t.displayArtist).none { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' || it in '\uFF66'..'\uFF9F' }

    /** ジャンルからの「勢い」0〜1（分からなければ 0.5）。 */
    private val energyOf = listOf("ambient" to .1, "new age" to .15, "classical" to .2, "piano" to .2, "soundtrack" to .35, "jazz" to .35, "bossa" to .35,
        "ballad" to .3, "folk" to .35, "acoustic" to .35, "singer" to .4, "blues" to .45, "soul" to .5, "r&b" to .5, "reggae" to .5, "city pop" to .55, "country" to .5,
        "j-pop" to .6, "pop" to .6, "idol" to .7, "anime" to .7, "hip hop" to .7, "hip-hop" to .7, "rap" to .7, "latin" to .7, "rock" to .75, "funk" to .75,
        "disco" to .8, "electronic" to .8, "dance" to .85, "house" to .85, "techno" to .9, "edm" to .95, "metal" to .9, "punk" to .9, "drum" to .9)
    private fun energy(t: Track): Double { val g = (t.genre ?: "").lowercase(); return energyOf.firstOrNull { g.contains(it.first) }?.second ?: 0.5 }

    /**
     * DJ のような並べ方：
     *  1. 邦楽・洋楽を、手元の曲の割合どおりに入れる（どちらかに偏らない）
     *  2. 同じアーティストは 2 曲まで、続けて流さない
     *  3. 落ち着いた曲から始めて盛り上げ、終盤で落ち着かせる（ジャンルから見た勢いの山）
     *  4. 隣り合う曲はジャンル・年代が近いものをつなぐ
     * scored＝合う度合いの点数（高いほど優先）、fill＝足りないときに足す曲（雰囲気に合うジャンル）。
     */
    private fun djSequence(scored: Map<Track, Double>, all: List<Track>, fill: (Track) -> Boolean, size: Int = 50): List<Track> {
        if (all.isEmpty()) return emptyList()
        val westRatio = all.count(::western).toDouble() / all.size
        val wantWest = if (westRatio in 0.05..0.95) (size * westRatio.coerceIn(0.2, 0.8)).toInt() else if (westRatio > 0.95) size else 0
        fun pick(pool: List<Track>, n: Int): List<Track> {
            val perArtist = HashMap<String, Int>()
            val ranked = pool.sortedByDescending { (scored[it] ?: 0.0) + (if (fill(it)) 0.5 else 0.0) + Math.random() * 0.8 }
            val out = ArrayList<Track>()
            for (t in ranked) {
                if (out.size >= n) break
                val a = t.displayArtist
                if ((perArtist[a] ?: 0) >= 2) continue
                perArtist[a] = (perArtist[a] ?: 0) + 1; out += t
            }
            return out
        }
        val west = all.filter(::western); val jp = all.filterNot(::western)
        var chosen = pick(west, wantWest) + pick(jp, size - wantWest)
        if (chosen.size < size) chosen = chosen + pick(all.filter { it !in chosen }, size - chosen.size)
        // 勢いの山に沿って並べ、その中で隣り合う曲がつながりやすいように
        val byEnergy = chosen.sortedBy { energy(it) + Math.random() * 0.15 }
        val low = byEnergy.take(byEnergy.size / 3); val high = byEnergy.drop(byEnergy.size / 3)
        val curve = low.take(low.size / 2).shuffled() + high.sortedBy { energy(it) } + low.drop(low.size / 2).sortedByDescending { energy(it) }
        val seq = ArrayList<Track>()
        val left = curve.toMutableList()
        while (left.isNotEmpty()) {
            val prev = seq.lastOrNull()
            // 近い順番の候補（先頭から 4 曲）から、同じアーティストを避け、ジャンル・年代が近いものを選ぶ
            val window = left.take(4)
            val next = window.filter { prev == null || it.displayArtist != prev.displayArtist }
                .minByOrNull { c -> if (prev == null) 0.0 else (if ((c.genre ?: "") == (prev.genre ?: "")) 0.0 else 1.0) + kotlin.math.abs(c.year - prev.year).coerceAtMost(30) / 30.0 }
                ?: window.first()
            seq += next; left.remove(next)
        }
        return seq
    }

    private fun genreHit(t: Track, gs: List<String>) = gs.any { g -> (t.genre ?: "").lowercase().contains(g) }

    /** 現在地の天気（Open-Meteo、登録不要）。おおよその位置の許可がある場合だけ。(説明, 種類, 気温) */
    private fun weather(ctx: Context): Triple<String, String, Double>? {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val loc = lm.getProviders(true).mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time } ?: return null
        val url = "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code".format(java.util.Locale.US, loc.latitude, loc.longitude)
        val j = CoverArt.json(url)?.optJSONObject("current") ?: return null
        val code = j.optInt("weather_code"); val temp = j.optDouble("temperature_2m")
        val (label, kind) = when (code) {
            0, 1 -> "Clear" to "clear"
            2, 3 -> "Cloudy" to "cloudy"
            45, 48 -> "Fog" to "cloudy"
            in 51..67, in 80..82 -> "Rain" to "rainy"
            in 71..77, 85, 86 -> "Snow" to "snow"
            in 95..99 -> "Thunderstorm" to "storm"
            else -> "Cloudy" to "cloudy"
        }
        return Triple(label, kind, temp)
    }

    private fun season(ctx: Context, all: List<Track>): Result {
        val cal = Calendar.getInstance()
        val month = cal.get(Calendar.MONTH) + 1; val hour = cal.get(Calendar.HOUR_OF_DAY)
        // 北半球（日本）の季節。6 月は梅雨
        val season = when (month) { 3, 4, 5 -> "spring"; 6 -> "rainy"; 7, 8 -> "summer"; 9, 10, 11 -> "autumn"; else -> "winter" }
        val w = runCatching { weather(ctx) }.getOrNull()
        val time = when (hour) { in 5..9 -> "morning"; in 19..23, in 0..4 -> "night"; else -> null }
        val keys = words.getValue(season) + (w?.second?.let { words[it] } ?: emptyList()) + (time?.let { words[it] } ?: emptyList()) +
            (if ((w?.third ?: 15.0) >= 28) words.getValue("summer") else emptyList()) + (if ((w?.third ?: 15.0) <= 5) words.getValue("winter") else emptyList())
        // 晴れ・暑い日は明るめのジャンル、雨・曇り・雪・夜は落ち着いたジャンルを足す
        val gentle = w?.second in setOf("rainy", "cloudy", "snow", "storm") || time == "night" || season == "winter"
        val genres = if (gentle) calm else upbeat
        val scored = all.associateWith { hit(it, keys).toDouble() }.filterValues { it > 0 }
        val list = djSequence(scored, all, { genreHit(it, genres) || (if (gentle) energy(it) <= 0.55 else energy(it) >= 0.55) })
        val seasonName = tr(when (season) { "spring" -> "Spring"; "rainy" -> "Rainy season"; "summer" -> "Summer"; "autumn" -> "Autumn"; else -> "Winter" })
        val note = listOfNotNull(seasonName, w?.let { "${tr(it.first)} ${"%.0f".format(it.third)}℃" }, time?.let { tr(if (it == "night") "Night" else "Morning") }).joinToString(" · ") +
            (if (w == null) " · " + tr("Allow location to also use the weather") else "")
        return Result(list, note)
    }

    // ------------------------------------------------ ニュース

    /** 国内（NHK）と海外（BBC）の見出し。洋楽のアーティストや英語の曲名にも当たるように両方読む。 */
    private fun headlines(): List<String> =
        listOf("https://www3.nhk.or.jp/rss/news/cat0.xml", "https://feeds.bbci.co.uk/news/world/rss.xml", "https://feeds.bbci.co.uk/news/entertainment_and_arts/rss.xml")
            .flatMap { runCatching { feed(it) }.getOrDefault(emptyList()) }

    private fun feed(url: String): List<String> {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000; setRequestProperty("User-Agent", "TokanPlayer/1.1") }
        val xml = try { if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else return emptyList() } finally { c.disconnect() }
        return Regex("<item>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</title>(?:.*?<description>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</description>)?", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { (it.groupValues[1] + " " + it.groupValues[2]).replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").trim() }.toList()
    }

    /** 話題 → 曲を選ぶ言葉。 */
    private val topics = listOf(
        listOf("優勝", "勝利", "金メダル", "メダル", "快挙", "win", "wins", "victory", "champion", "champions", "gold medal", "title") to
            listOf("勝", "夢", "走", "翼", "ヒーロー", "victory", "champion", "champions", "hero", "heroes", "winner", "glory", "dream", "run", "fly", "celebrate", "celebration", "we are the champions", "eye of the tiger"),
        listOf("台風", "大雨", "豪雨", "storm", "rain", "flood", "floods") to words.getValue("rainy"),
        listOf("雪", "寒波", "snow", "blizzard", "cold snap") to words.getValue("winter"),
        listOf("猛暑", "暑さ", "熱中症", "heatwave", "heat wave") to words.getValue("summer"),
        listOf("桜", "開花", "cherry blossom") to words.getValue("spring"),
        listOf("紅葉", "autumn") to words.getValue("autumn"),
        listOf("地震", "災害", "被害", "戦争", "disaster", "earthquake", "war", "conflict", "wildfire") to
            listOf("希望", "祈", "明日", "光", "愛", "ありがとう", "hope", "pray", "prayer", "tomorrow", "light", "love", "home", "heal", "peace", "imagine", "stand by me", "bridge over troubled water", "together"),
        listOf("宇宙", "ロケット", "月面", "space", "rocket", "nasa", "moon landing", "astronaut") to
            listOf("宇宙", "星", "月", "space", "star", "stars", "moon", "galaxy", "rocket", "planet", "starman", "space oddity", "rocket man"),
        listOf("祭", "花火", "festival", "fireworks", "carnival") to listOf("祭", "花火", "festival", "dance", "party", "fireworks", "carnival", "celebrate"),
        listOf("選挙", "election", "vote") to listOf("change", "freedom", "people", "revolution", "未来", "時代"),
        listOf("経済", "株価", "economy", "market", "inflation") to listOf("money", "gold", "rich", "dollar", "cash", "お金"),
    )

    private fun news(ctx: Context, all: List<Track>): Result {
        val heads = runCatching { headlines() }.getOrDefault(emptyList())
        if (heads.isEmpty()) return Result(emptyList(), tr("Couldn’t get the news. Check the connection."))
        val text = heads.joinToString("\n")
        val low = text.lowercase()
        fun mentioned(name: String): Boolean {
            val n = name.trim(); if (n.isEmpty()) return false
            val latin = n.all { it.code < 0x2E80 }
            if (latin && n.length < 4) return false
            if (!latin && n.length < 2) return false
            return if (latin) Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(n.lowercase()) + "(?![\\p{L}\\p{N}])").containsMatchIn(low) else text.contains(n)
        }
        val reasons = LinkedHashSet<String>()
        val score = HashMap<Track, Int>()
        // ニュースに名前が出たアーティストの曲・題名が出た曲
        val artists = all.flatMap { listOfNotNull(it.artist, it.albumArtist) }.distinct().filter { it != Track.UNKNOWN_ARTIST && mentioned(it) }
        for (a in artists) {
            all.filter { it.artist == a || it.albumArtist == a }.forEach { score[it] = (score[it] ?: 0) + 5 }
            heads.firstOrNull { it.contains(a, true) }?.let { reasons += it.take(60) }
        }
        all.filter { t -> t.title?.let { it.length >= 3 && mentioned(it) } == true }.forEach { score[it] = (score[it] ?: 0) + 4 }
        // 話題に合う言葉の曲
        for ((trig, keys) in topics) {
            val h = heads.firstOrNull { line -> val l = line.lowercase(); trig.any { has(l, it.lowercase()) } } ?: continue
            reasons += h.take(60)
            all.forEach { t -> val k = hit(t, keys); if (k > 0) score[t] = (score[t] ?: 0) + k }
        }
        val picked = if (score.isEmpty()) emptyList() else djSequence(score.mapValues { it.value.toDouble() }, score.keys.toList(), { true }, minOf(50, score.size))
        val note = if (picked.isEmpty()) tr("No songs matched today’s news.") else tr("From:") + " " + reasons.take(3).joinToString(" / ")
        return Result(picked, note)
    }
}
