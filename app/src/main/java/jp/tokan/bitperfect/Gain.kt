package jp.tokan.bitperfect

import android.media.AudioFormat
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * アプリ内デジタル音量。gain = 1（0 dB）のときは一切触らない＝ビットパーフェクトを保つ。
 * 1 未満のときだけ PCM を書き換える（＝その間はビットパーフェクトではない）。
 * 変化時はチャンク内で直線的に補間してクリックノイズを防ぐ。16bit のみ TPDF ディザで量子化歪みを抑える。
 */
object Gain {
    const val MIN_DB = -60f

    fun dbToLinear(db: Float): Float = if (db <= MIN_DB) 0f else 10f.pow(db / 20f)

    private var seed = 0x2545F491

    private fun rnd(): Float { // xorshift32 → [-0.5, 0.5)
        var x = seed
        x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
        seed = x
        return (x ushr 8) / 16_777_216f - 0.5f
    }

    /** buf[0, n) を from→to のゲインで書き換える（n はフレーム境界）。 */
    fun apply(buf: ByteArray, n: Int, f: PcmFormat, from: Float, to: Float, q: Quantizer16? = null) {
        val bps = f.bytesPerSample
        val count = n / bps
        if (count == 0) return
        val step = (to - from) / count
        var g = from
        var p = 0
        when (f.encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> repeat(count) { i ->
                val s = (buf[p].toInt() and 0xFF) or (buf[p + 1].toInt() shl 8)
                val v = if (q != null) q.sample(i % f.channels, s * g.toDouble()) else (s * g + rnd() + rnd()).roundToInt().coerceIn(-32768, 32767)
                buf[p] = v.toByte(); buf[p + 1] = (v shr 8).toByte()
                p += 2; g += step
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> repeat(count) {
                val s = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8) or (buf[p + 2].toInt() shl 16)
                val v = (s * g).roundToInt().coerceIn(-8_388_608, 8_388_607)
                buf[p] = v.toByte(); buf[p + 1] = (v shr 8).toByte(); buf[p + 2] = (v shr 16).toByte()
                p += 3; g += step
            }
            AudioFormat.ENCODING_PCM_32BIT -> repeat(count) {
                val s = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8) or
                    ((buf[p + 2].toInt() and 0xFF) shl 16) or (buf[p + 3].toInt() shl 24)
                val v = (s * g.toDouble()).roundToLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                buf[p] = v.toByte(); buf[p + 1] = (v shr 8).toByte(); buf[p + 2] = (v shr 16).toByte(); buf[p + 3] = (v shr 24).toByte()
                p += 4; g += step
            }
            AudioFormat.ENCODING_PCM_FLOAT -> repeat(count) {
                val bits = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8) or
                    ((buf[p + 2].toInt() and 0xFF) shl 16) or (buf[p + 3].toInt() shl 24)
                val v = java.lang.Float.floatToRawIntBits(java.lang.Float.intBitsToFloat(bits) * g)
                buf[p] = v.toByte(); buf[p + 1] = (v shr 8).toByte(); buf[p + 2] = (v shr 16).toByte(); buf[p + 3] = (v shr 24).toByte()
                p += 4; g += step
            }
            AudioFormat.ENCODING_PCM_8BIT -> repeat(count) { // 8bit は符号なし（中心 128）
                val v = (((buf[p].toInt() and 0xFF) - 128) * g).roundToInt().coerceIn(-128, 127) + 128
                buf[p] = v.toByte()
                p += 1; g += step
            }
        }
    }
}
