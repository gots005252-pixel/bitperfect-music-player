package jp.tokan.bitperfect

import android.content.Context
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** タグの文字化け（UTF-8 の日本語を Latin-1 / Windows-1252 / 1250 として読んだもの。例「äą…çźłč­˛」＝久石譲）を直す。 */
object TextFix {
    private val charsets = listOf("windows-1250", "windows-1252", "ISO-8859-1").mapNotNull { runCatching { Charset.forName(it) }.getOrNull() }

    fun repair(s: String): String {
        // 日本語が無く、Latin-1 補助・ラテン拡張の文字が 2 つ以上あるときだけ試す
        if (SmartLists.hasJa(s) || s.count { it.code in 0x80..0x2FF || it in "…‚„†‡‰‹›‘’“”•–—˜™˛˘˝" } < 2) return s
        for (cs in charsets) {
            val bytes = runCatching {
                val e = cs.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                val b = e.encode(CharBuffer.wrap(s)); ByteArray(b.remaining()).also { b.get(it) }
            }.getOrNull() ?: continue
            val fixed = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrNull() ?: continue
            if (SmartLists.hasJa(fixed)) return fixed
        }
        return s
    }
}

/**
 * アーティストが日本の歌手・バンドかどうか。
 *  1. Wikidata の国籍（P27）・出身国（P495）（音楽家・バンドの項目だけ）。一度調べたら端末に覚える
 *  2. 分からなければ名前の文字（漢字・ひらがな）と、その人の曲名（漢字・ひらがなの曲名が 3 割以上なら日本）
 * ジャンルのタグは人によって付け方がばらばらなので使わない。
 */
object ArtistRegion {
    private fun file(ctx: Context) = java.io.File(ctx.filesDir, "artist_region.json")
    private val known = HashMap<String, String>()   // 名前 → 国の Wikidata ID（"Q30,Q145" など）/ "?"（見つからない）
    @Volatile private var loaded = false
    @Volatile private var worker: Thread? = null
    @Volatile var checked = 0; private set
    @Volatile var pending = 0; private set
    /** 調べた結果が増えるたびに増える（一覧の作り直し用）。 */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun key(name: String) = name.lowercase().replace(Regex("[\\s・.,'’&\\-]+"), "")

    private fun load(ctx: Context) = synchronized(known) {
        if (loaded) return@synchronized
        loaded = true
        // 古い形式（"JP" / "XX"）は調べ直す
        runCatching { val o = org.json.JSONObject(file(ctx).readText()); o.keys().forEach { k -> o.getString(k).takeIf { it == "?" || it.startsWith("Q") }?.let { known[k] = it } } }
    }

    private fun save(ctx: Context) = synchronized(known) { runCatching { file(ctx).writeText(org.json.JSONObject(known as Map<*, *>).toString()) } }

    /** Wikidata の国（国籍・出身国の ID）。null＝まだ調べていない、空＝見つからない。 */
    fun countries(ctx: Context, name: String): List<String>? {
        load(ctx)
        val v = synchronized(known) { known[key(name)] } ?: return null
        return if (v == "?") emptyList() else v.split(',').filter { it.isNotEmpty() }
    }

    /** 裏で調べている途中か。 */
    @Volatile var running = false; private set

    const val JAPAN = "Q17"
    /** 日本以外のアジア（「洋楽」に入れない）：韓国・北朝鮮・中国・台湾・香港・フィリピン・タイ・インドネシア・ベトナム・マレーシア・シンガポール・インド・モンゴル。 */
    val ASIA = setOf("Q884", "Q423", "Q148", "Q865", "Q8646", "Q928", "Q869", "Q252", "Q881", "Q833", "Q334", "Q668", "Q711")
    /** 英語圏：アメリカ・イギリス・カナダ・オーストラリア・アイルランド・ニュージーランド（＋イングランド・スコットランド・ウェールズ・北アイルランド）。 */
    val ENGLISH = setOf("Q30", "Q145", "Q16", "Q408", "Q27", "Q664", "Q21", "Q22", "Q25", "Q26")
    val US = setOf("Q30")
    val UK = setOf("Q145", "Q21", "Q22", "Q25", "Q26")

    @Volatile var lastError = ""; private set
    @Volatile var failures = 0; private set

    /** ライブラリのアーティストを裏でまとめて調べる（調べたことのある名前は飛ばす）。 */
    fun prefetch(ctx: Context, all: List<Track>) {
        val app = ctx.applicationContext
        load(app)
        if (worker?.isAlive == true || running) return
        val names = all.flatMap { listOfNotNull(it.artist, it.albumArtist) }.map { it.trim() }
            .filter { it.length >= 2 && !Regex("(?i)various|unknown|オムニバス|v\\.a\\.").containsMatchIn(it) }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
            .filter { synchronized(known) { key(it) !in known } }
            .distinctBy { key(it) }
        pending = names.size
        if (names.isEmpty()) return
        running = true
        worker = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            DiagLog.add("bg", "artist country check started (${names.size} artists)")
            var n = 0
            for (chunk in names.chunked(40)) {
                while (RipService.driveBusy) Thread.sleep(5000)
                val r = try { lookupBatch(chunk) } catch (e: Exception) {
                    failures++; lastError = e.toString(); DiagLog.add("bg", "artist country check failed: $e"); null
                } ?: continue // 通信の失敗は覚えない（次回やり直す）
                synchronized(known) { r.forEach { (nm, v) -> known[key(nm)] = v } }
                n += r.size; checked += r.size; pending = (pending - r.size).coerceAtLeast(0)
                save(app); version.value++
            }
            save(app); running = false; pending = 0; version.value++
            DiagLog.add("bg", "artist country check finished ($n artists, ${failures} failed requests)")
        }.apply { isDaemon = true; start() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** 通信（「|」は %7C に。混んでいるときは少し待って 3 回まで）。失敗は例外。 */
    private fun get(url: String): org.json.JSONObject {
        val u = url.replace("|", "%7C")
        var last: Exception? = null
        for (attempt in 0 until 3) {
            CoverArt.throttle("wiki", if (PlayerEngine.btPlaying) 1200 else 150)
            try {
                Lan.require(u)
                val c = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 10000; readTimeout = 25000
                    setRequestProperty("User-Agent", "TokanPlayer/1.1 (https://github.com/gots005252-pixel/bitperfect-music-player)")
                    setRequestProperty("Accept", "application/json")
                }
                try {
                    val code = c.responseCode
                    if (code == 429 || code == 503) { last = java.io.IOException("HTTP $code"); Thread.sleep(2000L * (attempt + 1)); continue }
                    if (code != 200) throw java.io.IOException("HTTP $code ${java.net.URL(u).host}")
                    return org.json.JSONObject(c.inputStream.bufferedReader().readText())
                } finally { c.disconnect() }
            } catch (e: java.io.IOException) { last = e; Thread.sleep(1000) }
        }
        throw last ?: java.io.IOException("network")
    }

    private val musicCatJa = Regex("歌手|バンド|ミュージシャン|音楽グループ|シンガー|グループ|演奏家|作曲家|デュオ|ユニット|アイドル|ラッパー|ピアニスト|ギタリスト")
    private val musicCatEn = Regex("(?i)singer|musician|bands|musical group|rapper|composer|duos|pianist|guitarist|vocalist")
    /** カテゴリ名の国（Wikidata に国が無いときの予備）。 */
    private val catCountry = listOf("日本の" to "Q17", "アメリカ合衆国の" to "Q30", "イギリスの" to "Q145", "イングランドの" to "Q21", "スコットランドの" to "Q22",
        "カナダの" to "Q16", "オーストラリアの" to "Q408", "アイルランドの" to "Q27", "ニュージーランドの" to "Q664", "大韓民国の" to "Q884", "韓国の" to "Q884",
        "中華人民共和国の" to "Q148", "台湾の" to "Q865", "香港の" to "Q8646", "スウェーデンの" to "Q34", "ドイツの" to "Q183", "フランスの" to "Q142",
        "American " to "Q30", "English " to "Q21", "British " to "Q145", "Scottish " to "Q22", "Welsh " to "Q25", "Canadian " to "Q16", "Australian " to "Q408",
        "Irish " to "Q27", "Japanese " to "Q17", "South Korean " to "Q884", "Swedish " to "Q34")

    private class Found(val qid: String?, val cats: List<String>)

    /**
     * 名前をまとめて Wikipedia で引く（転送をたどる・曖昧さ回避は除く・音楽家のカテゴリがある記事だけ）。
     * 戻り値：名前 → 見つかった記事。
     */
    private fun pages(lang: String, titles: Map<String, String>): Map<String, Found> { // 引く記事名 → 元の名前
        val out = HashMap<String, Found>()
        if (titles.isEmpty()) return out
        for (batch in titles.keys.chunked(40)) {
            val pageInfo = HashMap<String, Pair<String?, MutableList<String>>>()
            val alias = HashMap<String, String>() // 正規化・転送の前 → 後
            var cont = ""
            do {
                val j = get("https://$lang.wikipedia.org/w/api.php?format=json&formatversion=2&action=query&redirects=1&prop=pageprops|categories" +
                    "&ppprop=wikibase_item|disambiguation&cllimit=max&clshow=!hidden&titles=" + enc(batch.joinToString("|")) + cont)
                val q = j.optJSONObject("query") ?: break
                for (key in listOf("normalized", "redirects")) q.optJSONArray(key)?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { alias[it.optString("from")] = it.optString("to") } }
                q.optJSONArray("pages")?.let { a ->
                    for (i in 0 until a.length()) {
                        val p = a.getJSONObject(i)
                        if (p.optBoolean("missing") || p.optJSONObject("pageprops")?.has("disambiguation") == true) continue
                        val e = pageInfo.getOrPut(p.optString("title")) { p.optJSONObject("pageprops")?.optString("wikibase_item")?.takeIf { it.isNotEmpty() } to ArrayList() }
                        p.optJSONArray("categories")?.let { c -> for (k in 0 until c.length()) e.second += c.getJSONObject(k).optString("title").substringAfter(':') }
                    }
                }
                cont = j.optJSONObject("continue")?.let { c -> c.keys().asSequence().joinToString("") { k -> "&$k=" + enc(c.optString(k)) } } ?: ""
            } while (cont.isNotEmpty())
            val musicCat = if (lang == "ja") musicCatJa else musicCatEn
            for (t in batch) {
                var f = t; repeat(3) { alias[f]?.let { f = it } }
                val info = pageInfo[f] ?: continue
                if (info.second.none { musicCat.containsMatchIn(it) }) continue
                out[titles.getValue(t)] = Found(info.first, info.second)
            }
        }
        return out
    }

    /** 名前 → 国（"Q30,Q145" など）／"?"（見つからない）。通信できなければ例外。 */
    private fun lookupBatch(names: List<String>): Map<String, String> {
        val found = HashMap<String, Found>()
        // 日本語版：そのまま → 「(歌手)」「(バンド)」など付き → 英語版：そのまま → 「(band)」「(singer)」付き
        val tries = listOf(
            "ja" to listOf(""), "ja" to listOf(" (歌手)", " (バンド)", " (ミュージシャン)", " (音楽グループ)"),
            "en" to listOf(""), "en" to listOf(" (band)", " (singer)", " (musician)", " (American band)", " (British band)"),
        )
        for ((lang, sfx) in tries) {
            val left = names.filter { it !in found }
            if (left.isEmpty()) break
            val titles = LinkedHashMap<String, String>()
            for (n in left) for (s in sfx) titles[n + s] = n
            pages(lang, titles).forEach { (n, f) -> if (n !in found) found[n] = f }
        }
        // Wikidata：国籍（P27）・出身国（P495）
        val countries = HashMap<String, List<String>>()
        val qids = found.values.mapNotNull { it.qid }.distinct()
        for (batch in qids.chunked(50)) {
            val e = get("https://www.wikidata.org/w/api.php?format=json&formatversion=2&action=wbgetentities&props=claims&ids=" + batch.joinToString("|")).optJSONObject("entities") ?: continue
            for (id in batch) {
                val claims = e.optJSONObject(id)?.optJSONObject("claims") ?: continue
                countries[id] = listOf("P27", "P495").flatMap { p ->
                    val a = claims.optJSONArray(p) ?: return@flatMap emptyList<String>()
                    (0 until a.length()).mapNotNull { a.getJSONObject(it).optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id") }
                }.distinct()
            }
        }
        val out = HashMap<String, String>()
        for (n in names) {
            val f = found[n]
            if (f == null) { out[n] = "?"; continue }
            val cs = f.qid?.let { countries[it] }.orEmpty().ifEmpty {
                // Wikidata に国が無い：カテゴリ名（「日本のロック・バンド」「American rock singers」など）から
                f.cats.flatMap { c -> catCountry.filter { (p, _) -> c.startsWith(p) }.map { it.second } }.distinct()
            }
            out[n] = if (cs.isEmpty()) "?" else cs.joinToString(",")
        }
        return out
    }
}
