package jp.tokan.bitperfect

import java.text.Normalizer

/**
 * ジャケット画像の候補がアルバムに合うかの判定（ネットにつながない部分）。
 *  - アーティスト：必ず一致させる（同じ人の別表記＝名前の統一ルール・MusicBrainz の別名は同じとみなす）
 *  - アルバム名：括弧・空白・ディスク番号・副題などの違いを吸収するため、いくつかの「削った形」を作り、
 *    いちばん近い組み合わせで比べる（冗長に比べて取りこぼしを減らす）
 */
object CoverMatch {
    private val open = "\\(\\[【〔（｛\\{<＜〈《「『"
    private val close = "\\)\\]】〕）｝\\}>＞〉》」』"
    private val bracket = Regex("[$open][^$close]*[$close]")
    private val disc = Regex("(?i)(\\b|^|\\s|[-_.])(disc|disk|cd|dvd|ディスク|枚目)\\s*[-_.#:]?\\s*\\d+\\b|\\b\\d+\\s*枚目")
    private val note = Regex("(?i)(remaster|deluxe|edition|expanded|anniversary|bonus|version|ver\\.|disc|disk|cd ?\\d|limited|special|初回|限定|通常|盤|生産|リマスター|デラックス|完全|記念|仕様|ハイレゾ|hi-?res|24bit|96khz|192khz|mqa|sacd|shm|blu-?spec)")

    /** 検索に使う形：版の説明の括弧・ディスク番号・「- Remastered」などを外す（曲名の一部の括弧は残す）。 */
    fun cleanTitle(s: String): String {
        var t = Normalizer.normalize(s, Normalizer.Form.NFKC)
        t = t.replace(bracket) { m -> if (note.containsMatchIn(m.value)) " " else m.value }
        t = t.replace(disc, " ")
        t = t.replace(Regex("(?i)\\s*[-–—:/]\\s*(\\d{4} )?(remaster(ed)?|deluxe|expanded|anniversary).*$"), "")
        t = t.replace(Regex("\\s+"), " ").trim().trim('-', '–', '—', ':', '/').trim()
        return t.ifEmpty { s.trim() }
    }

    /** もっと削った形：括弧の中身はすべて外し、「 - 」「:」の後ろ（副題）も外す。 */
    fun bareTitle(s: String): String {
        var t = cleanTitle(s).replace(bracket, " ")
        t = t.replace(Regex("\\s[-–—~〜]\\s.*$"), "").replace(Regex("\\s*[:：]\\s.*$"), "")
        return t.replace(Regex("\\s+"), " ").trim().ifEmpty { cleanTitle(s) }
    }

    /** 比べるための形：全角半角・大文字小文字・空白・記号の違いをなくす。ひらがなはカタカナに。「&」は and に。 */
    private fun flat(s: String): String {
        val t = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
            .replace("&", "and").replace(Regex("^the\\s+"), "")
            .replace(Regex("[\\s\\p{P}\\p{S}]"), "")
        val sb = StringBuilder(t.length)
        for (c in t) sb.append(if (c in 'ぁ'..'ゖ') (c + 0x60) else c)
        return sb.toString()
    }

    /** 名前の「削った形」いろいろ（空のものは除く）。 */
    fun variants(s: String): Set<String> =
        linkedSetOf(flat(s), flat(cleanTitle(s)), flat(bareTitle(s)), flat(s.replace(bracket, " ")), flat(s.replace(disc, " ")))
            .filter { it.isNotEmpty() }.toSet()

    fun norm(s: String): String = flat(cleanTitle(s))

    private fun baseSim(x: String, y: String): Double {
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val (s, l) = if (x.length <= y.length) x to y else y to x
        // 片方を含む：含む部分が長いほど高く（「Best」と「Best of …」のように短い名前で高くならないよう）
        if (l.contains(s) && s.length >= 2) return 0.6 + 0.38 * s.length / l.length
        return 1.0 - lev(x, y).toDouble() / maxOf(x.length, y.length)
    }

    /** 似ている度合い 0〜1。両方の「削った形」の組み合わせのうち、いちばん近いもの。 */
    fun sim(a: String, b: String): Double {
        var best = 0.0
        for (x in variants(a)) for (y in variants(b)) { best = maxOf(best, baseSim(x, y)); if (best == 1.0) return 1.0 }
        return best
    }

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    private val various = Regex("(?i)^(various( artists)?|v\\.?a\\.?|オムニバス|ヴァリアス.*|コンピレーション|omnibus)$")
    private val split = Regex("(?i)\\s*(\\bfeat\\.?|\\bft\\.|\\bfeaturing\\b|\\bwith\\b|\\bvs\\.?|\\bx\\b|&|＆|×|,|、|/|／|＋|\\+|;)\\s*")

    /** アクセント記号を外す（Beyoncé → Beyonce）。 */
    private fun noMarks(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    /** 並び順を問わない形（「Utada Hikaru」と「Hikaru Utada」を同じに）。2 語以上のときだけ。 */
    private fun orderFree(s: String): String? {
        val w = Normalizer.normalize(noMarks(s), Normalizer.Form.NFKC).lowercase().split(Regex("[\\s,・･.]+")).map { it.replace(Regex("[\\p{P}\\p{S}]"), "") }.filter { it.isNotEmpty() }
        return if (w.size >= 2) "#" + w.sorted().joinToString("|") else null
    }

    /**
     * アーティスト名の「形」いろいろ：そのまま／括弧を外した形と括弧の中の名前／アクセント記号なし／
     * 先頭の The・ザ を外した形／「Beatles, The」→「The Beatles」／並び順を問わない形／連名なら一人ずつ。
     */
    fun artistVariants(s0: String): Set<String> {
        val s = s0.trim()
        if (s.isEmpty()) return emptySet()
        val base = linkedSetOf(s, noMarks(s), s.replace(bracket, " ").trim())
        bracket.findAll(s).forEach { m -> base += m.value.drop(1).dropLast(1).replace(Regex("(?i)^\\s*(cv|vo|cast)\\s*[:：.]\\s*"), "").trim() }
        Regex("(?i)^(.*),\\s*(the|ザ)$").find(s)?.let { base += it.groupValues[2] + " " + it.groupValues[1] }
        Regex("^(.+?),\\s*(.+)$").find(s.replace(bracket, " ").trim())?.let { base += it.groupValues[2] + " " + it.groupValues[1] } // 「Utada, Hikaru」
        val out = LinkedHashSet<String>()
        for (b in base.filter { it.isNotBlank() }) {
            out += flat(b)
            out += flat(b.replace(Regex("(?i)^(the\\s+|ザ[・･\\s]?)"), ""))
            orderFree(b)?.let { out += it }
            // 連名：一人ずつ（2 文字以上）
            b.split(split).map { it.trim() }.filter { it.length >= 2 && it != b }.forEach { part ->
                out += "+" + flat(part)
            }
        }
        return out.filter { it.isNotEmpty() && it != "+" && it != "#" }.toSet()
    }

    /**
     * アーティストが一致するか（必ず一致させる）。names＝手元のアーティスト名（アルバムアーティスト・各曲のアーティスト）と、
     * 同じ人の別表記（名前の統一ルール・MusicBrainz の別名）。両方の「形」が 1 つでも同じなら一致。
     * 連名の一人どうしの一致も認める。表記の小さな揺れ（長い名前で 1〜2 文字の違い）も許す。
     */
    fun artistOk(cand: String, names: Collection<String>): Boolean {
        if (names.isEmpty() || cand.isBlank()) return false
        if (various.matches(cand.trim()) && names.any { various.matches(it.trim()) }) return true
        val cv = artistVariants(cand)
        val mv = names.flatMap { artistVariants(it) }.toSet()
        // 完全な形どうし（連名の一人「+」は、相手の完全な形か一人と一致すればよい）
        val cFull = cv.filter { !it.startsWith("+") }.toSet(); val cPart = cv.filter { it.startsWith("+") }.map { it.drop(1) }.toSet()
        val mFull = mv.filter { !it.startsWith("+") }.toSet(); val mPart = mv.filter { it.startsWith("+") }.map { it.drop(1) }.toSet()
        if (cFull.any { it in mFull }) return true
        if (cPart.any { it in mFull } || mPart.any { it in cFull }) return true
        if (cPart.isNotEmpty() && mPart.isNotEmpty() && cPart.any { it in mPart && it.length >= 3 }) return true
        // 小さな揺れ：6 文字以上で、8 文字ごとに 1 文字まで違ってよい
        for (x in cFull) for (y in mFull) {
            if (x.startsWith("#") || y.startsWith("#")) continue
            val l = maxOf(x.length, y.length)
            if (minOf(x.length, y.length) >= 6 && lev(x, y) <= maxOf(1, l / 8)) return true
        }
        return false
    }

    /** 手元のアーティスト名 → 同じ人とみなす名前の集まり（名前の統一ルールの両方向を含む）。 */
    fun artistNames(artist: String, rules: Map<String, String>, aliases: Collection<String> = emptyList()): Set<String> {
        if (artist.isBlank()) return emptySet()
        val canon = NameRules.apply(rules, artist)
        val out = linkedSetOf(artist, canon)
        rules.forEach { (k, v) -> if (v == canon || v == artist) out += k }
        out += aliases
        return out.filter { it.isNotBlank() }.toSet()
    }

    enum class Level { NONE, WEAK, STRONG }

    /**
     * 合う度合い：STRONG＝そのまま使ってよい、WEAK＝間違っているかもしれない（「要確認」に残す）。
     * アーティストが一致しない候補は使わない。アルバム名は「削った形」どうしで比べる。
     * 曲数・発売年が分かれば食い違いを確かめる（手元の曲数の方が多い→別の盤、年が大きく違う→要確認）。
     */
    fun level(
        title: String, candArtist: String, album: String, names: Collection<String>,
        localTracks: Int = 0, localYear: Int = 0, candTracks: Int = 0, candYear: Int = 0,
    ): Pair<Level, Double> {
        if (!artistOk(candArtist, names)) return Level.NONE to 0.0
        val t = sim(title, album)
        var score = t * 2
        val tracksBad = candTracks > 0 && localTracks > candTracks + 1
        // 年の違いは、曲数まで一致していれば再発盤（同じジャケットが多い）とみなして問わない
        val yearBad = candYear > 0 && localYear > 0 && kotlin.math.abs(candYear - localYear) > 2 && !(candTracks > 0 && candTracks == localTracks)
        if (candTracks > 0 && localTracks > 0) score += if (candTracks == localTracks) 0.3 else if (tracksBad) -0.5 else 0.0
        if (candYear > 0 && localYear > 0) score += if (candYear == localYear) 0.2 else if (yearBad) -0.3 else 0.0
        var lv = when {
            t >= 0.9 -> Level.STRONG
            t >= 0.75 -> Level.WEAK  // 同じアーティストの似た名前の盤
            else -> Level.NONE
        }
        if (lv == Level.STRONG && (tracksBad || yearBad)) lv = Level.WEAK
        if (tracksBad && t < 0.9) lv = Level.NONE
        return lv to score
    }
}
