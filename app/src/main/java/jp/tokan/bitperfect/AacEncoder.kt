package jp.tokan.bitperfect

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.File
import java.io.IOException

/**
 * AAC（.m4a）エンコーダー。端末の AAC-LC エンコーダー（MediaCodec）で圧縮し、
 * 自前の M4aWriter でタグ・ジャケット付きのファイルにする。
 */
class AacEncoder(file: File, private val sampleRate: Int, private val channels: Int, bitrate: Int, tags: RipTags?) : AutoCloseable {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val writer = M4aWriter(file, sampleRate, channels, bitrate).also { it.tags = tags }
    private val info = MediaCodec.BufferInfo()
    private var samples = 0L
    private var outBuf = ByteArray(8192)

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    /** 16bit リトルエンディアン、チャンネル交互の PCM。 */
    fun write(pcm: ByteArray, off: Int, len: Int) {
        var p = off
        val end = off + len
        while (p < end) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val ib = codec.getInputBuffer(i)!!
                ib.clear()
                val n = minOf(ib.remaining(), end - p) / (2 * channels) * (2 * channels)
                ib.put(pcm, p, n)
                codec.queueInputBuffer(i, 0, n, samples * 1_000_000L / sampleRate, 0)
                samples += n / (2 * channels)
                p += n
            }
            drain(false)
        }
    }

    private fun drain(untilEnd: Boolean) {
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (untilEnd) 10_000 else 0)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { if (untilEnd) continue else return }
            if (o < 0) continue // 形式の変更など
            val ob = codec.getOutputBuffer(o)!!
            if (outBuf.size < info.size) outBuf = ByteArray(info.size)
            ob.position(info.offset); ob.get(outBuf, 0, info.size)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) writer.setConfig(outBuf.copyOf(info.size))
            else if (info.size > 0) writer.writeFrame(outBuf, 0, info.size)
            codec.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    override fun close() {
        try {
            var queued = false
            var guard = 0
            while (!queued) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) { codec.queueInputBuffer(i, 0, 0, samples * 1_000_000L / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM); queued = true }
                else { drain(false); if (++guard > 500) throw IOException("AAC encoder stalled") }
            }
            drain(true)
        } finally {
            runCatching { codec.stop() }; codec.release()
            writer.close()
        }
    }
}
