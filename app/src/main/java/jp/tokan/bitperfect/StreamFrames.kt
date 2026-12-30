package jp.tokan.bitperfect

import java.io.EOFException
import java.io.InputStream

/**
 * ネットラジオ（Icecast / SHOUTcast）の音声を 1 フレームずつ取り出す。Android に依存しない部分。
 *  - ICY メタデータ（一定間隔で差し込まれる曲名情報）を取り除き、StreamTitle を [onTitle] に渡す
 *  - MP3 / AAC（ADTS）のフレーム境界を見つけ、ヘッダーの一貫性で誤検出を防ぐ
 */
class StreamFrames(private val input: InputStream, private val metaInt: Int, private val onTitle: (String) -> Unit = {}) {
    enum class Kind { MP3, AAC }

    class Frame(val data: ByteArray, val offset: Int, val length: Int)

    /** 最初のフレームから分かる形式。 */
    var kind: Kind? = null; private set
    var sampleRate = 0; private set
    var channels = 0; private set
    var aacProfile = 1; private set     // AAC の AudioObjectType（2 = LC）
    var aacRateIndex = 0; private set
    var samplesPerFrame = 1152; private set

    private var untilMeta = metaInt
    private var fixedHeader = -1        // 1 フレーム目のヘッダーのうち変わらない部分

    // ---- ICY メタデータを除いた 1 バイト読み ----
    private fun rawRead(): Int {
        if (metaInt > 0 && untilMeta == 0) {
            val len = input.read()
            if (len < 0) return -1
            if (len > 0) {
                val m = ByteArray(len * 16)
                var got = 0
                while (got < m.size) { val n = input.read(m, got, m.size - got); if (n < 0) return -1; got += n }
                parseMeta(decodeText(m).trimEnd('\u0000'))
            }
            untilMeta = metaInt
        }
        val b = input.read()
        if (b >= 0 && metaInt > 0) untilMeta--
        return b
    }

    private fun readFully(dst: ByteArray, off: Int, len: Int) {
        for (i in 0 until len) { val b = rawRead(); if (b < 0) throw EOFException(); dst[off + i] = b.toByte() }
    }

    /** 文字化け対策：UTF-8 として不正なら Latin-1 とみなす（多くの局はどちらか）。 */
    private fun decodeText(b: ByteArray): String =
        try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString() } catch (_: java.nio.charset.CharacterCodingException) { String(b, Charsets.ISO_8859_1) }

    private fun parseMeta(s: String) {
        val m = Regex("StreamTitle='(.*?)';", RegexOption.DOT_MATCHES_ALL).find(s) ?: return
        val t = m.groupValues[1].trim()
        if (t.isNotEmpty()) onTitle(t)
    }

    /** 次のフレーム。終端なら null。 */
    fun next(): Frame? {
        var b0 = rawRead()
        var resync = 0
        while (true) {
            if (b0 < 0) return null
            if (b0 == 0xFF) {
                val b1 = rawRead(); if (b1 < 0) return null
                if (b1 and 0xE0 == 0xE0) {
                    val h = ByteArray(4)
                    h[0] = 0xFF.toByte(); h[1] = b1.toByte()
                    readFully(h, 2, 2)
                    val header = ((h[0].toInt() and 0xFF) shl 24) or ((h[1].toInt() and 0xFF) shl 16) or ((h[2].toInt() and 0xFF) shl 8) or (h[3].toInt() and 0xFF)
                    val f = if (b1 and 0xF6 == 0xF0) adts(h, header) else mp3(h, header)
                    if (f != null) return f
                    b0 = h[3].toInt() and 0xFF // 誤検出：続きから探し直す
                } else b0 = b1
            } else b0 = rawRead()
            if (++resync > 1_000_000) throw java.io.IOException("No audio frames found in the stream")
        }
    }

    // ---- MP3（MPEG-1/2/2.5 Layer III） ----
    private fun mp3(h: ByteArray, header: Int): Frame? {
        val ver = (header shr 19) and 3       // 0 = 2.5, 2 = 2, 3 = 1
        val layer = (header shr 17) and 3     // 1 = Layer III
        val brIdx = (header shr 12) and 15
        val srIdx = (header shr 10) and 3
        val pad = (header shr 9) and 1
        val chMode = (header shr 6) and 3
        if (ver == 1 || layer != 1 || brIdx == 0 || brIdx == 15 || srIdx == 3) return null
        val fixed = header and 0xFFFE0C00.toInt() // 同期・版・層・標本化周波数
        if (fixedHeader != -1 && fixed != fixedHeader) return null
        val mpeg1 = ver == 3
        val br = (if (mpeg1) MP3_BR_V1 else MP3_BR_V2)[brIdx]
        val sr = MP3_SR[srIdx] / (when (ver) { 3 -> 1; 2 -> 2; else -> 4 })
        val spf = if (mpeg1) 1152 else 576
        val len = spf / 8 * br * 1000 / sr + pad
        if (len < 8 || len > 8000) return null
        val data = ByteArray(len)
        System.arraycopy(h, 0, data, 0, 4)
        readFully(data, 4, len - 4)
        if (fixedHeader == -1) {
            fixedHeader = fixed; kind = Kind.MP3; sampleRate = sr; channels = if (chMode == 3) 1 else 2
            samplesPerFrame = spf
        }
        return Frame(data, 0, len)
    }

    // ---- AAC（ADTS） ----
    private fun adts(h: ByteArray, header: Int): Frame? {
        val rest = ByteArray(3)
        readFully(rest, 0, 3)
        val b2 = h[2].toInt() and 0xFF; val b3 = h[3].toInt() and 0xFF
        val b4 = rest[0].toInt() and 0xFF; val b5 = rest[1].toInt() and 0xFF
        val protectionAbsent = (h[1].toInt() and 1) == 1
        val profile = (b2 shr 6) and 3
        val srIdx = (b2 shr 2) and 15
        val ch = ((b2 and 1) shl 2) or ((b3 shr 6) and 3)
        val len = ((b3 and 3) shl 11) or (b4 shl 3) or (b5 shr 5)
        val hdr = if (protectionAbsent) 7 else 9
        if (srIdx >= 13 || len <= hdr || len > 8192) return null
        val fixedKey = (profile shl 8) or (srIdx shl 4) or ch
        if (fixedHeader != -1 && fixedKey != fixedHeader) return null
        val data = ByteArray(len)
        System.arraycopy(h, 0, data, 0, 4); System.arraycopy(rest, 0, data, 4, 3)
        readFully(data, 7, len - 7)
        if (fixedHeader == -1) {
            fixedHeader = fixedKey; kind = Kind.AAC; aacProfile = profile + 1; aacRateIndex = srIdx
            sampleRate = AAC_SR[srIdx]; channels = if (ch == 0) 2 else ch; samplesPerFrame = 1024
        }
        // 生の AAC フレーム（ADTS ヘッダーを除く）
        return Frame(data, hdr, len - hdr)
    }

    /** AAC デコーダーに渡す AudioSpecificConfig（2 バイト）。 */
    fun aacConfig(): ByteArray {
        val v = (aacProfile shl 11) or (aacRateIndex shl 7) or ((if (channels > 7) 2 else channels) shl 3)
        return byteArrayOf((v shr 8).toByte(), v.toByte())
    }

    companion object {
        private val MP3_BR_V1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        private val MP3_BR_V2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
        private val MP3_SR = intArrayOf(44100, 48000, 32000, 0)
        private val AAC_SR = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}
