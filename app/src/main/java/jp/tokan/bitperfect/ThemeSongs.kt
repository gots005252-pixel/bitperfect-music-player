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

    // ------------------------------------------------ タグから

    private val words = mapOf(
        "anime" to listOf("アニメ", "anime", "アニソン", "animation", "tvアニメ", "op", "ed", "オープニング", "エンディング", "opening", "ending", "主題歌"),
        "drama" to listOf("ドラマ", "drama", "日曜劇場", "連続テレビ小説", "朝ドラ", "月9", "大河", "主題歌", "テレビ"),
        "film" to listOf("映画", "劇場版", "movie", "film", "the movie", "soundtrack", "サウンドトラック", "ost", "original motion picture", "サントラ", "theme from", "love theme"),
    )

    private fun tagHit(t: Track, type: String): Boolean {
        val g = (t.genre ?: "").lowercase()
        val text = ((t.title ?: "") + " " + (t.album ?: "")).lowercase()
        fun has(k: String) = if (k.all { it.code < 0x2E80 }) Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(k) + "(?![\\p{L}\\p{N}])").containsMatchIn(text) else text.contains(k)
        return when (type) {
            "anime" -> g.contains("anime") || g.contains("アニメ") || g.contains("アニソン") ||
                listOf("アニメ", "anime", "アニソン", "tvアニメ", "オープニング", "エンディング").any(::has) ||
                // 「OP」「ED」だけでは曖昧なので、アニメ・主題歌・テーマと一緒のときだけ
                ((has("op") || has("ed") || has("opening") || has("ending")) && (has("テーマ") || has("theme") || has("主題歌")))
            "drama" -> g.contains("drama") || g.contains("ドラマ") || listOf("ドラマ", "drama", "日曜劇場", "連続テレビ小説", "朝ドラ", "月9", "大河ドラマ").any(::has)
            else -> (g.contains("soundtrack") || g.contains("サウンドトラック") || g.contains("film") || g.contains("movie")) && !g.contains("anime") ||
                listOf("映画", "劇場版", "movie", "the movie", "original motion picture", "motion picture", "サントラ", "サウンドトラック").any(::has)
        }
    }

    /** その種類の主題歌（曲 → 作品名。タグで見つけた曲は作品名なし）。 */
    fun find(ctx: Context, type: String, all: List<Track>): Pair<Map<Track, String>, Int> {
        val out = LinkedHashMap<Track, String>()
        // 曲名の「形」→ 曲（Wikidata の曲名を速く引くため）
        val index = HashMap<String, MutableList<Track>>()
        all.forEach { t -> CoverMatch.variants(t.displayTitle).forEach { v -> index.getOrPut(v) { ArrayList() } += t } }
        val rules = NameRules.load(ctx)
        val list = entries(ctx)
        for (e in list) {
            if (e.type != type) continue
            val hits = CoverMatch.variants(e.song).flatMap { index[it].orEmpty() }.distinct()
            for (t in hits) {
                // アーティストも一致するものだけ（歌い手が登録されていない曲は、曲名がほぼ同じでも使わない）
                if (e.performer.isBlank()) continue
                val names = listOfNotNull(t.artist, t.albumArtist).flatMap { CoverMatch.artistNames(it, rules) }
                if (CoverMatch.artistOk(e.performer, names)) out.putIfAbsent(t, e.work)
            }
        }
        val fromWiki = out.size
        all.filter { it !in out && tagHit(it, type) }.forEach { out[it] = "" }
        return out to fromWiki
    }
}
