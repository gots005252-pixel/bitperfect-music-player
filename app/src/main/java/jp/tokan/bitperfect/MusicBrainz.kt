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

    /** ディスクを照会。見つからなければ null。通信できなければ例外。 */
    fun lookup(toc: CdToc): DiscInfo? {
        val id = discId(toc)
        val url = "https://musicbrainz.org/ws/2/discid/$id?toc=${tocParam(toc)}&cdstubs=no&inc=artist-credits+recordings&fmt=json"
        val json = get(url) ?: return null
        val releases = json.optJSONArray("releases") ?: return null
        if (releases.length() == 0) return null
        // この Disc ID を含む盤を優先。日本語表示なら日本盤（JP）を優先
        val list = (0 until releases.length()).map { releases.getJSONObject(it) }
        fun hasDisc(r: JSONObject) = r.optJSONArray("media")?.let { m -> (0 until m.length()).any { i -> m.getJSONObject(i).optJSONArray("discs")?.let { d -> (0 until d.length()).any { d.getJSONObject(it).optString("id") == id } } == true } } == true
        val pref = if (I18n.lang == "ja") "JP" else ""
        val rel = list.sortedWith(compareByDescending<JSONObject> { hasDisc(it) }.thenByDescending { it.optString("country") == pref }).first()
        val media = rel.optJSONArray("media") ?: JSONArray()
        val audioCount = toc.tracks.count { it.audio }
        var medium: JSONObject? = null
        var discNo = 0
        for (i in 0 until media.length()) {
            val m = media.getJSONObject(i)
            val d = m.optJSONArray("discs")
            val match = d != null && (0 until d.length()).any { d.getJSONObject(it).optString("id") == id }
            if (match || (medium == null && m.optInt("track-count") == audioCount)) { medium = m; discNo = m.optInt("position", i + 1); if (match) break }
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
            titles = titles, artists = artists, source = "MusicBrainz", releaseId = rel.optString("id"),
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

    private fun credit(a: JSONArray?): String {
        if (a == null) return ""
        return (0 until a.length()).joinToString("") { val o = a.getJSONObject(it); o.optString("name") + o.optString("joinphrase") }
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
