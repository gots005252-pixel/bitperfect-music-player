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

    // 縦並びタブ（5〜9 項目）の固定の区切り：表示名と、含める見出し文字
    private val fixedGroups: Map<String, List<Pair<String, String>>> = mapOf(
        "ABC" to listOf("A–C" to "ABC", "D–F" to "DEF", "G–I" to "GHI", "J–L" to "JKL", "M–O" to "MNO", "P–R" to "PQR", "S–U" to "STU", "V–Z" to "VWXYZ"),
        "かな" to listOf("あ" to "あ", "か" to "か", "さ" to "さ", "た" to "た", "な" to "な", "は" to "は", "ま" to "ま", "や〜わ" to "やらわ"),
        "한글" to listOf("ㄱㄴ" to "ㄱㄴ", "ㄷㄹ" to "ㄷㄹ", "ㅁㅂ" to "ㅁㅂ", "ㅅ" to "ㅅ", "ㅇ" to "ㅇ", "ㅈㅊ" to "ㅈㅊ", "ㅋ〜ㅎ" to "ㅋㅌㅍㅎ"),
        "АБВ" to listOf("А–Г" to "АБВГҐ", "Д–И" to "ДЕЄЖЗИІЇ", "Й–М" to "ЙКЛМ", "Н–Р" to "НОПР", "С–Ф" to "СТУФ", "Х–Я" to "ХЦЧШЩЪЫЬЭЮЯ"),
        "ΑΒΓ" to listOf("Α–Δ" to "ΑΒΓΔ", "Ε–Θ" to "ΕΖΗΘ", "Ι–Μ" to "ΙΚΛΜ", "Ν–Π" to "ΝΞΟΠ", "Ρ–Υ" to "ΡΣΤΥ", "Φ–Ω" to "ΦΧΨΩ"),
    )

    /**
     * 縦並びタブ：並べ済みの一覧（letters は各行の見出し文字）を 5〜9 個に区切り、(表示名, 先頭の位置, 項目があるか) を返す。
     * 決まった区切りのない文字（漢字・アラビア文字など）は件数で等分し、各区切りの先頭の文字を表示名にする。
     */
    fun sections(script: String, letters: List<String>): List<Triple<String, Int, Boolean>> {
        val groups = fixedGroups[script]
        if (groups != null) return groups.map { (label, set) ->
            val i = letters.indexOfFirst { it.isNotEmpty() && set.contains(it) }
            Triple(label, i.coerceAtLeast(0), i >= 0)
        }
        if (letters.isEmpty()) return emptyList()
        val k = minOf(8, letters.size)
        return (0 until k).map { g -> letters.size * g / k }.distinctBy { letters[it] }
            .map { Triple(letters[it].ifEmpty { "#" }, it, true) }
    }

    /** 見出し文字の並び順（かなは五十音順、ハングルは字母順、その他は文字コード順）。 */
    fun letterOrder(script: String, letters: Collection<String>): List<String> = when (script) {
        "かな" -> kanaRows.filter { it in letters }
        "한글" -> hangulInitials.distinct().filter { it in letters } + letters.filter { it !in hangulInitials }.sorted()
        else -> letters.sorted()
    }
}
