package jp.tokan.bitperfect

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** AudioTrack に渡す PCM の形式。 */
data class PcmFormat(val encoding: Int, val sampleRate: Int, val channels: Int) {
    val bytesPerSample: Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }
    val frameBytes: Int get() = bytesPerSample * channels

    /** Android の標準チャンネル配置。該当しないチャンネル数は null（再生対象外）。 */
    val channelMask: Int? = when (channels) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        else -> null
    }

    fun toAudioFormat(): AudioFormat? {
        val mask = channelMask ?: return null
        if (bytesPerSample == 0) return null
        // 24bit / 32bit 整数の AudioFormat は Android 12 から（それより前は例外になるので null）
        return try { AudioFormat.Builder().setEncoding(encoding).setSampleRate(sampleRate).setChannelMask(mask).build() } catch (_: Exception) { null }
    }

    fun describe() = "${encodingName(encoding)} / $sampleRate Hz / ${channelsName(channels)}"
}

/** ファイル（コンテナ・コーデック）側の情報。 */
data class SourceInfo(
    val codec: String,
    val lossless: Boolean,
    val sampleRate: Int,
    val channels: Int,
    val bits: Int?,
    val durationMs: Long,
) {
    fun describe(): String {
        val b = bits?.let { "${it}bit / " } ?: ""
        val kind = if (lossless) "lossless" else "lossy"
        return "$codec ($kind) / $b$sampleRate Hz / ${channelsName(channels)}"
    }
}

/** 再生用 PCM を順に取り出す口。read は常にフレーム単位のバイト数を返す（終端で -1）。 */
interface PcmSource : Closeable {
    val source: SourceInfo
    val output: PcmFormat
    val decoderName: String
    /** アプリ内で行った形式変換（値を変えない再パックのみ）。無ければ null。 */
    val conversion: String?
    /** 再パック時に「24bit 整数で表せなかった」サンプル数。0 以外なら値が変わっている。 */
    val inexactSamples: Long
    fun read(buf: ByteArray): Int
}

object PcmSources {
    /**
     * WAV（PCM/float）は自前で無加工読み出し、それ以外は MediaExtractor + MediaCodec でデコード。
     * startMs > 0 なら、その位置から読み出す（シーク）。
     */
    fun open(context: Context, uri: Uri, startMs: Long = 0): PcmSource {
        if (Radio.isLive(uri)) return LiveSource(uri.toString())
        val wav = try { WavReader.parse(context, uri) } catch (_: IOException) { null }
        if (wav != null && wav.pcmFormat().toAudioFormat() != null) return WavSource(context, uri, wav, startMs)
        return try { CodecSource(context, uri, startMs) } catch (_: InprocFailed) { CodecSource(context, uri, startMs, basic = true) }
    }
}

// ---------------------------------------------------------------- WAV

private class WavSource(context: Context, uri: Uri, private val wav: WavInfo, startMs: Long) : PcmSource {
    private val input: InputStream = context.contentResolver.openInputStream(uri)
        ?: throw IOException("Cannot open file")
    private var remaining = wav.dataSize - wav.dataSize % wav.blockAlign

    override val output = wav.pcmFormat()
    override val source = SourceInfo(
        codec = "WAV / PCM " + if (wav.isFloat) "float" else "integer",
        lossless = true,
        sampleRate = wav.sampleRate,
        channels = wav.channels,
        bits = wav.validBits,
        durationMs = wav.durationMs,
    )
    override val decoderName = "None (WAV PCM sent as is)"
    override val conversion: String? = null
    override val inexactSamples = 0L

    init {
        val skipBytes = (startMs * wav.sampleRate / 1000 * wav.blockAlign).coerceIn(0, remaining)
        try { skipFully(input, wav.dataOffset + skipBytes) } catch (e: IOException) { input.close(); throw e }
        remaining -= skipBytes
    }

    override fun read(buf: ByteArray): Int {
        if (remaining <= 0) return -1
        val want = minOf(buf.size.toLong(), remaining).toInt()
        var off = 0
        while (off < want) {
            val r = input.read(buf, off, want - off)
            if (r < 0) break
            off += r
        }
        val n = off - off % wav.blockAlign
        remaining = if (off < want) 0 else remaining - n
        return if (n == 0) -1 else n
    }

    override fun close() = input.close()
}

// ---------------------------------------------------------------- MediaCodec

/** Android 17 の新しい AAC デコーダーで開けなかった（標準のデコーダーで開き直す）。 */
private class InprocFailed(e: Exception) : IOException(e.message, e)

private class CodecSource(context: Context, uri: Uri, startMs: Long, basic: Boolean = false) : PcmSource {
    private val extractor = MediaExtractor()
    private lateinit var codec: MediaCodec
    /** ALAC はデコーダーが無い機種（Pixel など）があるので、アプリ内で復号する。 */
    private var alac: AlacDecoder? = null
    private var mp3: Mp3Decoder? = null
    private var packet = java.nio.ByteBuffer.allocate(0)
    private val bufInfo = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var repack24 = false

    // デコーダー出力の未消費分（コピーは1回だけ）
    private var pend = ByteArray(0)
    private var pendPos = 0
    private var pendLen = 0

    override lateinit var source: SourceInfo
    override lateinit var output: PcmFormat
    override lateinit var decoderName: String
    override var conversion: String? = null
    @Volatile override var inexactSamples = 0L

    init {
        try {
            Lan.require(uri.toString())
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track found")
            extractor.selectTrack(track)
            if (startMs > 0) extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val fmt = extractor.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val lossless = mime in LOSSLESS_MIMES
            val bits = sourceBits(fmt)
            source = SourceInfo(
                codec = codecName(mime),
                lossless = lossless,
                sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                bits = bits,
                durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000 else 0,
            )
            // 可逆で 16bit を超える（または不明な）音源は float 出力を要求して 24bit 精度を保つ
            if (lossless && (bits == null || bits > 16)) {
                fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
            }
            if (mime == "audio/alac" || mime == "audio/x-alac") openAlac(fmt)
            else if (mime == MediaFormat.MIMETYPE_AUDIO_MPEG && source.channels <= 2 && Mp3Native.available) openMp3(fmt)
            else {
                codec = Decoders.start(mime, fmt, basic)
                decoderName = codec.name
            }
            while (!this::output.isInitialized && !outputDone) pump()
            if (!this::output.isInitialized) throw IOException("Decoder did not report an output format")
        } catch (e: Exception) {
            val inproc = this::codec.isInitialized && Decoders.isInproc(codec)
            close()
            throw if (inproc) InprocFailed(e) else if (e is IOException) e else IOException("Cannot decode: ${e.message}", e)
        }
    }

    private fun openAlac(fmt: MediaFormat) {
        val csd = fmt.getByteBuffer("csd-0")?.duplicate() ?: throw IOException("ALAC header is missing")
        val d = AlacDecoder(ByteArray(csd.remaining()).also { csd.get(it) })
        alac = d
        decoderName = "Built-in ALAC decoder"
        source = source.copy(sampleRate = d.sampleRate, channels = d.channels, bits = d.bits)
        output = PcmFormat(
            when (d.outBytes) {
                2 -> AudioFormat.ENCODING_PCM_16BIT
                3 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                else -> AudioFormat.ENCODING_PCM_32BIT
            }, d.sampleRate, d.channels,
        )
        ensure(d.maxOutput)
        val max = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        packet = java.nio.ByteBuffer.allocate(maxOf(max, d.maxOutput + 1024)) // 圧縮できないパケットでも元の大きさ＋見出し程度
    }

    private fun openMp3(fmt: MediaFormat) {
        fun int(k: String) = if (fmt.containsKey(k)) fmt.getInteger(k) else 0
        val d = Mp3Decoder(source.sampleRate, source.channels, int("encoder-delay"), int("encoder-padding"))
        mp3 = d
        decoderName = "Built-in MP3 decoder (32-bit float)"
        output = PcmFormat(AudioFormat.ENCODING_PCM_FLOAT, source.sampleRate, source.channels)
        ensure(d.maxOutput)
        packet = java.nio.ByteBuffer.allocate(16384)
    }

    // デコーダーが止まったときの見張り：最後に音が出てきた時刻
    private var lastOutputAt = android.os.SystemClock.elapsedRealtime()

    override fun read(buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val avail = pendLen - pendPos
            if (avail > 0) {
                val c = minOf(avail, buf.size - n)
                System.arraycopy(pend, pendPos, buf, n, c)
                pendPos += c
                n += c
            } else if (outputDone) {
                break
            } else {
                val before = pendLen
                pump()
                val now = android.os.SystemClock.elapsedRealtime()
                if (pendLen != before || pendPos < pendLen) lastOutputAt = now
                else {
                    // ファイルを読み終えたのに終わりの合図が来ない（末尾が壊れた・特殊なファイル）→ 3 秒で曲の終わりとみなす
                    if (inputDone && now - lastOutputAt > 3_000) outputDone = true
                    // 途中で 15 秒も何も出てこない（デコーダーやネットが止まった）→ 待ち続けずに失敗として返す
                    else if (now - lastOutputAt > 15_000) throw IOException("Decoder stopped responding")
                }
            }
        }
        return if (n == 0) -1 else n
    }

    /** 入力を1つ送り、出力を1つ受け取る（どちらも無ければ短時間待つ）。 */
    private fun pump() {
        if (alac != null || mp3 != null) {
            val size = extractor.readSampleData(packet, 0)
            if (size < 0) { inputDone = true; outputDone = true; return }
            pendLen = alac?.decode(packet.array(), size, pend) ?: mp3!!.decode(packet.array(), size, pend)
            pendPos = 0
            extractor.advance()
            return
        }
        if (!inputDone) {
            val i = codec.dequeueInputBuffer(5_000)
            if (i >= 0) {
                val ib = codec.getInputBuffer(i)!!
                val size = extractor.readSampleData(ib, 0)
                if (size < 0) {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(i, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        val o = codec.dequeueOutputBuffer(bufInfo, 5_000)
        when {
            o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onOutputFormat(codec.outputFormat)
            o >= 0 -> {
                if (bufInfo.size > 0) {
                    if (!this::output.isInitialized) onOutputFormat(codec.getOutputFormat(o))
                    val ob = codec.getOutputBuffer(o)!!
                    ob.position(bufInfo.offset).limit(bufInfo.offset + bufInfo.size)
                    if (repack24) repackFloatTo24(ob) else {
                        ensure(bufInfo.size)
                        ob.get(pend, 0, bufInfo.size)
                        pendLen = bufInfo.size
                    }
                    pendPos = 0
                }
                codec.releaseOutputBuffer(o, false)
                if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
    }

    private fun onOutputFormat(f: MediaFormat) {
        val enc = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else AudioFormat.ENCODING_PCM_16BIT
        val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val next = if (enc == AudioFormat.ENCODING_PCM_FLOAT && source.lossless) {
            repack24 = true
            conversion = "Decoder float output repacked to 24-bit integer (values unchanged for lossless sources up to 24-bit)"
            PcmFormat(AudioFormat.ENCODING_PCM_24BIT_PACKED, rate, ch)
        } else PcmFormat(enc, rate, ch)
        if (this::output.isInitialized && next != output) {
            throw IOException("Output format changed during playback (${output.describe()} → ${next.describe()})")
        }
        output = next
    }

    /** float [-1,1) → 24bit 整数。×2^23 は誤差なく計算できるので、整数にならなければ元が 24bit を超える精度。 */
    private fun repackFloatTo24(ob: java.nio.ByteBuffer) {
        val fb = ob.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val count = fb.remaining()
        ensure(count * 3)
        var p = 0
        var inexact = 0L
        for (k in 0 until count) {
            val v = fb.get() * 8_388_608f
            var r = v.roundToInt()
            if (r.toFloat() != v) inexact++
            r = r.coerceIn(-8_388_608, 8_388_607)
            pend[p] = r.toByte(); pend[p + 1] = (r shr 8).toByte(); pend[p + 2] = (r shr 16).toByte()
            p += 3
        }
        if (inexact != 0L) inexactSamples += inexact
        pendLen = p
    }

    private fun ensure(n: Int) {
        if (pend.size < n) pend = ByteArray(n)
    }

    override fun close() {
        mp3?.close()
        if (this::codec.isInitialized) {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
        }
        extractor.release()
    }

    companion object {
        val LOSSLESS_MIMES = setOf("audio/flac", "audio/raw", "audio/alac", "audio/x-alac", "audio/ape", "audio/x-wavpack")

        fun sourceBits(f: MediaFormat): Int? = when {
            f.containsKey("bits-per-sample") -> f.getInteger("bits-per-sample")
            f.containsKey(MediaFormat.KEY_PCM_ENCODING) -> when (f.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                AudioFormat.ENCODING_PCM_8BIT -> 8
                AudioFormat.ENCODING_PCM_16BIT -> 16
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
                AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 32
                else -> null
            }
            else -> null
        }

        fun codecName(mime: String) = when (mime) {
            "audio/mpeg" -> "MP3"
            "audio/mp4a-latm" -> "AAC"
            "audio/flac" -> "FLAC"
            "audio/vorbis" -> "Ogg Vorbis"
            "audio/opus" -> "Opus"
            "audio/raw" -> "PCM"
            "audio/3gpp" -> "AMR-NB"
            "audio/amr-wb" -> "AMR-WB"
            "audio/alac", "audio/x-alac" -> "ALAC"
            "audio/g711-alaw" -> "G.711 A-law"
            "audio/g711-mlaw" -> "G.711 μ-law"
            "audio/ac3" -> "AC-3"
            "audio/eac3" -> "E-AC-3"
            else -> mime
        }
    }
}

// ---------------------------------------------------------------- 共通

internal fun skipFully(input: InputStream, n: Long) {
    var left = n
    while (left > 0) {
        val s = input.skip(left)
        if (s > 0) left -= s
        else if (input.read() >= 0) left -= 1
        else throw IOException("File ends unexpectedly")
    }
}

fun encodingName(e: Int): String = when (e) {
    AudioFormat.ENCODING_PCM_8BIT -> "PCM 8bit"
    AudioFormat.ENCODING_PCM_16BIT -> "PCM 16bit"
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24bit"
    AudioFormat.ENCODING_PCM_32BIT -> "PCM 32-bit integer"
    AudioFormat.ENCODING_PCM_FLOAT -> "PCM float"
    else -> "encoding=$e"
}

fun channelsName(ch: Int) = when (ch) {
    1 -> "Mono"
    2 -> "Stereo"
    else -> "${ch}ch"
}
