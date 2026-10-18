package jp.tokan.bitperfect

import java.text.Normalizer

/**
 * 一覧の見出し（索引）：名前の先頭の文字から「文字の種類」と「見出し文字」を決める。
 * 例：「Beatles」→ ABC / B、「あいみょん」→ かな / あ、「米津玄師」→ 漢字、「아이유」→ 한글 / ㅇ、「Земфира」→ АБВ / З。
 */
object TextIndex {
    data class Key(val script: String, val letter: String)

    // 文字の種類の表示順（ラテン文字・記号を先頭、その後に各言語の文字）
    val scriptOrder = listOf("ABC", "かな", "漢字", "한글", "АБВ", "ΑΒΓ", "ابج", "אבג", "ไทย", "अ", "অ", "#")

    private val kanaRows = listOf("あ", "か", "さ", "た", "な", "は", "ま", "や", "ら", "わ")
    private val kanaRowStart = "あかさたなはまやらわ"
    private val hangulInitials = listOf("ㄱ", "ㄱ", "ㄴ", "ㄷ", "ㄷ", "ㄹ", "ㅁ", "ㅂ", "ㅂ", "ㅅ", "ㅅ", "ㅇ", "ㅈ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")

    /**
     * 並べ替えに使う形：先頭の記号（「(」「'」「“」「♪」「-」「#」など）を除き、見出し文字と同じ文字から始まるようにする。
     * 例：「(I Can't Get No) Satisfaction」→「I Can't Get No) Satisfaction」（I の所に並ぶ）、「'Round Midnight」→ R、
     * 「「いちご白書」をもう一度」→ い。記号だけの名前はそのまま。
     */
    fun sortKey(name: String): String {
        val s = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) break
            i += Character.charCount(cp)
        }
        return if (i >= s.length) s else s.substring(i)
    }

    fun key(name: String): Key {
        val s = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC)
        val cp = s.codePoints().filter { Character.isLetterOrDigit(it) }.findFirst().orElse(-1)
        if (cp < 0) return Key("#", "#")
        val block = Character.UnicodeBlock.of(cp)
        return when {
            Character.isDigit(cp) -> Key("#", "#")
            isLatin(cp) -> Key("ABC", latinBase(cp))
            block == Character.UnicodeBlock.HIRAGANA || block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS -> Key("かな", kanaRow(cp))
            Character.isIdeographic(cp) -> Key("漢字", String(Character.toChars(cp)))
            block == Character.UnicodeBlock.HANGUL_SYLLABLES -> Key("한글", hangulInitials[(cp - 0xAC00) / 588])
            block == Character.UnicodeBlock.HANGUL_JAMO || block == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO -> Key("한글", String(Character.toChars(cp)))
            block == Character.UnicodeBlock.CYRILLIC -> Key("АБВ", String(Character.toChars(Character.toUpperCase(cp))).replace("Ё", "Е"))
            block == Character.UnicodeBlock.GREEK -> Key("ΑΒΓ", stripMarks(String(Character.toChars(Character.toUpperCase(cp)))))
            block == Character.UnicodeBlock.ARABIC -> Key("ابج", String(Character.toChars(cp)).replace(Regex("[أإآ]"), "ا"))
            block == Character.UnicodeBlock.HEBREW -> Key("אבג", String(Character.toChars(cp)))
            block == Character.UnicodeBlock.THAI -> Key("ไทย", thaiInitial(s))
            block == Character.UnicodeBlock.DEVANAGARI -> Key("अ", String(Character.toChars(cp)))
            block == Character.UnicodeBlock.BENGALI -> Key("অ", String(Character.toChars(cp)))
            else -> Key("#", "#")
        }
    }

    private fun isLatin(cp: Int): Boolean {
        val b = Character.UnicodeBlock.of(cp)
        return b == Character.UnicodeBlock.BASIC_LATIN || b == Character.UnicodeBlock.LATIN_1_SUPPLEMENT ||
            b == Character.UnicodeBlock.LATIN_EXTENDED_A || b == Character.UnicodeBlock.LATIN_EXTENDED_B ||
            b == Character.UnicodeBlock.LATIN_EXTENDED_ADDITIONAL
    }

    private fun stripMarks(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    /** Á → A、ß → S など、アクセント付き文字を基本の A〜Z に。 */
    private fun latinBase(cp: Int): String {
        val b = stripMarks(String(Character.toChars(cp))).uppercase()
        val c = b.firstOrNull() ?: return "#"
        return when {
            c in 'A'..'Z' -> c.toString()
            c == 'Æ' -> "A"; c == 'Ø' -> "O"; c == 'Œ' -> "O"; c == 'Ł' -> "L"; c == 'Ð' -> "D"; c == 'Þ' -> "T"
            else -> "#"
        }
    }

    /** かな → 五十音の行（あ・か・さ…）。カタカナ・濁音・小書きもまとめる。 */
    private fun kanaRow(cp: Int): String {
        var c = cp
        if (c in 0x30A1..0x30F6) c -= 0x60 // カタカナ → ひらがな
        if (c == 0x30F4) return "あ"         // ヴ
        val base = stripMarks(String(Character.toChars(c))).firstOrNull() ?: return "あ"
        val order = "ぁあぃいぅうぇえぉおかきくけこさしすせそたちっつてとなにぬねのはひふへほまみむめもゃやゅゆょよらりるれろゎわゐゑをん"
        val i = order.indexOf(base)
        if (i < 0) return "あ"
        val rowOf = intArrayOf(0, 10, 15, 20, 26, 31, 36, 41, 47, 52) // 各行の先頭位置（order 上）
        var r = 0
        for (k in rowOf.indices) if (i >= rowOf[k]) r = k
        return kanaRows[r]
    }

    /** タイ語：前置母音（เ แ โ ใ ไ）を飛ばして最初の子音。 */
    private fun thaiInitial(s: String): String =
        s.firstOrNull { it in 'ก'..'ฮ' }?.toString() ?: "ก"

    /** 横並びタブの順：表示言語の文字を先に（日本語は ABC・かな・漢字）。記号・数字は最後。 */
    fun scriptsFor(present: Set<String>): List<String> {
        val first = when (I18n.lang) {
            "ja" -> listOf("ABC", "かな", "漢字")
            "zh", "zh-TW" -> listOf("漢字", "ABC")
            "ko" -> listOf("한글", "ABC", "漢字")
            "ru", "uk" -> listOf("АБВ", "ABC")
            "el" -> listOf("ΑΒΓ", "ABC")
            "ar", "fa", "ur" -> listOf("ابج", "ABC")
            "he" -> listOf("אבג", "ABC")
            "th" -> listOf("ไทย", "ABC")
            "hi" -> listOf("अ", "ABC")
            "bn" -> listOf("অ", "ABC")
            else -> listOf("ABC")
        }
        return (first + scriptOrder).distinct().filter { it in present && it != "#" } + listOf("#").filter { it in present }
    }

    /** 文字の種類ごとの並べ方（漢字は文字コード順＝部首・画数の順）。 */
    fun comparator(script: String): Comparator<String> {
        val loc = when (script) {
            "かな" -> java.util.Locale.JAPANESE; "한글" -> java.util.Locale.KOREAN; "АБВ" -> java.util.Locale("ru")
            "ΑΒΓ" -> java.util.Locale("el"); "ابج" -> java.util.Locale("ar"); "אבג" -> java.util.Locale("he"); "ไทย" -> java.util.Locale("th")
            else -> java.util.Locale.ENGLISH
        }
        if (script == "漢字") return Comparator { a, b -> a.compareTo(b) }
        val c = java.text.Collator.getInstance(loc).apply { strength = java.text.Collator.SECONDARY }
        return Comparator { a, b -> c.compare(a, b) }
    }

    /** 縦並びタブの 1 項目：表示名・補足（漢字の画数など）・一覧での先頭位置・項目があるか。 */
    data class Section(val label: String, val sub: String, val start: Int, val enabled: Boolean)

    // 縦並びタブ（5〜9 項目）の固定の区切り：表示名と、含める見出し文字。
    // 各言語で一般的な字母の並び・まとまり（五十音の行、デーヴァナーガリーの調音点ごとの列など）に沿って区切り、
    // 表示名は「最初の文字–最後の文字」として、どの文字がどこにあるか一目でわかるようにする。
    private val fixedGroups: Map<String, List<Pair<String, String>>> = mapOf(
        "ABC" to listOf("A·B·C" to "ABC", "D·E·F" to "DEF", "G·H·I" to "GHI", "J·K·L" to "JKL", "M·N·O" to "MNO", "P·Q·R" to "PQR", "S·T·U" to "STU", "V·W·X" to "VWX", "Y·Z" to "YZ"),
        "かな" to listOf("あ" to "あ", "か" to "か", "さ" to "さ", "た" to "た", "な" to "な", "は" to "は", "ま" to "ま", "や–わ" to "やらわ"),
        "한글" to listOf("ㄱ–ㄴ" to "ㄱㄴ", "ㄷ–ㄹ" to "ㄷㄹ", "ㅁ–ㅂ" to "ㅁㅂ", "ㅅ" to "ㅅ", "ㅇ" to "ㅇ", "ㅈ–ㅊ" to "ㅈㅊ", "ㅋ–ㅎ" to "ㅋㅌㅍㅎ"),
        "АБВ" to listOf("А–Г" to "АБВГҐ", "Д–И" to "ДЕЄЖЗИІЇ", "Й–М" to "ЙКЛМ", "Н–Р" to "НОПР", "С–Ф" to "СТУФ", "Х–Я" to "ХЦЧШЩЪЫЬЭЮЯ"),
        "ΑΒΓ" to listOf("Α–Δ" to "ΑΒΓΔ", "Ε–Θ" to "ΕΖΗΘ", "Ι–Μ" to "ΙΚΛΜ", "Ν–Π" to "ΝΞΟΠ", "Ρ–Υ" to "ΡΣΤΥ", "Φ–Ω" to "ΦΧΨΩ"),
        // アラビア文字（ペルシア語・ウルドゥー語の追加文字は形の近い文字の組へ）
        "ابج" to listOf(
            "ا–ث" to "اٱبپتثٹ", "ج–د" to "جچحخدڈ", "ذ–س" to "ذرڑزژس", "ش–ط" to "شصضط",
            "ظ–ف" to "ظعغف", "ق–م" to "قكکگلم", "ن–ي" to "نںهةھۀوؤيىیئےۓ",
        ),
        "אבג" to listOf("א–ד" to "אבגד", "ה–ח" to "הוזח", "ט–ל" to "טיכךל", "מ–ע" to "מםנןסע", "פ–ק" to "פףצץק", "ר–ת" to "רשת"),
        "ไทย" to listOf(
            "ก–ง" to "กขฃคฅฆง", "จ–ญ" to "จฉชซฌญ", "ฎ–ณ" to "ฎฏฐฑฒณ", "ด–น" to "ดตถทธน",
            "บ–ม" to "บปผฝพฟภม", "ย–ว" to "ยรฤลฦว", "ศ–ฮ" to "ศษสหฬอฮ",
        ),
        // デーヴァナーガリー／ベンガル文字：母音、続いて子音の 5 列（調音点ごと）、半母音、歯擦音
        "अ" to listOf(
            "अ–औ" to "अआइईउऊऋॠऌएऐओऔऍऑ", "क–ङ" to "कखगघङ", "च–ञ" to "चछजझञ", "ट–ण" to "टठडढण",
            "त–न" to "तथदधनऩ", "प–म" to "पफबभम", "य–व" to "यरऱलळव", "श–ह" to "शषसह",
        ),
        "অ" to listOf(
            "অ–ঔ" to "অআইঈউঊঋএঐওঔ", "ক–ঙ" to "কখগঘঙ", "চ–ঞ" to "চছজঝঞ", "ট–ণ" to "টঠডঢণ",
            "ত–ন" to "তথদধনৎ", "প–ম" to "পফবভম", "য–ব" to "যরলবয়", "শ–হ" to "শষসহ",
        ),
    )

    /**
     * 縦並びタブ：並べ済みの一覧（letters は各行の見出し文字）を 5〜9 個に区切る。
     * 漢字は部首でまとめ（文字コード順＝部首・画数の順）、「亻–土 / 2–3画」のように部首の範囲と部首の画数で示す。
     */
    fun sections(script: String, letters: List<String>): List<Section> {
        if (script == "漢字") return kanjiSections(letters)
        val groups = fixedGroups[script]
        if (groups != null) {
            val firsts = groups.map { (_, set) -> letters.indexOfFirst { it.isNotEmpty() && set.contains(it) } }
            // どの組にも入らない文字（まれな字母）は、すぐ前の組の続きとして扱う
            return groups.mapIndexed { i, (label, _) -> Section(label, "", firsts[i].coerceAtLeast(0), firsts[i] >= 0) }
        }
        if (letters.isEmpty()) return emptyList()
        val k = minOf(8, letters.size)
        val starts = (0 until k).map { g -> letters.size * g / k }.distinctBy { letters[it] }
        return starts.mapIndexed { i, st ->
            val end = (starts.getOrNull(i + 1) ?: letters.size) - 1
            val a = letters[st].ifEmpty { "#" }; val b = letters[end].ifEmpty { "#" }
            Section(if (a == b) a else "$a–$b", "", st, true)
        }
    }

    // ---- 漢字：部首（康熙部首 214）----

    // 康熙部首 n（1〜214）の統合漢字。U+2F00〜U+2FD5 の互換分解から得る（部首の字は、その部首の並びの先頭にある）。
    private val radicalChars: List<Int> by lazy {
        val raw = (0 until 214).map { Normalizer.normalize(String(Character.toChars(0x2F00 + it)), Normalizer.Form.NFKC).codePointAt(0) }
        // 二分探索のため単調増加にそろえる（例外的に順序が前後する部首があっても破綻しないように）
        var m = 0
        raw.map { c -> m = maxOf(m, c); m }
    }

    /** 統合漢字（U+4E00〜）の部首番号（1〜214）。拡張 A は 1、互換漢字は 214 とみなす。 */
    fun radicalOf(cp: Int): Int {
        if (cp < 0x4E00) return 1
        if (cp > 0x9FFF) return 214
        val starts = radicalChars
        var lo = 0; var hi = starts.size - 1; var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (starts[mid] <= cp) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans + 1
    }

    /** 部首そのものの画数（康熙部首の番号の範囲で決まる）。 */
    private fun radicalStrokes(r: Int): Int = when {
        r <= 6 -> 1; r <= 29 -> 2; r <= 60 -> 3; r <= 94 -> 4; r <= 117 -> 5; r <= 146 -> 6; r <= 166 -> 7
        r <= 175 -> 8; r <= 186 -> 9; r <= 194 -> 10; r <= 200 -> 11; r <= 204 -> 12; r <= 208 -> 13
        r <= 210 -> 14; r == 211 -> 15; r <= 213 -> 16; else -> 17
    }

    // 名前で目にすることの多い形（にんべん・さんずい など）で表示する部首
    private val radicalShown = mapOf(9 to "亻", 18 to "刂", 61 to "忄", 64 to "扌", 85 to "氵", 94 to "犭", 140 to "艹", 162 to "辶", 163 to "阝", 170 to "阝")

    private fun radicalLabel(r: Int) = radicalShown[r] ?: Normalizer.normalize(String(Character.toChars(0x2F00 + r - 1)), Normalizer.Form.NFKC)

    private fun kanjiSections(letters: List<String>): List<Section> {
        if (letters.isEmpty()) return emptyList()
        val rad = letters.map { radicalOf(it.ifEmpty { "一" }.codePointAt(0)) }
        // 同じ部首が 2 つの項目に分かれないよう、部首の切れ目で 8 項目以内に区切る（件数がなるべく均等になるように）
        val k = 8
        val starts = mutableListOf(0)
        for (g in 1 until k) {
            var p = letters.size * g / k
            while (p in 1 until rad.size && rad[p] == rad[p - 1]) p++
            if (p < rad.size && p > starts.last()) starts += p
        }
        val unit = when (I18n.lang) { "ja", "zh", "zh-TW" -> "画"; "ko" -> "획"; else -> "" }
        return starts.mapIndexed { i, st ->
            val end = (starts.getOrNull(i + 1) ?: rad.size) - 1
            val r1 = rad[st]; val r2 = rad[end]
            val label = if (r1 == r2) radicalLabel(r1) else "${radicalLabel(r1)}–${radicalLabel(r2)}"
            val s1 = radicalStrokes(r1); val s2 = radicalStrokes(r2)
            Section(label, (if (s1 == s2) "$s1" else "$s1–$s2") + unit, st, true)
        }
    }

    /** 見出し文字の並び順（かなは五十音順、ハングルは字母順、その他は文字コード順）。 */
    fun letterOrder(script: String, letters: Collection<String>): List<String> = when (script) {
        "かな" -> kanaRows.filter { it in letters }
        "한글" -> hangulInitials.distinct().filter { it in letters } + letters.filter { it !in hangulInitials }.sorted()
        else -> letters.sorted()
    }
}
