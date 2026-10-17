package jp.tokan.bitperfect

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** CD のアルバム情報（曲名など）。 */
data class DiscInfo(
    val album: String,
    val albumArtist: String,
    val year: String,
    val titles: Map<Int, String>,   // トラック番号 → 曲名
    val artists: Map<Int, String>,  // トラック番号 → アーティスト（アルバムと同じなら省略可）
    val source: String,             // "MusicBrainz" / "CD-TEXT"
    val releaseId: String = "",
    val discNumber: Int = 0,
    val discTotal: Int = 0,
    val coverUrl: String = "",      // ジャケットの画像（MusicBrainz 以外で見つけたとき）
)

/**
 * MusicBrainz（誰でも編集できる音楽データベース、https）でディスクの曲名を調べる。
 * 送るのはディスクの目次から計算した ID だけ。
 */
object MusicBrainz {
    private const val UA = "TokanPlayer/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )"

    /** 音楽トラックだけの目次（CD-EXTRA のデータトラックは除き、終わりをその手前にする）。 */
    private fun audioPart(toc: CdToc): Triple<List<CdTrack>, Int, Int> {
        val audio = toc.tracks.filter { it.audio }
        val last = audio.last()
        val dataAfter = toc.tracks.firstOrNull { !it.audio && it.number > last.number }
        val leadout = if (dataAfter != null) dataAfter.lba - 11400 else toc.leadout
        return Triple(audio, last.number, leadout)
    }

    /** MusicBrainz の Disc ID（目次の SHA-1 を独自の Base64 で）。 */
    fun discId(toc: CdToc): String {
        val (audio, last, leadout) = audioPart(toc)
        val sb = StringBuilder()
        sb.append("%02X".format(audio.first().number)).append("%02X".format(last)).append("%08X".format(leadout + 150))
        for (n in 1..99) sb.append("%08X".format(audio.firstOrNull { it.number == n }?.let { it.lba + 150 } ?: 0))
        val sha = MessageDigest.getInstance("SHA-1").digest(sb.toString().toByteArray(Charsets.US_ASCII))
        return android.util.Base64.encodeToString(sha, android.util.Base64.NO_WRAP)
            .replace('+', '.').replace('/', '_').replace('=', '-')
    }

    private fun tocParam(toc: CdToc): String {
        val (audio, last, leadout) = audioPart(toc)
        return (listOf(audio.first().number, last, leadout + 150) + audio.map { it.lba + 150 }).joinToString("+")
    }

    /** ディスクを照会（いちばん確からしい盤）。見つからなければ null。通信できなければ例外。 */
    fun lookup(toc: CdToc): DiscInfo? = lookupAll(toc).firstOrNull()

    /** 各曲の長さ（秒）：目次から。 */
    private fun lengths(toc: CdToc): List<Double> {
        val (audio, _, leadout) = audioPart(toc)
        return audio.mapIndexed { i, t -> ((audio.getOrNull(i + 1)?.lba ?: leadout) - t.lba) / 75.0 }
    }

    /**
     * 盤の曲の長さが、このディスクの目次と合っているか（合わなければ別の CD）。
     * 戻り値：各曲のずれの最大（秒）。曲数が違えば null。
     */
    private fun mismatch(medium: JSONObject, mine: List<Double>): Double? {
        val tr = medium.optJSONArray("tracks") ?: return null
        if (tr.length() != mine.size) return null
        var worst = 0.0
        for (i in 0 until tr.length()) {
            val ms = tr.getJSONObject(i).optLong("length", 0L).takeIf { it > 0 } ?: tr.getJSONObject(i).optJSONObject("recording")?.optLong("length", 0L) ?: 0L
            if (ms <= 0) continue // 長さの記録が無い曲は比べない
            worst = maxOf(worst, kotlin.math.abs(ms / 1000.0 - mine[i]))
        }
        return worst
    }

    /**
     * ディスクを照会し、候補の盤を確からしい順に（最大 5 件）。
     *  1. このディスクの ID（目次から計算）が登録された盤 ＝ 確実
     *  2. ID が登録されていない古い CD などで MusicBrainz が「目次が似ている」として返す盤は、
     *     曲数が同じで、どの曲も長さのずれが 3 秒以内のものだけ（似ているだけの別のアルバムを除く）
     */
    fun lookupAll(toc: CdToc): List<DiscInfo> {
        val id = discId(toc)
        val url = "https://musicbrainz.org/ws/2/discid/$id?toc=${tocParam(toc)}&cdstubs=no&inc=artist-credits+recordings&fmt=json"
        val json = get(url) ?: return emptyList()
        val releases = json.optJSONArray("releases") ?: return emptyList()
        if (releases.length() == 0) return emptyList()
        val list = (0 until releases.length()).map { releases.getJSONObject(it) }
        fun hasDisc(r: JSONObject) = r.optJSONArray("media")?.let { m -> (0 until m.length()).any { i -> m.getJSONObject(i).optJSONArray("discs")?.let { d -> (0 until d.length()).any { d.getJSONObject(it).optString("id") == id } } == true } } == true
        val mine = lengths(toc)
        // 盤 → 合う面（ディスク）とずれ
        val fit = HashMap<JSONObject, Pair<Int, Double>>()
        for (r in list) {
            val media = r.optJSONArray("media") ?: continue
            var best: Pair<Int, Double>? = null
            for (i in 0 until media.length()) {
                val m = media.getJSONObject(i)
                val exact = m.optJSONArray("discs")?.let { d -> (0 until d.length()).any { d.getJSONObject(it).optString("id") == id } } == true
                val mm = mismatch(m, mine)
                val score = if (exact) 0.0 else mm ?: continue
                if (best == null || score < best.second) best = i to score
            }
            if (best != null) fit[r] = best
        }
        val exact = list.filter { hasDisc(it) }
        val cands = if (exact.isNotEmpty()) exact else list.filter { (fit[it]?.second ?: 99.0) <= 3.0 }
        if (cands.isEmpty()) return emptyList()
        val ja = I18n.lang == "ja"
        val pref = if (ja) "JP" else ""
        // 「Pseudo-Release」は別の文字（ローマ字など）に書き直した版。本来の盤を優先し、日本語表示なら日本語の文字で書かれた盤を優先
        fun script(r: JSONObject) = r.optJSONObject("text-representation")?.optString("script").orEmpty()
        val sorted = cands.sortedWith(
            compareBy<JSONObject> { if (exact.isNotEmpty()) 0.0 else ((fit[it]?.second ?: 9.0) * 2).toInt().toDouble() } // 似た盤は長さの合う順（0.5 秒刻み）
                .thenByDescending { !it.optString("status").equals("Pseudo-Release", true) }
                .thenByDescending { ja && script(it) in setOf("Jpan", "Hira", "Kana", "Hani", "Hrkt") }
                .thenByDescending { it.optString("country") == pref }
                .thenByDescending { !(ja && script(it) == "Latn") }
        )
        // 同じ曲名・アーティストになる盤（再発盤など）は 1 つにまとめる
        val out = ArrayList<DiscInfo>(); val seen = HashSet<String>()
        names.clear()
        for (rel in sorted) {
            if (out.size >= 5) break
            if (ja) japaneseNames(rel, list)
            val info = toInfo(rel, toc, id, fit[rel]?.first, exact.isNotEmpty())
            val key = info.album + "\u0001" + info.albumArtist + "\u0001" + info.titles.toSortedMap().values.joinToString("|")
            if (seen.add(key)) out += info
        }
        return out
    }

    private fun toInfo(rel: JSONObject, toc: CdToc, id: String, mediumIndex: Int?, exact: Boolean): DiscInfo {
        val media = rel.optJSONArray("media") ?: JSONArray()
        val audioCount = toc.tracks.count { it.audio }
        var medium: JSONObject? = mediumIndex?.let { media.optJSONObject(it) }
        var discNo = mediumIndex?.let { medium?.optInt("position", it + 1) } ?: 0
        if (medium == null) for (i in 0 until media.length()) {
            val m = media.getJSONObject(i)
            if (m.optInt("track-count") == audioCount) { medium = m; discNo = m.optInt("position", i + 1); break }
        }
        val albumArtist = credit(rel.optJSONArray("artist-credit"))
        val titles = HashMap<Int, String>(); val artists = HashMap<Int, String>()
        val audio = toc.tracks.filter { it.audio }
        medium?.optJSONArray("tracks")?.let { tr ->
            for (i in 0 until tr.length()) {
                val t = tr.getJSONObject(i)
                val no = audio.getOrNull(t.optInt("position", i + 1) - 1)?.number ?: continue
                titles[no] = t.optString("title")
                artists[no] = credit(t.optJSONArray("artist-credit")).ifEmpty { albumArtist }
            }
        }
        return DiscInfo(
            album = rel.optString("title"), albumArtist = albumArtist, year = rel.optString("date").take(4),
            titles = titles, artists = artists, source = if (exact) "MusicBrainz" else "MusicBrainz*", releaseId = rel.optString("id"),
            discNumber = if (media.length() > 1) discNo else 0, discTotal = if (media.length() > 1) media.length() else 0,
        )
    }

    /** Cover Art Archive の表ジャケット（500px の JPEG）。なければ null。 */
    fun cover(releaseId: String): ByteArray? {
        if (releaseId.isEmpty()) return null
        return runCatching {
            val c = open("https://coverartarchive.org/release/$releaseId/front-500")
            try { if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null } finally { c.disconnect() }
        }.getOrNull()
    }

    /** アーティスト ID → 表示に使う名前（日本語表示のとき、ローマ字の表記を日本語の表記に置き換える）。 */
    private val names = HashMap<String, String>()
    private val japanese = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]")

    /**
     * クレジットがローマ字のアーティストについて、日本語の名前を調べる。
     * アーティスト本来の名前が日本語ならそれを、無ければ日本語（ja）の別名を使う。1 秒 1 回の決まりを守って問い合わせる。
     */
    private fun japaneseNames(rel: JSONObject, all: List<JSONObject>) {
        val ids = LinkedHashMap<String, String>() // ID → クレジット上の名前
        fun collect(a: JSONArray?) { if (a != null) for (i in 0 until a.length()) { val o = a.getJSONObject(i); o.optJSONObject("artist")?.optString("id")?.takeIf { it.isNotEmpty() }?.let { ids.putIfAbsent(it, o.optString("name")) } } }
        collect(rel.optJSONArray("artist-credit"))
        rel.optJSONArray("media")?.let { m -> for (i in 0 until m.length()) m.getJSONObject(i).optJSONArray("tracks")?.let { t -> for (j in 0 until t.length()) collect(t.getJSONObject(j).optJSONArray("artist-credit")) } }
        var asked = 0
        for ((id, credited) in ids) {
            if (japanese.containsMatchIn(credited)) continue
            // 同じディスクの別の盤で日本語のクレジットがあればそれを使う（問い合わせ不要）
            val other = all.asSequence().flatMap { r -> sequenceOf(r.optJSONArray("artist-credit")) }.filterNotNull()
                .flatMap { a -> (0 until a.length()).asSequence().map { a.getJSONObject(it) } }
                .firstOrNull { it.optJSONObject("artist")?.optString("id") == id && japanese.containsMatchIn(it.optString("name")) }?.optString("name")
            if (other != null) { names[id] = other; continue }
            if (asked >= 5) continue
            if (asked++ > 0) Thread.sleep(1100)
            val a = runCatching { get("https://musicbrainz.org/ws/2/artist/$id?inc=aliases&fmt=json") }.getOrNull() ?: continue
            val name = a.optString("name")
            val alias = a.optJSONArray("aliases")?.let { al -> (0 until al.length()).map { al.getJSONObject(it) } }
                ?.filter { it.optString("locale").startsWith("ja") && it.optString("type") != "Search hint" }
                ?.sortedByDescending { it.optBoolean("primary") }?.firstOrNull()?.optString("name")
            when {
                japanese.containsMatchIn(name) -> names[id] = name
                alias != null && japanese.containsMatchIn(alias) -> names[id] = alias
            }
        }
    }

    private fun credit(a: JSONArray?): String {
        if (a == null) return ""
        return (0 until a.length()).joinToString("") { val o = a.getJSONObject(it)
            (o.optJSONObject("artist")?.optString("id")?.let { names[it] } ?: o.optString("name")) + o.optString("joinphrase") }
    }

    private fun open(url: String): HttpURLConnection {
        Lan.require(url)
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 15000
            setRequestProperty("User-Agent", UA); setRequestProperty("Accept", "application/json")
        }
    }

    private fun get(url: String): JSONObject? {
        val c = open(url)
        try {
            return when (c.responseCode) {
                200 -> JSONObject(c.inputStream.bufferedReader().readText())
                404 -> null
                else -> throw java.io.IOException("MusicBrainz: HTTP ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }
}
