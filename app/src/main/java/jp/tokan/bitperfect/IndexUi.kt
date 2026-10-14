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
            // 文字の種類が 1 つだけなら、その種類を選んだ状態にする（横並びタブは出さない）
            val sel = if (scripts.size == 1) scripts[0] else selected.takeIf { it in scripts } ?: ""
            if (sel.isEmpty()) {
                // すべて：文字の種類ごとにまとめ、縦並びタブは文字の種類
                val sorted = scripts.flatMap { sc ->
                    val cmp = TextIndex.comparator(sc)
                    keyed.filter { it.second.script == sc }.sortedWith { a, b -> cmp.compare(name(a.first), name(b.first)) }
                }
                var pos = 0
                val secs = scripts.map { sc ->
                    val start = pos; pos += sorted.count { it.second.script == sc }
                    TextIndex.Section(if (sc == "#") "#" else label(sc), "", start, true)
                }
                return IndexedNames(sorted.map { it.first }, if (scripts.size > 1) scripts else emptyList(), "", secs)
            }
            val cmp = TextIndex.comparator(sel)
            val sorted = keyed.filter { it.second.script == sel }.sortedWith { a, b -> cmp.compare(name(a.first), name(b.first)) }
            return IndexedNames(
                sorted.map { it.first }, if (scripts.size > 1) scripts else emptyList(), sel,
                TextIndex.sections(sel, sorted.map { it.second.letter }),
            )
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

/** 横並びタブ：すべて ＋ 文字の種類。 */
@Composable
fun ScriptTabs(scripts: List<String>, selected: String, onSelect: (String) -> Unit) {
    if (scripts.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(selected = selected.isEmpty(), onClick = { onSelect("") }, label = { Text("All") })
        scripts.forEach { sc ->
            FilterChip(selected = selected == sc, onClick = { onSelect(sc) }, label = { Text(IndexedNames.label(sc)) })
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
                            androidx.compose.material3.Text(
                                label, fontSize = if (label.length > 3) 12.sp else 14.sp, textAlign = TextAlign.Center, maxLines = 1,
                                fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, color = fg,
                            )
                            if (sub.isNotEmpty()) androidx.compose.material3.Text(sub, fontSize = 10.sp, maxLines = 1, color = fg.copy(alpha = 0.7f))
                        }
                    }
                }
            }
        }
    }
}
