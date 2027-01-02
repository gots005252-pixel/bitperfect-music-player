package jp.tokan.bitperfect.program

/** 原稿の読みを決める（Android非依存）。日付や助数詞はAIが間違えるため、規則で読む。 */
object Yomi {
    private val ONES = listOf("", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう")
    private val DAYS = ("ついたち ふつか みっか よっか いつか むいか なのか ようか ここのか とおか じゅういちにち じゅうににち じゅうさんにち じゅうよっか じゅうごにち じゅうろくにち じゅうしちにち じゅうはちにち じゅうくにち はつか " +
        "にじゅういちにち にじゅうににち にじゅうさんにち にじゅうよっか にじゅうごにち にじゅうろくにち にじゅうしちにち にじゅうはちにち にじゅうくにち さんじゅうにち さんじゅういちにち").split(" ")
    private val MONTHS = "いち に さん し ご ろく しち はち く じゅう じゅういち じゅうに".split(" ")
    private val THINGS = "ひとつ ふたつ みっつ よっつ いつつ むっつ ななつ やっつ ここのつ".split(" ")
    private val GEMINATE = mapOf("いち" to "いっ", "ろく" to "ろっ", "はち" to "はっ", "じゅう" to "じゅっ", "ひゃく" to "ひゃっ", "びゃく" to "びゃっ", "ぴゃく" to "ぴゃっ")

    // 音が変わる助数詞だけを扱う。変わらないもの（円、台など）は数字のまま渡す
    private val K = mapOf("か月" to "かげつ", "カ月" to "かげつ", "ヶ月" to "かげつ", "ヵ月" to "かげつ", "ケ月" to "かげつ", "か国" to "かこく", "カ国" to "かこく", "ヶ国" to "かこく", "ヵ国" to "かこく",
        "か所" to "かしょ", "カ所" to "かしょ", "ヶ所" to "かしょ", "ヵ所" to "かしょ", "か年" to "かねん", "カ年" to "かねん", "回" to "かい", "件" to "けん", "個" to "こ", "戸" to "こ", "階" to "かい", "校" to "こう")
    private val S = mapOf("歳" to "さい", "社" to "しゃ", "隻" to "せき", "冊" to "さつ", "棟" to "とう", "頭" to "とう", "点" to "てん", "店" to "てん", "丁目" to "ちょうめ", "センチ" to "センチ", "トン" to "トン")
    private val H = mapOf("本" to "ほん", "匹" to "ひき", "杯" to "はい", "票" to "ひょう", "泊" to "はく", "分" to "ふん")
    private val OTHER = listOf("年", "月", "日", "時", "人", "つ", "番", "対")

    private const val D = "[0-9０-９]"
    private val NUMBER = Regex("(?<![A-Za-zＡ-Ｚａ-ｚ0-9０-９.．,，:：\\-－])(?<![A-Za-z][ 　])($D+(?:[,，]$D{3})*(?:[.．]$D+)?(?:[万億兆](?:$D+(?:[,，]$D{3})*(?:[.．]$D+)?)?)*)" +
        "(?:(分の(?=$D)|" + (K.keys + S.keys + H.keys + OTHER).sortedByDescending { it.length }.joinToString("|") + ")|(?![A-Za-zＡ-Ｚａ-ｚ0-9０-９.．,，:：\\-－]))")
    private val KANJI_DATE = Regex("(?<![〇一二三四五六七八九十百千万数何])([〇一二三四五六七八九十]+)([年月日])(?![市町村月目本坂雨])")

    private fun small(n: Int): String {
        val t = n / 1000; val h = n / 100 % 10; val j = n / 10 % 10
        return (when (t) { 0 -> ""; 1 -> "せん"; 3 -> "さんぜん"; 8 -> "はっせん"; else -> ONES[t] + "せん" }) +
            (when (h) { 0 -> ""; 1 -> "ひゃく"; 3 -> "さんびゃく"; 6 -> "ろっぴゃく"; 8 -> "はっぴゃく"; else -> ONES[h] + "ひゃく" }) +
            (when (j) { 0 -> ""; 1 -> "じゅう"; else -> ONES[j] + "じゅう" }) + ONES[n % 10]
    }

    fun count(n: Long): String {
        if (n == 0L) return "ぜろ"
        val out = StringBuilder()
        for ((i, u) in listOf("ちょう", "おく", "まん", "").withIndex()) {
            var p = 1L; repeat(3 - i) { p *= 10_000 }
            val g = (n / p % 10_000).toInt()
            if (g == 0) continue
            val s = small(g).let { if (g / 1000 == 1 && u != "") "いっ$it" else it }
            out.append(if (u == "ちょう") geminate(s, "いち", "はち", "じゅう") else s).append(u)
        }
        return out.toString()
    }

    private fun geminate(s: String, vararg ends: String) = ends.firstOrNull { s.endsWith(it) }?.let { s.dropLast(it.length) + GEMINATE.getValue(it) } ?: s

    /** 数と助数詞の読み。決められなければ null。 */
    private fun say(n: Long, c: String, afterMonth: Boolean): String? {
        val s = count(n)
        fun end(vararg to: Pair<String, String>) = to.firstOrNull { s.endsWith(it.first) }?.let { s.dropLast(it.first.length) + it.second } ?: s
        val voiced = s.endsWith("さん") || s.endsWith("せん") || s.endsWith("ぜん") || s.endsWith("まん")
        return when (c) {
            "年" -> end("よん" to "よ", "きゅう" to "く", "ぜろ" to "れい") + "ねん"
            "月" -> MONTHS.getOrNull(n.toInt() - 1)?.plus("がつ")
            "日" -> if (n == 1L && !afterMonth) null else DAYS.getOrNull(n.toInt() - 1) ?: (s + "にち")
            "時" -> end("よん" to "よ", "なな" to "しち", "きゅう" to "く", "ぜろ" to "れい") + "じ"
            "人" -> when (n) { 1L -> "ひとり"; 2L -> "ふたり"; else -> end("よん" to "よ") + "にん" }
            "つ" -> THINGS.getOrNull(n.toInt() - 1)
            "番" -> if (n == 110L) "ひゃくとおばん" else s + "ばん"
            "対" -> s + "たい"
            "分の" -> s + "ぶんの"
            "階" -> if (n % 10 == 3L) s + "がい" else geminate(s, "いち", "ろく", "はち", "じゅう", "ひゃく") + "かい"
            "歳" -> if (n == 20L) "はたち" else geminate(s, "いち", "はち", "じゅう") + "さい"
            "分", "泊" -> { val k = geminate(s, "いち", "ろく", "はち", "じゅう", "ひゃく", "びゃく", "ぴゃく"); k + if (k != s || voiced || s.endsWith("よん") && c == "分") (if (c == "分") "ぷん" else "ぱく") else H.getValue(c) }
            in K -> geminate(s, "いち", "ろく", "はち", "じゅう", "ひゃく", "びゃく", "ぴゃく") + K.getValue(c)
            in S -> geminate(s, "いち", "はち", "じゅう") + S.getValue(c)
            else -> { // は行：いっぽん、さんぼん
                val k = geminate(s, "いち", "ろく", "はち", "じゅう", "ひゃく", "びゃく", "ぴゃく")
                val h = H.getValue(c)
                fun row(to: String) = to["はひ".indexOf(h[0]).let { if (it < 0) 2 else it }] + h.drop(1)
                k + if (k != s) row("ぱぴぽ") else if (voiced) row("ばびぼ") else h
            }
        }
    }

    private fun digits(s: String) = s.map { if (it in '０'..'９') '0' + (it - '０') else if (it == '．') '.' else it }.filter { it != ',' && it != '，' }.joinToString("")

    /** 数と助数詞の位置と読み。 */
    fun numbers(text: String): List<Pair<IntRange, String>> {
        fun month(at: Int) = at > 0 && text[at - 1] == '月'
        val a = NUMBER.findAll(text).mapNotNull { m ->
            val num = digits(m.groupValues[1])
            val c = m.groupValues[2]
            val next = text.getOrNull(m.range.last + 1)
            if (c == "分" && next != null && next in "野割類岐配布" || c == "日" && next == '本' || c == "人" && next == '工') return@mapNotNull null
            val kana = if ('.' in num) Regex("([0-9]+)\\.([0-9]+)([万億兆]?)").matchEntire(num)?.let { d ->
                val i = d.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                (if (i == 0L) "れい" else geminate(count(i), "いち", "はち", "じゅう")) + "てん" + d.groupValues[2].map { if (it == '0') "ぜろ" else ONES[it - '0'] }.joinToString("") +
                    (when (d.groupValues[3]) { "万" -> "まん"; "億" -> "おく"; "兆" -> "ちょう"; else -> "" }) + (K[c] ?: S[c] ?: H[c] ?: c)
            } else if (c.isEmpty()) null else {
                var n = 0L
                for (p in Regex("([0-9]+)([万億兆]?)").findAll(num)) n += (p.groupValues[1].toLongOrNull()?.takeIf { it < 1_000_000_000_000 } ?: return@mapNotNull null) *
                    when (p.groupValues[2]) { "万" -> 10_000L; "億" -> 100_000_000L; "兆" -> if (p.groupValues[1].length > 4) return@mapNotNull null else 1_000_000_000_000L; else -> 1L }
                say(n, c, month(m.range.first))
            }
            kana?.let { m.range to it }
        }
        // 漢数字は「三重県」「十分」などと紛れるので、年月日だけを読む
        val b = KANJI_DATE.findAll(text).mapNotNull { m ->
            val s = m.groupValues[1]
            fun d(c: Char) = "〇一二三四五六七八九".indexOf(c)
            val n = if ('十' !in s) s.map { d(it) }.joinToString("").toLongOrNull() else if (s.count { it == '十' } > 1 || s.substringBefore('十').length > 1 || s.substringAfter('十').length > 1) null
                else ((if (s[0] == '十') 1 else d(s[0])) * 10 + (if (s.last() == '十') 0 else d(s.last()))).toLong()
            n?.let { say(it, m.groupValues[2], month(m.range.first)) }?.let { m.range to it }
        }
        return (a + b).toList()
    }

    /** 前後で読みの決まる語。「後」は天気なら「のち」、期間の後なら「ご」。 */
    private val RULES = listOf(
        "(?<=晴れ|晴|くもり|曇り|曇|雨|雪|みぞれ)後(?![半期方ろ])" to "のち",
        "(?<=その)後(?![ろ])" to "ご",
        "(?<=[年月日間分秒]|時間)後(?![半期方ろ藤継輩任退部])" to "ご",
        "(?<=[たの])後(?![半期方ろ藤継輩任退部日])" to "あと",
        "一日中" to "いちにちじゅう", "一日も早" to "いちにちもはや", "一人ひとり|一人一人" to "ひとりひとり",
        "明日(?!香)" to "あす", "大雪(?!山)" to "おおゆき", "代替(?!わ)" to "だいたい", // 明日香村、大雪山、代替わりを除く
    ).map { (r, k) -> Regex(r) to k }

    /** 放送での読みが決まっている語と、地元の地名。 */
    private val WORDS = Studio.dictionary("""
昨日=きのう
昨年=さくねん
一昨日=おととい
一昨年=おととし
今年度=こんねんど
大荒れ=おおあれ
猛吹雪=もうふぶき
吹雪=ふぶき
雪崩=なだれ
人出=ひとで
行方=ゆくえ
重複=ちょうふく
早急=さっきゅう
施策=しさく
相殺=そうさい
出生=しゅっしょう
遺言=ゆいごん
世論=よろん
発足=ほっそく
脆弱=ぜいじゃく
訃報=ふほう
法面=のりめん
側溝=そっこう
路肩=ろかた
三が日=さんがにち
宮内庁=くないちょう
一般参賀=いっぱんさんが
年頭所感=ねんとうしょかん
飯田市=いいだし
下伊那=しもいな
上伊那=かみいな
伊那市=いなし
高森町=たかもりまち
松川町=まつかわまち
阿南町=あなんちょう
阿智村=あちむら
根羽村=ねばむら
下條村=しもじょうむら
売木村=うるぎむら
泰阜村=やすおかむら
喬木村=たかぎむら
豊丘村=とよおかむら
大鹿村=おおしかむら
""".trim())

    fun sentences(text: String) = Regex("[^。！？!?\n]+[。！？!?]*").findAll(text).filter { it.value.isNotBlank() }

    /** かなに直す。優先順は、利用者の辞書、数の規則、前後で決まる語、決まった語、AIが文ごとに付けた読み。 */
    fun read(text: String, auto: Map<String, Map<String, String>>, user: Map<String, String>): String {
        val hits = ArrayList<Pair<IntRange, String>>()
        fun claim(r: IntRange, kana: String) { if (hits.none { (o, _) -> r.first <= o.last && o.first <= r.last }) hits += r to kana }
        fun words(s: String, at: Int, map: Map<String, String>) = map.entries.sortedByDescending { it.key.length }.forEach { (w, k) ->
            var i = s.indexOf(w)
            while (i >= 0) { claim(at + i until at + i + w.length, k); i = s.indexOf(w, i + w.length) }
        }
        words(text, 0, user)
        numbers(text).forEach { claim(it.first, it.second) }
        for ((r, k) in RULES) r.findAll(text).forEach { claim(it.range, k) }
        words(text, 0, WORDS)
        for (m in sentences(text)) auto[m.value]?.let { words(m.value, m.range.first, it) }
        val out = StringBuilder()
        var at = 0
        for ((r, k) in hits.sortedBy { it.first.first }) { out.append(text, at, r.first).append(k); at = r.last + 1 }
        return out.append(text, at, text.length).toString()
    }

    /** 保存用。1行に1文で「文、語=よみ、…」をタブで区切る。 */
    fun save(auto: Map<String, Map<String, String>>) = auto.entries.joinToString("\n") { (s, w) -> s + w.entries.joinToString("") { "\t${it.key}=${it.value}" } }
    fun load(s: String) = s.lines().map { it.split('\t') }.filter { it.size > 1 }.associate { l -> l[0] to l.drop(1).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') } }
}
