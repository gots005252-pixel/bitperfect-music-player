package jp.tokan.bitperfect

import java.text.Normalizer

/**
 * ジャケット画像の候補がアルバムに合うかの判定（ネットにつながない部分）。
 * 表記の小さな違い（全角半角・大文字小文字・記号・「(Remastered)」「Disc 1」など）は無視し、
 * 似ている度合い（0〜1）で比べる。
 */
object CoverMatch {
    /** 比べる・検索するのに邪魔な飾り（括弧の中の版の説明、ディスク番号など）を外す。 */
    fun cleanTitle(s: String): String {
        var t = Normalizer.normalize(s, Normalizer.Form.NFKC)
        // 括弧書き：版・リマスター・ディスク番号などの説明なら外す（中身が曲名の一部のこともあるので、説明らしいものだけ）
        val note = Regex("(?i)(remaster|deluxe|edition|expanded|anniversary|bonus|version|ver\\.|disc|cd ?\\d|limited|special|初回|限定|通常|盤|生産|リマスター|デラックス|完全|記念|仕様)")
        t = t.replace(Regex("[\\(\\[【〔（｛\\{<＜〈《][^\\)\\]】〕）｝\\}>＞〉》]*[\\)\\]】〕）｝\\}>＞〉》]")) { m -> if (note.containsMatchIn(m.value)) " " else m.value }
        t = t.replace(Regex("(?i)\\s*[-–—:/]\\s*(\\d{4} )?(remaster(ed)?|deluxe|expanded).*$"), "")
        t = t.replace(Regex("(?i)\\s*(disc|cd|disk)\\s*\\d+\\s*$"), "")
        return t.trim().ifEmpty { s.trim() }
    }

    /** 比べるための形（記号・空白をなくし小文字に）。 */
    fun norm(s: String): String = Normalizer.normalize(cleanTitle(s), Normalizer.Form.NFKC).lowercase()
        .replace(Regex("^the\\s+"), "").replace(Regex("[\\s\\p{P}\\p{S}]"), "")

    /** 似ている度合い 0〜1（同じ＝1、片方を含む＝0.85〜、それ以外は編集距離）。 */
    fun sim(a: String, b: String): Double {
        val x = norm(a); val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val (s, l) = if (x.length <= y.length) x to y else y to x
        // 片方を含む：含む部分が長いほど高く（「Best」と「Best of …」のように短い名前で高くならないよう）
        if (l.contains(s) && s.length >= 2) return 0.6 + 0.38 * s.length / l.length
        val d = lev(x, y)
        return 1.0 - d.toDouble() / maxOf(x.length, y.length)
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

    private val various = Regex("(?i)^(various( artists)?|v\\.?a\\.?|オムニバス|ヴァリアス.*|コンピレーション)$")

    /** アーティストの似ている度合い。名前の統一ルール（ローマ字→漢字など）も考える。 */
    fun artistSim(cand: String, artist: String, rules: Map<String, String>): Double {
        if (artist.isBlank()) return 0.0
        if (various.matches(cand.trim()) && various.matches(artist.trim())) return 1.0
        val c2 = NameRules.apply(rules, cand)
        return maxOf(sim(cand, artist), sim(c2, artist), sim(cand, NameRules.apply(rules, artist)))
    }

    enum class Level { NONE, WEAK, STRONG }

    /**
     * 合う度合い：STRONG＝そのまま使ってよい、WEAK＝間違っているかもしれない（「要確認」に残す）。
     * アルバム名・アーティスト名に加え、曲数・発売年が分かれば食い違いを確かめる。
     *  - 手元の曲数が候補の盤の曲数より多い → 別の盤（STRONG にしない）
     *  - 発売年が 3 年以上違う → 再発盤や別の盤かもしれない（STRONG にしない）
     */
    fun level(
        title: String, candArtist: String, album: String, artist: String, rules: Map<String, String>,
        localTracks: Int = 0, localYear: Int = 0, candTracks: Int = 0, candYear: Int = 0,
    ): Pair<Level, Double> {
        val t = sim(title, album)
        val a = artistSim(candArtist, artist, rules)
        var score = t * 2 + a
        val tracksBad = candTracks > 0 && localTracks > candTracks + 1
        // 年の違いは、曲数まで一致していれば再発盤（同じジャケットが多い）とみなして問わない
        val yearBad = candYear > 0 && localYear > 0 && kotlin.math.abs(candYear - localYear) > 2 && !(candTracks > 0 && candTracks == localTracks)
        if (candTracks > 0 && localTracks > 0) score += if (candTracks == localTracks) 0.3 else if (tracksBad) -0.5 else 0.0
        if (candYear > 0 && localYear > 0) score += if (candYear == localYear) 0.2 else if (yearBad) -0.3 else 0.0
        var lv = when {
            artist.isBlank() -> if (t >= 0.95) Level.WEAK else Level.NONE
            t >= 0.9 && a >= 0.8 -> Level.STRONG
            t >= 0.75 && a >= 0.9 -> Level.WEAK                 // 同じアーティストの似た名前の盤
            t >= 0.95 && norm(album).length >= 6 -> Level.WEAK  // 名前が長く一致：アーティストの表記違い（ローマ字と漢字など）かも
            else -> Level.NONE
        }
        if (lv == Level.STRONG && (tracksBad || yearBad)) lv = Level.WEAK
        if (tracksBad && t < 0.9) lv = Level.NONE
        return lv to score
    }
}
