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

    /** ライブラリのアーティストを裏で Wikidata に問い合わせる（調べたことのある名前は飛ばす）。 */
    fun prefetch(ctx: Context, all: List<Track>) {
        val app = ctx.applicationContext
        load(app)
        if (worker?.isAlive == true || running) return
        val names = all.flatMap { listOfNotNull(it.artist, it.albumArtist) }.map { it.trim() }
            .filter { it.length >= 2 && !Regex("(?i)various|unknown|オムニバス|v\\.a\\.").containsMatchIn(it) }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
            .filter { synchronized(known) { key(it) !in known } }
        pending = names.size
        if (names.isEmpty()) return
        running = true
        worker = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            DiagLog.add("bg", "artist country check started (${names.size} artists)")
            var n = 0
            for (name in names) {
                while (RipService.driveBusy) Thread.sleep(5000)
                val r = runCatching { lookup(name) }.getOrElse { null } ?: continue // 通信の失敗は覚えない（次回やり直す）
                synchronized(known) { known[key(name)] = r }
                n++; checked++; pending--
                if (n % 20 == 0) { save(app); version.value++ }
            }
            save(app); running = false; pending = 0; version.value++
            DiagLog.add("bg", "artist country check finished ($n artists)")
        }.apply { isDaemon = true; start() }
    }

    private fun wd(params: String): org.json.JSONObject? {
        CoverArt.throttle("wiki", if (PlayerEngine.btPlaying) 1200 else 150)
        return CoverArt.json("https://www.wikidata.org/w/api.php?format=json&formatversion=2&$params")
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** "JP" / "XX" / "?"。通信できなければ例外。 */
    private fun lookup(name: String): String {
        val k = key(name)
        val ids = LinkedHashSet<String>()
        for (lang in listOf("en", "ja")) {
            val s = wd("action=wbsearchentities&language=$lang&uselang=$lang&type=item&limit=7&search=" + enc(name)) ?: throw java.io.IOException("wikidata")
            val arr = s.optJSONArray("search") ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val label = o.optString("label"); val match = o.optJSONObject("match")?.optString("text").orEmpty()
                if (key(label) == k || key(match) == k) ids += o.optString("id")
            }
        }
        if (ids.isEmpty()) return "?"
        val e = wd("action=wbgetentities&props=claims&ids=" + ids.take(8).joinToString("|"))?.optJSONObject("entities") ?: throw java.io.IOException("wikidata")
        for (id in ids) {
            val claims = e.optJSONObject(id)?.optJSONObject("claims") ?: continue
            // 人（職業 P106・活動開始 P2031）かバンド（結成 P571＋ジャンル P136）の項目だけ。アルバム・曲・映画（同名が多い）は除く
            val person = claims.has("P106") || claims.has("P2031")
            val group = claims.has("P571") && claims.has("P136") && !claims.has("P577")
            if (!person && !group) continue
            val countries = listOf("P27", "P495").flatMap { p ->
                val a = claims.optJSONArray(p) ?: return@flatMap emptyList<String>()
                (0 until a.length()).mapNotNull { a.getJSONObject(it).optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id") }
            }
            if (countries.isEmpty()) continue
            return countries.distinct().joinToString(",")
        }
        return "?"
    }
}
