package jp.tokan.bitperfect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** 索引つきの一覧：横並びタブ（文字の種類）と縦並びタブ（文字の順に 5〜9 区切り）。 */
class IndexedNames<T>(
    val items: List<T>,
    val scripts: List<String>,                       // 横並びタブ（項目のある文字の種類のみ）
    val script: String,                              // 選択中（"" = すべて）
    val sections: List<TextIndex.Section>,            // 縦並びタブ
) {
    companion object {
        private const val MIN_ITEMS = 1 // 曲・アルバム・アーティストで表示をそろえるため、件数に関係なく索引を出す

        fun <T> build(all: List<T>, name: (T) -> String, selected: String): IndexedNames<T> {
            if (all.size < MIN_ITEMS) return IndexedNames(all, emptyList(), "", emptyList())
            val keyed = all.map { it to TextIndex.key(name(it)) }
            val scripts = TextIndex.scriptsFor(keyed.map { it.second.script }.toSet())
            if (scripts.isEmpty()) return IndexedNames(all, emptyList(), "", emptyList())
            // 「すべて」は置かず、常にどれか 1 つの文字の種類を表示する（初期値は先頭＝日本語なら ABC）。
            // 縦並びタブは常に文字の区切り（A–C、あ、亻–土 など）になり、アルバム一覧と同じ見出しになる
            val sel = selected.takeIf { it in scripts } ?: scripts.first()
            val cmp = TextIndex.comparator(sel)
            // 先頭の記号を除いた形で並べる（記号で始まる名前が見出し文字と違う所に並ぶと、索引で飛ぶ位置がずれるため）。
            // 同じ形なら、記号の無い方を先に
            val sorted = keyed.filter { it.second.script == sel }.map { Triple(it.first, it.second, TextIndex.sortKey(name(it.first))) }
                .sortedWith { a, b -> cmp.compare(a.third, b.third).takeIf { it != 0 } ?: cmp.compare(name(a.first), name(b.first)) }
                .map { it.first to it.second }
            return IndexedNames(
                sorted.map { it.first }, scripts, sel,
                TextIndex.sections(sel, sorted.map { it.second.letter }),
            )
        }

        /**
         * 決まった分け方（地域など）で分類：横並びタブ＝グループ、縦並びタブ＝グループ内の見出し（国など）。
         * 見出しが 8 つ以下ならそのまま、多ければ並び順に 8 つ以下へまとめる（「A–C」のように範囲で示す）。
         * [groups] の中身はあらかじめ並べておく。
         */
        fun <T> byGroups(groups: List<Pair<String, List<T>>>, selected: String, heading: (T) -> String): IndexedNames<T> {
            val present = groups.filter { it.second.isNotEmpty() }
            if (present.isEmpty()) return IndexedNames(emptyList(), emptyList(), "", emptyList())
            val sel = present.firstOrNull { it.first == selected } ?: present.first()
            val items = sel.second
            val heads = items.map(heading)
            val starts = heads.indices.filter { it == 0 || heads[it] != heads[it - 1] }
            val secs = if (starts.size <= 8) starts.map { TextIndex.Section(heads[it], "", it, true) }
            else {
                val k = 8
                (0 until k).map { g -> starts[starts.size * g / k] }.distinct().let { st ->
                    st.mapIndexed { i, s0 ->
                        val endHead = heads[(st.getOrNull(i + 1) ?: items.size) - 1]
                        TextIndex.Section(if (heads[s0] == endHead) heads[s0] else "${heads[s0]}–$endHead", "", s0, true)
                    }
                }
            }
            return IndexedNames(items, present.map { it.first }, sel.first, secs)
        }

        /** 名前の頭文字（縦並びタブの見出し用）。 */
        fun initial(name: String): String {
            val t = name.trim()
            if (t.isEmpty()) return "#"
            val cp = t.codePointAt(0)
            return String(Character.toChars(Character.toUpperCase(cp)))
        }

        /** 横並びタブの表示名（日本語ではアルファベット・カナ・漢字）。 */
        fun label(script: String): String = when {
            I18n.lang == "ja" && script == "かな" -> "カナ"
            I18n.lang == "ja" && script == "#" -> "数字・記号"
            I18n.lang in setOf("zh", "zh-TW") && script == "漢字" -> if (I18n.lang == "zh") "汉字" else "漢字"
            I18n.lang == "ko" && script == "漢字" -> "한자"
            script == "#" -> "#"
            else -> script
        }
    }
}

/** 横並びタブ：文字の種類。 */
@Composable
fun ScriptTabs(scripts: List<String>, selected: String, onSelect: (String) -> Unit) {
    if (scripts.size <= 1) return // 1 種類だけならタブは不要
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        scripts.forEach { sc ->
            FilterChip(selected = selected == sc, onClick = { onSelect(sc) }, label = { FitText(IndexedNames.label(sc)) })
        }
    }
}

/**
 * 一覧＋右端の縦並びタブ。タブを押すとその区切りの先頭へ移動し、表示中の区切りを強調する。
 * [header] は一覧の先頭にある見出し行（「すべて再生」など）の数。
 */
@Composable
fun <T> IndexedList(idx: IndexedNames<T>, state: LazyListState, header: Int, content: LazyListScope.() -> Unit) {
    val scope = rememberCoroutineScope()
    val secs = idx.sections
    val current by remember(secs) {
        derivedStateOf {
            val first = state.firstVisibleItemIndex - header
            secs.indexOfLast { it.enabled && it.start <= first }.coerceAtLeast(0)
        }
    }
    Row(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), state = state, contentPadding = PaddingValues(bottom = 16.dp), content = content)
        if (secs.size >= 2) {
            Column(
                Modifier.width(56.dp).fillMaxHeight().padding(vertical = 8.dp, horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            ) {
                secs.forEachIndexed { i, (label, sub, start, enabled) ->
                    val on = i == current
                    Box(
                        Modifier.fillMaxWidth().weight(1f, fill = false).clip(MaterialTheme.shapes.small)
                            .background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                            .clickable(enabled = enabled) { scope.launch { state.scrollToItem(start + header) } }
                            .padding(vertical = if (sub.isEmpty()) 10.dp else 5.dp, horizontal = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val fg = when {
                            on -> MaterialTheme.colorScheme.onPrimaryContainer
                            enabled -> MaterialTheme.colorScheme.onSurface
                            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            FitText(
                                label, style = MaterialTheme.typography.bodyMedium.copy(fontSize = if (label.length > 3) 12.sp else 14.sp), textAlign = TextAlign.Center,
                                fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, color = fg, translate = false,
                            )
                            if (sub.isNotEmpty()) FitText(sub, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = fg.copy(alpha = 0.7f), translate = false)
                        }
                    }
                }
            }
        }
    }
}
