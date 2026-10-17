package jp.tokan.bitperfect

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.text.Normalizer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ジャケット（裏面の曲目）・歌詞カードの写真から文字を読み取り、曲名などに振り分ける。
 * 読み取りは端末の中（Google の ML Kit。日本語と英語）で行い、写真はどこにも送らない。
 */
object TextScan {
    /** 読み取った 1 行（文字の高さ＝大きさ。大きい文字ほどアルバム名・アーティスト名らしい）。 */
    data class Line(val text: String, val height: Int, val top: Int, val left: Int)

    data class Parsed(val titles: Map<Int, String>, val others: List<String>)

    suspend fun read(ctx: Context, uri: Uri): List<Line> {
        val image = InputImage.fromFilePath(ctx, uri)
        val client = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        try {
            val text = suspendCancellableCoroutine { cont ->
                client.process(image)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }
            return text.textBlocks.flatMap { b -> b.lines.map { l ->
                val r = l.boundingBox
                Line(l.text.trim(), r?.height() ?: 0, r?.top ?: 0, r?.left ?: 0)
            } }.filter { it.text.isNotBlank() }
        } finally { client.close() }
    }

    // 「1. 曲名」「01 曲名」「M1 曲名」「Tr.1 曲名」「1）曲名」など
    private val numbered = Regex("^(?:tr(?:ack)?\\.?\\s*|m\\s*)?0?(\\d{1,2})(?:\\s*[.:)\\]、,\\-]\\s*|\\s+)(\\S.*)$", RegexOption.IGNORE_CASE)
    private val numberOnly = Regex("^(?:tr(?:ack)?\\.?\\s*|m\\s*)?0?(\\d{1,2})\\s*[.:)]?$", RegexOption.IGNORE_CASE)
    // 曲の長さ「3:45」「(4'12\")」
    private val time = Regex("\\s*[(\\[]?\\d{1,2}\\s*[:'′]\\s*\\d{2}(?:[\"″])?[)\\]]?\\s*$")
    // 作詞・作曲などのクレジット
    private val credit = Regex("\\s*[(\\[]?(作詞|作曲|編曲|詞|曲|words|music|lyrics|arranged|written)\\s*[:：/].*$", RegexOption.IGNORE_CASE)

    private fun clean(s: String) = s.replace(time, "").replace(credit, "").trim().trim('-', '–', '—', '・', '.', '…').trim()

    /** 曲番号の付いた行を曲名に、残りの行（大きい文字の順）をアルバム名・アーティスト名の候補に。 */
    fun parse(lines: List<Line>, trackCount: Int): Parsed {
        val norm = lines.map { it.copy(text = Normalizer.normalize(it.text, Normalizer.Form.NFKC).replace(Regex("\\s+"), " ").trim()) }
        val titles = LinkedHashMap<Int, String>()
        val used = HashSet<Int>()
        for ((i, l) in norm.withIndex()) {
            val m = numbered.find(l.text)
            if (m != null) {
                val n = m.groupValues[1].toInt(); val t = clean(m.groupValues[2])
                if (n in 1..trackCount && t.length >= 1 && t.any { it.isLetter() } && n !in titles) { titles[n] = t; used += i }
                continue
            }
            // 番号だけの行：次の行が曲名
            numberOnly.find(l.text)?.let { mo ->
                val n = mo.groupValues[1].toInt(); val next = norm.getOrNull(i + 1)?.text?.let(::clean).orEmpty()
                if (n in 1..trackCount && next.any { it.isLetter() } && n !in titles) { titles[n] = next; used += i; used += i + 1 }
            }
        }
        val others = norm.withIndex().filter { it.index !in used }.map { it.value }
            .filter { o -> o.text.length >= 2 && o.text.any { it.isLetter() } && !Regex("(?i)(℗|©|\\(c\\)|all rights|jasrac|printed in|made in|unauthorized|digital audio|compact disc)").containsMatchIn(o.text) }
            .sortedByDescending { it.height }.map { it.text }.distinct().take(20)
        return Parsed(titles, others)
    }
}
