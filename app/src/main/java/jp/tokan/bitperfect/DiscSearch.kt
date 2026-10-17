package jp.tokan.bitperfect

import org.json.JSONObject
import java.net.URLEncoder

/**
 * ディスクの ID で見つからない CD を、アーティスト名とアルバム名で探す。
 * 曲目の分かるデータベース（MusicBrainz・iTunes・Deezer）を名前で検索し、
 * 曲数が同じで、曲の長さがこのディスクとほぼ合う盤だけを候補にする（長さの合う順）。
 * Google・Amazon は曲目を取り出せる窓口が無いため、画面からブラウザで開いて見られるようにしている。
 */
object DiscSearch {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** 各曲の長さ（秒）：目次から。 */
    private fun lengths(toc: CdToc): List<Double> {
        val audio = toc.tracks.filter { it.audio }
        val last = audio.last()
        val dataAfter = toc.tracks.firstOrNull { !it.audio && it.number > last.number }
        val leadout = if (dataAfter != null) dataAfter.lba - 11400 else toc.leadout
        return audio.mapIndexed { i, t -> ((audio.getOrNull(i + 1)?.lba ?: leadout) - t.lba) / 75.0 }
    }

    private class Found(val info: DiscInfo, val diff: Double)

    /** 曲の長さのずれ（秒、各曲の最大）。曲数が違えば null。長さの分からない曲は比べない。 */
    private fun diff(secs: List<Double?>, mine: List<Double>): Double? {
        if (secs.size != mine.size) return null
        var worst = 0.0; var known = 0
        for (i in secs.indices) { val s = secs[i] ?: continue; known++; worst = maxOf(worst, kotlin.math.abs(s - mine[i])) }
        return if (known == 0) 5.0 else worst
    }

    private fun info(toc: CdToc, album: String, artist: String, year: String, titles: List<String>, artists: List<String>, source: String, cover: String, releaseId: String = ""): DiscInfo {
        val audio = toc.tracks.filter { it.audio }
        return DiscInfo(
            album = album, albumArtist = artist, year = year,
            titles = audio.mapIndexedNotNull { i, t -> titles.getOrNull(i)?.let { t.number to it } }.toMap(),
            artists = audio.mapIndexedNotNull { i, t -> artists.getOrNull(i)?.ifEmpty { artist }?.let { t.number to it } }.toMap(),
            source = source, releaseId = releaseId, coverUrl = cover,
        )
    }

    /**
     * ジャケットのバーコード（JAN・EAN・UPC）で探す：MusicBrainz・iTunes・Deezer に登録された同じバーコードの盤。
     * 曲数が同じものだけ（曲の長さも分かれば、合う順に）。
     */
    fun byBarcode(toc: CdToc, code: String): List<DiscInfo> {
        val mine = lengths(toc)
        val n = mine.size
        val out = ArrayList<Found>()
        val ja = I18n.lang == "ja"
        val codes = listOf(code, code.trimStart('0')).distinct() // UPC（12 桁）と EAN（13 桁、先頭 0）の違い
        // MusicBrainz
        runCatching {
            CoverArt.throttle("mb", 1100)
            val r = CoverArt.json("https://musicbrainz.org/ws/2/release?query=${enc(codes.joinToString(" OR ") { "barcode:$it" })}&limit=8&fmt=json")?.optJSONArray("releases") ?: return@runCatching
            for (i in 0 until minOf(r.length(), 5)) {
                val id = r.getJSONObject(i).optString("id")
                CoverArt.throttle("mb", 1100)
                val rel = CoverArt.json("https://musicbrainz.org/ws/2/release/$id?inc=recordings+artist-credits&fmt=json") ?: continue
                out += mbRelease(toc, rel, id, mine, 30.0)
            }
        }
        // iTunes（UPC で直接引ける）
        for (country in if (ja) listOf("JP", "US") else listOf("US", "JP")) for (c in codes) runCatching {
            CoverArt.throttle("apple", 3000)
            val t = CoverArt.json("https://itunes.apple.com/lookup?upc=$c&entity=song&country=$country")?.optJSONArray("results") ?: return@runCatching
            val all = (0 until t.length()).map { t.getJSONObject(it) }
            val a = all.firstOrNull { it.optString("wrapperType") == "collection" } ?: return@runCatching
            appleAlbum(toc, a, all, mine)?.let { out += it }
        }
        // Deezer
        for (c in codes) runCatching {
            CoverArt.throttle("deezer", 300)
            val full = CoverArt.json("https://api.deezer.com/album/upc:$c") ?: return@runCatching
            if (full.has("error")) return@runCatching
            deezerAlbum(toc, full, mine)?.let { out += it }
        }
        val seen = HashSet<String>()
        return out.filter { it.diff <= 30.0 }.sortedBy { it.diff }.map { it.info }
            .filter { seen.add(it.albumArtist.lowercase() + "\u0001" + it.titles.toSortedMap().values.joinToString("|").lowercase()) }.take(8)
    }

    private fun appleAlbum(toc: CdToc, a: JSONObject, all: List<JSONObject>, mine: List<Double>): Found? {
        val songs = all.filter { it.optString("wrapperType") == "track" }.sortedWith(compareBy<JSONObject> { it.optInt("discNumber") }.thenBy { it.optInt("trackNumber") })
        // 複数枚組：このディスクと曲数の合う面
        val discs = songs.groupBy { it.optInt("discNumber", 1) }.values.toList()
        var best: Found? = null
        for (d in discs.ifEmpty { listOf(songs) }) {
            val df = diff(d.map { s -> s.optLong("trackTimeMillis").takeIf { it > 0 }?.let { it / 1000.0 } }, mine) ?: continue
            if (best == null || df < best.diff) best = Found(info(toc, a.optString("collectionName"), a.optString("artistName"), a.optString("releaseDate").take(4),
                d.map { it.optString("trackName") }, d.map { it.optString("artistName") }, "iTunes", a.optString("artworkUrl100").replace("100x100bb", "600x600bb")), df)
        }
        return best
    }

    private fun deezerAlbum(toc: CdToc, full: JSONObject, mine: List<Double>): Found? {
        val tr = full.optJSONObject("tracks")?.optJSONArray("data") ?: return null
        val songs = (0 until tr.length()).map { tr.getJSONObject(it) }
        val d = diff(songs.map { s -> s.optInt("duration").takeIf { it > 0 }?.toDouble() }, mine) ?: return null
        return Found(info(toc, full.optString("title"), full.optJSONObject("artist")?.optString("name").orEmpty(), full.optString("release_date").take(4),
            songs.map { it.optString("title") }, songs.map { it.optJSONObject("artist")?.optString("name").orEmpty() }, "Deezer", full.optString("cover_xl")), d)
    }

    private fun credit(o: JSONObject?) = o?.optJSONArray("artist-credit")?.let { a -> (0 until a.length()).joinToString("") { a.getJSONObject(it).optString("name") + a.getJSONObject(it).optString("joinphrase") } }.orEmpty()

    /** MusicBrainz の盤：曲数の合う面（ずれが max 秒以内）。 */
    private fun mbRelease(toc: CdToc, rel: JSONObject, id: String, mine: List<Double>, max: Double): List<Found> {
        val media = rel.optJSONArray("media") ?: return emptyList()
        val out = ArrayList<Found>()
        for (m in 0 until media.length()) {
            val tr = media.getJSONObject(m).optJSONArray("tracks") ?: continue
            val songs = (0 until tr.length()).map { tr.getJSONObject(it) }
            val d = diff(songs.map { s -> s.optLong("length").takeIf { it > 0 }?.let { it / 1000.0 } }, mine) ?: continue
            if (d > max) continue
            out += Found(info(toc, rel.optString("title"), credit(rel), rel.optString("date").take(4),
                songs.map { it.optString("title") }, songs.map { credit(it) }, "MusicBrainz", "", id), d)
        }
        return out
    }

    /** 名前で探す。合う盤が無ければ空。 */
    fun search(toc: CdToc, artist: String, album: String): List<DiscInfo> {
        val mine = lengths(toc)
        val n = mine.size
        val out = ArrayList<Found>()
        val ja = I18n.lang == "ja"
        // iTunes（日本のストアは日本語の曲名が多い）
        for (country in if (ja) listOf("JP", "US") else listOf("US", "JP")) runCatching {
            CoverArt.throttle("apple", 3000)
            val r = CoverArt.json("https://itunes.apple.com/search?term=${enc("$artist $album".trim())}&entity=album&limit=15&country=$country")?.optJSONArray("results") ?: return@runCatching
            for (i in 0 until r.length()) {
                val a = r.getJSONObject(i)
                if (a.optInt("trackCount") != n) continue
                CoverArt.throttle("apple", 3000)
                val t = CoverArt.json("https://itunes.apple.com/lookup?id=${a.optLong("collectionId")}&entity=song&country=$country")?.optJSONArray("results") ?: continue
                val songs = (0 until t.length()).map { t.getJSONObject(it) }.filter { it.optString("wrapperType") == "track" }
                    .sortedWith(compareBy<JSONObject> { it.optInt("discNumber") }.thenBy { it.optInt("trackNumber") })
                val d = diff(songs.map { s -> s.optLong("trackTimeMillis").takeIf { it > 0 }?.let { it / 1000.0 } }, mine) ?: continue
                out += Found(info(toc, a.optString("collectionName"), a.optString("artistName"), a.optString("releaseDate").take(4),
                    songs.map { it.optString("trackName") }, songs.map { it.optString("artistName") }, "iTunes",
                    a.optString("artworkUrl100").replace("100x100bb", "600x600bb")), d)
            }
        }
        // Deezer
        runCatching {
            CoverArt.throttle("deezer", 300)
            val q = if (artist.isBlank()) album else "artist:\"${artist.replace("\"", "")}\" album:\"${album.replace("\"", "")}\""
            val r = CoverArt.json("https://api.deezer.com/search/album?q=${enc(q)}&limit=15")?.optJSONArray("data") ?: return@runCatching
            for (i in 0 until r.length()) {
                val a = r.getJSONObject(i)
                if (a.optInt("nb_tracks") != n) continue
                CoverArt.throttle("deezer", 300)
                val full = CoverArt.json("https://api.deezer.com/album/${a.optLong("id")}") ?: continue
                val tr = full.optJSONObject("tracks")?.optJSONArray("data") ?: continue
                val songs = (0 until tr.length()).map { tr.getJSONObject(it) }
                val d = diff(songs.map { s -> s.optInt("duration").takeIf { it > 0 }?.toDouble() }, mine) ?: continue
                out += Found(info(toc, full.optString("title"), full.optJSONObject("artist")?.optString("name").orEmpty(), full.optString("release_date").take(4),
                    songs.map { it.optString("title") }, songs.map { it.optJSONObject("artist")?.optString("name").orEmpty() }, "Deezer", full.optString("cover_xl")), d)
            }
        }
        // MusicBrainz（名前・曲数で検索 → 曲目）
        runCatching {
            val q = buildString {
                append("release:\"${album.replace("\"", "")}\"")
                if (artist.isNotBlank()) append(" AND artist:\"${artist.replace("\"", "")}\"")
                append(" AND tracks:$n")
            }
            CoverArt.throttle("mb", 1100)
            val r = CoverArt.json("https://musicbrainz.org/ws/2/release?query=${enc(q)}&limit=8&fmt=json")?.optJSONArray("releases") ?: return@runCatching
            for (i in 0 until minOf(r.length(), 5)) {
                val id = r.getJSONObject(i).optString("id")
                CoverArt.throttle("mb", 1100)
                val rel = CoverArt.json("https://musicbrainz.org/ws/2/release/$id?inc=recordings+artist-credits&fmt=json") ?: continue
                val media = rel.optJSONArray("media") ?: continue
                for (m in 0 until media.length()) {
                    val tr = media.getJSONObject(m).optJSONArray("tracks") ?: continue
                    val songs = (0 until tr.length()).map { tr.getJSONObject(it) }
                    val d = diff(songs.map { s -> s.optLong("length").takeIf { it > 0 }?.let { it / 1000.0 } }, mine) ?: continue
                    fun credit(o: JSONObject?) = o?.optJSONArray("artist-credit")?.let { a -> (0 until a.length()).joinToString("") { a.getJSONObject(it).optString("name") + a.getJSONObject(it).optString("joinphrase") } }.orEmpty()
                    out += Found(info(toc, rel.optString("title"), credit(rel), rel.optString("date").take(4),
                        songs.map { it.optString("title") }, songs.map { credit(it) }, "MusicBrainz", "", id), d)
                }
            }
        }
        // 長さが合うもの（各曲 5 秒以内）を、合う順に。同じ曲目はまとめる
        val seen = HashSet<String>()
        return out.filter { it.diff <= 5.0 }.sortedBy { it.diff }.map { it.info }
            .filter { seen.add(it.albumArtist.lowercase() + "\u0001" + it.titles.toSortedMap().values.joinToString("|").lowercase()) }.take(8)
    }
}
