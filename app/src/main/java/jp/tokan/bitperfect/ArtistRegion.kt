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
    private val voices = HashMap<String, String>()  // 名前 → 声（"M" 男声 / "F" 女声 / "X" 混声 / "I" インスト、",AI" 付きは AI の判定）/ "?"（分からない）
    private fun vfile(ctx: Context) = java.io.File(ctx.filesDir, "artist_voice.json")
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
        runCatching { val o = org.json.JSONObject(vfile(ctx).readText()); o.keys().forEach { k -> voices[k] = o.getString(k) } }
    }

    private fun save(ctx: Context) = synchronized(known) {
        runCatching { file(ctx).writeText(org.json.JSONObject(known as Map<*, *>).toString()) }
        runCatching { vfile(ctx).writeText(org.json.JSONObject(voices as Map<*, *>).toString()) }
    }

    /** 声（版 170〜）："M" 男声 / "F" 女声 / "X" 混声 / "I" インスト。null＝まだ調べていない、""＝分からない。 */
    fun voice(ctx: Context, name: String): String? {
        load(ctx)
        val v = synchronized(known) { voices[key(name)] } ?: return null
        return if (v == "?") "" else v.removeSuffix(",AI")
    }

    /** Wikidata の国（国籍・出身国の ID）。null＝まだ調べていない、空＝見つからない。 */
    fun countries(ctx: Context, name: String): List<String>? {
        load(ctx)
        val v = synchronized(known) { known[key(name)] } ?: return null
        return if (v == "?") emptyList() else v.split(',').filter { it.isNotEmpty() && it != "AI" }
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
            .filter { synchronized(known) { key(it) !in known || key(it) !in voices } }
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
                synchronized(known) { r.forEach { (nm, cv) -> known[key(nm)] = cv.first; voices[key(nm)] = cv.second } }
                n += r.size; checked += r.size; pending = (pending - r.size).coerceAtLeast(0)
                save(app); version.value++
            }
            // Wikipedia・Wikidata で見つからなかった名前は、AI に国を聞く（鍵があり、設定でオンのとき）
            if (AiClient.available(app) && AiClient.useFor(app, "playlists")) {
                runCatching { askAi(app, names) }.onFailure { DiagLog.add("bg", "artist country by AI failed: $it") }
                runCatching { askAiVoice(app, names) }.onFailure { DiagLog.add("bg", "artist voice by AI failed: $it") }
            }
            save(app); running = false; pending = 0; version.value++
            DiagLog.add("bg", "artist country check finished ($n artists, ${failures} failed requests)")
        }.apply { isDaemon = true; start() }
    }

    /** 国の ISO 2 文字 → Wikidata の ID（日本・アジア・英語圏の判定に使う国。それ以外は「その他の国」）。 */
    private val iso = mapOf("JP" to "Q17", "US" to "Q30", "GB" to "Q145", "CA" to "Q16", "AU" to "Q408", "IE" to "Q27", "NZ" to "Q664",
        "KR" to "Q884", "KP" to "Q423", "CN" to "Q148", "TW" to "Q865", "HK" to "Q8646", "PH" to "Q928", "TH" to "Q869", "ID" to "Q252",
        "VN" to "Q881", "MY" to "Q833", "SG" to "Q334", "IN" to "Q668", "MN" to "Q711", "DE" to "Q183", "FR" to "Q142", "IT" to "Q38",
        "ES" to "Q29", "SE" to "Q34", "NO" to "Q20", "DK" to "Q35", "FI" to "Q33", "NL" to "Q55", "BE" to "Q31", "BR" to "Q155", "MX" to "Q96",
        "JM" to "Q766", "IS" to "Q189", "AT" to "Q40", "CH" to "Q39", "PT" to "Q45", "GR" to "Q41", "RU" to "Q159", "PL" to "Q36")

    /** AI で国を判定したアーティスト（記録・表示で Wikidata と区別する）。 */
    fun byAi(ctx: Context, name: String): Boolean { load(ctx); return synchronized(known) { known[key(name)] }?.endsWith(",AI") == true }

    /** 見つからなかった（"?"）名前を 80 人ずつ AI に聞く。答えは国の 2 文字（分からなければ空）。 */
    private fun askAi(ctx: Context, names: List<String>) {
        val unknown = names.filter { synchronized(known) { known[key(it)] } == "?" }
        var got = 0
        for (chunk in unknown.chunked(80)) {
            val prompt = "For each music artist below, give the ISO 3166-1 alpha-2 code of the country the artist is from " +
                "(for a band, where it was formed). If you are not sure who the artist is, give an empty string. " +
                "Reply with a JSON array of codes in the same order only.\n" + org.json.JSONArray(chunk).toString()
            val arr = AiClient.array(AiClient.text(ctx, prompt, "artist countries")) ?: break
            synchronized(known) {
                for (i in chunk.indices) {
                    val code = arr.optString(i).trim().uppercase().takeIf { it.length == 2 } ?: continue
                    known[key(chunk[i])] = (iso[code] ?: "QX$code") + ",AI"; got++
                }
            }
        }
        if (unknown.isNotEmpty()) DiagLog.add("bg", "artist country by AI: $got of ${unknown.size} not found on Wikipedia")
    }

    /** 声が分からなかった名前を 80 人ずつ AI に聞く（メインのボーカルの性別。インストは I）。 */
    private fun askAiVoice(ctx: Context, names: List<String>) {
        val unknown = names.filter { synchronized(known) { voices[key(it)] } == "?" }
        var got = 0
        for (chunk in unknown.chunked(80)) {
            val prompt = "For each music artist below, give the gender of the lead vocalist: \"M\" (male), \"F\" (female), " +
                "\"X\" (male and female lead vocals), or \"I\" (instrumental, no vocals). If you are not sure who the artist is, give an empty string. " +
                "Reply with a JSON array of codes in the same order only.\n" + org.json.JSONArray(chunk).toString()
            val arr = AiClient.array(AiClient.text(ctx, prompt, "artist voices")) ?: break
            synchronized(known) {
                for (i in chunk.indices) {
                    val c = arr.optString(i).trim().uppercase().takeIf { it in setOf("M", "F", "X", "I") } ?: continue
                    voices[key(chunk[i])] = "$c,AI"; got++
                }
            }
        }
        if (unknown.isNotEmpty()) DiagLog.add("bg", "artist voice by AI: $got of ${unknown.size}")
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
                    setRequestProperty("User-Agent", "Tuneingam/1.1 (https://github.com/gots005252-pixel/bitperfect-music-player)")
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

    private val catVoice = listOf("女性歌手" to "F", "女性アイドル" to "F", "ガールズバンド" to "F", "女性ボーカル" to "F", "女性シンガー" to "F", "女性ラッパー" to "F",
        "男性歌手" to "M", "男性アイドル" to "M", "男性ボーカル" to "M", "男性シンガー" to "M", "男性ラッパー" to "M",
        "women singers" to "F", "female singers" to "F", "girl groups" to "F", "women rappers" to "F", "female-fronted" to "F",
        "male singers" to "M", "boy bands" to "M", "male rappers" to "M")
    private fun sex(q: String) = when (q) { "Q6581097", "Q2449503" -> "M"; "Q6581072", "Q1052281" -> "F"; else -> null }

    /** 名前 → (国（"Q30,Q145" など）／"?"、声（M/F/X）／"?")。通信できなければ例外。 */
    private fun lookupBatch(names: List<String>): Map<String, Pair<String, String>> {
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
        val sexOf = HashMap<String, String>(); val members = HashMap<String, List<String>>(); val singer = HashSet<String>()
        fun ids(claims: org.json.JSONObject, p: String): List<String> { val a = claims.optJSONArray(p) ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.getJSONObject(it).optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id")?.takeIf { s -> s.isNotEmpty() } } }
        val qids = found.values.mapNotNull { it.qid }.distinct()
        for (batch in qids.chunked(50)) {
            val e = get("https://www.wikidata.org/w/api.php?format=json&formatversion=2&action=wbgetentities&props=claims&ids=" + batch.joinToString("|")).optJSONObject("entities") ?: continue
            for (id in batch) {
                val claims = e.optJSONObject(id)?.optJSONObject("claims") ?: continue
                // 声：本人の性別（P21）。グループはメンバー（P527）を後で調べる
                ids(claims, "P21").firstNotNullOfOrNull { sex(it) }?.let { sexOf[id] = it }
                members[id] = ids(claims, "P527")
                countries[id] = listOf("P27", "P495").flatMap { p ->
                    val a = claims.optJSONArray(p) ?: return@flatMap emptyList<String>()
                    (0 until a.length()).mapNotNull { a.getJSONObject(it).optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id") }
                }.distinct()
            }
        }
        // グループのメンバーの性別と、歌手（P106＝歌手・ボーカリスト）かどうか
        for (batch in members.values.flatten().distinct().filter { it !in sexOf }.take(400).chunked(50)) {
            val e = get("https://www.wikidata.org/w/api.php?format=json&formatversion=2&action=wbgetentities&props=claims&ids=" + batch.joinToString("|")).optJSONObject("entities") ?: continue
            for (id in batch) {
                val claims = e.optJSONObject(id)?.optJSONObject("claims") ?: continue
                ids(claims, "P21").firstNotNullOfOrNull { sex(it) }?.let { sexOf[id] = it }
                if (ids(claims, "P106").any { it == "Q177220" || it == "Q2643890" }) singer += id
            }
        }
        fun voiceOf(f: Found): String {
            f.qid?.let { q -> sexOf[q]?.let { return it } }
            val ms = f.qid?.let { members[it] }.orEmpty()
            val vs = ms.filter { it in singer }.ifEmpty { ms }.mapNotNull { sexOf[it] }
            if (vs.isNotEmpty()) { val fs = vs.count { it == "F" }.toDouble() / vs.size; return if (fs >= 0.67) "F" else if (fs <= 0.33) "M" else "X" }
            return f.cats.firstNotNullOfOrNull { c -> catVoice.firstOrNull { (w, _) -> c.contains(w, ignoreCase = true) }?.second } ?: "?"
        }
        val out = HashMap<String, Pair<String, String>>()
        for (n in names) {
            val f = found[n]
            if (f == null) { out[n] = "?" to "?"; continue }
            val cs = f.qid?.let { countries[it] }.orEmpty().ifEmpty {
                // Wikidata に国が無い：カテゴリ名（「日本のロック・バンド」「American rock singers」など）から
                f.cats.flatMap { c -> catCountry.filter { (p, _) -> c.startsWith(p) }.map { it.second } }.distinct()
            }
            out[n] = (if (cs.isEmpty()) "?" else cs.joinToString(",")) to voiceOf(f)
        }
        return out
    }
}
