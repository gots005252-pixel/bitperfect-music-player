package jp.tokan.bitperfect

import android.content.Context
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

    private fun client() = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())

    /**
     * 読み取り用のデータ（日本語）を Google Play 開発者サービスに用意してもらう（アプリには入れず、容量を小さくするため）。
     * CD の画面を開いたときに呼び、写真を撮るころには使えるようにしておく。
     */
    fun prepare(ctx: Context) {
        runCatching {
            val c = client()
            com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(ctx.applicationContext)
                .installModules(com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder().addApi(c).build())
                .addOnCompleteListener { runCatching { c.close() } }
        }
    }

    suspend fun read(ctx: Context, bitmap: android.graphics.Bitmap, onWaiting: () -> Unit = {}): List<Line> {
        val image = InputImage.fromBitmap(bitmap, 0)
        prepare(ctx)
        val client = client()
        try {
            // 読み取り用のデータを取り寄せている途中なら、最大 60 秒待って読み直す
            var tries = 0
            while (true) {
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
                } catch (e: com.google.mlkit.common.MlKitException) {
                    if (e.errorCode != com.google.mlkit.common.MlKitException.UNAVAILABLE || ++tries > 30) throw e
                    onWaiting()
                    kotlinx.coroutines.delay(2000)
                }
            }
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
        .removeSurrounding("「", "」").removeSurrounding("『", "』").removeSurrounding("\"", "\"").removeSurrounding("“", "”").trim()

    /**
     * ページの文字（ブラウザ）から曲名：番号付きの行。番号が無い一覧（「曲名  3:45」が並ぶ形）なら、その順に 1 曲目から。
     */
    fun parseText(text: String, trackCount: Int): Parsed {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.map { Line(it, 0, 0, 0) }
        // ページには番号付きの行がほかにもある（ランキング・レビューなど）ので、「1. 2. 3. …」と順に続くまとまりのうち
        // いちばん長いものを曲目とする（Amazon の「説明」「曲目リスト」など）
        val run = bestRun(lines, trackCount)
        if (run.size >= (trackCount + 1) / 2) return Parsed(run, emptyList())
        val p = parse(lines, trackCount)
        if (p.titles.size >= (trackCount + 1) / 2) return p
        // 番号の無い一覧：曲の長さが後ろに付いた行が、曲数ぶん続いているところ
        val timed = Regex("^(.+?)\\s+\\d{1,2}:\\d{2}$")
        val norm = lines.map { Normalizer.normalize(it.text, Normalizer.Form.NFKC).trim() }
        for (start in norm.indices) {
            val run = norm.drop(start).takeWhile { timed.matches(it) }
            if (run.size >= trackCount) return Parsed(run.take(trackCount).mapIndexed { i, l -> (i + 1) to clean(timed.find(l)!!.groupValues[1]) }.toMap(), emptyList())
        }
        return p
    }

    /** 番号が 1 から順に続く行のまとまり（間に番号の無い行が 2 行まであってもよい）のうち、いちばん長いもの。 */
    internal fun bestRun(lines: List<Line>, trackCount: Int): Map<Int, String> {
        val norm = lines.map { Normalizer.normalize(it.text, Normalizer.Form.NFKC).replace(Regex("\\s+"), " ").trim() }
        var best: Map<Int, String> = emptyMap()
        var i = 0
        while (i < norm.size) {
            val m = numbered.find(norm[i])
            if (m == null || m.groupValues[1].toInt() != 1) { i++; continue }
            val cur = LinkedHashMap<Int, String>()
            var j = i; var gap = 0
            while (j < norm.size && cur.size < trackCount) {
                val mj = numbered.find(norm[j])
                if (mj != null && mj.groupValues[1].toInt() == cur.size + 1) {
                    val t = clean(mj.groupValues[2])
                    if (!t.any { it.isLetter() }) break
                    cur[cur.size + 1] = t; gap = 0
                } else if (++gap > 2) break
                j++
            }
            if (cur.size > best.size) best = cur
            i = j.coerceAtLeast(i + 1)
        }
        return best
    }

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
