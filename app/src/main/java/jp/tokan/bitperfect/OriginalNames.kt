package jp.tokan.bitperfect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer

/**
 * 日本語（カタカナ・邦題）で登録された欧米の歌手名・曲名を、英語名・原題に直す。
 *  歌手名：MusicBrainz の歌手の別名（日本語表記）から本来の名前
 *  曲名：
 *   1. 曲名の中に原題が書かれていれば（「ダンシング・シスター (I'm In The Mood For Dancing)」）それ
 *   2. 同じ日本盤が MusicBrainz にあれば、その曲の元の録音の名前（原題）
 *   3. iTunes の日本のストアの同じアルバムを、アメリカのストアで引いた曲名
 *   4. その歌手の、長さがほぼ同じ録音（読み方が近いもの）＝要確認
 *  Wikipedia・Wikidata（古い歌手に強い）も使う：
 *   歌手名：日本語版 Wikipedia の歌手の記事 → 英語版の記事名
 *   曲名：Wikidata の曲（日本語名が同じで、歌手が同じもの）の英語名／日本語版の曲の記事 → 英語版の記事名／
 *        歌手の記事・ディスコグラフィの「邦題（原題）」「原題（邦題：〜）」の書き方
 */
object OriginalNames {
    private val jp = Regex("[\\p{IsHiragana}\\p{IsKatakana}\\p{IsHan}]")
    fun japanese(s: String?) = s != null && jp.containsMatchIn(s)
    private fun latin(s: String) = s.isNotBlank() && !jp.containsMatchIn(s)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    data class Proposal(val track: Track, val title: String?, val artist: String?, val source: String, val sure: Boolean)

    // ---------------------------------------------------------------- 歌手名

    private val artistCache = HashMap<String, Pair<String, String>?>() // 日本語名 → (英語名, MusicBrainz の ID)

    /** 日本語の歌手名 → 英語名（と ID）。分からなければ null。 */
    fun englishArtist(name: String): Pair<String, String>? {
        if (!japanese(name)) return null
        synchronized(artistCache) { if (name in artistCache) return artistCache[name] }
        val r = runCatching {
            val q = "alias:\"${name.replace("\"", "")}\" OR artist:\"${name.replace("\"", "")}\""
            CoverArt.throttle("mb", 1100)
            val arr = CoverArt.json("https://musicbrainz.org/ws/2/artist?query=${enc(q)}&limit=8&fmt=json")?.optJSONArray("artists") ?: return@runCatching null
            val want = CoverMatch.norm(name)
            (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optInt("score") >= 80 }.firstNotNullOfOrNull { a ->
                val n = a.optString("name")
                val al = a.optJSONArray("aliases")?.let { x -> (0 until x.length()).map { x.getJSONObject(it).optString("name") } }.orEmpty()
                val hit = al.any { CoverMatch.norm(it) == want } || CoverMatch.norm(a.optString("sort-name")) == want
                // 本来の名前がラテン文字の歌手だけ（日本人の歌手は対象外）
                if (hit && latin(n)) n to a.optString("id") else null
            }
        }.getOrNull()
        synchronized(artistCache) { artistCache[name] = r }
        return r
    }

    // ---------------------------------------------------------------- Wikipedia・Wikidata

    private fun wiki(lang: String, params: String): JSONObject? {
        CoverArt.throttle("wiki", 150)
        return CoverArt.json("https://$lang.wikipedia.org/w/api.php?format=json&formatversion=2&$params")
    }

    private fun wikidata(params: String): JSONObject? {
        CoverArt.throttle("wiki", 150)
        return CoverArt.json("https://www.wikidata.org/w/api.php?format=json&formatversion=2&$params")
    }

    /** 英語版の記事名から「(band)」「(singer)」「(song)」「(John Denver song)」などを除く。 */
    private fun stripQualifier(t: String) = t.replace(Regex("\\s*\\([^()]*\\)\\s*$"), "").trim()

    private val musicianCat = Regex("歌手|バンド|ミュージシャン|音楽グループ|シンガー|グループ|演奏家|作曲家|デュオ|トリオ|アイドル|ラッパー")

    /** 日本語版 Wikipedia の歌手の記事：(記事名, 英語版の記事名（英語名）, Wikidata の ID)。歌手の記事でなければ null。 */
    data class WikiArtist(val jaTitle: String, val en: String?, val qid: String?)
    private val wikiArtistCache = HashMap<String, WikiArtist?>()

    fun wikiArtist(name: String): WikiArtist? {
        synchronized(wikiArtistCache) { if (name in wikiArtistCache) return wikiArtistCache[name] }
        val r = runCatching {
            val j = wiki("ja", "action=query&redirects=1&prop=langlinks|pageprops|categories&lllang=en&ppprop=wikibase_item|disambiguation&cllimit=max&clshow=!hidden&titles=" + enc(name)) ?: return@runCatching null
            val p = j.optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0) ?: return@runCatching null
            if (p.optBoolean("missing") || p.optJSONObject("pageprops")?.has("disambiguation") == true) return@runCatching null
            val cats = p.optJSONArray("categories")?.let { c -> (0 until c.length()).map { c.getJSONObject(it).optString("title") } }.orEmpty()
            if (cats.none { musicianCat.containsMatchIn(it) }) return@runCatching null
            val en = p.optJSONArray("langlinks")?.optJSONObject(0)?.optString("title")?.let(::stripQualifier)?.takeIf { latin(it) }
            WikiArtist(p.optString("title"), en, p.optJSONObject("pageprops")?.optString("wikibase_item")?.takeIf { it.isNotEmpty() })
        }.getOrNull()
        synchronized(wikiArtistCache) { wikiArtistCache[name] = r }
        return r
    }

    /** 歌手の記事・ディスコグラフィの文章から「邦題 → 原題」の組。 */
    private val pairCache = HashMap<String, List<Pair<String, String>>>()

    private fun articlePairs(wa: WikiArtist): List<Pair<String, String>> {
        synchronized(pairCache) { pairCache[wa.jaTitle]?.let { return it } }
        val out = ArrayList<Pair<String, String>>()
        runCatching {
            val titles = listOf(wa.jaTitle, wa.jaTitle + "のディスコグラフィ", wa.jaTitle + "の作品", wa.jaTitle + "の楽曲一覧")
            val j = wiki("ja", "action=query&redirects=1&prop=revisions&rvprop=content&rvslots=main&titles=" + enc(titles.joinToString("|"))) ?: return@runCatching
            val pages = j.optJSONObject("query")?.optJSONArray("pages") ?: return@runCatching
            val en = "([A-Za-z0-9][A-Za-z0-9 ,'’!?&.\\-:/]{1,80}?)"
            val ja = "([^「」（）()\\n]{1,60}?)"
            val pats = listOf(
                // 「邦題」（原題：Original） ／ 「邦題」(Original)
                Regex("「$ja」\\s*[（(]\\s*(?:原題\\s*[:：]?\\s*)?[\"“]?$en[\"”]?\\s*[)）]") to false,
                // 「Original」（邦題：「邦題」） ／ "Original"（邦題「邦題」）
                Regex("[「\"“]$en[」\"”]\\s*[（(]\\s*邦題\\s*[:：]?\\s*「?$ja」?\\s*[)）]") to true,
                // Original（邦題：邦題）
                Regex("$en\\s*[（(]\\s*邦題\\s*[:：]\\s*「?$ja」?\\s*[)）]") to true,
            )
            for (i in 0 until pages.length()) {
                val text = ThemeSongs.cleanWiki(pages.getJSONObject(i).optJSONArray("revisions")?.optJSONObject(0)?.optJSONObject("slots")?.optJSONObject("main")?.optString("content").orEmpty())
                for ((re, enFirst) in pats) for (m in re.findAll(text)) {
                    val a = m.groupValues[1].trim(); val b = m.groupValues[2].trim()
                    val (jp, orig) = if (enFirst) b to a else a to b
                    if (japanese(jp) && latin(orig) && orig.any { it.isLetter() }) out += jp to orig
                }
            }
        }
        synchronized(pairCache) { pairCache[wa.jaTitle] = out }
        return out
    }

    /** Wikidata：日本語名がこの曲名で、歌い手がこの歌手（Wikidata の ID）の曲の英語名。 */
    private fun wikidataTitle(title: String, artistQid: String): String? {
        val s = wikidata("action=wbsearchentities&language=ja&uselang=ja&type=item&limit=10&search=" + enc(title)) ?: return null
        val ids = s.optJSONArray("search")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("id") } }.orEmpty().filter { it.isNotEmpty() }
        if (ids.isEmpty()) return null
        val e = wikidata("action=wbgetentities&props=labels|claims&languages=en|ja&ids=" + ids.joinToString("|")) ?: return null
        val ents = e.optJSONObject("entities") ?: return null
        for (id in ids) {
            val o = ents.optJSONObject(id) ?: continue
            val jaLabel = o.optJSONObject("labels")?.optJSONObject("ja")?.optString("value").orEmpty()
            if (!ThemeSongs.sameTitle(jaLabel, title)) continue
            val claims = o.optJSONObject("claims") ?: continue
            // 歌い手（P175）・作詞作曲者（P86・P676）のどれかがこの歌手
            val people = listOf("P175", "P86", "P676").flatMap { p ->
                claims.optJSONArray(p)?.let { a -> (0 until a.length()).mapNotNull { a.getJSONObject(it).optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id") } }.orEmpty()
            }
            if (artistQid !in people) continue
            val en = o.optJSONObject("labels")?.optJSONObject("en")?.optString("value").orEmpty()
            if (latin(en)) return en
        }
        return null
    }

    /** 日本語版の曲の記事（「邦題」「邦題 (歌手の曲)」）→ 英語版の記事名、または記事名そのものが原題。歌手の曲であることを分類で確かめる。 */
    private fun wikiSongArticle(title: String, wa: WikiArtist): String? {
        val base = Regex("\\s*[(（][^()（）]*[)）]\\s*$").replace(title, "").trim().ifEmpty { title }
        val cands = listOf(base, "$base (${wa.jaTitle}の曲)", "$base (${wa.jaTitle}の楽曲)", "$base (曲)")
        val j = wiki("ja", "action=query&redirects=1&prop=langlinks|categories|pageprops&lllang=en&cllimit=max&clshow=!hidden&ppprop=disambiguation|wikibase_item&titles=" + enc(cands.joinToString("|"))) ?: return null
        val pages = j.optJSONObject("query")?.optJSONArray("pages") ?: return null
        val an = CoverMatch.norm(wa.jaTitle)
        for (i in 0 until pages.length()) {
            val p = pages.getJSONObject(i)
            if (p.optBoolean("missing") || p.optJSONObject("pageprops")?.has("disambiguation") == true) continue
            val cats = p.optJSONArray("categories")?.let { c -> (0 until c.length()).map { c.getJSONObject(it).optString("title") } }.orEmpty()
            if (cats.none { CoverMatch.norm(it).contains(an) }) continue // その歌手の曲の記事だけ
            val t = stripQualifier(p.optString("title"))
            if (latin(t)) return t
            p.optJSONArray("langlinks")?.optJSONObject(0)?.optString("title")?.let(::stripQualifier)?.takeIf { latin(it) }?.let { return it }
        }
        return null
    }

    /** 英語名 → MusicBrainz の歌手の ID（名前が完全に同じ人の中で最も確からしい人）。 */
    private fun mbidOf(name: String): String? {
        CoverArt.throttle("mb", 1100)
        val arr = CoverArt.json("https://musicbrainz.org/ws/2/artist?query=${enc("artist:\"" + name.replace("\"", "") + "\"")}&limit=5&fmt=json")?.optJSONArray("artists") ?: return null
        return (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optInt("score") >= 95 && CoverMatch.norm(it.optString("name")) == CoverMatch.norm(name) }?.optString("id")
    }

    // ---------------------------------------------------------------- 曲名

    /** 曲名の中の原題（「邦題 (Original Title)」「邦題 ～Original Title～」など）。 */
    fun embedded(title: String): String? {
        val m = Regex("[(（～〜~\\[［「]\\s*([A-Za-z][^()（）～〜~\\[\\]［］「」]{2,})\\s*[)）～〜~\\]］」]\\s*$").find(title) ?: return null
        val o = m.groupValues[1].trim()
        if (Regex("(?i)^(remaster|live|mono|stereo|single|version|edit|mix|tv size|instrumental|bonus|demo|original|ver\\.?)").containsMatchIn(o)) return null
        return o
    }

    /** カタカナ → ローマ字（読みの比べ用。長音・小さい文字はおおまかに）。 */
    private fun romaji(s: String): String {
        val t = Normalizer.normalize(s, Normalizer.Form.NFKC).map { c -> if (c in 'ぁ'..'ゖ') (c + 0x60) else c }.joinToString("")
        val map = mapOf(
            "キャ" to "kya", "キュ" to "kyu", "キョ" to "kyo", "シャ" to "sha", "シュ" to "shu", "ショ" to "sho", "チャ" to "cha", "チュ" to "chu", "チョ" to "cho",
            "ニャ" to "nya", "ニュ" to "nyu", "ニョ" to "nyo", "ヒャ" to "hya", "ヒュ" to "hyu", "ヒョ" to "hyo", "ミャ" to "mya", "ミュ" to "myu", "ミョ" to "myo",
            "リャ" to "rya", "リュ" to "ryu", "リョ" to "ryo", "ギャ" to "gya", "ギュ" to "gyu", "ギョ" to "gyo", "ジャ" to "ja", "ジュ" to "ju", "ジョ" to "jo",
            "ビャ" to "bya", "ビュ" to "byu", "ビョ" to "byo", "ピャ" to "pya", "ピュ" to "pyu", "ピョ" to "pyo", "ティ" to "ti", "ディ" to "di", "トゥ" to "tu", "ドゥ" to "du",
            "ファ" to "fa", "フィ" to "fi", "フェ" to "fe", "フォ" to "fo", "ウィ" to "wi", "ウェ" to "we", "ウォ" to "wo", "ヴァ" to "va", "ヴィ" to "vi", "ヴ" to "vu", "ヴェ" to "ve", "ヴォ" to "vo",
            "シェ" to "she", "ジェ" to "je", "チェ" to "che", "イェ" to "ye", "デュ" to "dyu", "テュ" to "tyu",
        )
        val single = "アaイiウuエeオoカkaキkiクkuケkeコkoサsaシshiスsuセseソsoタtaチchiツtsuテteトtoナnaニniヌnuネneノnoハhaヒhiフfuヘheホho" +
            "マmaミmiムmuメmeモmoヤyaユyuヨyoラraリriルruレreロroワwaヲoンnガgaギgiグguゲgeゴgoザzaジjiズzuゼzeゾzoダdaヂjiヅzuデdeドdo" +
            "バbaビbiブbuベbeボboパpaピpiプpuペpeポpoァaィiゥuェeォoャyaュyuョyo"
        val one = HashMap<Char, String>()
        var i = 0
        while (i < single.length) { val k = single[i]; var j = i + 1; while (j < single.length && single[j].isLowerCase() && single[j] in 'a'..'z') j++; one[k] = single.substring(i + 1, j); i = j }
        val sb = StringBuilder(); var k = 0
        while (k < t.length) {
            val two = if (k + 1 < t.length) t.substring(k, k + 2) else ""
            when {
                two in map -> { sb.append(map[two]); k += 2 }
                t[k] == 'ッ' -> { k++ } // 促音は次の子音を重ねるが、比べるだけなので省く
                t[k] == 'ー' -> { k++ }
                one.containsKey(t[k]) -> { sb.append(one[t[k]]); k++ }
                t[k].isLetterOrDigit() -> { sb.append(t[k].lowercaseChar()); k++ }
                else -> { k++ }
            }
        }
        return sb.toString()
    }

    /** 英語の曲名と読みの近さ（0〜1）：ローマ字にした邦題と、英語の子音の並びを比べる。 */
    private fun soundLike(jpTitle: String, en: String): Double {
        fun skel(x: String) = x.lowercase().filter { it in 'a'..'z' }.replace(Regex("[aeiouy]+"), "")
            .replace("ph", "f").replace("ck", "k").replace("c", "k").replace("q", "k").replace("x", "ks").replace("l", "r").replace("v", "b").replace("w", "")
            .replace(Regex("(.)\\1+"), "$1")
        val a = skel(romaji(jpTitle)); val b = skel(en)
        if (a.length < 2 || b.length < 2) return 0.0
        fun bi(x: String) = x.windowed(2).toList()
        val ba = bi(a); val bb = bi(b).toMutableList()
        var common = 0
        for (g in ba) { val ix = bb.indexOf(g); if (ix >= 0) { common++; bb.removeAt(ix) } }
        return 2.0 * common / (ba.size + bi(b).size)
    }

    private fun secs(t: Track) = t.durationMs / 1000.0

    /** 選んだ曲を調べて、直す候補を作る。progress(済んだ数, 全体)。 */
    fun lookup(tracks: List<Track>, rules: Map<String, String>, progress: (Int, Int) -> Unit): List<Proposal> {
        val todo = tracks.filter { japanese(it.title) || japanese(it.artist) || japanese(it.albumArtist) }
        val out = ArrayList<Proposal>()
        val titleOf = HashMap<Track, Pair<String, String>>() // 曲 → (原題, 出どころ)
        val guessed = HashSet<Track>()
        var done = 0
        val groups = todo.groupBy { (it.album ?: "") + "\u0001" + (it.albumArtist ?: it.artist ?: "") }
        val total = todo.size
        for ((_, g) in groups) {
            val jpArtist = g.firstNotNullOfOrNull { t -> listOfNotNull(t.albumArtist, t.artist).firstOrNull { japanese(it) } }
            val wa = jpArtist?.let { wikiArtist(NameRules.apply(rules, it)) ?: wikiArtist(it) }
            val en = jpArtist?.let { englishArtist(NameRules.apply(rules, it)) ?: englishArtist(it) }
                ?: wa?.en?.let { e -> e to (runCatching { mbidOf(e) }.getOrNull() ?: "") }
            val enName = en?.first ?: g.firstNotNullOfOrNull { t -> listOfNotNull(t.albumArtist, t.artist).firstOrNull { latin(it) } }
            // 1. 曲名の中の原題
            for (t in g) embedded(t.title ?: "")?.let { titleOf[t] = it to "title" }
            val rest = { g.filter { japanese(it.title) && it !in titleOf } }
            // Wikipedia・Wikidata：歌手の記事の「邦題（原題）」、Wikidata の曲、日本語版の曲の記事
            if (wa != null && rest().isNotEmpty()) {
                val pairs = runCatching { articlePairs(wa) }.getOrDefault(emptyList())
                for (t in rest()) pairs.firstOrNull { ThemeSongs.sameTitle(it.first, t.title ?: "") }?.let { titleOf[t] = it.second to "Wikipedia" }
                for (t in rest()) {
                    val title = t.title ?: continue
                    (wa.qid?.let { q -> runCatching { wikidataTitle(title, q) }.getOrNull() }?.let { it to "Wikidata" }
                        ?: runCatching { wikiSongArticle(title, wa) }.getOrNull()?.let { it to "Wikipedia" })?.let { titleOf[t] = it }
                }
            }
            // 2. MusicBrainz の同じ日本盤 → 元の録音の名前
            if (rest().isNotEmpty() && !g.first().album.isNullOrBlank()) runCatching { mbRelease(g, enName, jpArtist, titleOf) }
            // 3. iTunes（日本のストアのアルバム → アメリカのストアの曲名）
            if (rest().isNotEmpty() && !g.first().album.isNullOrBlank()) runCatching { itunes(g, jpArtist ?: enName ?: "", titleOf) }
            // 4. その歌手の、長さがほぼ同じ録音（読みが近いもの）
            if (en != null && en.second.isNotEmpty()) for (t in rest()) runCatching { byDuration(t, en.second)?.let { titleOf[t] = it to "MusicBrainz"; guessed += t } }
            for (t in g) {
                val newTitle = titleOf[t]?.first?.takeIf { japanese(t.title) && it != t.title }
                val newArtist = en?.first?.takeIf { japanese(t.artist) }
                if (newTitle != null || newArtist != null)
                    out += Proposal(t, newTitle, newArtist, titleOf[t]?.second ?: "MusicBrainz", sure = newTitle == null || t !in guessed)
                done++; progress(done, total)
            }
        }
        return out
    }

    private fun mbRelease(g: List<Track>, enName: String?, jpArtist: String?, titleOf: HashMap<Track, Pair<String, String>>) {
        val album = g.first().album ?: return
        val q = "release:\"${album.replace("\"", "")}\"" + (listOfNotNull(enName, jpArtist).takeIf { it.isNotEmpty() }?.joinToString(" OR ", " AND (", ")") { "artist:\"${it.replace("\"", "")}\"" } ?: "")
        CoverArt.throttle("mb", 1100)
        val r = CoverArt.json("https://musicbrainz.org/ws/2/release?query=${enc(q)}&limit=5&fmt=json")?.optJSONArray("releases") ?: return
        for (i in 0 until minOf(r.length(), 3)) {
            val id = r.getJSONObject(i).optString("id")
            CoverArt.throttle("mb", 1100)
            val rel = CoverArt.json("https://musicbrainz.org/ws/2/release/$id?inc=recordings&fmt=json") ?: continue
            val media = rel.optJSONArray("media") ?: continue
            var hits = 0
            for (m in 0 until media.length()) {
                val med = media.getJSONObject(m)
                val disc = med.optInt("position", m + 1)
                val tr = med.optJSONArray("tracks") ?: continue
                for (k in 0 until tr.length()) {
                    val o = tr.getJSONObject(k)
                    val rec = o.optJSONObject("recording") ?: continue
                    val orig = rec.optString("title"); if (!latin(orig)) continue
                    val pos = o.optInt("position", k + 1); val len = o.optLong("length") / 1000.0
                    // この盤の曲：曲名が同じ、または同じ番号で長さが合う
                    val t = g.firstOrNull { x -> x !in titleOf && ThemeSongs.sameTitle(x.title ?: "", o.optString("title")) }
                        ?: g.firstOrNull { x -> x !in titleOf && x.trackNo == pos && (x.discNo == 0 || x.discNo == disc) && (len <= 0 || kotlin.math.abs(secs(x) - len) <= 4) }
                        ?: continue
                    titleOf[t] = orig to "MusicBrainz"; hits++
                }
            }
            if (hits > 0) return
        }
    }

    private fun itunes(g: List<Track>, artist: String, titleOf: HashMap<Track, Pair<String, String>>) {
        val album = g.first().album ?: return
        CoverArt.throttle("apple", 3000)
        val r = CoverArt.json("https://itunes.apple.com/search?term=${enc("$artist $album".trim())}&entity=album&limit=10&country=JP")?.optJSONArray("results") ?: return
        for (i in 0 until minOf(r.length(), 4)) {
            val a = r.getJSONObject(i)
            if (!CoverMatch.variants(a.optString("collectionName")).any { it in CoverMatch.variants(album) }) continue
            CoverArt.throttle("apple", 3000)
            val songs = CoverArt.json("https://itunes.apple.com/lookup?id=${a.optLong("collectionId")}&entity=song&country=US")?.optJSONArray("results") ?: continue
            var hits = 0
            for (k in 0 until songs.length()) {
                val s = songs.getJSONObject(k)
                if (s.optString("wrapperType") != "track") continue
                val name = s.optString("trackName"); if (!latin(name)) continue
                val pos = s.optInt("trackNumber"); val disc = s.optInt("discNumber", 1); val len = s.optLong("trackTimeMillis") / 1000.0
                val t = g.firstOrNull { x -> x !in titleOf && x.trackNo == pos && (x.discNo == 0 || x.discNo == disc) && (len <= 0 || kotlin.math.abs(secs(x) - len) <= 4) } ?: continue
                titleOf[t] = name.replace(Regex("\\s*[(\\[](\\d{4} )?Remaster(ed)?( \\d{4})?( Version)?[)\\]]", RegexOption.IGNORE_CASE), "") to "iTunes"; hits++
            }
            if (hits > 0) return
        }
    }

    /** その歌手の録音のうち、長さが ±3 秒で、読みがいちばん近いもの（近いものが無ければ null）。 */
    private fun byDuration(t: Track, arid: String): String? {
        val ms = t.durationMs; if (ms <= 0) return null
        val q = "arid:$arid AND dur:[${ms - 3000} TO ${ms + 3000}]"
        CoverArt.throttle("mb", 1100)
        val arr = CoverArt.json("https://musicbrainz.org/ws/2/recording?query=${enc(q)}&limit=40&fmt=json")?.optJSONArray("recordings") ?: return null
        val names = (0 until arr.length()).map { arr.getJSONObject(it).optString("title") }.filter { latin(it) }.distinct()
        val jpTitle = t.title ?: return null
        val best = names.maxByOrNull { soundLike(jpTitle, it) } ?: return null
        return best.takeIf { soundLike(jpTitle, it) >= 0.45 || names.size == 1 }
    }
}

/** 一覧の 1 行（選ぶか・直した曲名・歌手名を変えるか）。 */
private class OriginalItem(val p: OriginalNames.Proposal) {
    var on by mutableStateOf(p.sure)
    var title by mutableStateOf(p.title ?: "")
    var artistOn by mutableStateOf(p.artist != null)
}

/**
 * 英語名・原題に直す画面：選んだ曲を調べ、直す候補を一覧にする（チェックを外した曲・項目は変えない。曲名はその場で直せる）。
 */
@Composable
fun OriginalNamesScreen(lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val tracks = remember { TagSession.tracks.filter(TagEditor::editable) }
    var done by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var searching by remember { mutableStateOf(true) }
    val rows = remember { mutableStateListOf<OriginalItem>() }
    var albumArtistToo by remember { mutableStateOf(true) }
    var keepRule by remember { mutableStateOf(true) }
    val saver = rememberTagSaver(lvm) { r ->
        notify(if (r.failed.isEmpty()) I18n.f("Updated {0}", countLabel(r.ok, "song")) else I18n.f("Updated {0}; {1} failed: {2}", countLabel(r.ok, "song"), r.failed.size, r.failed.first().second))
        if (r.failed.isEmpty()) nav.back()
    }
    LaunchedEffect(Unit) {
        val rules = NameRules.load(ctx)
        val list = withContext(Dispatchers.IO) { runCatching { OriginalNames.lookup(tracks, rules) { d, t -> done = d; total = t } }.getOrDefault(emptyList()) }
        rows.clear(); rows.addAll(list.map { OriginalItem(it) }); searching = false
    }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("English names and original titles", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("For Western artists registered in Japanese: artist names come from MusicBrainz; original titles from the title itself, MusicBrainz and iTunes. Items marked “check” were guessed from the song length and how the title sounds.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (searching) {
                Text(if (total > 0) I18n.f("Looking up… {0} / {1}", done, total) else tr("Looking up…"), style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (rows.isEmpty()) Text("Nothing to change: no Japanese names of Western artists were found, or no English names were found for them.",
                style = MaterialTheme.typography.bodyMedium)
        }
        HorizontalDivider(Modifier.padding(top = 8.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(rows, key = { it.p.track.uri.toString() }) { r ->
                val t = r.p.track
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.Top) {
                    Checkbox(r.on, { r.on = it })
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        androidx.compose.material3.Text(t.displayTitle + "  ·  " + t.displayArtist, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (r.p.title != null) OutlinedTextField(r.title, { r.title = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = r.on,
                            label = { Text(tr("Title") + " · " + r.p.source + if (!r.p.sure) " · " + tr("check") else "") })
                        if (r.p.artist != null) Row(Modifier.clickable(enabled = r.on) { r.artistOn = !r.artistOn }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(r.artistOn, { r.artistOn = it }, enabled = r.on)
                            androidx.compose.material3.Text(tr("Artist") + " → " + r.p.artist, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                HorizontalDivider()
            }
        }
        SaveProgress(saver)
        Surface(tonalElevation = 3.dp) {
            Column(Modifier.padding(horizontal = 8.dp)) {
                if (rows.any { it.p.artist != null }) {
                    Row(Modifier.fillMaxWidth().clickable { albumArtistToo = !albumArtistToo }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(albumArtistToo, { albumArtistToo = it }); Text("Also change the album artist")
                    }
                    Row(Modifier.fillMaxWidth().clickable { keepRule = !keepRule }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(keepRule, { keepRule = it }); Text("Use the English name for future CD imports too")
                    }
                }
                val n = rows.count { it.on && (it.title.isNotBlank() || it.artistOn) }
                Button(enabled = !searching && !saver.busy && n > 0, modifier = Modifier.fillMaxWidth().padding(8.dp), onClick = {
                    val jobs = rows.filter { it.on }.mapNotNull { r ->
                        val t = r.p.track
                        val title = r.p.title?.let { r.title.trim().ifEmpty { null } }
                        val artist = if (r.artistOn) r.p.artist else null
                        val aa = if (artist != null && albumArtistToo && (t.albumArtist == null || t.albumArtist == t.artist || OriginalNames.japanese(t.albumArtist))) artist else null
                        if (title == null && artist == null) null else t to TagChange(title = title, artist = artist, albumArtist = aa)
                    }
                    if (keepRule) rows.filter { it.on && it.artistOn && it.p.artist != null }.groupBy { it.p.artist!! }
                        .forEach { (en, rs) -> NameRules.add(ctx, rs.flatMap { listOfNotNull(it.p.track.artist, it.p.track.albumArtist) }.filter { OriginalNames.japanese(it) }.distinct(), en) }
                    saver.start(jobs)
                }) { Text(I18n.f("Change {0}", countLabel(n, "song"))) }
            }
        }
    }
}
