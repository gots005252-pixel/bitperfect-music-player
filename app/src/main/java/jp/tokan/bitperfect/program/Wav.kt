package jp.tokan.bitperfect.program

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** 16bitモノラルPCMのWAVを扱う（Android非依存）。 */
object Wav {
    fun seconds(wav: ByteArray) = (wav.size - 44) / 2.0 / ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(24)

    fun of(pcm: ByteArray, rate: Int): ByteArray = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size).put(pcm).array()

    /**
     * 文字数の比から見当をつけた位置の近くで、際立って長い無音を探して切り分ける。
     * 記事の途中で切る恐れがあれば（無音が短い、同じくらいの無音がほかにもある）null。
     */
    fun split(wav: ByteArray, weights: List<Int>, why: (String) -> Unit = {}): List<ByteArray>? {
        if (weights.size == 1) return listOf(wav)
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at + 8 <= wav.size && String(wav, at, 4, Charsets.ISO_8859_1) != "data") at += 8 + b.getInt(at + 4).coerceAtLeast(0).let { it + it % 2 }
        if (at + 8 > wav.size || b.getShort(22).toInt() != 1 || b.getShort(34).toInt() != 16) return null
        val rate = b.getInt(24)
        val start = at + 8
        val step = rate / 50 // 20ミリ秒
        val level = IntArray((wav.size - start) / 2 / step) { f -> var sum = 0L; for (i in 0 until step) sum += abs(b.getShort(start + (f * step + i) * 2).toInt()); (sum / step).toInt() }
        if (level.isEmpty()) return null
        val quiet = level.sorted()[level.size * 9 / 10] / 20
        val runs = ArrayList<IntRange>()
        var from = -1
        for (f in 0..level.size) if (f < level.size && level[f] <= quiet) { if (from < 0) from = f } else if (from >= 0) { runs += from until f; from = -1 }
        var score = emptyList<Double>()
        val cuts = (1 until weights.size).map { k ->
            val guess = level.size.toLong() * weights.take(k).sum() / weights.sum()
            val near = runs.filter { abs((it.first + it.last) / 2 - guess) < level.size * 3 / 20 && it.first > 0 && it.last < level.size - 1 }.filter { it.count() >= 30 }
                .map { it to it.count() - abs((it.first + it.last) / 2 - guess) * 0.04 }.sortedByDescending { it.second }.also { score = it.map { x -> x.second } }.map { it.first }
            val best = near.firstOrNull()
            // 点数は無音の長さから、見当との隔たり（1秒につき0.04秒）を引いたもの。次点と0.1秒差がなければ決めない
            if (best == null || score.size > 1 && score[0] - score[1] < 5) {
                why("切れ目の候補 " + near.take(3).joinToString("、") { "%.1f秒目に%.2f秒".format(it.first / 50.0, it.count() / 50.0) })
                return null
            }
            best
        }
        if (cuts.zipWithNext().any { (a, c) -> a.last >= c.first }) return null
        return (0..cuts.size).map { k -> // 前後に0.2秒ずつ間を残す
            val s = if (k == 0) 0 else cuts[k - 1].last - 9
            val e = if (k == cuts.size) (wav.size - start) / 2 else (cuts[k].first + 10) * step
            of(wav.copyOfRange(start + s * step * 2, start + e * 2), rate)
        }
    }
}

/** 16bitのWAV（GeminiとAndroidの音声合成が出すもの）を、48kHz・モノラルで読む。 */
fun Wav.read(wav: ByteArray): Pcm {
    val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    var at = 12
    while (at + 8 <= wav.size && String(wav, at, 4, Charsets.ISO_8859_1) != "data") at += 8 + b.getInt(at + 4).coerceAtLeast(0).let { it + it % 2 }
    val ch = b.getShort(22).toInt()
    if (at + 8 > wav.size || b.getShort(34).toInt() != 16 || ch !in 1..2) throw java.io.IOException("音声の形式が違います")
    val s = at + 8
    return Mix.resample(ShortArray((wav.size - s) / 2 / ch) { i -> if (ch == 1) b.getShort(s + i * 2) else ((b.getShort(s + i * 4) + b.getShort(s + i * 4 + 2)) / 2).toShort() }, 1, b.getInt(24))
}
