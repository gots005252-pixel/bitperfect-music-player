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
            Character.isIdeographic(cp) -> Key("漢字", "")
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

    /** 見出し文字の並び順（かなは五十音順、ハングルは字母順、その他は文字コード順）。 */
    fun letterOrder(script: String, letters: Collection<String>): List<String> = when (script) {
        "かな" -> kanaRows.filter { it in letters }
        "한글" -> hangulInitials.distinct().filter { it in letters } + letters.filter { it !in hangulInitials }.sorted()
        else -> letters.sorted()
    }
}
