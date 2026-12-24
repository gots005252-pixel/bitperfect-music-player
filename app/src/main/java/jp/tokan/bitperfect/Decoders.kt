package jp.tokan.bitperfect

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import java.io.IOException

/** MP3 の float 復号（app/src/main/cpp/mp3.c）。 */
internal object Mp3Native {
    /** ライブラリを読めない端末では OS のデコーダーを使う。 */
    val available = runCatching { System.loadLibrary("tuneingam") }.isSuccess
    external fun open(): Long
    external fun close(h: Long)
    external fun decode(h: Long, packet: ByteArray, size: Int, rate: Int, channels: Int, out: ByteArray): Int
}

/**
 * MP3 の復号と頭・終わりの切りそろえ。OS の経路（デコーダーの遅れ 529 サンプル＋エンコーダーの詰め物を除く）と同じ位置になる。
 * delay / padding は MediaExtractor が LAME の情報から読んだ値（無ければ 0）。
 */
internal class Mp3Decoder(private val rate: Int, private val channels: Int, delay: Int, padding: Int) {
    private var h = Mp3Native.open().also { if (it == 0L) throw IOException("Out of memory") }
    private val frame = channels * 4
    private var skip = (DECODER_DELAY + delay.coerceAtLeast(0)) * frame
    private val hold = (padding - DECODER_DELAY).coerceAtLeast(0) * frame // 曲の終わりに捨てる分。いつも手元に残しておく
    private val pcm = ByteArray(MAX_OUT)
    private val buf = ByteArray(hold + MAX_OUT)
    private var len = 0
    val maxOutput get() = buf.size

    fun decode(packet: ByteArray, size: Int, out: ByteArray): Int {
        val n = Mp3Native.decode(h, packet, size, rate, channels, pcm)
        if (n < 0) throw IOException(if (n == -1) "The sample rate changes in the middle of this MP3" else "MP3 data is damaged")
        val s = minOf(skip, n); skip -= s
        System.arraycopy(pcm, s, buf, len, n - s); len += n - s
        val ready = (len - hold).coerceAtLeast(0)
        System.arraycopy(buf, 0, out, 0, ready)
        System.arraycopy(buf, ready, buf, 0, len - ready); len -= ready
        return ready
    }

    fun close() { if (h != 0L) Mp3Native.close(h); h = 0 }

    private companion object {
        const val DECODER_DELAY = 529
        const val MAX_OUT = 1152 * 2 * 4 * 8
    }
}

internal object Decoders {
    private const val INPROC_AAC = "c2.android.inproc.aac.decoder"

    /**
     * OS のデコーダーを用意して動かし始める。AAC は次の 2 つで音を良くする。
     *  - DRC（小さな音量向けの圧縮・音量合わせ。情報の入ったファイルでは既定で効く）を切る
     *  - Android 17 の新しい浮動小数点のデコーダーがあれば float で受け取る（basic = true なら使わない）
     */
    fun start(mime: String, fmt: MediaFormat, basic: Boolean): MediaCodec {
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            fmt.setInteger(MediaFormat.KEY_AAC_DRC_TARGET_REFERENCE_LEVEL, -1)
            fmt.setInteger(MediaFormat.KEY_AAC_DRC_ATTENUATION_FACTOR, 0)
            fmt.setInteger(MediaFormat.KEY_AAC_DRC_BOOST_FACTOR, 0)
            fmt.setInteger(MediaFormat.KEY_AAC_DRC_HEAVY_COMPRESSION, 0)
            fmt.setInteger(MediaFormat.KEY_AAC_DRC_EFFECT_TYPE, -1)
            if (!basic && Build.VERSION.SDK_INT >= 37) {
                val f = MediaFormat(fmt).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }
                var c: MediaCodec? = null
                try {
                    c = MediaCodec.createByCodecName(INPROC_AAC)
                    c.configure(f, null, null, 0)
                    c.start()
                    return c
                } catch (_: Exception) { runCatching { c?.release() } } // 無い・受け付けない → 標準のデコーダー
            }
        }
        val c = MediaCodec.createDecoderByType(mime)
        try { c.configure(fmt, null, null, 0); c.start() } catch (e: Exception) { runCatching { c.release() }; throw e }
        return c
    }

    fun isInproc(c: MediaCodec) = runCatching { c.name == INPROC_AAC }.getOrDefault(false)
}
