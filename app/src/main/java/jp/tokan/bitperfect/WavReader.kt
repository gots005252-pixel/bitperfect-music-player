package jp.tokan.bitperfect

import android.content.Context
import android.media.AudioFormat
import android.net.Uri
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WAV（RIFF）ヘッダーを解析した結果。
 * WAV の PCM はデコード不要なので「ファイルのPCM形式」＝「デコーダー出力のPCM形式」になる。
 */
data class WavInfo(
    val formatTag: Int,          // 1=PCM整数, 3=IEEE float, 0xFFFE=拡張形式
    val isFloat: Boolean,
    val channels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,      // コンテナのビット数（例: 24bit は 3バイト/サンプル）
    val validBits: Int,          // 実際に有効なビット数（拡張形式のみ別値になりうる）
    val blockAlign: Int,         // 1フレームのバイト数
    val dataOffset: Long,        // data チャンク本体の開始位置（バイト）
    val dataSize: Long,          // data チャンク本体のサイズ（バイト）
) {
    val totalFrames: Long get() = if (blockAlign > 0) dataSize / blockAlign else 0
    val durationMs: Long get() = if (sampleRate > 0) totalFrames * 1000 / sampleRate else 0

    /** AudioTrack に渡すエンコーディング。対応しない組み合わせは null。 */
    fun toAndroidEncoding(): Int? = when {
        isFloat && bitsPerSample == 32 -> AudioFormat.ENCODING_PCM_FLOAT
        isFloat -> null
        bitsPerSample == 8 -> AudioFormat.ENCODING_PCM_8BIT
        bitsPerSample == 16 -> AudioFormat.ENCODING_PCM_16BIT
        bitsPerSample == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
        bitsPerSample == 32 -> AudioFormat.ENCODING_PCM_32BIT
        else -> null
    }

    /** 第3段階はモノラル/ステレオのみ。多チャンネルは後段階で対応。 */
    fun toChannelMask(): Int? = when (channels) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        else -> null
    }

    fun describe(): String {
        val kind = if (isFloat) "浮動小数点" else "整数"
        val valid = if (validBits != bitsPerSample) "（有効 ${validBits}bit）" else ""
        return "PCM $kind ${bitsPerSample}bit$valid / ${sampleRate} Hz / ${channels}ch"
    }
}

class WavFormatException(message: String) : IOException(message)

object WavReader {

    fun parse(context: Context, uri: Uri): WavInfo {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("ファイルを開けませんでした")
        input.use { return parse(input) }
    }

    fun parse(input: InputStream): WavInfo {
        var pos = 0L
        fun readExact(n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) throw WavFormatException("ファイルが途中で終わっています")
                off += r
            }
            pos += n
            return buf
        }
        fun le(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun skipExact(n: Long) {
            var left = n
            while (left > 0) {
                val s = input.skip(left)
                if (s <= 0) {
                    if (input.read() < 0) throw WavFormatException("ファイルが途中で終わっています")
                    left -= 1
                } else left -= s
            }
            pos += n
        }

        val riff = readExact(12)
        val riffId = String(riff, 0, 4, Charsets.US_ASCII)
        val waveId = String(riff, 8, 4, Charsets.US_ASCII)
        if (riffId == "RF64") throw WavFormatException("RF64（4GB超WAV）は未対応です")
        if (riffId != "RIFF" || waveId != "WAVE") throw WavFormatException("WAV（RIFF/WAVE）ではありません")

        var fmt: ByteArray? = null
        while (true) {
            val header = readExact(8)
            val id = String(header, 0, 4, Charsets.US_ASCII)
            val size = le(header).getInt(4).toLong() and 0xFFFFFFFFL
            when (id) {
                "fmt " -> {
                    fmt = readExact(size.toInt())
                    if (size % 2 == 1L) skipExact(1)
                }
                "data" -> {
                    val f = fmt ?: throw WavFormatException("fmt チャンクより前に data チャンクがあります")
                    return buildInfo(f, dataOffset = pos, dataSize = size)
                }
                else -> skipExact(size + (size % 2)) // LIST などは読み飛ばす（RIFF は偶数境界）
            }
        }
    }

    private fun buildInfo(fmt: ByteArray, dataOffset: Long, dataSize: Long): WavInfo {
        if (fmt.size < 16) throw WavFormatException("fmt チャンクが短すぎます")
        val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
        val tag = b.getShort(0).toInt() and 0xFFFF
        val channels = b.getShort(2).toInt() and 0xFFFF
        val sampleRate = b.getInt(4)
        val blockAlign = b.getShort(12).toInt() and 0xFFFF
        val bits = b.getShort(14).toInt() and 0xFFFF

        var isFloat: Boolean
        var validBits = bits
        when (tag) {
            1 -> isFloat = false
            3 -> isFloat = true
            0xFFFE -> {
                if (fmt.size < 40) throw WavFormatException("拡張WAVの fmt が短すぎます")
                validBits = b.getShort(18).toInt() and 0xFFFF
                val subFormat = b.getShort(24).toInt() and 0xFFFF // GUID 先頭2バイト
                isFloat = when (subFormat) {
                    1 -> false
                    3 -> true
                    else -> throw WavFormatException("拡張WAVのサブ形式 $subFormat は未対応です")
                }
            }
            else -> throw WavFormatException("WAV の形式コード $tag は未対応です（圧縮WAVなど）")
        }
        if (channels <= 0 || sampleRate <= 0 || blockAlign != channels * bits / 8) {
            throw WavFormatException("ヘッダーの値が不整合です（ch=$channels, rate=$sampleRate, align=$blockAlign, bits=$bits）")
        }
        return WavInfo(tag, isFloat, channels, sampleRate, bits, validBits, blockAlign, dataOffset, dataSize)
    }
}
