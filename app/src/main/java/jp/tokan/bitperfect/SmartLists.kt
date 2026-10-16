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

    private val words = mapOf(
        "spring" to listOf("春", "桜", "さくら", "サクラ", "spring", "cherry", "blossom", "卒業", "旅立", "april", "花"),
        "rainy" to listOf("雨", "rain", "梅雨", "紫陽花", "あじさい", "umbrella", "傘", "雫"),
        "summer" to listOf("夏", "summer", "海", "sea", "beach", "花火", "sun", "太陽", "祭", "ひまわり", "向日葵", "波", "wave"),
        "autumn" to listOf("秋", "autumn", "fall", "紅葉", "月", "moon", "夕焼", "枯葉", "october", "september", "sunset"),
        "winter" to listOf("冬", "winter", "雪", "snow", "christmas", "クリスマス", "聖夜", "正月", "december", "白い"),
        "clear" to listOf("晴", "sun", "太陽", "sky", "空", "青空", "shine", "sunny", "光", "light"),
        "cloudy" to listOf("曇", "cloud", "雲", "grey", "gray", "影"),
        "snow" to listOf("雪", "snow", "白", "winter", "冬"),
        "storm" to listOf("雷", "thunder", "storm", "嵐", "風", "wind"),
        "night" to listOf("夜", "night", "星", "star", "moon", "月", "midnight", "dream", "夢"),
        "morning" to listOf("朝", "morning", "sunrise", "日の出", "wake", "始まり"),
    )
    private val upbeat = listOf("pop", "rock", "dance", "reggae", "latin", "electronic", "anime", "disco", "funk", "ska", "edm", "house")
    private val calm = listOf("jazz", "ballad", "acoustic", "bossa", "soul", "r&b", "ambient", "classical", "piano", "folk", "lounge", "chill")

    private fun hit(t: Track, keys: List<String>): Int {
        val title = (t.title ?: "").lowercase(); val album = (t.album ?: "").lowercase(); val genre = (t.genre ?: "").lowercase()
        return keys.sumOf { k -> val w = k.lowercase(); (if (title.contains(w)) 2 else 0) + (if (album.contains(w)) 1 else 0) + (if (genre.contains(w)) 1 else 0) }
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
        val scored = all.map { it to hit(it, keys) + (if (genreHit(it, genres)) 1 else 0) }.filter { it.second > 0 }
            .sortedByDescending { it.second + Math.random() * 0.9 }.map { it.first }
        val fill = all.filter { it !in scored }.shuffled()
        val list = (scored + fill).take(50)
        val seasonName = tr(when (season) { "spring" -> "Spring"; "rainy" -> "Rainy season"; "summer" -> "Summer"; "autumn" -> "Autumn"; else -> "Winter" })
        val note = listOfNotNull(seasonName, w?.let { "${tr(it.first)} ${"%.0f".format(it.third)}℃" }, time?.let { tr(if (it == "night") "Night" else "Morning") }).joinToString(" · ") +
            (if (w == null) " · " + tr("Allow location to also use the weather") else "")
        return Result(list, note)
    }

    // ------------------------------------------------ ニュース

    private fun headlines(): List<String> {
        val url = if (I18n.lang == "ja") "https://www3.nhk.or.jp/rss/news/cat0.xml" else "https://feeds.bbci.co.uk/news/rss.xml"
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000; setRequestProperty("User-Agent", "TokanPlayer/1.1") }
        val xml = try { if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else return emptyList() } finally { c.disconnect() }
        return Regex("<item>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</title>(?:.*?<description>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</description>)?", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { (it.groupValues[1] + " " + it.groupValues[2]).replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").trim() }.toList()
    }

    /** 話題 → 曲を選ぶ言葉。 */
    private val topics = listOf(
        listOf("優勝", "勝利", "金メダル", "メダル", "快挙", "記録", "win", "victory", "champion", "gold") to listOf("勝", "victory", "champion", "hero", "夢", "dream", "走", "run", "fly", "翼"),
        listOf("台風", "大雨", "豪雨", "雨", "storm", "rain", "flood") to words.getValue("rainy"),
        listOf("雪", "寒波", "snow", "cold") to words.getValue("winter"),
        listOf("猛暑", "暑さ", "熱中症", "heat") to words.getValue("summer"),
        listOf("桜", "開花", "cherry") to words.getValue("spring"),
        listOf("紅葉", "autumn") to words.getValue("autumn"),
        listOf("地震", "災害", "被害", "事故", "disaster", "earthquake", "war", "戦争") to listOf("希望", "hope", "祈", "pray", "明日", "tomorrow", "光", "light", "愛", "love", "home", "ありがとう"),
        listOf("宇宙", "ロケット", "月面", "space", "rocket", "moon") to listOf("宇宙", "space", "star", "星", "moon", "月", "galaxy", "rocket"),
        listOf("祭", "花火", "festival", "fireworks") to listOf("祭", "花火", "festival", "dance", "party"),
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
            val h = heads.firstOrNull { line -> trig.any { line.contains(it, true) } } ?: continue
            reasons += h.take(60)
            all.forEach { t -> val k = hit(t, keys); if (k > 0) score[t] = (score[t] ?: 0) + k }
        }
        val picked = score.entries.sortedByDescending { it.value + Math.random() * 0.9 }.map { it.key }.take(50)
        val note = if (picked.isEmpty()) tr("No songs matched today’s news.") else tr("From:") + " " + reasons.take(3).joinToString(" / ")
        return Result(picked, note)
    }
}
