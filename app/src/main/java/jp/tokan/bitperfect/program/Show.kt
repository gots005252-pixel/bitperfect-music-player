package jp.tokan.bitperfect.program

/** 番組の並べ方（Android非依存）。 */
object Show {
    /** ニュースを per 本ずつ（後に続く雑談も一緒に）まとめる。まとまりの後に曲を1曲流す。天気は最後のまとまりに入れる。 */
    fun groups(list: List<Segment>, per: Int): List<List<Segment>> {
        val out = ArrayList<MutableList<Segment>>()
        for (s in list) if (s.news && (out.isEmpty() || out.last().count { it.news } >= per)) out += mutableListOf(s) else if (out.isEmpty()) out += mutableListOf(s) else out.last() += s
        return out
    }

    /** まとまりの間に曲紹介と曲を入れ、次のまとまりの頭で曲を受ける。songs: 曲と曲紹介。足りなければ、後ろのまとまりには曲が付かない。 */
    fun weave(groups: List<List<Segment>>, songs: List<Pair<Slot, Segment>>, who: (Int) -> Cast): List<Segment> = buildList {
        groups.forEachIndexed { i, g ->
            val before = songs.getOrNull(i - 1)
            addAll(g.mapIndexed { k, s -> if (k == 0 && before != null) s.copy(lead = Studio.after(before.first, who(i), i)) else s })
            songs.getOrNull(i)?.let { add(it.second) }
        }
    }

    /** 曲名から、読み上げないほうがよい注記（リマスターなど）を外す。 */
    fun spoken(title: String) = title.replace(Regex("[(（\\[【〔][^)）\\]】〕]*[)）\\]】〕]"), "")
        .replace(Regex("(?i)\\s+[-–—]\\s+.*(remaster|version|ver\\.|mix|edit|live|single|リマスター).*$"), "").trim().ifEmpty { title }
}
